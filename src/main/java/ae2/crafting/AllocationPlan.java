package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AEKeyTypesInternal;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.common.util.Constants;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;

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

    public static final long UNKNOWN_VERSION = -1L;

    private static final int NBT_SCHEMA_VERSION = 1;
    private static final String NBT_VERSION = "v";
    private static final String NBT_VERSION_TOKEN = "versionToken";
    private static final String NBT_NET_REV = "netRev";
    private static final String NBT_PAT_HASH = "patHash";
    private static final String NBT_STOCK_HASH = "stockHash";
    private static final String NBT_REC_VER = "recVer";
    private static final String NBT_STEPS = "steps";
    private static final String NBT_TASK = "task";
    private static final String NBT_CRAFTS = "crafts";
    private static final String NBT_REGION_KIND = "regionKind";
    private static final String NBT_SLOTS = "slots";
    private static final String NBT_REQUIRED_STOCK = "requiredStock";
    private static final String NBT_BOOTSTRAP_SEEDS = "bootstrapSeeds";

    private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;
    private static final long MIX_MUL_1 = 0xBF58476D1CE4E5B9L;
    private static final long MIX_MUL_2 = 0x94D049BB133111EBL;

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

    public static AllocationPlan forPlan(@Nullable ICraftingPlan plan) {
        if (plan instanceof CraftingPlan concrete) {
            var allocation = concrete.allocationPlan();
            return allocation == null ? EMPTY : allocation;
        }
        if (plan instanceof BatchCraftingPlan batch) {
            var allocation = batch.allocationPlan();
            return allocation == null ? EMPTY : allocation;
        }
        return EMPTY;
    }

    public static AllocationPlan replacePattern(@Nullable AllocationPlan plan,
                                                IPatternDetails target,
                                                IPatternDetails replacement) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(replacement, "replacement");
        if (plan == null) {
            return EMPTY;
        }
        if (plan.isEmpty() || target.equals(replacement)) {
            return plan;
        }

        boolean changed = false;
        int stepCount = plan.steps.size();
        var updatedSteps = new ObjectArrayList<BoundStep>(stepCount);
        for (int i = 0; i < stepCount; i++) {
            var step = plan.steps.get(i);
            if (step.pattern().equals(target)) {
                updatedSteps.add(new BoundStep(
                    replacement,
                    step.crafts(),
                    step.slotInputs(),
                    step.consumed(),
                    step.produced(),
                    step.returned(),
                    step.regionKind()));
                changed = true;
            } else {
                updatedSteps.add(step);
            }
        }

        int regionCount = plan.regions.size();
        var updatedRegions = new ObjectArrayList<RegionSummary>(regionCount);
        for (int i = 0; i < regionCount; i++) {
            var region = plan.regions.get(i);
            var patterns = region.patterns();
            int patternCount = patterns.size();
            ObjectArrayList<IPatternDetails> replacedPatterns = null;
            for (int j = 0; j < patternCount; j++) {
                var pattern = patterns.get(j);
                if (pattern.equals(target)) {
                    if (replacedPatterns == null) {
                        replacedPatterns = new ObjectArrayList<>(patternCount);
                        for (int k = 0; k < j; k++) {
                            replacedPatterns.add(patterns.get(k));
                        }
                    }
                    replacedPatterns.add(replacement);
                } else if (replacedPatterns != null) {
                    replacedPatterns.add(pattern);
                }
            }
            if (replacedPatterns != null) {
                updatedRegions.add(new RegionSummary(
                    region.regionId(),
                    region.kind(),
                    replacedPatterns,
                    region.requiredStock(),
                    region.netDelta(),
                    region.safeBatchRepeats()));
                changed = true;
            } else {
                updatedRegions.add(region);
            }
        }

        if (!changed) {
            return plan;
        }
        return create(plan.versionToken, updatedSteps, updatedRegions, plan.totalRequiredStock, plan.bootstrapSeeds);
    }

    public static AllocationPlan combine(List<AllocationPlan> plans) {
        if (plans == null || plans.isEmpty()) {
            return EMPTY;
        }
        var nonEmpty = new ObjectArrayList<AllocationPlan>(plans.size());
        for (int i = 0, size = plans.size(); i < size; i++) {
            var plan = plans.get(i);
            if (!isEffectivelyEmpty(plan)) {
                nonEmpty.add(plan);
            }
        }
        if (nonEmpty.isEmpty()) {
            return EMPTY;
        }
        if (nonEmpty.size() == 1) {
            return nonEmpty.get(0);
        }

        var combinedSteps = new ObjectArrayList<BoundStep>();
        var combinedRegions = new ObjectArrayList<RegionSummary>();
        var combinedStock = KeyCounter.checked();
        var combinedSeeds = KeyCounter.checked();
        PlanVersionToken combinedToken = nonEmpty.get(0).versionToken;
        int nextRegionId = 0;

        for (int i = 0, count = nonEmpty.size(); i < count; i++) {
            var plan = nonEmpty.get(i);
            if (i > 0) {
                combinedToken = mergeVersionTokens(combinedToken, plan.versionToken);
            }
            var planSteps = plan.steps;
            for (int s = 0, stepSize = planSteps.size(); s < stepSize; s++) {
                combinedSteps.add(planSteps.get(s));
            }
            var planRegions = plan.regions;
            for (int r = 0, regionSize = planRegions.size(); r < regionSize; r++) {
                var region = planRegions.get(r);
                combinedRegions.add(new RegionSummary(
                    nextRegionId++,
                    region.kind(),
                    region.patterns(),
                    region.requiredStock(),
                    region.netDelta(),
                    region.safeBatchRepeats()));
            }
            addRequiredStockChecked(combinedStock, plan.totalRequiredStock);
            mergeBootstrapSeedsMax(combinedSeeds, plan.bootstrapSeeds);
        }

        return create(combinedToken, combinedSteps, combinedRegions, combinedStock, combinedSeeds);
    }

    public ExecutionTracker newExecutionTracker() {
        return new ExecutionTracker(this);
    }

    public NBTTagCompound writeToNBT(ToIntFunction<IPatternDetails> patternIndex) {
        Objects.requireNonNull(patternIndex, "patternIndex");
        var root = new NBTTagCompound();
        root.setInteger(NBT_VERSION, NBT_SCHEMA_VERSION);

        var tokenTag = new NBTTagCompound();
        tokenTag.setLong(NBT_NET_REV, this.versionToken.networkRevision());
        tokenTag.setInteger(NBT_PAT_HASH, this.versionToken.patternHash());
        tokenTag.setLong(NBT_STOCK_HASH, this.versionToken.stockHash());
        tokenTag.setLong(NBT_REC_VER, this.versionToken.recipeVersion());
        root.setTag(NBT_VERSION_TOKEN, tokenTag);

        var stepsList = new NBTTagList();
        for (int i = 0, size = this.steps.size(); i < size; i++) {
            var step = this.steps.get(i);
            if (step.crafts() <= 0L) {
                continue;
            }
            int taskIndex = patternIndex.applyAsInt(step.pattern());
            if (taskIndex < 0) {
                continue;
            }
            var stepTag = new NBTTagCompound();
            stepTag.setInteger(NBT_TASK, taskIndex);
            stepTag.setLong(NBT_CRAFTS, step.crafts());
            stepTag.setString(NBT_REGION_KIND, step.regionKind().name());

            var slotsList = new NBTTagList();
            var slotInputs = step.slotInputs();
            for (int s = 0, slotCount = slotInputs.size(); s < slotCount; s++) {
                var slotStacks = slotInputs.get(s);
                var slotTagList = new NBTTagList();
                for (int k = 0, stackCount = slotStacks.size(); k < stackCount; k++) {
                    slotTagList.appendTag(GenericStack.writeTag(slotStacks.get(k)));
                }
                slotsList.appendTag(slotTagList);
            }
            stepTag.setTag(NBT_SLOTS, slotsList);
            stepsList.appendTag(stepTag);
        }
        root.setTag(NBT_STEPS, stepsList);
        root.setTag(NBT_REQUIRED_STOCK, writeCounter(this.totalRequiredStock));
        root.setTag(NBT_BOOTSTRAP_SEEDS, writeCounter(this.bootstrapSeeds));
        return root;
    }

    public static AllocationPlan readFromNBT(@Nullable NBTTagCompound tag,
                                             List<IPatternDetails> savedPatterns,
                                             ToLongFunction<IPatternDetails> remainingTasks) {
        if (tag == null || tag.isEmpty() || savedPatterns == null || remainingTasks == null) {
            return EMPTY;
        }
        try {
            if (!tag.hasKey(NBT_VERSION, Constants.NBT.TAG_INT)
                || tag.getInteger(NBT_VERSION) != NBT_SCHEMA_VERSION) {
                return EMPTY;
            }

            PlanVersionToken token;
            if (!tag.hasKey(NBT_VERSION_TOKEN)) {
                token = PlanVersionToken.of(UNKNOWN_VERSION, 0, 0L, UNKNOWN_VERSION);
            } else {
                NBTBase rawToken = tag.getTag(NBT_VERSION_TOKEN);
                if (!(rawToken instanceof NBTTagCompound tokenTag)) {
                    return EMPTY;
                }
                long netRev;
                if (!tokenTag.hasKey(NBT_NET_REV)) {
                    netRev = UNKNOWN_VERSION;
                } else if (tokenTag.hasKey(NBT_NET_REV, Constants.NBT.TAG_LONG)) {
                    netRev = tokenTag.getLong(NBT_NET_REV);
                } else {
                    return EMPTY;
                }
                int patHash;
                if (!tokenTag.hasKey(NBT_PAT_HASH)) {
                    patHash = 0;
                } else if (tokenTag.hasKey(NBT_PAT_HASH, Constants.NBT.TAG_INT)) {
                    patHash = tokenTag.getInteger(NBT_PAT_HASH);
                } else {
                    return EMPTY;
                }
                long stockHash;
                if (!tokenTag.hasKey(NBT_STOCK_HASH)) {
                    stockHash = 0L;
                } else if (tokenTag.hasKey(NBT_STOCK_HASH, Constants.NBT.TAG_LONG)) {
                    stockHash = tokenTag.getLong(NBT_STOCK_HASH);
                } else {
                    return EMPTY;
                }
                long recVer;
                if (!tokenTag.hasKey(NBT_REC_VER)) {
                    recVer = UNKNOWN_VERSION;
                } else if (tokenTag.hasKey(NBT_REC_VER, Constants.NBT.TAG_LONG)) {
                    recVer = tokenTag.getLong(NBT_REC_VER);
                } else {
                    return EMPTY;
                }
                token = PlanVersionToken.of(netRev, patHash, stockHash, recVer);
            }

            NBTBase rawSteps = tag.getTag(NBT_STEPS);
            if (!(rawSteps instanceof NBTTagList stepsList)) {
                return EMPTY;
            }
            if (stepsList.tagCount() > 0 && stepsList.getTagType() != Constants.NBT.TAG_COMPOUND) {
                return EMPTY;
            }

            int patternCount = savedPatterns.size();
            int stepCount = stepsList.tagCount();
            var parsedSteps = new ObjectArrayList<BoundStep>(stepCount);
            var cumulativeCrafts = new Object2LongOpenHashMap<IPatternDetails>();

            for (int i = 0; i < stepCount; i++) {
                var stepTag = stepsList.getCompoundTagAt(i);
                if (!stepTag.hasKey(NBT_TASK, Constants.NBT.TAG_INT)
                    || !stepTag.hasKey(NBT_CRAFTS, Constants.NBT.TAG_LONG)
                    || !stepTag.hasKey(NBT_REGION_KIND, Constants.NBT.TAG_STRING)) {
                    return EMPTY;
                }
                int taskIndex = stepTag.getInteger(NBT_TASK);
                if (taskIndex < 0 || taskIndex >= patternCount) {
                    return EMPTY;
                }
                var pattern = savedPatterns.get(taskIndex);
                if (pattern == null) {
                    return EMPTY;
                }
                long crafts = stepTag.getLong(NBT_CRAFTS);
                if (crafts <= 0L) {
                    return EMPTY;
                }
                RegionKind regionKind = RegionKind.valueOf(stepTag.getString(NBT_REGION_KIND));

                NBTBase rawSlots = stepTag.getTag(NBT_SLOTS);
                if (!(rawSlots instanceof NBTTagList slotsList)) {
                    return EMPTY;
                }
                if (slotsList.tagCount() > 0 && slotsList.getTagType() != Constants.NBT.TAG_LIST) {
                    return EMPTY;
                }
                int slotCount = slotsList.tagCount();
                var slotInputs = new ObjectArrayList<List<GenericStack>>(slotCount);
                for (int s = 0; s < slotCount; s++) {
                    NBTBase rawSlot = slotsList.get(s);
                    if (!(rawSlot instanceof NBTTagList slotTagList)) {
                        return EMPTY;
                    }
                    if (slotTagList.tagCount() > 0 && slotTagList.getTagType() != Constants.NBT.TAG_COMPOUND) {
                        return EMPTY;
                    }
                    int stackCount = slotTagList.tagCount();
                    var slotStacks = new ObjectArrayList<GenericStack>(stackCount);
                    for (int k = 0; k < stackCount; k++) {
                        var stack = readValidStack(slotTagList.getCompoundTagAt(k));
                        if (stack == null) {
                            return EMPTY;
                        }
                        slotStacks.add(stack);
                    }
                    slotInputs.add(slotStacks);
                }

                long totalCrafts = Math.addExact(cumulativeCrafts.getLong(pattern), crafts);
                long allowedCrafts = remainingTasks.applyAsLong(pattern);
                if (allowedCrafts < 0L || totalCrafts > allowedCrafts) {
                    return EMPTY;
                }
                cumulativeCrafts.put(pattern, totalCrafts);

                parsedSteps.add(new BoundStep(
                    pattern,
                    crafts,
                    slotInputs,
                    KeyCounter.checked(),
                    KeyCounter.checked(),
                    KeyCounter.checked(),
                    regionKind));
            }

            var requiredStock = readCounter(tag, NBT_REQUIRED_STOCK);
            if (requiredStock == null) {
                return EMPTY;
            }
            var bootstrapSeeds = readCounter(tag, NBT_BOOTSTRAP_SEEDS);
            if (bootstrapSeeds == null) {
                return EMPTY;
            }

            return create(token, parsedSteps, List.of(), requiredStock, bootstrapSeeds);
        } catch (RuntimeException ignored) {
            return EMPTY;
        }
    }

    public static Builder builder(PlanVersionToken versionToken) {
        return new Builder(versionToken);
    }

    private static boolean isEffectivelyEmpty(@Nullable AllocationPlan plan) {
        return plan == null || (plan.steps.isEmpty() && plan.regions.isEmpty()
            && plan.totalRequiredStock.isEmpty() && plan.bootstrapSeeds.isEmpty());
    }

    private static AllocationPlan create(PlanVersionToken versionToken,
                                         List<BoundStep> steps,
                                         List<RegionSummary> regions,
                                         KeyCounter totalRequiredStock,
                                         KeyCounter bootstrapSeeds) {
        if (steps.isEmpty() && regions.isEmpty()
            && totalRequiredStock.isEmpty() && bootstrapSeeds.isEmpty()) {
            return EMPTY;
        }
        var stepList = List.copyOf(steps);
        var regionList = List.copyOf(regions);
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
            versionToken,
            stepList,
            regionList,
            copyCounter(totalRequiredStock),
            copyCounter(bootstrapSeeds),
            Collections.unmodifiableMap(frozenByPattern));
    }

    private static PlanVersionToken mergeVersionTokens(PlanVersionToken left, PlanVersionToken right) {
        long netRev = left.networkRevision() >= 0L
            && right.networkRevision() >= 0L
            && left.networkRevision() == right.networkRevision()
            ? left.networkRevision()
            : UNKNOWN_VERSION;
        long recVer = left.recipeVersion() >= 0L
            && right.recipeVersion() >= 0L
            && left.recipeVersion() == right.recipeVersion()
            ? left.recipeVersion()
            : UNKNOWN_VERSION;
        long mixedPattern = mix64((((long) left.patternHash()) << 32) ^ (right.patternHash() & 0xFFFFFFFFL) ^ GOLDEN_GAMMA);
        int patHash = (int) (mixedPattern ^ (mixedPattern >>> 32));
        long stockHash = mix64(left.stockHash() ^ mix64(right.stockHash() + GOLDEN_GAMMA));
        return PlanVersionToken.of(netRev, patHash, stockHash, recVer);
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * MIX_MUL_1;
        z = (z ^ (z >>> 27)) * MIX_MUL_2;
        return z ^ (z >>> 31);
    }

    private static void addRequiredStockChecked(KeyCounter target, KeyCounter addition) {
        if (addition.isEmpty()) {
            return;
        }
        addition.forEach((key, amount) -> {
            if (amount > 0L) {
                target.set(key, KeyAmounts.add(key, target.get(key), amount));
            }
        });
    }

    private static void mergeBootstrapSeedsMax(KeyCounter target, KeyCounter addition) {
        if (addition.isEmpty()) {
            return;
        }
        addition.forEach((key, amount) -> {
            if (amount > 0L) {
                long current = target.get(key);
                if (amount > current) {
                    target.set(key, amount);
                }
            }
        });
    }

    private static NBTTagList writeCounter(KeyCounter counter) {
        var list = new NBTTagList();
        counter.forEach((key, amount) -> {
            if (amount > 0L) {
                list.appendTag(GenericStack.writeTag(new GenericStack(key, amount)));
            }
        });
        return list;
    }

    private static @Nullable KeyCounter readCounter(NBTTagCompound root, String key) {
        var counter = KeyCounter.checked();
        if (!root.hasKey(key)) {
            return counter;
        }
        NBTBase raw = root.getTag(key);
        if (!(raw instanceof NBTTagList list)) {
            return null;
        }
        if (list.tagCount() > 0 && list.getTagType() != Constants.NBT.TAG_COMPOUND) {
            return null;
        }
        for (int i = 0, count = list.tagCount(); i < count; i++) {
            var stack = readValidStack(list.getCompoundTagAt(i));
            if (stack == null) {
                return null;
            }
            counter.set(stack.what(), KeyAmounts.add(stack.what(), counter.get(stack.what()), stack.amount()));
        }
        return counter;
    }

    private static @Nullable GenericStack readValidStack(NBTTagCompound tag) {
        if (tag.isEmpty()
            || !tag.hasKey(AEKey.TYPE_FIELD, Constants.NBT.TAG_STRING)
            || !tag.hasKey(GenericStack.AMOUNT_FIELD, Constants.NBT.TAG_ANY_NUMERIC)) {
            return null;
        }
        long amount = tag.getLong(GenericStack.AMOUNT_FIELD);
        if (amount <= 0L) {
            return null;
        }
        var keyType = AEKeyTypesInternal.get(new ResourceLocation(tag.getString(AEKey.TYPE_FIELD)));
        if (keyType == null) {
            return null;
        }
        var what = keyType.loadKeyFromTag(tag);
        if (what == null) {
            return null;
        }
        return new GenericStack(what, amount);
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
            return create(this.versionToken, this.steps, this.regions, this.totalRequiredStock, this.bootstrapSeeds);
        }
    }

    /**
     * Mutable execution-time cursor over remaining {@link BoundStep} batches per pattern.
     */
    public static final class ExecutionTracker {
        private static final class RemainingStep {
            private final BoundStep step;
            private long remainingCrafts;

            private RemainingStep(BoundStep step, long remainingCrafts) {
                this.step = step;
                this.remainingCrafts = remainingCrafts;
            }
        }

        private PlanVersionToken versionToken;
        private boolean initialized;
        private final ObjectArrayList<RemainingStep> orderedSteps = new ObjectArrayList<>();
        private final Object2ObjectOpenHashMap<IPatternDetails, ArrayDeque<RemainingStep>> queuesByPattern =
            new Object2ObjectOpenHashMap<>();
        private final KeyCounter totalRequiredStock = KeyCounter.checked();
        private final KeyCounter bootstrapSeeds = KeyCounter.checked();

        private ExecutionTracker(AllocationPlan source) {
            this.versionToken = source.versionToken;
            this.initialized = !isEffectivelyEmpty(source);
            if (!source.totalRequiredStock.isEmpty()) {
                this.totalRequiredStock.addAll(source.totalRequiredStock);
            }
            if (!source.bootstrapSeeds.isEmpty()) {
                this.bootstrapSeeds.addAll(source.bootstrapSeeds);
            }
            enqueueSteps(source.steps);
        }

        private void enqueueSteps(List<BoundStep> steps) {
            for (int i = 0, size = steps.size(); i < size; i++) {
                var step = steps.get(i);
                if (step.crafts() <= 0L) {
                    continue;
                }
                var node = new RemainingStep(step, step.crafts());
                this.orderedSteps.add(node);
                this.queuesByPattern.computeIfAbsent(step.pattern(), ignored -> new ArrayDeque<>(1)).addLast(node);
            }
        }

        public PlanVersionToken versionToken() {
            return this.versionToken;
        }

        public boolean isEmpty() {
            return this.queuesByPattern.isEmpty();
        }

        public @Nullable List<List<GenericStack>> currentSlotInputs(IPatternDetails pattern) {
            if (pattern == null) {
                return null;
            }
            var queue = this.queuesByPattern.get(pattern);
            if (queue == null || queue.isEmpty()) {
                return null;
            }
            var head = queue.peekFirst();
            if (head == null || head.remainingCrafts <= 0L) {
                return null;
            }
            var slotInputs = head.step.slotInputs();
            return slotInputs.isEmpty() ? null : slotInputs;
        }

        public long currentBatchRemaining(IPatternDetails pattern) {
            if (pattern == null) {
                return Long.MAX_VALUE;
            }
            var queue = this.queuesByPattern.get(pattern);
            if (queue == null || queue.isEmpty()) {
                return Long.MAX_VALUE;
            }
            var head = queue.peekFirst();
            return head == null || head.remainingCrafts <= 0L ? Long.MAX_VALUE : head.remainingCrafts;
        }

        public boolean hasHeterogeneousBindings(IPatternDetails pattern) {
            if (pattern == null) {
                return false;
            }
            var queue = this.queuesByPattern.get(pattern);
            if (queue == null || queue.size() < 2) {
                return false;
            }
            List<List<GenericStack>> first = null;
            for (var node : queue) {
                if (node.remainingCrafts <= 0L) {
                    continue;
                }
                var slotInputs = node.step.slotInputs();
                if (slotInputs.isEmpty()) {
                    continue;
                }
                if (first == null) {
                    first = slotInputs;
                } else if (!first.equals(slotInputs)) {
                    return true;
                }
            }
            return false;
        }

        public void advance(IPatternDetails pattern, long crafts) {
            if (pattern == null || crafts <= 0L) {
                return;
            }
            var queue = this.queuesByPattern.get(pattern);
            if (queue == null || queue.isEmpty()) {
                return;
            }
            long remainingToConsume = crafts;
            while (remainingToConsume > 0L && !queue.isEmpty()) {
                var head = queue.peekFirst();
                if (head.remainingCrafts <= remainingToConsume) {
                    remainingToConsume -= head.remainingCrafts;
                    head.remainingCrafts = 0L;
                    queue.removeFirst();
                } else {
                    head.remainingCrafts -= remainingToConsume;
                    remainingToConsume = 0L;
                }
            }
            if (queue.isEmpty()) {
                this.queuesByPattern.remove(pattern);
            }
        }

        public void append(@Nullable AllocationPlan other) {
            if (isEffectivelyEmpty(other)) {
                return;
            }
            if (!this.initialized) {
                this.versionToken = other.versionToken;
                this.initialized = true;
            } else {
                this.versionToken = mergeVersionTokens(this.versionToken, other.versionToken);
            }
            addRequiredStockChecked(this.totalRequiredStock, other.totalRequiredStock);
            mergeBootstrapSeedsMax(this.bootstrapSeeds, other.bootstrapSeeds);
            enqueueSteps(other.steps);
        }

        public void invalidatePattern(IPatternDetails pattern) {
            if (pattern == null) {
                return;
            }
            var removed = this.queuesByPattern.remove(pattern);
            if (removed != null) {
                for (var node : removed) {
                    node.remainingCrafts = 0L;
                }
            }
        }

        public void invalidateAll() {
            this.orderedSteps.clear();
            this.queuesByPattern.clear();
            this.totalRequiredStock.clear();
            this.bootstrapSeeds.clear();
            this.versionToken = PlanVersionToken.of(UNKNOWN_VERSION, 0, 0L, UNKNOWN_VERSION);
            this.initialized = true;
        }

        public AllocationPlan snapshotRemaining() {
            if (this.queuesByPattern.isEmpty()) {
                this.orderedSteps.clear();
                return EMPTY;
            }
            var remaining = new ObjectArrayList<BoundStep>(this.orderedSteps.size());
            int writeIndex = 0;
            for (int i = 0, size = this.orderedSteps.size(); i < size; i++) {
                var node = this.orderedSteps.get(i);
                if (node.remainingCrafts <= 0L) {
                    continue;
                }
                this.orderedSteps.set(writeIndex++, node);
                var step = node.step;
                if (node.remainingCrafts == step.crafts()) {
                    remaining.add(step);
                } else {
                    remaining.add(new BoundStep(
                        step.pattern(),
                        node.remainingCrafts,
                        step.slotInputs(),
                        step.consumed(),
                        step.produced(),
                        step.returned(),
                        step.regionKind()));
                }
            }
            if (writeIndex < this.orderedSteps.size()) {
                this.orderedSteps.size(writeIndex);
            }
            if (remaining.isEmpty()) {
                return EMPTY;
            }
            return create(this.versionToken, remaining, List.of(), this.totalRequiredStock, this.bootstrapSeeds);
        }
    }
}
