package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.Variant;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

public final class LinkedListExample {
    private static final int CLIENT_ID = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration LIST_TTL = Duration.ofMinutes(5);

    private LinkedListExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String key = "linkedlist-example:" + UUID.randomUUID();

        System.out.printf("Connecting to %s:%d%n", host, port);
        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            client.createList(key, null, List.of(Variant.ofLong(2)), LIST_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            client.pushHead(key, List.of(Variant.ofLong(1))).get();
            client.pushTail(key, List.of(Variant.ofLong(3))).get();

            List<Long> afterPushes = client.getList(key).get().stream().map(Variant::longValue).toList();
            if (!afterPushes.equals(List.of(1L, 2L, 3L))) {
                throw new IllegalStateException("Expected list [1, 2, 3] after pushes, got " + afterPushes);
            }
            System.out.printf("After pushes: %s%n", afterPushes);

            long head = client.popHead(key).get().longValue();
            long tail = client.popTail(key).get().longValue();
            List<Long> remaining = client.getList(key).get().stream().map(Variant::longValue).toList();
            if (head != 1 || tail != 3 || !remaining.equals(List.of(2L))) {
                throw new IllegalStateException("Unexpected pop results: head=" + head
                        + ", tail=" + tail + ", remaining=" + remaining);
            }
            System.out.printf("Popped head: %d%n", head);
            System.out.printf("Popped tail: %d%n", tail);
            System.out.printf("Remaining list: %s%n", remaining);
        } finally {
            client.shutdown();
        }
    }
}
