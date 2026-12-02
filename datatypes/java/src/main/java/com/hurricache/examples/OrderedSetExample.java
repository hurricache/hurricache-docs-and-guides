package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.OrderedVariant;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

public final class OrderedSetExample {
    private static final int CLIENT_ID = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration SET_TTL = Duration.ofMinutes(5);
    private static final long MIN_WEIGHT = 20;
    private static final long MAX_WEIGHT = 30;

    private OrderedSetExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String key = "orderedset-example:" + UUID.randomUUID();
        List<OrderedVariant> members = List.of(
                member("dina", 40), member("ben", 20), member("ada", 10), member("cora", 30));

        System.out.printf("Connecting to %s:%d%n", host, port);
        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            client.createOrderedSet(key, null, members, SET_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            List<OrderedVariant> ascending = client.getElementInRangeOrderedSet(key, MIN_WEIGHT, MAX_WEIGHT, false).get();
            List<OrderedVariant> descending = client.getElementInRangeOrderedSet(key, MIN_WEIGHT, MAX_WEIGHT, true).get();
            List<String> ascendingMembers = namesAndWeights(ascending);
            List<String> descendingMembers = namesAndWeights(descending);

            if (!ascendingMembers.equals(List.of("ben=20", "cora=30"))
                    || !descendingMembers.equals(List.of("cora=30", "ben=20"))) {
                throw new IllegalStateException("Unexpected weight-range results: ascending=" + ascendingMembers
                        + ", descending=" + descendingMembers);
            }

            System.out.printf("Ascending weights %d..%d: %s%n", MIN_WEIGHT, MAX_WEIGHT, ascendingMembers);
            System.out.printf("Descending weights %d..%d: %s%n", MIN_WEIGHT, MAX_WEIGHT, descendingMembers);
        } finally {
            client.shutdown();
        }
    }

    private static OrderedVariant member(String name, long weight) {
        return OrderedVariant.ofBytes(name.getBytes(StandardCharsets.UTF_8), weight);
    }

    private static List<String> namesAndWeights(List<OrderedVariant> entries) {
        return entries.stream()
                .map(entry -> new String(entry.bytesValue(), StandardCharsets.UTF_8)
                        + "=" + Long.toUnsignedString(entry.getOrder()))
                .toList();
    }
}
