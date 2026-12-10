package com.hurricache.recipes.r16;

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
 * Frequency capping: at most CAP impressions per user per tenant per window.
 * The impression counter lives under a tenant-scoped key with a TTL equal to the
 * capping window — the window resets itself. The admission decision is made
 * solely by the atomic_add return value (pre-increment).
 */
@Component
public class FrequencyCapping implements Recipe {

    static final long CAP = 5;
    static final long WINDOW_S = 2;
    static final Duration WINDOW = Duration.ofSeconds(WINDOW_S);
    static final String USER = "u-1";

    @Override
    public String id() {
        return "frequency-capping";
    }

    private static byte[] counterKey(String tenant, String user) {
        return Hc.b("recipe:r16:fc:" + tenant + ":" + user);
    }

    /** True if this impression fits the cap. Decision by pre-increment value. */
    private static boolean showAd(Hc hc, String tenant, String user) {
        byte[] key = counterKey(tenant, user);
        try {
            return hc.add(key, 1) < CAP;
        } catch (HcError.NotFound e) {
            try {
                hc.create(key, Variant.ofLong(1), WINDOW);
                return true;
            } catch (HcError.AlreadyExists ignored) {
                return hc.add(key, 1) < CAP;
            }
        }
    }

    @Override
    public void run(Hc hc) {
        for (String tenant : new String[] {"tenant-a", "tenant-b"}) {
            hc.removeQuietly(counterKey(tenant, USER));
        }

        java.util.function.Supplier<Long> hammer = () -> {
            long shown = 0;
            for (int i = 0; i < 4; i++) {
                if (showAd(hc, "tenant-a", USER)) shown++;
            }
            return shown;
        };

        long shownA;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Long> f1 = pool.submit(hammer::get);
            Future<Long> f2 = pool.submit(hammer::get);
            shownA = f1.get() + f2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        // tenant-b is a different counter: the same user id caps independently
        long shownB = 0;
        for (int i = 0; i < 7; i++) {
            if (showAd(hc, "tenant-b", USER)) shownB++;
        }

        System.out.println("tenant-a: " + shownA + "/8 shown (cap " + CAP + "); tenant-b: "
                + shownB + "/7 shown (cap " + CAP + ")");
        assert shownA == CAP : "cap breached or lost: tenant-a " + shownA;
        assert shownB == CAP : "tenant isolation broken: tenant-b " + shownB;

        hc.sleep(WINDOW_S + 0.3);
        boolean ok = showAd(hc, "tenant-a", USER);
        System.out.println("after window TTL: tenant-a show -> " + ok);
        assert ok : "new window should admit impressions again";
        System.out.println("INVARIANT OK: at most CAP impressions per window, tenants fully isolated");
    }
}
