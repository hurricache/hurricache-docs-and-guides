package com.hurricache.recipes.r09;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Distributed FSM with out-of-order events: stale events are rejected.
 * State and version live packed in one INT value: value = seq * 100 + state.
 * An event carries its sequence number; anything not newer than the stored seq
 * is stale and rejected. CAS on the packed value serializes concurrent events.
 */
@Component
public class DistributedFsm implements Recipe {

    static final byte[] DOC = Hc.b(System.getenv().getOrDefault("DOC_KEY", "recipe:r9:document"));

    static final Map<Integer, String> NAMES = Map.of(1, "DRAFT", 2, "REVIEW", 3, "APPROVED", 4, "PUBLISHED");
    static final Map<Integer, Integer> NEXT_STATE = Map.of(1, 2, 2, 3, 3, 4);

    @Override
    public String id() {
        return "distributed-fsm";
    }

    static long pack(long seq, long state) {
        return seq * 100 + state;
    }

    private static long[] readPacked(Hc hc) {
        try {
            Variant value = hc.get(DOC);
            if (value == null || value.isNone()) {
                return null;
            }
            long packed = value.longValue();
            return new long[] {packed / 100, packed % 100};
        } catch (HcError.NotFound e) {
            return null;
        }
    }

    /** Apply (seq, state). Returns "applied", "stale", "illegal" or "contention". */
    static String applyEvent(Hc hc, long seq, long eventState) {
        String[] outcome = {"contention"};
        long[][] current = new long[1][];
        boolean[] read = {false};

        hc.casRetry(() -> {
            if (!read[0]) {
                current[0] = readPacked(hc);
                read[0] = true;
            }
            long[] packed = current[0];
            long curSeq = packed == null ? 0 : packed[0];
            long curState = packed == null ? 1 : packed[1];
            if (seq <= curSeq) {
                outcome[0] = "stale";
                return true;
            }
            if (NEXT_STATE.get((int) curState) != eventState) {
                outcome[0] = "illegal";
                return true;
            }
            long newPacked = pack(seq, eventState);
            if (packed == null) {
                try {
                    hc.create(DOC, Variant.ofLong(newPacked));
                    outcome[0] = "applied";
                    return true;
                } catch (HcError.AlreadyExists e) {
                    read[0] = false;
                    return false;
                }
            }
            Hc.CasRes res = hc.compareAndSet(DOC, pack(curSeq, curState), newPacked);
            if (res.success()) {
                outcome[0] = "applied";
                return true;
            }
            if (res.expectedValue() == null) {
                read[0] = false;
            } else {
                current[0] = new long[] {res.expectedValue() / 100, res.expectedValue() % 100};
            }
            return false;
        });
        return outcome[0];
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(DOC);
        hc.create(DOC, Variant.ofLong(pack(1, 1))); // seq 1, DRAFT
        System.out.println("seed: seq=1 DRAFT");

        String e3, e2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> r3 = pool.submit(() -> applyEvent(hc, 3, 3));
            Future<String> r2 = pool.submit(() -> applyEvent(hc, 2, 2));
            e3 = r3.get();
            e2 = r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("shuffled: seq3/APPROVED -> " + e3 + ", seq2/REVIEW -> " + e2);

        if (!"applied".equals(e3)) {
            e3 = applyEvent(hc, 3, 3);
            System.out.println("seq3/APPROVED retry -> " + e3);
        }

        String dup = applyEvent(hc, 2, 2);
        System.out.println("duplicate seq2/REVIEW -> " + dup);

        long[] finalState = readPacked(hc);
        System.out.println("final: seq=" + finalState[0] + " state=" + NAMES.get((int) finalState[1]));
        assert finalState[0] == 3 && finalState[1] == 3 : "expected seq=3 APPROVED, got "
                + java.util.Arrays.toString(finalState);
        assert "applied".equals(e2) || "stale".equals(e2) : "REVIEW is the only legal step from DRAFT";
        assert "applied".equals(e3) : "APPROVED must land after REVIEW";
        assert "stale".equals(dup) : "the duplicate must be rejected as stale";
        System.out.println("INVARIANT OK: stale events rejected, latest sequence wins");
    }
}
