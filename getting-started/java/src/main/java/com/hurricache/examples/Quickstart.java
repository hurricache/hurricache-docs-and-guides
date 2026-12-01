package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.Variant;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

public final class Quickstart {
    private static final int CLIENT_ID = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DATA_TTL = Duration.ofMinutes(5);

    private Quickstart() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String prefix = "quickstart:" + UUID.randomUUID();
        String visitsKey = prefix + ":visits";
        String jobsKey = prefix + ":jobs";

        System.out.printf("Connecting to %s:%d%n", host, port);
        var cache = new FastCacheAsyncStandaloneClient(host, port, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            cache.create(visitsKey, null, Variant.ofLong(1), DATA_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            long initialValue = cache.get(visitsKey).get().longValue();
            check(initialValue == 1, "Expected the first read to return 1, got " + initialValue);
            System.out.printf("Read int64: %d%n", initialValue);

            cache.add(visitsKey, null, 1L, DATA_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            long incrementedValue = cache.get(visitsKey).get().longValue();
            check(incrementedValue == 2, "Expected the increment to produce 2, got " + incrementedValue);
            System.out.printf("After increment: %d%n", incrementedValue);

            var cas = cache.compareAndSet(visitsKey, null, 2L, 10L, DATA_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            check(cas.getResult(), "Expected compare-and-set from 2 to 10 to succeed");
            long updatedValue = cache.get(visitsKey).get().longValue();
            check(updatedValue == 10, "Expected to read 10 after compare-and-set, got " + updatedValue);
            System.out.printf("After CAS: %d%n", updatedValue);

            Variant firstJob = Variant.ofBytes("job-1".getBytes(StandardCharsets.UTF_8));
            Variant secondJob = Variant.ofBytes("job-2".getBytes(StandardCharsets.UTF_8));
            cache.createQueue(jobsKey, null, List.of(firstJob), DATA_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            cache.pushTail(jobsKey, List.of(secondJob)).get();
            Variant job = cache.popHead(jobsKey).get();
            String jobName = new String(job.bytesValue(), StandardCharsets.UTF_8);
            check("job-1".equals(jobName), "Expected FIFO pop to return job-1, got " + jobName);
            System.out.printf("First queued job: %s%n", jobName);

            check(cache.setTtl(visitsKey, DATA_TTL.toMillis()).get(), "Expected setTtl to succeed");
            long remainingTtlMs = cache.getTtl(visitsKey).get();
            check(remainingTtlMs > 0 && remainingTtlMs <= DATA_TTL.toMillis(),
                    "Expected a remaining TTL between 1 and 300000 ms, got " + remainingTtlMs);
            System.out.printf("Remaining data TTL: %d ms%n", remainingTtlMs);
        } finally {
            cache.shutdown();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
