package com.hurricache.recipes.r11;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import org.springframework.stereotype.Component;

/**
 * Usage aggregation: many sources meter usage into shared counters.
 * Per-subscriber usage lives in typed scalar counters mutated only by
 * atomic_add / atomic_sub — parallel metering never loses an update.
 */
@Component
public class UsageAggregation implements Recipe {

    static final String SUBSCRIBER = System.getenv().getOrDefault("SUB_KEY", "recipe:r11:usage:u-1");
    static final byte[] TRAFFIC = Hc.b(SUBSCRIBER + ":traffic");
    static final byte[] MINUTES = Hc.b(SUBSCRIBER + ":minutes");
    static final byte[] MESSAGES = Hc.b(SUBSCRIBER + ":messages");
    static final byte[][] KEYS = {TRAFFIC, MINUTES, MESSAGES};

    static final int EVENTS_PER_SOURCE = 50;

    @Override
    public String id() {
        return "usage-aggregation";
    }

    private static String meter(Hc hc, String source) {
        for (int i = 0; i < EVENTS_PER_SOURCE; i++) {
            hc.add(TRAFFIC, 3);
            hc.add(MINUTES, 2);
            hc.add(MESSAGES, 1);
        }
        return source + ": metered " + EVENTS_PER_SOURCE + " events";
    }

    private static Map<String, Long> totals(Hc hc) {
        Map<String, Long> totals = new LinkedHashMap<>();
        totals.put("traffic", hc.getLong(TRAFFIC));
        totals.put("minutes", hc.getLong(MINUTES));
        totals.put("messages", hc.getLong(MESSAGES));
        return totals;
    }

    @Override
    public void run(Hc hc) {
        for (byte[] key : KEYS) {
            hc.removeQuietly(key);
        }
        for (byte[] key : KEYS) {
            hc.create(key, Variant.ofLong(0));
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> r1 = pool.submit(() -> meter(hc, "src-1"));
            Future<String> r2 = pool.submit(() -> meter(hc, "src-2"));
            System.out.println(r1.get() + " | " + r2.get());
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        // Billing correction: 30 traffic units were metered by mistake — atomic_sub
        // applies it without a read-modify-write race.
        hc.sub(TRAFFIC, 30);

        Map<String, Long> totals = totals(hc);
        System.out.println("totals: " + totals);
        assert totals.get("traffic") == 2L * EVENTS_PER_SOURCE * 3 - 30 : "traffic drift: " + totals;
        assert totals.get("minutes") == 2L * EVENTS_PER_SOURCE * 2 : "minutes drift: " + totals;
        assert totals.get("messages") == 2L * EVENTS_PER_SOURCE : "messages drift: " + totals;
        System.out.println("INVARIANT OK: no metered event lost, correction applied exactly once");
    }
}
