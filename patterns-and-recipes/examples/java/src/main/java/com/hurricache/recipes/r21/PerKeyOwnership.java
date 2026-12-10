package com.hurricache.recipes.r21;

import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Per-key ownership: one client owns the key; others read but never write.
 * Ownership is a WRITE lock taken with the owner's client_id: while the lock is
 * active, only the owner writes; every other client_id reads freely and gets
 * PermissionDenied on writes.
 */
@Component
public class PerKeyOwnership implements Recipe {

    static final byte[] KEY = Hc.b(System.getenv().getOrDefault("OWNERSHIP_KEY", "recipe:r21:state"));
    static final int OWNER = 100;
    static final int OTHER = 200;

    @Override
    public String id() {
        return "per-key-ownership";
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(KEY);
        hc.create(KEY, Variant.ofLong(0), OWNER);

        // owner takes ownership: a WRITE lock with its client_id
        LockStatus status = hc.lock(KEY, 10, OWNER);
        assert status == LockStatus.OK : "owner lock: " + status;

        // while owned, the other client can read but not write
        assert hc.getLong(KEY) == 0L;
        try {
            hc.add(KEY, 1, OTHER);
            throw new AssertionError("other client must not write while the key is owned");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }

        // a competing lock attempt is a normal CANT_LOCK, not an error
        if (hc.lock(KEY, 10, OTHER) != LockStatus.CANT_LOCK) {
            throw new AssertionError("expected CANT_LOCK");
        }

        // the owner works freely
        hc.add(KEY, 5, OWNER);
        assert hc.getLong(KEY) == 5L;

        // release: ownership ends, everyone gets access back
        if (hc.unlock(KEY, OWNER) != LockStatus.OK) {
            throw new AssertionError("cant unlock");
        }
        hc.add(KEY, 1, OTHER);
        assert hc.getLong(KEY) == 6L;

        System.out.println("INVARIANT OK: only the owner touched the key while owned; access returned after release");
    }
}
