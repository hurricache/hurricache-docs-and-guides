package com.hurricache.recipes.r22;

import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Multi-service state isolation: each service owns its keys; cross writes denied.
 * Service A (client_id=100) and service B (client_id=200) each take a WRITE lock
 * on their own state key. While the locks are active, A cannot write to B's key
 * and vice versa — the engine enforces the boundary on every operation.
 */
@Component
public class MultiServiceIsolation implements Recipe {

    static final int SVC_A = 100;
    static final int SVC_B = 200;
    static final byte[] KEY_A = Hc.b(System.getenv().getOrDefault("KEY_A", "recipe:r22:state:svc-a"));
    static final byte[] KEY_B = Hc.b(System.getenv().getOrDefault("KEY_B", "recipe:r22:state:svc-b"));

    @Override
    public String id() {
        return "multi-service-isolation";
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(KEY_A);
        hc.removeQuietly(KEY_B);
        hc.create(KEY_A, Variant.ofLong(0));
        hc.create(KEY_B, Variant.ofLong(0));

        // each service owns its own key
        if (hc.lock(KEY_A, 10, SVC_A) != LockStatus.OK){
            throw new AssertionError("cant lock");
        }
        if ( hc.lock(KEY_B, 10, SVC_B) != LockStatus.OK){
            throw new AssertionError("cant lock");
        }

        // each service modifies its own state freely
        hc.add(KEY_A, 10, SVC_A);
        hc.add(KEY_B, 20, SVC_B);

        // cross-service writes are denied by the engine
        try {
            hc.add(KEY_B, 999, SVC_A);
            throw new AssertionError("cross-service write must be denied");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }
        try {
            hc.add(KEY_A, 999, SVC_B);
            throw new AssertionError("cross-service write must be denied");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }

        long a = hc.getLong(KEY_A);
        long b = hc.getLong(KEY_B);
        System.out.println("state: svc-a=" + a + ", svc-b=" + b);
        assert a == 10 && b == 20 : "isolation broken: (" + a + ", " + b + ")";

        if (hc.unlock(KEY_A, SVC_A) != LockStatus.OK) {
            throw new AssertionError("cant unlock");
        }
        if (hc.unlock(KEY_B, SVC_B) != LockStatus.OK) {
            throw new AssertionError("cant unlock");
        }
        System.out.println("INVARIANT OK: each service changed only its own key; cross writes were denied");
    }
}