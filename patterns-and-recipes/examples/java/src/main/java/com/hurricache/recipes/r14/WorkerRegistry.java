package com.hurricache.recipes.r14;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.OrderedPayload;
import com.hurricache.client.intf.OrderedVariant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Distributed worker registry: liveness by heartbeat weight, dead workers filtered.
 * Workers live in an OrderedSet: element = worker id, weight = last heartbeat
 * time (epoch ms). A heartbeat is an atomic increment_order that moves the
 * weight to "now". Liveness is a range read [now - STALE..+inf).
 */
@Component
public class WorkerRegistry implements Recipe {

    static final byte[] WORKERS = Hc.b(System.getenv().getOrDefault("WORKERS_KEY", "recipe:r14:workers"));
    static final long MAX_ORDER = Long.MAX_VALUE;
    static final long STALE_MS = 400;

    @Override
    public String id() {
        return "worker-registry";
    }

    private static long nowMs() {
        return System.currentTimeMillis();
    }

    private static Long currentWeight(Hc hc, String worker) {
        byte[] name = Hc.b(worker);
        for (OrderedVariant entry : hc.getOrderedSetRange(WORKERS, 0, MAX_ORDER, false)) {
            if (java.util.Arrays.equals(entry.variant().bytesValue(), name)) {
                return entry.getOrder();
            }
        }
        return null;
    }

    private static void register(Hc hc, String worker) {
        hc.addElementWithWeight(WORKERS, List.of(OrderedVariant.of(Hc.v(worker), nowMs())));
    }

    /** Move the worker's weight to now. Exact selector, retry on race. */
    private static String heartbeat(Hc hc, String worker) {
        while (true) {
            Long weight = currentWeight(hc, worker);
            if (weight == null) {
                return "unregistered";
            }
            long delta = nowMs() - weight;
            if (delta == 0) {
                return "alive";
            }
            try {
                hc.incrementOrder(WORKERS, OrderedPayload.of(Hc.b(worker), weight), delta);
                return "alive";
            } catch (HcError.NotFound ignored) {
                // weight moved concurrently -> re-read
            }
        }
    }

    private static List<String> live(Hc hc) {
        long cutoff = nowMs() - STALE_MS;
        List<String> out = new ArrayList<>();
        for (OrderedVariant entry : hc.getOrderedSetRange(WORKERS, cutoff, MAX_ORDER, false)) {
            out.add(Hc.str(entry.variant().bytesValue()));
        }
        return out;
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(WORKERS);
        hc.createOrderedSet(WORKERS, List.of(OrderedVariant.of(Hc.v("worker-1"), nowMs())));
        register(hc, "worker-2");
        System.out.println("registered: " + live(hc));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<String>> f1 = pool.submit(() -> List.of(
                    heartbeat(hc, "worker-1"), heartbeat(hc, "worker-1"), heartbeat(hc, "worker-1")));
            Future<List<String>> f2 = pool.submit(() -> List.of(
                    heartbeat(hc, "worker-2"), heartbeat(hc, "worker-2"), heartbeat(hc, "worker-2")));
            System.out.println("heartbeats: worker-1 " + f1.get() + ", worker-2 " + f2.get());
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        // worker-2 dies: it simply stops heartbeating
        hc.sleep(STALE_MS / 1000.0 + 0.15);
        System.out.println("worker-1 heartbeat after pause: " + heartbeat(hc, "worker-1"));

        List<String> alive = live(hc);
        System.out.println("live after worker-2 stopped: " + alive);
        assert alive.equals(List.of("worker-1")) : "dead worker must be filtered, got " + alive;
        System.out.println("INVARIANT OK: liveness is derived from heartbeat weights; the dead worker dropped out");
    }
}
