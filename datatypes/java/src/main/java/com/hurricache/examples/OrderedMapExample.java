package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.OrderedPayload;
import com.hurricache.client.intf.Variant;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

public final class OrderedMapExample {
    private static final int CLIENT_ID = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration MAP_TTL = Duration.ofMinutes(5);
    private static final long EARLIEST_TIME = 1;
    private static final long DUE_THROUGH = 20;

    private OrderedMapExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String key = "orderedmap-example:" + UUID.randomUUID();

        OrderedPayload firstJob = OrderedPayload.of(utf8("job-1"), 10L);
        OrderedPayload secondJob = OrderedPayload.of(utf8("job-2"), 20L);
        OrderedPayload laterJob = OrderedPayload.of(utf8("job-3"), 30L);
        Map<OrderedPayload, Variant> scheduled = Map.of(
                firstJob, Variant.ofBytes(utf8("send reminder")),
                secondJob, Variant.ofBytes(utf8("refresh report")),
                laterJob, Variant.ofBytes(utf8("export summary")));

        System.out.printf("Connecting to %s:%d%n", host, port);
        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            client.createOrderedMap(key, null, scheduled, MAP_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            Map<OrderedPayload, Variant> claimed = client
                    .getAndDeleteElementInRangeOrderedMap(key, EARLIEST_TIME, DUE_THROUGH, false).get();
            if (!claimed.equals(Map.of(firstJob, scheduled.get(firstJob), secondJob, scheduled.get(secondJob)))) {
                throw new IllegalStateException("Unexpected due jobs: " + describeJobs(claimed));
            }
            System.out.printf("Claimed due jobs: %s%n", describeJobs(claimed));

            Map<OrderedPayload, Variant> repeatedClaim = client
                    .getAndDeleteElementInRangeOrderedMap(key, EARLIEST_TIME, DUE_THROUGH, false).get();
            if (!repeatedClaim.isEmpty()) {
                throw new IllegalStateException("Expected no jobs on the second claim, got "
                        + describeJobs(repeatedClaim));
            }
            System.out.printf("Second claim: %s%n", describeJobs(repeatedClaim));

            Map<OrderedPayload, Variant> remaining = client.getOrderedMap(key).get();
            if (!remaining.equals(Map.of(laterJob, scheduled.get(laterJob)))) {
                throw new IllegalStateException("Unexpected remaining jobs: " + describeJobs(remaining));
            }
            System.out.printf("Still scheduled: %s%n", describeJobs(remaining));
        } finally {
            client.shutdown();
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> describeJobs(Map<OrderedPayload, Variant> jobs) {
        return jobs.entrySet().stream()
                .sorted((left, right) -> Long.compareUnsigned(left.getKey().getOrder(), right.getKey().getOrder()))
                .map(entry -> new String(entry.getKey().getValue(), StandardCharsets.UTF_8)
                        + "@" + Long.toUnsignedString(entry.getKey().getOrder())
                        + "=" + new String(entry.getValue().bytesValue(), StandardCharsets.UTF_8))
                .toList();
    }
}
