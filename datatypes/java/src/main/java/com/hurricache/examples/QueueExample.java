package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.Variant;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

public final class QueueExample {
    private static final int CLIENT_ID = 0;
    private static final int FIRST_WORKER_ID = 101;
    private static final int SECOND_WORKER_ID = 102;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration QUEUE_TTL = Duration.ofMinutes(5);

    private QueueExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String key = "queue-example:" + UUID.randomUUID();

        System.out.printf("Connecting to %s:%d%n", host, port);
        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            client.createQueue(key, null, List.of(), QUEUE_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            client.pushTail(key, List.of(job("job-1"))).get();
            client.pushTail(key, List.of(job("job-2"))).get();

            String firstJob = jobName(client.popHead(key).get());
            if (!"job-1".equals(firstJob)) {
                throw new IllegalStateException("Expected job-1 as the first claim, got " + firstJob);
            }
            System.out.printf("First claim: %s%n", firstJob);

            // Start both claims before waiting for either result.
            var firstClaim = client.popHead(key, null, FIRST_WORKER_ID);
            var secondClaim = client.popHead(key, null, SECOND_WORKER_ID);
            Variant firstResult = firstClaim.get();
            Variant secondResult = secondClaim.get();
            if (firstResult.isNone() == secondResult.isNone()) {
                throw new IllegalStateException("Expected exactly one of the competing claims to be empty");
            }
            String claimedJob = jobName(firstResult.isNone() ? secondResult : firstResult);
            if (!"job-2".equals(claimedJob)) {
                throw new IllegalStateException("Expected the competing claims to yield job-2, got " + claimedJob);
            }
            System.out.printf("Competing claims: one got %s, one got no job%n", claimedJob);

            int depth = client.getSize(key).get();
            if (depth != 0) {
                throw new IllegalStateException("Expected queue depth 0, got " + depth);
            }
            System.out.printf("Final queue depth: %d%n", depth);
        } finally {
            client.shutdown();
        }
    }

    private static Variant job(String name) {
        return Variant.ofBytes(name.getBytes(StandardCharsets.UTF_8));
    }

    private static String jobName(Variant value) {
        return value.isNone() ? "no job" : new String(value.bytesValue(), StandardCharsets.UTF_8);
    }
}
