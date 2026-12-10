package com.hurricache.recipes.r20;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import org.springframework.stereotype.Component;

/**
 * Multi-tenant resource allocation: per-tenant caps over a shared pool.
 * Tenants reserve chunks of a shared resource pool. Two guards, both CAS:
 * (1) the tenant's own usage counter must stay within the tenant cap,
 * (2) the shared pool must stay non-negative. If the pool is short, the tenant
 * counter is compensated back with an atomic sub.
 */
@Component
public class TenantResourceAllocation implements Recipe {

    static final byte[] POOL = Hc.b(System.getenv().getOrDefault("POOL_KEY", "recipe:r20:pool"));
    static final long POOL_SIZE = 1500;
    static final Map<String, Long> CAPS = Map.of("tenant-a", 1000L, "tenant-b", 800L);

    @Override
    public String id() {
        return "tenant-resource-allocation";
    }

    private static byte[] usageKey(String tenant) {
        return Hc.b("recipe:r20:usage:" + tenant);
    }

    /** Reserve `amount` for a tenant. Returns "allocated", "cap exceeded",
     *  "pool exhausted" or "contention". */
    private static String allocate(Hc hc, String tenant, long amount) {
        String[] outcome = {"contention"};
        byte[] ukey = usageKey(tenant);
        Long[] cur = {null};
        boolean[] read = {false};

        // Guard 1: tenant usage + amount <= tenant cap, via CAS.
        boolean capOk = hc.casRetry(() -> {
            if (!read[0]) {
                cur[0] = hc.getLong(ukey);
                read[0] = true;
            }
            long usage = cur[0];
            if (usage + amount > CAPS.get(tenant)) {
                outcome[0] = "cap exceeded";
                return true;
            }
            Hc.CasRes res = hc.compareAndSet(ukey, usage, usage + amount);
            if (res.success()) {
                return true;
            }
            if (res.expectedValue() == null) {
                read[0] = false;
            } else {
                cur[0] = res.expectedValue();
            }
            return false;
        });
        if (!capOk && outcome[0].equals("cap exceeded")) {
            return outcome[0];
        }

        Long[] pool = {null};
        boolean[] poolRead = {false};

        // Guard 2: pool - amount >= 0, via CAS; compensate the tenant on shortage.
        hc.casRetry(() -> {
            if (!poolRead[0]) {
                pool[0] = hc.getLong(POOL);
                poolRead[0] = true;
            }
            long current = pool[0];
            if (current < amount) {
                hc.sub(ukey, amount); // atomic rollback of guard 1
                outcome[0] = "pool exhausted";
                return true;
            }
            Hc.CasRes res = hc.compareAndSet(POOL, current, current - amount);
            if (res.success()) {
                outcome[0] = "allocated";
                return true;
            }
            if (res.expectedValue() == null) {
                poolRead[0] = false;
            } else {
                pool[0] = res.expectedValue();
            }
            return false;
        });
        return outcome[0];
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(POOL);
        for (String tenant : CAPS.keySet()) {
            hc.removeQuietly(usageKey(tenant));
        }
        hc.create(POOL, Variant.ofLong(POOL_SIZE));
        for (String tenant : CAPS.keySet()) {
            hc.create(usageKey(tenant), Variant.ofLong(0));
        }

        String r1, r2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> f1 = pool.submit(() -> allocate(hc, "tenant-a", 700));
            Future<String> f2 = pool.submit(() -> allocate(hc, "tenant-b", 700));
            r1 = f1.get();
            r2 = f2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("race: tenant-a/700 -> " + r1 + ", tenant-b/700 -> " + r2);

        String r3 = allocate(hc, "tenant-a", 200); // cap allows, pool does not (1500-1400=100 < 200)
        String r4 = allocate(hc, "tenant-b", 200); // over its own cap (700+200 > 800)
        System.out.println("tenant-a/200 -> " + r3 + "; tenant-b/200 -> " + r4);

        long poolLeft = hc.getLong(POOL);
        Map<String, Long> usage = new LinkedHashMap<>();
        CAPS.keySet().forEach(t -> usage.put(t, hc.getLong(usageKey(t))));
        System.out.println("final: pool=" + poolLeft + ", usage=" + usage);
        assert "allocated".equals(r1) && "allocated".equals(r2);
        assert "pool exhausted".equals(r3) : "pool shortage must compensate, got " + r3;
        assert "cap exceeded".equals(r4) : "tenant cap must hold, got " + r4;
        assert poolLeft == 100 && usage.equals(Map.of("tenant-a", 700L, "tenant-b", 700L));
        assert poolLeft + usage.values().stream().mapToLong(Long::longValue).sum() == POOL_SIZE
                : "conservation broken";
        System.out.println("INVARIANT OK: pool never negative, tenant caps hold, units conserved");
    }
}
