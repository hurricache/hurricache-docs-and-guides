package com.hurricache.recipes.r19;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Distributed configuration state: a version guard keeps stale writers out.
 * The config lives in two keys: cfg:version (an INT guarded by CAS) and
 * cfg:data (the payload). A writer bumps the version via CAS and only then
 * publishes the payload. Readers do a consistent read without locks:
 * version → payload → version again, retrying if the version moved in between.
 */
@Component
public class ConfigurationState implements Recipe {

    static final String PREFIX = System.getenv().getOrDefault("CFG_KEY", "recipe:r19:config:app");
    static final byte[] VERSION = Hc.b(PREFIX + ":version");
    static final byte[] DATA = Hc.b(PREFIX + ":data");

    @Override
    public String id() {
        return "configuration-state";
    }

    /** Consistent read without locks: version -> payload -> version again. */
    private static Config readConfig(Hc hc) {
        while (true) {
            long v1 = hc.getLong(VERSION);
            String payload = Hc.str(hc.get(DATA));
            long v2 = hc.getLong(VERSION);
            if (v1 == v2) {
                return new Config(v1, payload);
            }
            // version moved mid-read: retry for a consistent pair
        }
    }

    record Config(long version, String payload) {
    }

    /** Publish a new config version. Returns "published" or "contention". */
    private static String updateConfig(Hc hc, String payload) {
        String[] outcome = {"contention"};
        Long[] current = {null};
        boolean[] read = {false};

        hc.casRetry(() -> {
            if (!read[0]) {
                current[0] = hc.getLong(VERSION);
                read[0] = true;
            }
            long version = current[0];
            Hc.CasRes res = hc.compareAndSet(VERSION, version, version + 1);
            if (res.success()) {
                // version guard passed: publish the payload for the new version
                hc.updateValue(DATA, Hc.v(payload));
                outcome[0] = "published";
                return true;
            }
            if (res.expectedValue() == null) {
                read[0] = false;
            } else {
                current[0] = res.expectedValue();
            }
            return false;
        });
        return outcome[0];
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(VERSION);
        hc.removeQuietly(DATA);
        hc.create(VERSION, Variant.ofLong(1));
        hc.create(DATA, Hc.v("feature_x=off"));
        System.out.println("seed: " + readConfig(hc));

        String r1, r2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> f1 = pool.submit(() -> updateConfig(hc, "feature_x=on"));
            Future<String> f2 = pool.submit(() -> updateConfig(hc, "feature_y=on"));
            r1 = f1.get();
            r2 = f2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("race: admin-A -> " + r1 + ", admin-B -> " + r2);

        Config config = readConfig(hc);
        System.out.println("final: version=" + config.version() + " payload=" + config.payload());
        assert "published".equals(r1) && "published".equals(r2) : "both updates land via retry";
        assert config.version() == 3 : "two updates from v1 must give v3, got " + config.version();
        assert config.payload().equals("feature_x=on") || config.payload().equals("feature_y=on");

        // a stale writer with an old version must not overwrite anything
        Hc.CasRes stale = hc.compareAndSet(VERSION, 2, 99);
        assert !stale.success() : "stale CAS must fail";
        assert readConfig(hc).equals(config) : "stale write changed nothing";
        System.out.println("INVARIANT OK: versions only increase; a stale writer changed nothing");
    }
}
