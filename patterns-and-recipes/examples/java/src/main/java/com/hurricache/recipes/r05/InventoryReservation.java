package com.hurricache.recipes.r05;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Concurrent inventory reservation: the last items must never go negative.
 * Stock is a scalar counter changed only via CAS. A successful reservation also
 * writes a reservation record with a TTL — unpaid reservations expire by
 * themselves. The reservation key doubles as the idempotency key.
 */
@Component
public class InventoryReservation implements Recipe {

    static final byte[] STOCK = Hc.b(System.getenv().getOrDefault("STOCK_KEY", "recipe:r5:stock:sku-1"));
    static final Duration RESERVATION_TTL = Duration.ofSeconds(60);

    @Override
    public String id() {
        return "inventory-reservation";
    }

    /** Reserve qty items. Returns "reserved", "duplicate", "soldout" or "contention". */
    private static String reserve(Hc hc, String resvId, long qty) {
        byte[] resvKey = Hc.b("recipe:r5:resv:" + resvId);

        try {
            hc.get(resvKey);
            return "duplicate";
        } catch (HcError.NotFound ignored) {
            // no reservation yet
        }

        String[] outcome = {"contention"};
        Long[] stock = {null};
        boolean[] read = {false};

        hc.casRetry(() -> {
            if (!read[0]) {
                stock[0] = hc.getLong(STOCK);
                read[0] = true;
            }
            long current = stock[0];
            if (current < qty) {
                outcome[0] = "soldout";
                return true;
            }
            Hc.CasRes res = hc.compareAndSet(STOCK, current, current - qty);
            if (res.success()) {
                try {
                    hc.create(resvKey, Variant.ofLong(qty), RESERVATION_TTL);
                } catch (HcError.AlreadyExists e) {
                    outcome[0] = "duplicate";
                    return true;
                }
                outcome[0] = "reserved";
                return true;
            }
            if (res.expectedValue() == null) {
                read[0] = false;
            } else {
                stock[0] = res.expectedValue();
            }
            return false;
        });
        return outcome[0];
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(STOCK);
        for (String rid : new String[] {"buyer-1", "buyer-2"}) {
            hc.removeQuietly(Hc.b("recipe:r5:resv:" + rid));
        }
        hc.create(STOCK, Variant.ofLong(5));
        System.out.println("seed: stock = 5");

        String d1, d2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> r1 = pool.submit(() -> reserve(hc, "buyer-1", 4));
            Future<String> r2 = pool.submit(() -> reserve(hc, "buyer-2", 4));
            d1 = r1.get();
            d2 = r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("race: buyer-1 -> " + d1 + ", buyer-2 -> " + d2);

        String winner = "reserved".equals(d1) ? "buyer-1" : "buyer-2";
        String dup = reserve(hc, winner, 4);
        System.out.println("retry of " + winner + " -> " + dup);

        long stock = hc.getLong(STOCK);
        System.out.println("final: stock = " + stock);
        assert stock >= 0 : "stock went negative";
        assert ("reserved".equals(d1) && !"reserved".equals(d2)) || (!"reserved".equals(d1) && "reserved".equals(d2))
                : "exactly one buyer can win the last items";
        assert "duplicate".equals(dup) : "a retry with the same resv_id must be a duplicate, got " + dup;
        assert stock == 1 : "expected stock 1 after one reservation of 4, got " + stock;
        System.out.println("INVARIANT OK: stock never went below 0, exactly one reservation applied");
    }
}
