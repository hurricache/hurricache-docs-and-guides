package com.hurricache.recipes.r01;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Payment state machine: late events must not resurrect a terminal state.
 */
@Component
public class PaymentStateMachine implements Recipe {

    static final byte[] PAYMENT = Hc.b(System.getenv().getOrDefault("PAYMENT_KEY", "recipe:r1:payment:0001"));

    static final int NEW = 1, AUTHORIZED = 2, PAID = 3, REFUNDED = 4, CANCELLED = 5;
    static final Map<Integer, String> STATE_NAMES = Map.of(
            NEW, "NEW", AUTHORIZED, "AUTHORIZED", PAID, "PAID",
            REFUNDED, "REFUNDED", CANCELLED, "CANCELLED");

    static final Map<Integer, Set<Integer>> TRANSITIONS = Map.of(
            NEW, Set.of(AUTHORIZED, CANCELLED),
            AUTHORIZED, Set.of(PAID, REFUNDED, CANCELLED),
            PAID, Set.of(REFUNDED),
            REFUNDED, Set.of(),
            CANCELLED, Set.of());

    @Override
    public String id() {
        return "payment-state-machine";
    }

    private static Long readState(Hc hc) {
        try {
            Variant value = hc.get(PAYMENT);
            return value == null || value.isNone() ? null : value.longValue();
        } catch (HcError.NotFound e) {
            return null;
        }
    }

    /** One event through the FSM. Returns "applied", "rejected" or "contention". */
    static String applyEvent(Hc hc, long event) {
        String[] outcome = {"contention"};
        Long[] current = {null};
        boolean[] read = {false};

        boolean done = hc.casRetry(() -> {
            if (!read[0]) {
                current[0] = readState(hc);
                read[0] = true;
            }
            Long state = current[0];
            if (state == null) {
                if (!TRANSITIONS.get(NEW).contains((int) event)) {
                    outcome[0] = "rejected";
                    return true;
                }
                try {
                    hc.create(PAYMENT, Variant.ofLong(event));
                    outcome[0] = "applied";
                    return true;
                } catch (HcError.AlreadyExists e) {
                    read[0] = false;
                    return false;
                }
            }
            if (!TRANSITIONS.getOrDefault(state.intValue(), Set.of()).contains((int) event)) {
                outcome[0] = "rejected";
                return true;
            }
            Hc.CasRes res = hc.compareAndSet(PAYMENT, state, event);
            if (res.success()) {
                outcome[0] = "applied";
                return true;
            }
            if (res.expectedValue() == null) {
                read[0] = false;
            } else {
                current[0] = res.expectedValue();
            }
            return false;
        });
        if (!done) {
            outcome[0] = "contention";
        }
        return outcome[0];
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(PAYMENT);
        hc.create(PAYMENT, Variant.ofLong(AUTHORIZED));
        System.out.println("seed: " + STATE_NAMES.get(AUTHORIZED));

        String r1, r2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = pool.submit(() -> applyEvent(hc, PAID));
            Future<String> second = pool.submit(() -> applyEvent(hc, REFUNDED));
            r1 = first.get();
            r2 = second.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("race: PAID -> " + r1 + ", REFUNDED -> " + r2);

        Long state = readState(hc);
        if (state != null && state == PAID) {
            System.out.println("REFUNDED after PAID -> " + applyEvent(hc, REFUNDED));
        }

        String late = applyEvent(hc, PAID);
        System.out.println("late PAID after terminal -> " + late);

        Long finalState = readState(hc);
        assert finalState != null && finalState == REFUNDED : "expected terminal REFUNDED, got "
                + (finalState == null ? null : STATE_NAMES.get(finalState.intValue()));
        assert "rejected".equals(late) : "late event must be rejected after the terminal state";
        System.out.println("final: " + STATE_NAMES.get(finalState.intValue()));
        System.out.println("INVARIANT OK: terminal state was never overwritten by a late event");
    }
}
