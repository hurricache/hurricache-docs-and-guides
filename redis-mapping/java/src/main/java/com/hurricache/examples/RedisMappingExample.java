package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.Payload;
import com.hurricache.client.intf.Variant;
import io.grpc.Status;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

public final class RedisMappingExample {
    private static final int CLIENT_ID = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DATA_TTL = Duration.ofMinutes(5);
    private static final long INITIAL_VISITS = 10L;
    private static final long INCREMENT = 5L;

    private RedisMappingExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String prefix = "redis-mapping:" + UUID.randomUUID();

        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            runCounter(client, prefix + ":visits");
            runProfile(client, prefix + ":profile");
        } finally {
            client.shutdown();
        }
    }

    private static void runCounter(FastCacheAsyncStandaloneClient client, String key)
            throws InterruptedException, ExecutionException {
        client.create(key, null, Variant.ofLong(INITIAL_VISITS), DATA_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
        expectStatus(client.create(key, null, Variant.ofLong(99L), DATA_TTL, CLIENT_ID, REQUEST_TIMEOUT),
                Status.Code.ALREADY_EXISTS);
        System.out.println("Duplicate create: ALREADY_EXISTS");

        long remainingTtlMs = client.getTtl(key).get();
        check(remainingTtlMs > 0 && remainingTtlMs <= DATA_TTL.toMillis(), "Unexpected data TTL: " + remainingTtlMs);
        System.out.printf("Remaining data TTL: %d ms%n", remainingTtlMs);

        // A zero duration leaves the expiration field out of the increment request.
        long incrementResponse = client.add(key, null, INCREMENT, Duration.ZERO, CLIENT_ID, REQUEST_TIMEOUT)
                .get().longValue();
        check(incrementResponse == INITIAL_VISITS, "Unexpected counter increment response: " + incrementResponse);
        long current = client.get(key).get().longValue();
        check(current == INITIAL_VISITS + INCREMENT, "Unexpected counter value: " + current);
        System.out.printf("Counter increment response: %d%n", incrementResponse);
        System.out.printf("Counter after increment: %d%n", current);

        long popped = client.pop(key).get().longValue();
        check(popped == current, "Unexpected value returned by pop: " + popped);
        System.out.printf("Counter returned by pop: %d%n", popped);
        expectStatus(client.get(key), Status.Code.NOT_FOUND);
        System.out.println("Read after pop: NOT_FOUND");
    }

    private static void runProfile(FastCacheAsyncStandaloneClient client, String key)
            throws InterruptedException, ExecutionException {
        byte[] visits = "visits".getBytes(StandardCharsets.UTF_8);
        Map<Payload, Variant> fields = Map.of(Payload.of(visits), Variant.ofLong(INITIAL_VISITS));
        client.createMap(key, null, fields, DATA_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();

        long incrementResponse = client.addInContainer(key, visits, INCREMENT).get().longValue();
        check(incrementResponse == INITIAL_VISITS, "Unexpected profile increment response: " + incrementResponse);
        long current = client.getInContainer(key, visits).get().longValue();
        check(current == INITIAL_VISITS + INCREMENT, "Unexpected profile visits: " + current);
        System.out.printf("Profile increment response: %d%n", incrementResponse);
        System.out.printf("Profile visits after increment: %d%n", current);
    }

    private static void expectStatus(CompletableFuture<?> request, Status.Code expected)
            throws InterruptedException, ExecutionException {
        try {
            request.get();
        } catch (ExecutionException error) {
            if (Status.fromThrowable(error).getCode() == expected) {
                return;
            }
            throw error;
        }
        throw new IllegalStateException("Expected " + expected + " but the request succeeded");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
