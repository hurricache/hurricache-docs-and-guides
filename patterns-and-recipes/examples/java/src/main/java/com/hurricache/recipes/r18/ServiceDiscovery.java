package com.hurricache.recipes.r18;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Service discovery & health registry: registered vs alive, dead instances filtered.
 * Registration and health are separate: a SET holds the registered instance ids
 * of a service, and each instance owns an alive key with a TTL refreshed by
 * heartbeats. Discovery reads the SET and keeps only members whose alive key
 * still exists.
 */
@Component
public class ServiceDiscovery implements Recipe {

    static final byte[] SET = Hc.b(System.getenv().getOrDefault("SVC_KEY", "recipe:r18:svc:payments:instances"));
    static final Duration ALIVE_TTL = Duration.ofSeconds(1);

    @Override
    public String id() {
        return "service-discovery";
    }

    private static byte[] aliveKey(String instance) {
        return Hc.b("recipe:r18:alive:" + instance);
    }

    private static void register(Hc hc, String instance) {
        // idempotent: SET dedups the member; the alive key restarts its TTL
        hc.addElementUnordered(SET, List.of(Hc.v(instance)));
        try {
            hc.create(aliveKey(instance), Variant.ofLong(1), ALIVE_TTL);
        } catch (HcError.AlreadyExists e) {
            hc.setTtl(aliveKey(instance), ALIVE_TTL);
        }
    }

    private static String heartbeat(Hc hc, String instance) {
        try {
            hc.setTtl(aliveKey(instance), ALIVE_TTL);
            return "alive";
        } catch (HcError.NotFound e) {
            return "dead";
        }
    }

    private static List<String> discover(Hc hc) {
        List<String> alive = new ArrayList<>();
        for (Variant member : hc.getSet(SET)) {
            String instance = Hc.str(member);
            if (hc.existKey(aliveKey(instance))) {
                alive.add(instance);
            }
        }
        return alive.stream().sorted().toList();
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(SET);
        for (String inst : new String[] {"i-1", "i-2"}) {
            hc.removeQuietly(aliveKey(inst));
        }
        hc.createSet(SET, List.of(Hc.v("i-1")));
        register(hc, "i-1"); // SET dedups the member; creates the alive key
        register(hc, "i-2");
        System.out.println("registered: " + discover(hc));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<String>> f1 = pool.submit(() -> List.of(
                    heartbeat(hc, "i-1"), heartbeat(hc, "i-1"), heartbeat(hc, "i-1")));
            Future<List<String>> f2 = pool.submit(() -> List.of(
                    heartbeat(hc, "i-2"), heartbeat(hc, "i-2"), heartbeat(hc, "i-2")));
            System.out.println("heartbeats: i-1 " + f1.get() + ", i-2 " + f2.get());
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        // i-2 dies silently: it stops heartbeating; i-1 keeps going,
        // so its alive key outlives i-2's by the TTL margin
        for (int i = 0; i < 4; i++) {
            hc.sleep(0.4);
            heartbeat(hc, "i-1");
        }
        List<String> alive = discover(hc);
        System.out.println("discover after i-2 died: " + alive);
        assert alive.equals(List.of("i-1")) : "dead instance must be filtered, got " + alive;

        // i-2 comes back: re-registers and reappears in discovery
        register(hc, "i-2");
        List<String> back = discover(hc);
        System.out.println("discover after i-2 re-registered: " + back);
        assert back.equals(List.of("i-1", "i-2")) : "re-registered instance must reappear, got " + back;
        System.out.println("INVARIANT OK: discovery returns only live instances; death and return are handled");
    }
}
