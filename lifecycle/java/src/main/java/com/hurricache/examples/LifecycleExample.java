package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.grpc.LockType;
import io.grpc.Status;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class LifecycleExample {
    private static final int CLIENT_A = 101;
    private static final int CLIENT_B = 102;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DATA_TTL = Duration.ofMinutes(5);
    private static final long SHORT_DATA_TTL_MS = 1_500;
    private static final Duration LOCK_TTL = Duration.ofSeconds(3);
    private static final Duration EXPIRY_WAIT = Duration.ofSeconds(10);
    private static final long POLL_INTERVAL_MS = 100;
    private static final long ORIGINAL_VALUE = 42;

    private LifecycleExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException, TimeoutException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String prefix = "lifecycle-example:" + UUID.randomUUID();

        System.out.printf("Connecting to %s:%d%n", host, port);
        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_A, REQUEST_TIMEOUT);
        try {
            demonstrateDataExpiry(client, prefix + ":data");
            demonstrateLockExpiry(client, prefix + ":lock");
        } finally {
            client.shutdown();
        }
    }

    private static void demonstrateDataExpiry(FastCacheAsyncStandaloneClient client, String key)
            throws InterruptedException, ExecutionException, TimeoutException {
        client.create(key, null, Variant.ofLong(ORIGINAL_VALUE), DATA_TTL, CLIENT_A, REQUEST_TIMEOUT).get();
        if (!client.setTtl(key, SHORT_DATA_TTL_MS).get()) {
            throw new IllegalStateException("Could not set the data TTL");
        }
        System.out.printf("Data TTL set: %d ms%n", SHORT_DATA_TTL_MS);

        long deadline = System.nanoTime() + EXPIRY_WAIT.toNanos();
        while (true) {
            try {
                readBeforeDeadline(client, key, CLIENT_A, deadline, "Data TTL expiry");
            } catch (ExecutionException error) {
                if (Status.fromThrowable(error).getCode() != Status.Code.NOT_FOUND) {
                    throw error;
                }
                System.out.println("Read after data expiry: NOT_FOUND");
                return;
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
    }

    private static void demonstrateLockExpiry(FastCacheAsyncStandaloneClient client, String key)
            throws InterruptedException, ExecutionException, TimeoutException {
        client.create(key, null, Variant.ofLong(ORIGINAL_VALUE), DATA_TTL, CLIENT_A, REQUEST_TIMEOUT).get();
        LockStatus lock = client.lock(key, LockType.GLOBAL, CLIENT_A, LOCK_TTL).get();
        if (lock != LockStatus.OK) {
            throw new IllegalStateException("Could not acquire the GLOBAL lock: " + lock);
        }
        System.out.printf("GLOBAL lock TTL: %d seconds%n", LOCK_TTL.toSeconds());
        try {
            client.get(key, CLIENT_B).get();
            throw new IllegalStateException("Client B read unexpectedly succeeded while locked");
        } catch (ExecutionException error) {
            if (Status.fromThrowable(error).getCode() != Status.Code.PERMISSION_DENIED) {
                throw error;
            }
            System.out.println("Client B read while locked: PERMISSION_DENIED");
        }

        long deadline = System.nanoTime() + EXPIRY_WAIT.toNanos();
        while (true) {
            try {
                long value = readBeforeDeadline(client, key, CLIENT_B, deadline, "Lock TTL expiry").longValue();
                if (value != ORIGINAL_VALUE) {
                    throw new IllegalStateException("Expected the original value after lock expiry, got " + value);
                }
                System.out.printf("Client B read after lock expiry: %d%n", value);
                return;
            } catch (ExecutionException error) {
                if (Status.fromThrowable(error).getCode() != Status.Code.PERMISSION_DENIED) {
                    throw error;
                }
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
    }

    private static Variant readBeforeDeadline(FastCacheAsyncStandaloneClient client, String key, int clientId,
                                             long deadline, String check)
            throws InterruptedException, ExecutionException, TimeoutException {
        long remaining = deadline - System.nanoTime();
        if (remaining > 0) {
            try {
                return client.get(key, clientId).get(remaining, TimeUnit.NANOSECONDS);
            } catch (TimeoutException error) {
                // Report the expiry check that exceeded its deadline.
            }
        }
        throw new TimeoutException(check + " did not complete within " + EXPIRY_WAIT.toSeconds() + " seconds");
    }
}
