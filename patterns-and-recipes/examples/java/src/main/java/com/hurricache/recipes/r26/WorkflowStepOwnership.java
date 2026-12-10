package com.hurricache.recipes.r26;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.hurricache.client.intf.Variant;
import com.hurricache.grpc.LockStatus;
import com.hurricache.recipes.Recipe;
import com.hurricache.recipes.support.Hc;
import org.springframework.stereotype.Component;

/**
 * Workflow step ownership: each step is owned by exactly one service at a time.
 * A workflow document moves through steps owned by different services. A step is
 * a short ownership burst: lock with the service's client_id → read-check-advance
 * → unlock (handover). While a step is owned, a competing service gets
 * CANT_LOCK and its operations are denied.
 */
@Component
public class WorkflowStepOwnership implements Recipe {

    static final byte[] DOC = Hc.b(System.getenv().getOrDefault("DOC_KEY", "recipe:r26:order:1"));
    static final int VALIDATE = 11;
    static final int CHARGE = 22;

    @Override
    public String id() {
        return "workflow-step-ownership";
    }

    /** One workflow step as an ownership burst. Returns "done" or "busy". */
    private static String doStep(Hc hc, int svc, long expect, double holdSeconds) {
        LockStatus status = hc.lock(DOC, 5, svc);
        if (status != LockStatus.OK) {
            return "busy"; // CANT_LOCK: another service owns the step right now
        }
        try {
            if (holdSeconds > 0) {
                hc.sleep(holdSeconds); // work on the step while owned
            }
            long current = hc.getLong(DOC);
            assert current == expect : "unexpected state " + current;
            hc.add(DOC, 1, svc); // advance the state
            return "done";
        } finally {
            hc.unlock(DOC, svc); // handover
        }
    }

    @Override
    public void run(Hc hc) {
        hc.removeQuietly(DOC);
        hc.create(DOC, Variant.ofLong(0));

        // svc-validate starts step 0→1; svc-charge races in mid-step and is refused
        String r1, r2;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> f1 = pool.submit(() -> doStep(hc, VALIDATE, 0, 0.25));
            hc.sleep(0.05);
            Future<String> f2 = pool.submit(() -> doStep(hc, CHARGE, 1, 0));
            r1 = f1.get();
            r2 = f2.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
        } finally {
            pool.shutdown();
        }
        System.out.println("validate step -> " + r1 + ", concurrent charge step -> " + r2);
        assert "done".equals(r1) && "busy".equals(r2)
                : "step owner must not be disturbed, got (" + r1 + ", " + r2 + ")";

        // after the handover the next service takes its step
        String r3 = doStep(hc, CHARGE, 1, 0);
        System.out.println("charge step after handover -> " + r3);

        long finalState = hc.getLong(DOC);
        System.out.println("final state: " + finalState);
        assert "done".equals(r3) && finalState == 2 : "steps must apply in order 0→1→2, got " + finalState;
        System.out.println("INVARIANT OK: steps ran in order, each owned by exactly one service at a time");
    }
}
