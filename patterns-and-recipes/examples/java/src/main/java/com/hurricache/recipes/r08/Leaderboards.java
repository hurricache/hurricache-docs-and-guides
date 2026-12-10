package com.hurricache.recipes.r08;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.OrderedPayload;
import com.hurricache.client.intf.OrderedVariant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import com.hurricache.recipes.support.HcError;
import org.springframework.stereotype.Component;

/**
 * Real-time ranking & leaderboards: atomic score bumps + range reads.
 * An OrderedSet holds players with weight = score. increment_order bumps the
 * score atomically (concurrent bumps never lose an update); top-N is a reverse
 * range read from the top.
 */
@Component
public class Leaderboards implements Recipe {

    static final byte[] BOARD = Hc.b(System.getenv().getOrDefault("BOARD_KEY", "recipe:r8:leaderboard"));
    static final long MAX_ORDER = Long.MAX_VALUE;

    static final Map<String, Long> PLAYERS = Map.of("alice", 100L, "bob", 80L, "carol", 60L);

    @Override
    public String id() {
        return "leaderboards";
    }

    private static Long currentOrder(Hc hc, String player) {
        List<OrderedVariant> entries = hc.getOrderedSetRange(BOARD, 0, MAX_ORDER, false);
        byte[] name = Hc.b(player);
        for (OrderedVariant entry : entries) {
            if (java.util.Arrays.equals(entry.variant().bytesValue(), name)) {
                return entry.getOrder();
            }
        }
        return null;
    }

    /** Atomic score increment: exact (bytes+order) selector, retry on race. */
    private static void bump(Hc hc, String player, long delta) {
        while (true) {
            Long order = currentOrder(hc, player);
            if (order == null) {
                throw new IllegalStateException("player " + player + " is missing from the board");
            }
            try {
                hc.incrementOrder(BOARD, OrderedPayload.of(Hc.b(player), order), delta);
                return;
            } catch (HcError.NotFound ignored) {
                // score moved concurrently -> re-read the order
            }
        }
    }

    private static List<String> top(Hc hc, int n) {
        List<OrderedVariant> entries = hc.getOrderedSetRange(BOARD, 0, MAX_ORDER, true);
        List<String> out = new ArrayList<>();
        for (OrderedVariant entry : entries.subList(0, Math.min(n, entries.size()))) {
            out.add(Hc.str(entry.variant().bytesValue()) + "=" + entry.getOrder());
        }
        return out;
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(BOARD);
        List<OrderedVariant> seed = new ArrayList<>();
        PLAYERS.forEach((p, s) -> seed.add(OrderedVariant.of(Hc.v(p), s)));
        hc.createOrderedSet(BOARD, seed);
        System.out.println("seed: " + top(hc, 3));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Void> r1 = pool.submit(() -> {
                for (int i = 0; i < 5; i++) bump(hc, "alice", 10);
                return null;
            });
            Future<Void> r2 = pool.submit(() -> {
                for (int i = 0; i < 5; i++) bump(hc, "alice", 10);
                return null;
            });
            r1.get();
            r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        List<String> board = top(hc, 3);
        System.out.println("final top-3: " + board);
        assert board.get(0).equals("alice=200") : "expected alice=200, got " + board.get(0);
        long total = board.stream().mapToLong(s -> Long.parseLong(s.split("=")[1])).sum();
        assert total == 200 + 80 + 60 : "a bump was lost";
        System.out.println("INVARIANT OK: no score update lost, top-1 is alice with 200");
    }
}
