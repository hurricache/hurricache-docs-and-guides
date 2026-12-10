package com.hurricache.recipes.r02;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Hierarchical balance: every debit must keep all levels non-negative.
 * A WRITE lock on the map serializes read-check-update rounds; each level is
 * debited by an atomic sub_in_container. Locks are owned by client_id — only
 * the owner may access the key while holding the lock.
 */
@Component
public class HierarchicalBalance implements Recipe {

    static final byte[] BALANCES = Hc.b(System.getenv().getOrDefault("BALANCES_KEY", "recipe:r2:balances"));
    static final byte[] SUBSCRIBER = Hc.b("subscriber:alice");
    static final byte[] GROUP = Hc.b("group:g1");
    static final byte[] CORPORATE = Hc.b("corporate");
    static final byte[][] LEVELS = {SUBSCRIBER, GROUP, CORPORATE};
    static final long LOCK_DURATION_S = 10;

    private static final ThreadLocal<Integer> ownerIds = new ThreadLocal<>();
    private static int nextOwner = 100;

    private static synchronized int ownerId() {
        Integer current = ownerIds.get();
        if (current == null) {
            nextOwner++;
            current = nextOwner;
            ownerIds.set(current);
        }
        return current;
    }

    @Override
    public String id() {
        return "hierarchical-balance";
    }

    private static Map<String, Long> readAll(Hc hc, int clientId) {
        Map<String, Long> result = new LinkedHashMap<>();
        hc.getMap(BALANCES, clientId).forEach((k, v) -> result.put(Hc.str(k.getValue()), v.longValue()));
        return result;
    }

    private static String debit(Hc hc, long amount) {
        int owner = ownerId();
        while (hc.lock(BALANCES, LOCK_DURATION_S, owner) != LockStatus.OK) {
            hc.sleep(0.005);
        }
        try {
            Map<String, Long> state = readAll(hc, owner);
            for (byte[] level : LEVELS) {
                if (state.get(Hc.str(level)) - amount < 0) {
                    return "insufficient";
                }
            }
            for (byte[] level : LEVELS) {
                hc.subInContainer(BALANCES, level, amount, owner);
            }
            return "debited";
        } finally {
            hc.unlock(BALANCES, owner);
        }
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(BALANCES);
        var keys = java.util.List.of(
                com.hurricache.client.intf.Payload.of(SUBSCRIBER),
                com.hurricache.client.intf.Payload.of(GROUP),
                com.hurricache.client.intf.Payload.of(CORPORATE));
        var values = java.util.List.of(
                Variant.ofLong(1000), Variant.ofLong(5000), Variant.ofLong(20000));
        hc.createMap(BALANCES, keys, values);
        System.out.println("seed: " + readAll(hc, 0));

        String d1, d2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> r1 = pool.submit(() -> debit(hc, 700));
            Future<String> r2 = pool.submit(() -> debit(hc, 700));
            d1 = r1.get();
            d2 = r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("race: debit(700) -> " + d1 + ", debit(700) -> " + d2);

        Map<String, Long> finalState = readAll(hc, 0);
        System.out.println("final: " + finalState);
        for (byte[] level : LEVELS) {
            assert finalState.get(Hc.str(level)) >= 0 : "a level went below zero";
        }
        assert (d1.equals("debited") && d2.equals("insufficient"))
                || (d1.equals("insufficient") && d2.equals("debited"))
                : "exactly one debit must win, got (" + d1 + ", " + d2 + ")";
        System.out.println("INVARIANT OK: no level ever went below 0, and exactly one debit applied");
    }
}
