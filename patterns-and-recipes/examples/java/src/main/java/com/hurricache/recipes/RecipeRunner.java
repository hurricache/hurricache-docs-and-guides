package com.hurricache.recipes;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.hurricache.client.intf.HurriCacheClientInterface;
import com.hurricache.recipes.support.Hc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/**
 * Runs recipes by id from the command line (or all of them, sequentially).
 */
@Component
public class RecipeRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(RecipeRunner.class);

    private final HurriCacheClientInterface client;
    private final Map<String, Recipe> recipes;

    public RecipeRunner(HurriCacheClientInterface client, List<Recipe> recipes) {
        this.client = client;
        this.recipes = recipes.stream().collect(Collectors.toMap(Recipe::id, Function.identity()));
    }

    @Override
    public void run(String... args) {
        List<String> ids = args.length == 0 ? List.of("all") : Arrays.asList(args);
        Hc hc = new Hc(client);
        for (String id : ids) {
            if ("all".equals(id)) {
                recipes.entrySet().stream().sorted(Map.Entry.comparingByKey())
                        .forEach(entry -> runOne(hc, entry.getKey(), entry.getValue()));
                return;
            }
            Recipe recipe = recipes.get(id);
            if (recipe == null) {
                throw new IllegalArgumentException("unknown recipe: " + id
                        + " (available: " + recipes.keySet() + ")");
            }
            runOne(hc, id, recipe);
        }
    }

    private void runOne(Hc hc, String id, Recipe recipe) {
        log.warn("=== {} ===", id);
        recipe.run(hc);
    }
}
