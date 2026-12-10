package com.hurricache.recipes.support;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

import com.hurricache.client.intf.HurriCacheClientInterface;
import com.hurricache.client.intf.OrderedPayload;
import com.hurricache.client.intf.OrderedVariant;
import com.hurricache.client.intf.Payload;
import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.AtomicCasRes;
import com.hurricache.grpc.LockStatus;
import com.hurricache.grpc.LockType;
import io.grpc.StatusRuntimeException;

/**
 * Python-semantics facade over the autoconfigured {@link HurriCacheClientInterface}.
 * Recipes mirror examples/python/* line by line on top of this class.
 */
public class Hc {

    private final HurriCacheClientInterface client;

    public Hc(HurriCacheClientInterface client) {
        this.client = client;
    }

    public static byte[] b(String value) {
        return value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    public static String str(byte[] value) {
        return new String(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    public static String str(Variant value) {
        return str(value.bytesValue());
    }

    public static Variant v(String value) {
        return Variant.ofBytes(b(value));
    }

    private static <T> T await(java.util.concurrent.CompletableFuture<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof StatusRuntimeException sre) {
                throw HcError.of(sre);
            }
            throw new IllegalStateException("HurriCache call failed", e.getCause());
        }
    }

    // ------------------------------------------------------------------ scalars

    public Variant get(byte[] key) {
        Variant value = await(client.get(key));
        return value;
    }

    public Long getLong(byte[] key) {
        Variant value = get(key);
        return value == null || value.isNone() ? null : value.longValue();
    }

    public void create(byte[] key, Variant value) {
        await(client.create(key, null, value));
    }

    public void create(byte[] key, Variant value, Duration ttl) {
        await(client.create(key, null, value, ttl, 0, Duration.ofSeconds(30)));
    }

    public void create(byte[] key, Variant value, int clientId) {
        await(client.create(key, null, value, null, clientId, Duration.ofSeconds(30)));
    }

    public void create(byte[] key, Variant value, Duration ttl, int clientId) {
        await(client.create(key, null, value, ttl, clientId, Duration.ofSeconds(30)));
    }

    public void remove(byte[] key) {
        Boolean removed = await(client.remove(key));
        if (!removed) {
            throw new HcError.NotFound("key not found");
        }
    }

    public void removeQuietly(byte[] key) {
        try {
            remove(key);
        } catch (HcError.NotFound | HcError.PermissionDenied ignored) {
            // residual ownership or absence is fine at seed time
        }
    }

    public long add(byte[] key, long delta) {
        return await(client.add(key, delta)).longValue();
    }

    public long add(byte[] key, long delta, int clientId) {
        return await(client.add(key, null, delta, null, clientId, Duration.ofSeconds(30))).longValue();
    }

    public long sub(byte[] key, long delta) {
        return await(client.sub(key, delta)).longValue();
    }

    public long sub(byte[] key, long delta, int clientId) {
        return await(client.sub(key, null, delta, null, clientId, Duration.ofSeconds(30))).longValue();
    }

    public long exchange(byte[] key, long value) {
        return await(client.exchange(key, value)).longValue();
    }

    public void updateValue(byte[] key, Variant value) {
        await(client.replace(key, null, value));
    }

    // ---------------------------------------------------------------------- CAS

    public record CasRes(boolean success, Long expectedValue) {
    }

    public CasRes compareAndSet(byte[] key, long expectedValue, long newValue) {
        AtomicCasRes res = await(client.compareAndSet(key, expectedValue, newValue));
        return new CasRes(res.getResult(), expected(res));
    }

    private static Long expected(AtomicCasRes res) {
        if (!res.hasExpected()) {
            return null;
        }
        var unordered = res.getExpected().getValueUnordered();
        return unordered.getValue().getIntPayload();
    }

    // --------------------------------------------------------------------- lock

    public LockStatus lock(byte[] key, long durationSeconds, int clientId) {
        return await(client.lock(key, null, LockType.WRITE_LOCK, clientId,
                                 Duration.ofSeconds(durationSeconds), Duration.ofSeconds(30)));
    }

    public LockStatus unlock(byte[] key, int clientId) {
        return await(client.unlock(key, null, clientId));
    }

    // ---------------------------------------------------------------------- TTL

    public boolean setTtl(byte[] key, Duration ttl) {
        return await(client.setTtl(key, ttl.toMillis()));
    }

    public long getTtl(byte[] key) {
        return await(client.getTtl(key));
    }

    public boolean existKey(byte[] key) {
        return await(client.containsKey(key));
    }

    // --------------------------------------------------------------------- queue

    public void createQueue(byte[] key, List<Variant> values) {
        await(client.createQueue(key, values));
    }

    public void pushTail(byte[] key, List<Variant> values) {
        await(client.pushTail(key, values));
    }

    /** Returns null on an empty queue, throws NotFound when the key is missing. */
    public Variant popHead(byte[] key) {
        Variant value = await(client.popHead(key));
        return value.isNone() ? null : value;
    }

    // ---------------------------------------------------------------------- map

    public void createMap(byte[] key, List<Payload> keys, List<Variant> values) {
        await(client.createMap(key, mapEntries(keys, values)));
    }

    private static java.util.Map<Payload, Variant> mapEntries(List<Payload> keys, List<Variant> values) {
        java.util.Map<Payload, Variant> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            map.put(keys.get(i), values.get(i));
        }
        return map;
    }

    public Map<Payload, Variant> getMap(byte[] key, int clientId) {
        return await(client.getMap(key, null, clientId, Duration.ofSeconds(30)));
    }

    public long subInContainer(byte[] key, byte[] selector, long delta, int clientId) {
        return await(client.subInContainer(key, null, selector, delta, null, clientId,
                                           Duration.ofSeconds(30))).longValue();
    }

    // ------------------------------------------------------------- ordered set

    public void createOrderedSet(byte[] key, List<OrderedVariant> values) {
        await(client.createOrderedSet(key, values));
    }

    public void addElementWithWeight(byte[] key, List<OrderedVariant> values) {
        await(client.addElementWithWeight(key, values));
    }

    public List<OrderedVariant> getAndDeleteOrderedSet(byte[] key, long start, long end) {
        return await(client.getAndDeleteElementInRangeOrderedSet(key, null, start, end, false));
    }

    public List<OrderedVariant> getOrderedSetRange(byte[] key, long start, long end, boolean reverse) {
        return await(client.getElementInRangeOrderedSet(key, null, start, end, reverse, 0,
                                                        Duration.ofSeconds(30)));
    }

    public void incrementOrder(byte[] key, OrderedPayload selector, long delta) {
        await(client.incrementOrder(key, null, selector, delta, 0, Duration.ofSeconds(30)));
    }

    // ------------------------------------------------------------- ordered map

    public void createOrderedMap(byte[] key, List<OrderedPayload> keys, List<Variant> values) {
        java.util.Map<OrderedPayload, Variant> map = new java.util.LinkedHashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            map.put(keys.get(i), values.get(i));
        }
        await(client.createOrderedMap(key, map));
    }

    public void addElementOrderedMap(byte[] key, List<OrderedPayload> keys, List<Variant> values) {
        await(client.addElementOrderedMap(key, null, keys, values));
    }

    public Map<OrderedPayload, Variant> getAndDeleteOrderedMap(byte[] key, long start, long end) {
        return await(client.getAndDeleteElementInRangeOrderedMap(key, null, start, end, false));
    }

    // ---------------------------------------------------------------------- set

    public void createSet(byte[] key, List<Variant> values) {
        await(client.createSet(key, values));
    }

    public void addElementUnordered(byte[] key, List<Variant> values) {
        await(client.addElementUnordered(key, values));
    }

    public List<Variant> getSet(byte[] key) {
        return await(client.getSet(key));
    }

    // ------------------------------------------------------------------ cas retry

    /**
     * Retry a read-check-CAS step until it returns true (won or intentionally finished).
     * Mirrors clients/python/hc.py cas_retry: one full round per attempt, False only on
     * CAS conflict, small backoff between attempts. Returns false when attempts run out.
     */
    public boolean casRetry(Supplier<Boolean> step) {
        return casRetry(step, 100, 2.0);
    }

    public boolean casRetry(Supplier<Boolean> step, int maxAttempts, double backoffMs) {
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (step.get()) {
                return true;
            }
            try {
                Thread.sleep((long) (backoffMs * (1 + attempt % 8)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    public void sleep(double seconds) {
        try {
            Thread.sleep((long) (seconds * 1000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted", e);
        }
    }
}
