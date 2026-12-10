package com.hurricache.recipes.r25;

import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Service-owned counters: only the owning service writes; bursts, not holds.
 * A counter is owned by the metrics service during a short ownership burst:
 * lock → atomic adds → unlock. During the burst every other client_id can read
 * but gets PermissionDenied on writes; between bursts everyone reads freely.
 */
@Component
public class ServiceOwnedCounters implements Recipe {

    static final byte[] COUNTER = Hc.b(System.getenv().getOrDefault("COUNTER_KEY", "recipe:r25:metrics:api"));
    static final int SVC = 42;
    static final int OTHER = 7;

    @Override
    public String id() {
        return "service-owned-counters";
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(COUNTER);
        hc.create(COUNTER, Variant.ofLong(0));

        // ownership burst by the owning service: lock -> adds -> unlock
        if (hc.lock(COUNTER, 5, SVC) != LockStatus.OK) {
            throw new AssertionError("cant lock");
        }
        hc.add(COUNTER, 3, SVC);

        // during the burst, a foreign service can read but not write
        assert hc.getLong(COUNTER) == 3L;
        try {
            hc.add(COUNTER, 100, OTHER);
            throw new AssertionError("foreign write must be denied during the burst");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }

        hc.add(COUNTER, 4, SVC);
        if (hc.unlock(COUNTER, SVC) != LockStatus.OK) {
            throw new AssertionError("cant unlock");
        }

        // between bursts, everyone reads the total freely
        long total = hc.getLong(COUNTER);
        System.out.println("total after burst: " + total);
        assert total == 7 : "only the owner's increments must apply, got " + total;

        System.out.println("INVARIANT OK: only the owning service wrote; the total is readable between bursts");
    }
}
