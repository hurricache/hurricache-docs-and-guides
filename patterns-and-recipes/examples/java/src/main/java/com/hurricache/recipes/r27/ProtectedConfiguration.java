package com.hurricache.recipes.r27;

import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Protected configuration: only the config service writes; long ownership by re-lock.
 * The config service holds the config key long-term: a WRITE lock renewed by
 * periodic re-lock. When the service goes silent (shutdown), the lock expires
 * and another writer can take over — ownership follows liveness.
 */
@Component
public class ProtectedConfiguration implements Recipe {

    static final byte[] CONFIG = Hc.b(System.getenv().getOrDefault("CONFIG_KEY", "recipe:r27:config:app"));
    static final int CFG_SVC = 1;
    static final int OTHER = 2;
    static final long HOLD_S = 2;

    @Override
    public String id() {
        return "protected-configuration";
    }

    @Override
    public void run(Hc hc) {
        // a previous run may leave residual ownership: retry the seed until it expires
        boolean seeded = false;
        for (int attempt = 0; attempt < 10 && !seeded; attempt++) {
            hc.removeQuietly(CONFIG);
            try {
                hc.create(CONFIG, Variant.ofLong(1)); // config version 1
                seeded = true;
            } catch (HcError.AlreadyExists e) {
                hc.sleep(0.5);
            }
        }
        if (!seeded) {
            throw new IllegalStateException("cannot seed the config key");
        }

        // the config service takes long-term ownership
        if (hc.lock(CONFIG, HOLD_S, CFG_SVC) != LockStatus.OK) {
            throw new AssertionError("cant lock");
        }
        hc.add(CONFIG, 1, CFG_SVC); // publish version 2

        // while the owner is alive, another writer is refused on both paths
        if (hc.lock(CONFIG, HOLD_S, OTHER) != LockStatus.CANT_LOCK) {
            throw new AssertionError("expected CANT_LOCK");
        }
        try {
            hc.add(CONFIG, 10, OTHER);
            throw new AssertionError("foreign writer must be denied while the service owns the config");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }

        // the owner keeps the ownership alive while it works: periodic re-lock
        if (hc.lock(CONFIG, HOLD_S, CFG_SVC) != LockStatus.OK) {
            throw new AssertionError("cant lock");
        }
        hc.add(CONFIG, 1, CFG_SVC); // publish version 3

        // the service goes silent (shutdown): no more re-lock, the hold expires
        hc.sleep(HOLD_S + 1.5);

        // now another writer can take over
        if (hc.lock(CONFIG, HOLD_S, OTHER) != LockStatus.OK) {
            throw new AssertionError("cant lock");
        }
        hc.add(CONFIG, 1, OTHER); // publish version 4
        long version = hc.getLong(CONFIG);
        System.out.println("final: version=" + version + ", owner=writer-2");
        assert version == 4 : "versions 2..4 must land in order, got " + version;
        System.out.println("INVARIANT OK: only the owning service wrote; takeover followed its silence");
    }
}
