package com.hurricache.examples;

import com.hurricache.client.FastCacheAsyncStandaloneClient;
import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.grpc.LockType;
import io.grpc.Status;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

public final class LocksExample {
    private static final int CLIENT_A = 101;
    private static final int CLIENT_B = 102;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DATA_TTL = Duration.ofMinutes(5);
    private static final Duration LOCK_TTL = Duration.ofSeconds(30);

    private LocksExample() {}

    public static void main(String[] args) throws InterruptedException, ExecutionException {
        String host = System.getenv().getOrDefault("HURRICACHE_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("HURRICACHE_PORT", "50000"));
        String key = "locks-example:" + UUID.randomUUID();

        System.out.printf("Connecting to %s:%d%n", host, port);
        var client = new FastCacheAsyncStandaloneClient(host, port, CLIENT_A, REQUEST_TIMEOUT);
        try {
            client.create(key, null, Variant.ofLong(10), DATA_TTL, CLIENT_A, REQUEST_TIMEOUT).get();
            expectStatus("Client A lock", LockStatus.OK,
                    client.lock(key, LockType.WRITE_LOCK, CLIENT_A, LOCK_TTL).get());
            try {
                client.add(key, 1L, CLIENT_A).get();
                expectValue("Client A incremented value", 11, client.get(key, CLIENT_A).get().longValue());

                try {
                    client.add(key, 100L, CLIENT_B).get();
                    throw new IllegalStateException("Client B write unexpectedly succeeded while locked");
                } catch (ExecutionException error) {
                    Status.Code code = Status.fromThrowable(error).getCode();
                    if (code != Status.Code.PERMISSION_DENIED) {
                        throw error;
                    }
                    System.out.printf("Client B write while locked: %s%n", code);
                }
                expectStatus("Client B unlock", LockStatus.CANT_UNLOCK, client.unlock(key, CLIENT_B).get());
            } finally {
                expectStatus("Client A unlock", LockStatus.OK, client.unlock(key, CLIENT_A).get());
            }

            client.add(key, 1L, CLIENT_B).get();
            expectValue("Client B incremented value after unlock", 12, client.get(key, CLIENT_B).get().longValue());
        } finally {
            client.shutdown();
        }
    }

    private static void expectStatus(String operation, LockStatus expected, LockStatus actual) {
        if (actual != expected) {
            throw new IllegalStateException(operation + " returned " + actual + ", expected " + expected);
        }
        System.out.printf("%s: %s%n", operation, actual);
    }

    private static void expectValue(String operation, long expected, long actual) {
        if (actual != expected) {
            throw new IllegalStateException(operation + " was " + actual + ", expected " + expected);
        }
        System.out.printf("%s: %d%n", operation, actual);
    }
}
