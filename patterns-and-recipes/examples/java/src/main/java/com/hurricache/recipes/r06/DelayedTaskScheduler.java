package com.hurricache.recipes.r06;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.OrderedVariant;
import com.hurricache.client.intf.Variant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import org.springframework.stereotype.Component;

/**
 * Delayed task scheduler: tasks execute at a given time, claimed exactly once.
 * An OrderedSet holds tasks with weight = execute_at (epoch ms). Workers atomically
 * pop due tasks with get_and_delete_element_in_range_ordered_set([0..now]).
 */
@Component
public class DelayedTaskScheduler implements Recipe {

    static final byte[] TASKS = Hc.b(System.getenv().getOrDefault("TASKS_KEY", "recipe:r6:tasks"));
    static final long MAX_ORDER = Long.MAX_VALUE;

    @Override
    public String id() {
        return "delayed-task-scheduler";
    }

    private static long nowMs() {
        return System.currentTimeMillis();
    }

    private static void schedule(Hc hc, String task, long delayMs) {
        hc.addElementWithWeight(TASKS, List.of(OrderedVariant.of(Hc.v(task), nowMs() + delayMs)));
    }

    private static List<String> worker(Hc hc, String name, int rounds) {
        List<String> done = new ArrayList<>();
        for (int round = 0; round < rounds; round++) {
            List<OrderedVariant> due = hc.getAndDeleteOrderedSet(TASKS, 0, nowMs());
            for (OrderedVariant item : due) {
                done.add(Hc.str(item.variant().bytesValue()));
            }
            if (due.isEmpty()) {
                break;
            }
        }
        System.out.println(name + ": executed " + done.stream().sorted().toList());
        return done;
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(TASKS);
        // first one creates the ordered set (add_element_* requires an existing container)
        hc.createOrderedSet(TASKS, List.of(OrderedVariant.of(Hc.v("task-1"), nowMs())));
        for (int i = 2; i <= 5; i++) {
            schedule(hc, "task-" + i, i <= 2 ? 0 : 300);
        }

        List<String> first = worker(hc, "worker-early", 1);
        assert first.stream().sorted().toList().equals(List.of("task-1", "task-2"))
                : "early pass got " + first;

        hc.sleep(0.35);

        List<String> d1, d2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<String>> r1 = pool.submit(() -> worker(hc, "worker-1", 5));
            Future<List<String>> r2 = pool.submit(() -> worker(hc, "worker-2", 5));
            d1 = r1.get();
            d2 = r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        List<String> total = new ArrayList<>(first);
        total.addAll(d1);
        total.addAll(d2);
        List<String> expected = List.of("task-1", "task-2", "task-3", "task-4", "task-5");
        assert total.stream().sorted().toList().equals(expected)
                : "tasks lost/duplicated: " + total;
        assert total.size() == total.stream().distinct().count() : "a task was executed twice";
        assert hc.getAndDeleteOrderedSet(TASKS, 0, nowMs() + 10_000).isEmpty();
        System.out.println("INVARIANT OK: every due task was executed exactly once, by exactly one worker");
    }
}
