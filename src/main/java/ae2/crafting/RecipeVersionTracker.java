package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks real recipe-change generations across Forge recipe registrations and explicit reload hooks.
 * <p>
 * Standard deterministic patterns receive a positive monotonic generation ({@code >= 1L}). Foreign
 * {@link IAssemblerPattern} implementations, custom non-standard {@code IRecipe} subclasses whose
 * matching/remainder callbacks may inspect arbitrary external state, and patterns whose recipe binding
 * is no longer registered in {@link ForgeRegistries#RECIPES} conservatively receive
 * {@link PlanVersionToken#UNKNOWN_VERSION} ({@code -1L}) so callers never mistake a constant for proof
 * of validity.
 */
public final class RecipeVersionTracker {
    private static final AtomicLong GENERATION = new AtomicLong(1L);
    private static volatile int lastObservedRegistrySize = -1;

    private RecipeVersionTracker() {
    }

    /**
     * Advances the global recipe generation monotonically. Call whenever external recipe tables or
     * runtime reloaders mutate crafting recipes.
     */
    public static long bumpRecipeVersion() {
        return GENERATION.incrementAndGet();
    }

    /**
     * Returns the current positive recipe generation, automatically advancing if {@link ForgeRegistries#RECIPES}
     * changed size since the last observation.
     */
    public static long currentGeneration() {
        if (ForgeRegistries.RECIPES != null) {
            int size = ForgeRegistries.RECIPES.getKeys().size();
            int prev = lastObservedRegistrySize;
            if (prev < 0) {
                lastObservedRegistrySize = size;
            } else if (prev != size) {
                lastObservedRegistrySize = size;
                return GENERATION.incrementAndGet();
            }
        }
        return GENERATION.get();
    }

    /**
     * Resolves the recipe version for a single pattern.
     *
     * @return a positive generation ({@code >= 1L}) when the pattern's transition semantics are
     *         verifiably tied to the tracked recipe registry, or {@link PlanVersionToken#UNKNOWN_VERSION}
     *         ({@code -1L}) for foreign/dynamic/stale patterns that must be validated live.
     */
    public static long versionForPattern(@Nullable IPatternDetails pattern) {
        if (pattern == null) {
            return PlanVersionToken.UNKNOWN_VERSION;
        }
        if (!CraftingCalculation.isNativePatternDescriptor(pattern)) {
            return PlanVersionToken.UNKNOWN_VERSION;
        }
        var unwrapped = PseudoPatternDetails.unwrap(pattern);
        if (unwrapped instanceof AECraftingPattern nativeCrafting) {
            if (!nativeCrafting.hasStandardIngredientMatching() || !nativeCrafting.hasStandardRemainingItems()) {
                return PlanVersionToken.UNKNOWN_VERSION;
            }
            if (!nativeCrafting.isRecipeRegistrationCurrent()) {
                GENERATION.incrementAndGet();
                return PlanVersionToken.UNKNOWN_VERSION;
            }
            return currentGeneration();
        }
        if (unwrapped instanceof IAssemblerPattern) {
            return PlanVersionToken.UNKNOWN_VERSION;
        }
        return currentGeneration();
    }

    /**
     * Resolves the recipe version for an entire plan. If any active pattern in the plan has an
     * unknown or external dynamic recipe version, conservatively returns {@link PlanVersionToken#UNKNOWN_VERSION}.
     */
    public static long versionForPlan(@Nullable Object2LongMap<IPatternDetails> patternTimes) {
        long gen = currentGeneration();
        if (patternTimes == null || patternTimes.isEmpty()) {
            return gen;
        }
        for (var it = Object2LongMaps.fastIterator(patternTimes); it.hasNext(); ) {
            var entry = it.next();
            if (entry.getLongValue() <= 0L) {
                continue;
            }
            long patVersion = versionForPattern(entry.getKey());
            if (patVersion < 0L) {
                return PlanVersionToken.UNKNOWN_VERSION;
            }
            if (patVersion > gen) {
                gen = patVersion;
            }
        }
        return gen;
    }
}
