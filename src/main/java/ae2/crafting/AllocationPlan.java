package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable concrete allocation and execution plan shared across planning, replay verification, and CPU dispatch.
 * Records per-pattern concrete slot bindings, region-level prefix required stock, net deltas, bootstrap seeds,
 * and the {@link PlanVersionToken} under which the plan was proven.
 */
public final class AllocationPlan {
    public enum RegionKind {
        FIXED_ACYCLIC,
        SUBSTITUTION_SHARED,
        CYCLIC_SCC,
        DYNAMIC_SIMULATED
    }

    public record BoundStep(IPatternDetails pattern,
                            long crafts,
                            List<List<GenericStack>> slotInputs,
                            KeyCounter consumed,
                            KeyCounter produced,
                            KeyCounter returned,
                            RegionKind regionKind) {
        public BoundStep {
            Objects.requireNonNull(pattern, "pattern");
            Objects.requireNonNull(slotInputs, "slotInputs");
            Objects.requireNonNull(consumed, "consumed");
            Objects.requireNonNull(produced, "produced");
            Objects.requireNonNull(returned, "returned");
            Objects.requireNonNull(regionKind, "regionKind");
            slotInputs = copySlotInputs(slotInputs);
            consumed = copyCounter(consumed);
            produced = copyCounter(produced);
            returned = copyCounter(returned);
        }
    }

    public record RegionSummary(int regionId,
                                RegionKind kind,
                                List<IPatternDetails> patterns,
                                KeyCounter requiredStock,
                                AEKey2LongMap netDelta,
                                long safeBatchRepeats) {
        public RegionSummary {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(patterns, "patterns");
            Objects.requireNonNull(requiredStock, "requiredStock");
            Objects.requireNonNull(netDelta, "netDelta");
            patterns = List.copyOf(patterns);
            requiredStock = copyCounter(requiredStock);
            var deltaCopy = new AEKey2LongMap.CheckedOpenHashMap();
            netDelta.forEachEntry(deltaCopy::put);
            netDelta = deltaCopy;
        }
    }

    public static final AllocationPlan EMPTY = new AllocationPlan(
        PlanVersionToken.EMPTY,
        List.of(),
        List.of(),
        KeyCounter.checked(),
        KeyCounter.checked(),
        Map.of());

    private final PlanVersionToken versionToken;
    private final List<BoundStep> steps;
    private final List<RegionSummary> regions;
    private final KeyCounter totalRequiredStock;
    private final KeyCounter bootstrapSeeds;
    private final Map<IPatternDetails, List<BoundStep>> stepsByPattern;

    private AllocationPlan(PlanVersionToken versionToken,
                           List<BoundStep> steps,
                           List<RegionSummary> regions,
                           KeyCounter totalRequiredStock,
                           KeyCounter bootstrapSeeds,
                           Map<IPatternDetails, List<BoundStep>> stepsByPattern) {
        this.versionToken = Objects.requireNonNull(versionToken, "versionToken");
        this.steps = steps;
        this.regions = regions;
        this.totalRequiredStock = totalRequiredStock;
        this.bootstrapSeeds = bootstrapSeeds;
        this.stepsByPattern = stepsByPattern;
    }

    public boolean isEmpty() {
        return this.steps.isEmpty() && this.regions.isEmpty();
    }

    public PlanVersionToken versionToken() {
        return this.versionToken;
    }

    public List<BoundStep> steps() {
        return this.steps;
    }

    public List<RegionSummary> regions() {
        return this.regions;
    }

    public KeyCounter totalRequiredStock() {
        return copyCounter(this.totalRequiredStock);
    }

    public KeyCounter bootstrapSeeds() {
        return copyCounter(this.bootstrapSeeds);
    }

    public List<BoundStep> bindingsFor(IPatternDetails pattern) {
        var found = this.stepsByPattern.get(pattern);
        return found == null ? List.of() : found;
    }

    /**
     * Returns the unambiguous concrete per-slot input binding for the pattern when all bound steps with explicit
     * slot assignments agree on the same slot inputs, or {@code null} when no unique binding applies.
     */
    public @Nullable List<List<GenericStack>> preferredSlotInputs(IPatternDetails pattern) {
        var found = this.stepsByPattern.get(pattern);
        if (found == null || found.isEmpty()) {
            return null;
        }
        List<List<GenericStack>> candidate = null;
        for (int i = 0, size = found.size(); i < size; i++) {
            var slotInputs = found.get(i).slotInputs();
            if (slotInputs.isEmpty()) {
                continue;
            }
            if (candidate == null) {
                candidate = slotInputs;
            } else if (!candidate.equals(slotInputs)) {
                return null;
            }
        }
        return candidate;
    }

    public boolean isCompatibleWith(@Nullable PlanVersionToken current) {
        return current != null && this.versionToken.matches(current);
    }

    public static Builder builder(PlanVersionToken versionToken) {
        return new Builder(versionToken);
    }

    private static List<List<GenericStack>> copySlotInputs(List<List<GenericStack>> slotInputs) {
        if (slotInputs.isEmpty()) {
            return List.of();
        }
        var copy = new ObjectArrayList<List<GenericStack>>(slotInputs.size());
        for (int i = 0, size = slotInputs.size(); i < size; i++) {
            copy.add(List.copyOf(slotInputs.get(i)));
        }
        return Collections.unmodifiableList(copy);
    }

    private static KeyCounter copyCounter(KeyCounter source) {
        var copy = KeyCounter.checked();
        if (!source.isEmpty()) {
            copy.addAll(source);
        }
        return copy;
    }

    public static final class Builder {
        private final PlanVersionToken versionToken;
        private final ObjectArrayList<BoundStep> steps = new ObjectArrayList<>();
        private final ObjectArrayList<RegionSummary> regions = new ObjectArrayList<>();
        private final KeyCounter totalRequiredStock = KeyCounter.checked();
        private final KeyCounter bootstrapSeeds = KeyCounter.checked();

        private Builder(PlanVersionToken versionToken) {
            this.versionToken = Objects.requireNonNull(versionToken, "versionToken");
        }

        public Builder addStep(BoundStep step) {
            this.steps.add(Objects.requireNonNull(step, "step"));
            return this;
        }

        public Builder addRegion(RegionSummary region) {
            this.regions.add(Objects.requireNonNull(region, "region"));
            return this;
        }

        public Builder addRequiredStock(AEKey key, long amount) {
            if (amount > 0) {
                long current = this.totalRequiredStock.get(key);
                if (amount > current) {
                    this.totalRequiredStock.set(key, amount);
                }
            }
            return this;
        }

        public Builder addBootstrapSeed(AEKey key, long amount) {
            if (amount > 0) {
                long current = this.bootstrapSeeds.get(key);
                if (amount > current) {
                    this.bootstrapSeeds.set(key, amount);
                }
            }
            return this;
        }

        public AllocationPlan build() {
            if (this.steps.isEmpty() && this.regions.isEmpty()
                && this.totalRequiredStock.isEmpty() && this.bootstrapSeeds.isEmpty()) {
                return EMPTY;
            }
            var stepList = List.copyOf(this.steps);
            var regionList = List.copyOf(this.regions);
            var byPattern = new Object2ObjectOpenHashMap<IPatternDetails, ObjectArrayList<BoundStep>>();
            for (int i = 0, size = stepList.size(); i < size; i++) {
                var step = stepList.get(i);
                byPattern.computeIfAbsent(step.pattern(), ignored -> new ObjectArrayList<>(1)).add(step);
            }
            var frozenByPattern = new Object2ObjectOpenHashMap<IPatternDetails, List<BoundStep>>(byPattern.size());
            for (var it = byPattern.object2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                var entry = it.next();
                frozenByPattern.put(entry.getKey(), List.copyOf(entry.getValue()));
            }
            return new AllocationPlan(
                this.versionToken,
                stepList,
                regionList,
                copyCounter(this.totalRequiredStock),
                copyCounter(this.bootstrapSeeds),
                Collections.unmodifiableMap(frozenByPattern));
        }
    }
}
