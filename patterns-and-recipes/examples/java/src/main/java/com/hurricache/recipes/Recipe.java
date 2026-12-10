package com.hurricache.recipes;

import com.hurricache.recipes.support.Hc;

/**
 * One runnable recipe from the patterns-and-recipes catalog.
 */
public interface Recipe {

    /** Catalog id (e.g. "payment-state-machine"). */
    String id();

    /** Runs the scenario against the given client facade and asserts invariants. */
    void run(Hc hc);
}
