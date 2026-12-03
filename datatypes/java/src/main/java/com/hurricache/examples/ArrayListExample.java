package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.Variant;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

public final class ArrayListExample {
    private static final int CLIENT_ID = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration VECTOR_TTL = Duration.ofMinutes(5);
    private static final int INDEX = 1;

    private ArrayListExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String key = "arraylist-example:" + UUID.randomUUID();
        List<Variant> initialValues = List.of(Variant.ofLong(10), Variant.ofLong(20), Variant.ofLong(30));

        System.out.printf("Connecting to %s:%d%n", host, port);
        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            client.createVector(key, null, initialValues, VECTOR_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            long initialValue = client.getAt(key, INDEX).get().longValue();
            long previousValue = client.exchangeInContainer(key, INDEX, 25L).get().longValue();
            List<Long> updatedValues = client.getVector(key).get().stream().map(Variant::longValue).toList();

            if (initialValue != 20 || previousValue != 20 || !updatedValues.equals(List.of(10L, 25L, 30L))) {
                throw new IllegalStateException("Unexpected positional replacement: initial=" + initialValue
                        + ", previous=" + previousValue + ", updated=" + updatedValues);
            }

            System.out.printf("Index %d before replacement: %d%n", INDEX, initialValue);
            System.out.printf("Previous value returned by exchangeInContainer: %d%n", previousValue);
            System.out.printf("Updated vector: %s%n", updatedValues);
        } finally {
            client.shutdown();
        }
    }
}
