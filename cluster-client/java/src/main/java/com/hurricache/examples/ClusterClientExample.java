package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncSmartClient;
import com.hurricache.client.intf.KeyHintData;
import com.hurricache.client.intf.Mode;
import com.hurricache.client.intf.Variant;
import io.grpc.Status;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class ClusterClientExample {
    private static final int CLIENT_ID = 0;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration ROUTING_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration BACKUP_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(100);
    private static final Duration DATA_TTL = Duration.ofMinutes(5);
    private static final long ORDER_TOTAL = 42;
    private static final long ITEM_COUNT = 3;

    private ClusterClientExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException, TimeoutException {
        List<String> coordinators = coordinatorAddresses();
        System.out.printf("Connecting to coordinators: %s%n", String.join(", ", coordinators));

        var client = new FastCacheAsyncSmartClient(coordinators, CLIENT_ID, REQUEST_TIMEOUT);
        try {
            awaitRouting(client, coordinators);

            String order = "cluster-example:" + UUID.randomUUID();
            String totalKey = order + ":total";
            String itemsKey = order + ":items";
            int weakHash = ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE);
            int strongHash = ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE - 1);
            KeyHintData totalHint = KeyHintData.of(strongHash, weakHash);
            KeyHintData itemsHint = KeyHintData.of(strongHash + 1, weakHash);
            System.out.printf("Shared weak hash: %d%n", weakHash);

            client.setMode(Mode.MASTER);
            client.create(totalKey, totalHint, Variant.ofLong(ORDER_TOTAL), DATA_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            client.create(itemsKey, itemsHint, Variant.ofLong(ITEM_COUNT), DATA_TTL, CLIENT_ID, REQUEST_TIMEOUT).get();
            printOrder("MASTER", client.get(totalKey, totalHint).get().longValue(),
                    client.get(itemsKey, itemsHint).get().longValue());

            client.setMode(Mode.BACKUP);
            long backupDeadline = System.nanoTime() + BACKUP_TIMEOUT.toNanos();
            long backupTotal = awaitBackupValue(client, totalKey, totalHint, backupDeadline);
            long backupItems = awaitBackupValue(client, itemsKey, itemsHint, backupDeadline);
            printOrder("BACKUP", backupTotal, backupItems);
        } finally {
            client.clearMode();
            client.shutdown();
        }
    }

    private static List<String> coordinatorAddresses() {
        String addresses = System.getenv().getOrDefault("HURRICACHE_COORDINATORS", "");
        List<String> coordinators = Arrays.stream(addresses.split(",", -1)).map(String::trim).toList();
        if (coordinators.stream().anyMatch(String::isEmpty)) {
            throw new IllegalArgumentException("Set HURRICACHE_COORDINATORS to one or more "
                    + "comma-separated host:port coordinator addresses");
        }
        return coordinators;
    }

    private static void awaitRouting(FastCacheAsyncSmartClient client, List<String> coordinators)
            throws InterruptedException, TimeoutException {
        long deadline = System.nanoTime() + ROUTING_TIMEOUT.toNanos();
        while (!client.getReadyFlag()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                throw new TimeoutException("Timed out after " + ROUTING_TIMEOUT.toSeconds()
                        + " seconds waiting for routing information from " + String.join(", ", coordinators));
            }
            TimeUnit.NANOSECONDS.sleep(Math.min(POLL_INTERVAL.toNanos(), remaining));
        }
        System.out.println("Routing table loaded");
    }

    private static long awaitBackupValue(FastCacheAsyncSmartClient client, String key, KeyHintData hint,
                                         long deadline)
            throws InterruptedException, ExecutionException, TimeoutException {
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            try {
                return client.get(key, hint).get(remaining, TimeUnit.NANOSECONDS).longValue();
            } catch (ExecutionException error) {
                if (Status.fromThrowable(error).getCode() != Status.Code.NOT_FOUND) {
                    throw error;
                }
            } catch (TimeoutException error) {
                break;
            }
            TimeUnit.NANOSECONDS.sleep(Math.min(POLL_INTERVAL.toNanos(),
                    Math.max(0, deadline - System.nanoTime())));
        }
        throw new TimeoutException("Timed out after " + BACKUP_TIMEOUT.toSeconds()
                + " seconds waiting for " + key + " in BACKUP mode");
    }

    private static void printOrder(String mode, long total, long items) {
        if (total != ORDER_TOTAL || items != ITEM_COUNT) {
            throw new IllegalStateException(mode + " returned unexpected values: total=" + total + ", items=" + items);
        }
        System.out.printf("%s read: total=%d, items=%d%n", mode, total, items);
    }
}
