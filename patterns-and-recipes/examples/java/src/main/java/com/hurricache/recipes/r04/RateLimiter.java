package com.hurricache.recipes.r04;

import java.time.Duration;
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
 * Distributed rate limiter: one global limit shared by all gateway nodes.
 * A counter key per fixed time window (created with a TTL, so the window resets
 * itself). The admission decision is made solely by the atomic_add return value
 * (pre-increment): values 0..LIMIT-1 are admitted — no check-then-act window.
 */
@Component
public class RateLimiter implements Recipe {

    static final long LIMIT = 10;
    static final long WINDOW_S = 2;
    static final Duration WINDOW = Duration.ofSeconds(WINDOW_S);
    static final byte[] COUNTER = Hc.b(System.getenv().getOrDefault("COUNTER_KEY", "recipe:r4:ratelimit"));

    @Override
    public String id() {
        return "rate-limiter";
    }

    private static boolean acquire(Hc hc) {
        try {
            return hc.add(COUNTER, 1) < LIMIT;
        } catch (HcError.NotFound e) {
            try {
                hc.create(COUNTER, Variant.ofLong(1), WINDOW);
                return true;
            } catch (HcError.AlreadyExists ignored) {
                return hc.add(COUNTER, 1) < LIMIT;
            }
        }
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(COUNTER);

        java.util.function.Supplier<List<Boolean>> hammer = () -> {
            List<Boolean> out = new java.util.ArrayList<>(8);
            for (int i = 0; i < 8; i++) {
                out.add(acquire(hc));
            }
            return out;
        };

        List<Boolean> a1, a2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<Boolean>> r1 = pool.submit(hammer::get);
            Future<List<Boolean>> r2 = pool.submit(hammer::get);
            a1 = r1.get();
            a2 = r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        long passed = a1.stream().filter(b -> b).count() + a2.stream().filter(b -> b).count();
        long rejected = a1.stream().filter(b -> !b).count() + a2.stream().filter(b -> !b).count();
        System.out.println("gw-1: " + a1.stream().filter(b -> b).count() + " pass / "
                + a1.stream().filter(b -> !b).count() + " reject");
        System.out.println("gw-2: " + a2.stream().filter(b -> b).count() + " pass / "
                + a2.stream().filter(b -> !b).count() + " reject");
        System.out.println("total: " + passed + " pass / " + rejected + " reject (limit " + LIMIT + ")");
        assert passed <= LIMIT : "limit breached: " + passed + " > " + LIMIT;
        assert passed == LIMIT : "expected exactly " + LIMIT + " admitted, got " + passed;

        hc.sleep(WINDOW_S + 0.2);
        boolean ok = acquire(hc);
        System.out.println("after window TTL: acquire -> " + ok);
        assert ok : "new window should admit requests again";
        System.out.println("INVARIANT OK: at most LIMIT requests passed per window");
    }
}
