package com.hurricache.recipes.r28;

import java.util.LinkedHashMap;
import java.util.Map;

import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Distributed state partitioning by owner: keys belong to services by partition.
 * The keyspace is partitioned: owner_of(key) maps a key to the service that owns
 * it (client_id 101 or 102). Each service holds WRITE locks on its partition's
 * keys. A write routed to the wrong service is denied by the engine.
 */
@Component
public class StatePartitioning implements Recipe {

    static final byte[][] KEYS = {
            Hc.b(System.getenv().getOrDefault("K0", "recipe:r28:k0")),
            Hc.b(System.getenv().getOrDefault("K1", "recipe:r28:k1"))};
    static final int SVC_1 = 101;
    static final int SVC_2 = 102;

    @Override
    public String id() {
        return "state-partitioning";
    }

    /** Partition function: the owning service's client_id for this key. */
    static int ownerOf(byte[] key) {
        int sum = 0;
        for (byte b : key) {
            sum += b;
        }
        return sum % 2 == 0 ? SVC_1 : SVC_2;
    }

    @Override
    public void run(Hc hc) {
        for (byte[] key : KEYS) {
            hc.removeQuietly(key);
        }
        for (byte[] key : KEYS) {
            hc.create(key, Variant.ofLong(0));
        }

        // each service owns the keys of its partition
        Map<byte[], Integer> owners = new LinkedHashMap<>();
        for (byte[] key : KEYS) {
            owners.put(key, ownerOf(key));
        }
        for (var entry : owners.entrySet()) {
            if (hc.lock(entry.getKey(), 10, entry.getValue()) != LockStatus.OK) {
                throw new AssertionError("cant lock");
            }
        }
        System.out.println("partitions: " + owners.entrySet().stream()
                .map(e -> Hc.str(e.getKey()) + "->" + e.getValue()).toList());

        // correctly routed writes: each key is written by its partition owner
        for (var entry : owners.entrySet()) {
            hc.add(entry.getKey(), 1, entry.getValue());
        }

        // a misrouted write: any key written with the WRONG owner id
        byte[] key = KEYS[0];
        int wrongOwner = owners.get(key) == SVC_1 ? SVC_2 : SVC_1;
        try {
            hc.add(key, 1, wrongOwner);
            throw new AssertionError("misrouted write must be denied by the engine");
        } catch (HcError.PermissionDenied ignored) {
            // expected
        }

        Map<String, Long> totals = new LinkedHashMap<>();
        for (var entry : owners.entrySet()) {
            totals.put(Hc.str(entry.getKey()), hc.getLong(entry.getKey()));
        }
        System.out.println("final: " + totals);
        assert totals.values().stream().allMatch(v -> v == 1L)
                : "only owner writes must land, got " + totals;

        for (var entry : owners.entrySet()) {
            if (hc.unlock(entry.getKey(), entry.getValue()) != LockStatus.OK) {
                throw new AssertionError("cant unlock");
            }
        }
        System.out.println("INVARIANT OK: every key was written only by its partition owner");
    }
}
