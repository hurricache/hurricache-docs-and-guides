package com.hurricache.recipes.r13;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.OrderedPayload;
import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import org.springframework.stereotype.Component;

/**
 * Distributed job scheduler: jobs with payloads, claimed once, retried on failure.
 * Jobs live in an OrderedMap: key = job id, weight = execute_at (epoch ms),
 * value = payload. Workers atomically claim due jobs via
 * get_and_delete_element_in_range_ordered_map([0..now]). A failed job is re-queued
 * explicitly with a backoff weight.
 */
@Component
public class JobScheduler implements Recipe {

    static final byte[] JOBS = Hc.b(System.getenv().getOrDefault("JOBS_KEY", "recipe:r13:jobs"));
    static final String FLAKY = "job-flaky";
    static final long RETRY_DELAY_MS = 150;

    private static boolean flakyFailed = false;

    @Override
    public String id() {
        return "job-scheduler";
    }

    private static long nowMs() {
        return System.currentTimeMillis();
    }

    private static void schedule(Hc hc, String jobId, long delayMs, String payload) {
        hc.addElementOrderedMap(
                JOBS,
                List.of(OrderedPayload.of(Hc.b(jobId), nowMs() + delayMs)),
                List.of(Hc.v(payload)));
    }

    private static Map<String, String> worker(Hc hc, String name, int idleRounds) {
        Map<String, String> done = new LinkedHashMap<>();
        int idle = 0;
        while (idle < idleRounds) {
            Map<com.hurricache.client.intf.OrderedPayload, Variant> claimed =
                    hc.getAndDeleteOrderedMap(JOBS, 0, nowMs());
            if (claimed.isEmpty()) {
                idle++;
                hc.sleep(0.1);
                continue;
            }
            idle = 0;
            for (var entry : claimed.entrySet()) {
                String jobId = Hc.str(entry.getKey().getValue());
                if (jobId.equals(FLAKY) && !flakyFailed) {
                    // the FIRST attempt of job-flaky fails process-wide, the retried one succeeds
                    flakyFailed = true;
                    schedule(hc, jobId, RETRY_DELAY_MS, Hc.str(entry.getValue()));
                    System.out.println(name + ": " + jobId + " FAILED -> re-queued with backoff");
                    continue;
                }
                done.put(jobId, Hc.str(entry.getValue()));
            }
        }
        System.out.println(name + ": done " + done.keySet().stream().sorted().toList());
        return done;
    }

    @Override
    public void run(Hc hc) {
        flakyFailed = false;
        hc.removeQuietly(JOBS);
        hc.createOrderedMap(
                JOBS,
                List.of(OrderedPayload.of(Hc.b("job-a"), nowMs())),
                List.of(Hc.v("email")));
        schedule(hc, "job-b", 0, "report");
        schedule(hc, "job-c", 300, "cleanup");
        schedule(hc, FLAKY, 0, "sync");

        Map<String, String> d1, d2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, String>> r1 = pool.submit(() -> worker(hc, "worker-1", 3));
            Future<Map<String, String>> r2 = pool.submit(() -> worker(hc, "worker-2", 3));
            d1 = r1.get();
            d2 = r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        Map<String, String> done = new LinkedHashMap<>(d1);
        done.putAll(d2);
        System.out.println("total done: " + done.keySet().stream().sorted().toList());
        assert done.keySet().stream().sorted().toList()
                .equals(List.of(FLAKY, "job-a", "job-b", "job-c"))
                : "jobs lost/duplicated: " + done.keySet();
        assert flakyFailed : "the flaky job must fail once and be re-queued";
        assert "sync".equals(done.get(FLAKY)) : "the payload must survive the retry, got " + done.get(FLAKY);
        assert hc.getAndDeleteOrderedMap(JOBS, 0, nowMs() + 10_000).isEmpty()
                : "queue must be drained";
        System.out.println("INVARIANT OK: every job ran exactly once; the failed job was retried and finished");
    }
}
