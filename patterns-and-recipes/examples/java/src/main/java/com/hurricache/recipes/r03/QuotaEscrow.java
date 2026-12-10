package com.hurricache.recipes.r03;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Distributed quota & escrow: children reserve chunks of a shared limit and
 * consume them locally, without hitting the parent on every operation.
 * The parent pool is a scalar counter guarded by CAS.
 */
@Component
public class QuotaEscrow implements Recipe {

    static final byte[] POOL = Hc.b(System.getenv().getOrDefault("POOL_KEY", "recipe:r3:pool"));
    static final long CHUNK = 1000;

    @Override
    public String id() {
        return "quota-escrow";
    }

    private static byte[] escrowKey(String node) {
        return Hc.b("recipe:r3:escrow:" + node);
    }

    private static boolean takeEscrow(Hc hc, String node) {
        byte[] key = escrowKey(node);
        boolean[] won = {false};
        Long[] pool = {null};
        boolean[] read = {false};

        boolean done = hc.casRetry(() -> {
            if (!read[0]) {
                pool[0] = hc.getLong(POOL);
                read[0] = true;
            }
            long current = pool[0];
            if (current < CHUNK) {
                return true; // decision: pool exhausted
            }
            Hc.CasRes res = hc.compareAndSet(POOL, current, current - CHUNK);
            if (res.success()) {
                hc.add(key, CHUNK);
                won[0] = true;
                return true;
            }
            if (res.expectedValue() == null) {
                read[0] = false;
            } else {
                pool[0] = res.expectedValue();
            }
            return false;
        });
        return done && won[0];
    }

    private static String consumeLocal(Hc hc, String node, long ops) {
        byte[] key = escrowKey(node);
        long spent = 0;
        while (spent < ops) {
            Long escrow = hc.getLong(key);
            if ((escrow == null ? 0 : escrow) <= 0 && !takeEscrow(hc, node)) {
                break;
            }
            hc.sub(key, 1);
            spent++;
        }
        return node + ": consumed=" + spent;
    }

    private static long release(Hc hc, String node) {
        byte[] key = escrowKey(node);
        long leftover = hc.getLong(key);
        if (leftover > 0) {
            hc.add(POOL, leftover);
            hc.exchange(key, 0);
        }
        return leftover;
    }

    @Override
    public void run(Hc hc) {
        for (byte[] key : new byte[][] {POOL, escrowKey("node-1"), escrowKey("node-2")}) {
            hc.removeQuietly(key);
        }
        hc.create(POOL, Variant.ofLong(1500));
        hc.create(escrowKey("node-1"), Variant.ofLong(0));
        hc.create(escrowKey("node-2"), Variant.ofLong(0));

        boolean w1, w2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> r1 = pool.submit(() -> takeEscrow(hc, "node-1"));
            Future<Boolean> r2 = pool.submit(() -> takeEscrow(hc, "node-2"));
            w1 = r1.get();
            w2 = r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("escrow race: node-1 -> " + w1 + ", node-2 -> " + w2
                + ", pool=" + hc.getLong(POOL));
        assert w1 != w2 : "only one child can get the chunk";

        String winner = w1 ? "node-1" : "node-2";
        System.out.println(consumeLocal(hc, winner, 250));
        long returned = release(hc, winner);
        System.out.println("released " + returned + " back to pool, pool=" + hc.getLong(POOL));

        long total = hc.getLong(POOL);
        assert total == 1500 - 250 : "pool drift: expected 1250, got " + total;
        System.out.println("INVARIANT OK: pool - spent == initial pool, no double reservation");
    }
}
