package com.hurricache.recipes.r12;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Duplicate transaction protection with idempotency keys.
 * Every incoming charge carries a client-generated request id. The first thing
 * the handler does is create-if-absent on idem:<req_id> with a TTL: the winner
 * executes the charge, the loser sees ALREADY_EXISTS and answers "duplicate"
 * without touching money.
 */
@Component
public class IdempotencyKeys implements Recipe {

    static final byte[] TOTAL = Hc.b(System.getenv().getOrDefault("TOTAL_KEY", "recipe:r12:charged:u-1"));
    static final Duration IDEM_TTL = Duration.ofSeconds(300);

    @Override
    public String id() {
        return "idempotency-keys";
    }

    private static byte[] idemKey(String reqId) {
        return Hc.b("recipe:r12:idem:" + reqId);
    }

    /** Charge `amount` exactly once per req_id. Returns "charged" or "duplicate". */
    private static String charge(Hc hc, String reqId, long amount) {
        try {
            // the idempotency record doubles as the execution ticket:
            // whoever creates it, executes the charge
            hc.create(idemKey(reqId), Variant.ofLong(amount), IDEM_TTL);
        } catch (HcError.AlreadyExists e) {
            return "duplicate";
        }
        hc.add(TOTAL, amount); // atomic: money moves once per ticket
        return "charged";
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(TOTAL);
        for (String rid : new String[] {"req-1", "req-2"}) {
            hc.removeQuietly(idemKey(rid));
        }
        hc.create(TOTAL, Variant.ofLong(0));

        String r1, r2, r3;
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<String> f1 = pool.submit(() -> charge(hc, "req-1", 100));
            Future<String> f2 = pool.submit(() -> charge(hc, "req-1", 100));
            Future<String> f3 = pool.submit(() -> charge(hc, "req-2", 40));
            r1 = f1.get();
            r2 = f2.get();
            r3 = f3.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("race: req-1 -> " + r1 + ", req-1 retry -> " + r2 + ", req-2 -> " + r3);

        String late = charge(hc, "req-1", 100);
        System.out.println("late retry of req-1 -> " + late);

        long total = hc.getLong(TOTAL);
        System.out.println("total charged: " + total);
        List<String> sorted = new ArrayList<>(List.of(r1, r2));
        java.util.Collections.sort(sorted);
        assert sorted.equals(List.of("charged", "duplicate")) : "req-1 must execute exactly once";
        assert "charged".equals(r3) : "req-2 is a different charge";
        assert "duplicate".equals(late) : "late retry must not re-charge, got " + late;
        assert total == 140 : "expected 100+40, got " + total;
        System.out.println("INVARIANT OK: duplicate requests never re-charge; total == 100 + 40");
    }
}
