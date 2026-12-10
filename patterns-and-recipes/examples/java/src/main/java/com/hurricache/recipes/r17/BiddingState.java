package com.hurricache.recipes.r17;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Real-time bidding state: only a strictly higher bid displaces the leader.
 * The auction's best bid lives in one INT value packed as amount*1000 + bidder
 * (ties break deterministically by bidder id). A bid is placed via CAS: it is
 * accepted only while it beats the currently stored packed value.
 */
@Component
public class BiddingState implements Recipe {

    static final byte[] BEST = Hc.b(System.getenv().getOrDefault("AUCTION_KEY", "recipe:r17:auction:slot-1"));

    @Override
    public String id() {
        return "bidding-state";
    }

    static long pack(long amount, long bidder) {
        return amount * 1000 + bidder;
    }

    private static Long readBest(Hc hc) {
        try {
            Variant value = hc.get(BEST);
            return value == null || value.isNone() ? null : value.longValue();
        } catch (HcError.NotFound e) {
            return null;
        }
    }

    /** Place a bid. Returns "accepted", "outbid" or "contention". */
    private static String placeBid(Hc hc, long bidder, long amount) {
        String[] outcome = {"contention"};
        Long[] current = {null};
        boolean[] read = {false};

        hc.casRetry(() -> {
            if (!read[0]) {
                current[0] = readBest(hc);
                read[0] = true;
            }
            Long best = current[0];
            long offer = pack(amount, bidder);
            if (best != null && offer <= best) {
                outcome[0] = "outbid";
                return true;
            }
            if (best == null) {
                try {
                    hc.create(BEST, Variant.ofLong(offer));
                    outcome[0] = "accepted";
                    return true;
                } catch (HcError.AlreadyExists e) {
                    read[0] = false;
                    return false;
                }
            }
            Hc.CasRes res = hc.compareAndSet(BEST, best, offer);
            if (res.success()) {
                outcome[0] = "accepted";
                return true;
            }
            if (res.expectedValue() == null) {
                read[0] = false;
            } else {
                current[0] = res.expectedValue();
            }
            return false;
        });
        return outcome[0];
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(BEST);
        hc.create(BEST, Variant.ofLong(pack(100, 1))); // bidder 1 opens at 100
        System.out.println("open: bidder=1 amount=100");

        String r1, r2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> f1 = pool.submit(() -> placeBid(hc, 2, 150));
            Future<String> f2 = pool.submit(() -> placeBid(hc, 1, 140));
            r1 = f1.get();
            r2 = f2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("race: bidder2/150 -> " + r1 + ", bidder1/140 -> " + r2);

        String late = placeBid(hc, 1, 120);
        System.out.println("late bidder1/120 -> " + late);

        long finalBest = readBest(hc);
        long amount = finalBest / 1000;
        long winner = finalBest % 1000;
        System.out.println("final: winner=bidder" + winner + " amount=" + amount);
        assert amount == 150 && winner == 2 : "expected bidder2/150, got amount=" + amount
                + " winner=bidder" + winner;
        assert "outbid".equals(late) : "lower late bid must be rejected, got " + late;
        System.out.println("INVARIANT OK: only strictly higher bids displaced the leader; the lower one lost");
    }
}
