package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.Payload;
import com.hurricache.client.intf.Variant;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

public final class HashMapExample {
    private static final int CLIENT_ID = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration MAP_TTL = Duration.ofMinutes(5);
    private static final long INITIAL_VISITS = 10;
    private static final long VISIT_INCREMENT = 5;

    private HashMapExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String mapKey = "hashmap-example:" + UUID.randomUUID();
        byte[] visits = "visits".getBytes(StandardCharsets.UTF_8);
        Map<Payload, Variant> fields = Map.of(Payload.of(visits), Variant.ofLong(INITIAL_VISITS));

        System.out.printf("Connecting to %s:%d%n", host, port);
        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            client.createMap(mapKey, null, fields, MAP_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            long initialValue = client.getInContainer(mapKey, visits).get().longValue();
            long previousValue = client.addInContainer(mapKey, visits, VISIT_INCREMENT).get().longValue();
            long updatedValue = client.getInContainer(mapKey, visits).get().longValue();

            if (initialValue != INITIAL_VISITS || previousValue != INITIAL_VISITS
                    || updatedValue != INITIAL_VISITS + VISIT_INCREMENT) {
                throw new IllegalStateException("Unexpected visits counts: initial=" + initialValue
                        + ", previous=" + previousValue + ", updated=" + updatedValue);
            }

            System.out.printf("Initial visits: %d%n", initialValue);
            System.out.printf("Previous visits returned by addInContainer: %d%n", previousValue);
            System.out.printf("Updated visits: %d%n", updatedValue);
        } finally {
            client.shutdown();
        }
    }
}
