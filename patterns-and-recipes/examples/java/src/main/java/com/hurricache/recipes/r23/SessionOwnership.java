package com.hurricache.recipes.r23;

import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Distributed session ownership: one node writes the session; failover by lock expiry.
 * The node serving a user owns the session key: a WRITE lock with the node's
 * client_id. The lock lives `duration` seconds; if the owner dies, it stops
 * re-locking, the lock expires by itself, and the failover node takes over —
 * after which the old owner's writes are denied too (split-brain protection).
 */
@Component
public class SessionOwnership implements Recipe {

    static final byte[] SESSION = Hc.b(System.getenv().getOrDefault("SESSION_KEY", "recipe:r23:session:u-1"));
    static final int NODE1 = 101;
    static final int NODE2 = 102;
    static final long OWNERSHIP_S = 2;

    @Override
    public String id() {
        return "session-ownership";
    }

    private static LockStatus takeOver(Hc hc, int node) {
        return hc.lock(SESSION, OWNERSHIP_S, node);
    }

    @Override
    public void run(Hc hc) {
        // a previous run may leave residual ownership: retry the seed until it expires
        boolean seeded = false;
        for (int attempt = 0; attempt < 10 && !seeded; attempt++) {
            hc.removeQuietly(SESSION);
            try {
                hc.create(SESSION, Variant.ofLong(0));
                seeded = true;
            } catch (HcError.AlreadyExists e) {
                // still owned by a previous run's lock -> wait for it to expire
                hc.sleep(0.5);
            }
        }
        if (!seeded) {
            throw new IllegalStateException("cannot seed the session key");
        }

        // node-1 owns the session and works with it
        if (takeOver(hc, NODE1) != LockStatus.OK) {
            throw new AssertionError("cant lock");
        }
        hc.add(SESSION, 1, NODE1);

        // the live owner extends the ownership before it lapses (re-lock)
        hc.sleep(OWNERSHIP_S - 1);
        if (takeOver(hc, NODE1) != LockStatus.OK) {
            throw new AssertionError("cant lock");
        }
        hc.add(SESSION, 1, NODE1);

        // failover attempt while the owner is alive: politely refused
        if (takeOver(hc, NODE2) != LockStatus.CANT_LOCK) {
            throw new AssertionError("expected CANT_LOCK");
        }
        try {
            hc.add(SESSION, 1, NODE2);
            throw new AssertionError("standby node must not write while node-1 owns");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }

        // node-1 dies: it stops re-locking, the ownership expires by itself
        hc.sleep(OWNERSHIP_S + 1.5);

        // node-2 takes over — and the late node-1 loses its write rights too
        if (takeOver(hc, NODE2) != LockStatus.OK) {
            throw new AssertionError("cant lock");
        }
        hc.add(SESSION, 1, NODE2);
        assert hc.getLong(SESSION) == 3L;
        try {
            hc.add(SESSION, 1, NODE1);
            throw new AssertionError("late old owner must be denied after takeover");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }

        System.out.println("final: counter=" + hc.getLong(SESSION) + ", owner=node-2");
        System.out.println("INVARIANT OK: single writer at a time; takeover after expiry; old owner fenced off");
    }
}
