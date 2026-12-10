package com.hurricache.recipes.r15;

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
 * Concurrent task claiming from a shared queue: every task taken exactly once.
 * Tasks live in a QUEUE container. Workers claim with pop_head — an atomic
 * "return and remove the head". Producers append with push_tail. An empty queue
 * is a normal outcome, not an error.
 */
@Component
public class TaskClaiming implements Recipe {

    static final byte[] TASKS = Hc.b(System.getenv().getOrDefault("TASKS_KEY", "recipe:r15:tasks"));
    static final int TASK_COUNT = 6;

    @Override
    public String id() {
        return "task-claiming";
    }

    /** Pop tasks until the queue stays empty for `idleRounds` polls. */
    private static List<String> worker(Hc hc, String name, int idleRounds) {
        List<String> done = new ArrayList<>();
        int idle = 0;
        while (idle < idleRounds) {
            Variant task;
            try {
                task = hc.popHead(TASKS);
            } catch (HcError.NotFound e) {
                task = null;
            }
            if (task == null) {
                idle++;
                hc.sleep(0.05);
                continue;
            }
            idle = 0;
            done.add(Hc.str(task));
        }
        System.out.println(name + ": processed " + done.stream().sorted().toList());
        return done;
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(TASKS);
        List<Variant> initial = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            initial.add(Hc.v("task-" + i));
        }
        hc.createQueue(TASKS, initial);

        List<String> d1, d2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<String>> f1 = pool.submit(() -> worker(hc, "worker-1", 2));
            Future<List<String>> f2 = pool.submit(() -> worker(hc, "worker-2", 2));
            hc.sleep(0.05);
            // producer appends more tasks mid-run
            List<Variant> more = new ArrayList<>();
            for (int i = 4; i <= TASK_COUNT; i++) {
                more.add(Hc.v("task-" + i));
            }
            hc.pushTail(TASKS, more);
            d1 = f1.get();
            d2 = f2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }

        List<String> done = new ArrayList<>(d1);
        done.addAll(d2);
        System.out.println("total processed: " + done.stream().sorted().toList());
        List<String> expected = new ArrayList<>();
        for (int i = 1; i <= TASK_COUNT; i++) {
            expected.add("task-" + i);
        }
        assert done.stream().sorted().toList().equals(expected) : "tasks lost/duplicated: " + done;
        assert done.size() == done.stream().distinct().count() : "a task was processed twice";
        Variant left = hc.popHead(TASKS);
        assert left == null : "queue must be drained";
        System.out.println("INVARIANT OK: every task was claimed by exactly one worker; the queue is drained");
    }
}
