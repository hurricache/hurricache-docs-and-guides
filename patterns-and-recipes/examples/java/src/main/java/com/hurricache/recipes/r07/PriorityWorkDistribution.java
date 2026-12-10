package com.hurricache.recipes.r07;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.OrderedVariant;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import org.springframework.stereotype.Component;

/**
 * Priority-based work distribution: one id may live in several priority queues.
 * An OrderedSet holds work items with weight = priority (lower = more urgent).
 * The composite key (weight, name) lets the same task name exist at several
 * priorities at once — they are distinct entries. Workers pop the most urgent
 * range atomically via get_and_delete_element_in_range_ordered_set.
 */
@Component
public class PriorityWorkDistribution implements Recipe {

    static final byte[] QUEUE = Hc.b(System.getenv().getOrDefault("QUEUE_KEY", "recipe:r7:queue"));
    static final long MAX_URGENT_ORDER = Long.MAX_VALUE;

    record WorkItem(String task, long priority) {
    }

    static final List<WorkItem> SEED = List.of(
            new WorkItem("job-A", 10), new WorkItem("job-B", 50), new WorkItem("job-A", 50),
            new WorkItem("job-A", 90), new WorkItem("job-C", 90));

    @Override
    public String id() {
        return "priority-work-distribution";
    }

    private static void enqueue(Hc hc, String task, long priority) {
        hc.addElementWithWeight(QUEUE, List.of(OrderedVariant.of(Hc.v(task), priority)));
    }

    private static List<WorkItem> worker(Hc hc, String name) {
        List<WorkItem> got = new ArrayList<>();
        while (true) {
            List<OrderedVariant> batch = hc.getAndDeleteOrderedSet(QUEUE, 0, MAX_URGENT_ORDER);
            if (batch.isEmpty()) {
                break;
            }
            for (OrderedVariant item : batch) {
                got.add(new WorkItem(Hc.str(item.variant().bytesValue()), item.getOrder()));
            }
        }
        System.out.println(name + ": took " + got);
        return got;
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(QUEUE);
        // first entry creates the ordered set (add_element_* requires an existing container)
        WorkItem firstItem = SEED.get(0);
        hc.createOrderedSet(QUEUE, List.of(OrderedVariant.of(Hc.v(firstItem.task()), firstItem.priority())));
        for (WorkItem item : SEED.subList(1, SEED.size())) {
            enqueue(hc, item.task(), item.priority());
        }
        System.out.println("seed: " + SEED);

        List<WorkItem> w1, w2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<WorkItem>> r1 = pool.submit(() -> worker(hc, "worker-1"));
            Future<List<WorkItem>> r2 = pool.submit(() -> worker(hc, "worker-2"));
            w1 = r1.get();
            w2 = r2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        List<WorkItem> taken = new ArrayList<>(w1);
        taken.addAll(w2);
        assert taken.size() == SEED.size() : "entries lost: " + taken;
        assert taken.size() == taken.stream().distinct().count() : "an entry was claimed twice";
        assert taken.contains(new WorkItem("job-A", 10)) && taken.contains(new WorkItem("job-A", 90))
                : "same id must be able to live at several priorities";
        WorkItem firstPopped = !w1.isEmpty() ? w1.get(0) : w2.get(0);
        assert new WorkItem("job-A", 10).equals(firstPopped)
                : "highest priority entry should be popped first, got " + firstPopped;
        System.out.println("INVARIANT OK: priorities respected, every entry claimed exactly once");
    }
}
