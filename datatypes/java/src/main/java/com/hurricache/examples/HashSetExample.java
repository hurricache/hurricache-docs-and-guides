package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.ContainerType;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

public final class HashSetExample {
    private static final int CLIENT_ID = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration SET_TTL = Duration.ofMinutes(5);

    private HashSetExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String key = "hashset-example:" + UUID.randomUUID();
        Variant alpha = Variant.ofBytes("alpha".getBytes(StandardCharsets.UTF_8));
        Variant beta = Variant.ofBytes("beta".getBytes(StandardCharsets.UTF_8));
        List<Variant> betaOnly = List.of(beta);

        System.out.printf("Connecting to %s:%d%n", host, port);
        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            client.createSet(key, null, List.of(alpha), SET_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            int added = client.addElementUnordered(key, betaOnly).get();
            int duplicateAdded = client.addElementUnordered(key, betaOnly).get();
            int sizeAfterAdds = client.getSize(key).get();
            boolean presentBeforeRemoval = client.containsKey(key, beta.bytesValue()).get();
            if (added != 1 || duplicateAdded != 0 || sizeAfterAdds != 2 || !presentBeforeRemoval) {
                throw new IllegalStateException("Unexpected set after adds: added=" + added
                        + ", duplicateAdded=" + duplicateAdded + ", size=" + sizeAfterAdds
                        + ", betaPresent=" + presentBeforeRemoval);
            }

            int removed = client.removeFromContainerByKeyAndValue(key, ContainerType.SET, List.of(), betaOnly).get();
            boolean presentAfterRemoval = client.containsKey(key, beta.bytesValue()).get();
            List<String> remaining = client.getSet(key).get().stream()
                    .map(member -> new String(member.bytesValue(), StandardCharsets.UTF_8))
                    .toList();
            if (removed != 1 || presentAfterRemoval || !remaining.equals(List.of("alpha"))) {
                throw new IllegalStateException("Unexpected set after removal: removed=" + removed
                        + ", betaPresent=" + presentAfterRemoval + ", remaining=" + remaining);
            }

            System.out.printf("Added beta: %d%n", added);
            System.out.printf("Added beta again: %d%n", duplicateAdded);
            System.out.printf("Set size after adds: %d%n", sizeAfterAdds);
            System.out.printf("Beta present before removal: %b%n", presentBeforeRemoval);
            System.out.printf("Removed beta: %d%n", removed);
            System.out.printf("Beta present after removal: %b%n", presentAfterRemoval);
            System.out.printf("Remaining members: %s%n", remaining);
        } finally {
            client.shutdown();
        }
    }
}
