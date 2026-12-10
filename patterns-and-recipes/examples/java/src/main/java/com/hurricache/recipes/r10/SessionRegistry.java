package com.hurricache.recipes.r10;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Distributed session registry: TTL expiry, heartbeat refresh, logout race.
 * A session is a key with a TTL (the session itself expires) holding a version
 * number. Heartbeat = CAS(version, version+1) + set_ttl to prolong. Logout races
 * with heartbeat — CAS decides; a heartbeat after logout cannot recreate the session.
 */
@Component
public class SessionRegistry implements Recipe {

    static final byte[] SESSION = Hc.b(System.getenv().getOrDefault("SESSION_KEY", "recipe:r10:session:u-1"));
    static final Duration SESSION_TTL = Duration.ofSeconds(60);

    @Override
    public String id() {
        return "session-registry";
    }

    /** Prolong the session: bump version and refresh TTL. Fails if gone. */
    private static String heartbeat(Hc hc) {
        String[] outcome = {"contention"};
        Long[] current = {null};
        boolean[] read = {false};

        hc.casRetry(() -> {
            if (!read[0]) {
                try {
                    Variant value = hc.get(SESSION);
                    current[0] = value == null || value.isNone() ? null : value.longValue();
                } catch (HcError.NotFound e) {
                    current[0] = null;
                }
                read[0] = true;
            }
            Long version = current[0];
            if (version == null) {
                outcome[0] = "expired";
                return true;
            }
            Hc.CasRes res = hc.compareAndSet(SESSION, version, version + 1);
            if (res.success()) {
                try {
                    hc.setTtl(SESSION, SESSION_TTL);
                } catch (HcError.NotFound e) {
                    outcome[0] = "expired";
                    return true;
                }
                outcome[0] = "alive";
                return true;
            }
            current[0] = res.expectedValue();
            return false;
        });
        return outcome[0];
    }

    private static String logout(Hc hc) {
        try {
            hc.remove(SESSION);
            return "logged out";
        } catch (HcError.NotFound e) {
            return "already gone";
        }
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(SESSION);
        hc.create(SESSION, Variant.ofLong(1), SESSION_TTL);
        System.out.println("registered: ttl=" + hc.getTtl(SESSION) + "ms");

        System.out.println("heartbeat: " + heartbeat(hc) + " | heartbeat: " + heartbeat(hc));

        String l, h;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> r1 = pool.submit(() -> logout(hc));
            Future<String> r2 = pool.submit(() -> heartbeat(hc));
            l = r1.get();
            h = r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("race: logout -> " + l + ", heartbeat -> " + h);

        boolean alive;
        long version = -1;
        try {
            Variant value = hc.get(SESSION);
            alive = value != null && !value.isNone();
            version = alive ? value.longValue() : -1;
        } catch (HcError.NotFound e) {
            alive = false;
        }

        if (alive) {
            System.out.println("final: alive, version=" + version);
            assert "alive".equals(h) : "heartbeat won — session must be alive";
        } else {
            System.out.println("final: session is gone");
            assert "logged out".equals(l) : "logout won — session must be gone";
            String late = heartbeat(hc);
            assert "expired".equals(late) : "dead session must not resurrect, got " + late;
            System.out.println("late heartbeat after logout -> " + late);
        }
        System.out.println("INVARIANT OK: logout and heartbeat serialized; no resurrection after logout");
    }
}
