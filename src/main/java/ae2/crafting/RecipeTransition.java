package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/**
 * Unified, immutable state-transition descriptor for a single {@link IPatternDetails}.
 * Classifies whether a pattern may be safely batched analytically ({@link Batchability#FIXED_BATCHABLE}),
 * requires step-by-step simulation ({@link Batchability#DYNAMIC_SIMULATE}), or comes from a foreign
 * {@link IAssemblerPattern} that must always stay conservative ({@link Batchability#UNKNOWN_CONSERVATIVE}).
 */
public final class RecipeTransition {
    public enum Batchability {
        FIXED_BATCHABLE,
        DYNAMIC_SIMULATE,
        UNKNOWN_CONSERVATIVE
    }

    public record SlotSpec(int slotIndex,
                           List<GenericStack> declaredCandidates,
                           long multiplier,
                           boolean allowsSubstitution,
                           boolean fluidSubstitution) {
        public SlotSpec {
            Objects.requireNonNull(declaredCandidates, "declaredCandidates");
            declaredCandidates = List.copyOf(declaredCandidates);
        }
    }

    private final IPatternDetails pattern;
    private final List<SlotSpec> slots;
    private final KeyCounter defaultConsumed;
    private final KeyCounter defaultOutputs;
    private final KeyCounter defaultRemainders;
    private final AEKey2LongMap netDelta;
    private final Batchability batchability;
    private final String batchabilityReason;
    private final PlanVersionToken versionToken;

    private RecipeTransition(IPatternDetails pattern,
                             List<SlotSpec> slots,
                             KeyCounter defaultConsumed,
                             KeyCounter defaultOutputs,
                             KeyCounter defaultRemainders,
                             AEKey2LongMap netDelta,
                             Batchability batchability,
                             String batchabilityReason,
                             PlanVersionToken versionToken) {
        this.pattern = pattern;
        this.slots = slots;
        this.defaultConsumed = defaultConsumed;
        this.defaultOutputs = defaultOutputs;
        this.defaultRemainders = defaultRemainders;
        this.netDelta = netDelta;
        this.batchability = batchability;
        this.batchabilityReason = batchabilityReason;
        this.versionToken = versionToken;
    }

    public static RecipeTransition describe(IPatternDetails pattern,
                                            @Nullable KeyCounter defaultAssemblerRemainders,
                                            boolean fixedAssemblerResult,
                                            long networkRevision) {
        return describe(pattern, defaultAssemblerRemainders, fixedAssemblerResult,
            networkRevision, RecipeVersionTracker.versionForPattern(pattern));
    }

    public static RecipeTransition describe(IPatternDetails pattern,
                                            @Nullable KeyCounter defaultAssemblerRemainders,
                                            boolean fixedAssemblerResult,
                                            long networkRevision,
                                            long recipeVersion) {
        Objects.requireNonNull(pattern, "pattern");

        boolean pseudo = PseudoPatternDetails.isPseudo(pattern);
        boolean nativeDescriptor = CraftingCalculation.isNativePatternDescriptor(pattern);
        var unwrapped = PseudoPatternDetails.unwrap(pattern);
        boolean isAssembler = unwrapped instanceof IAssemblerPattern;
        boolean canSubstitute = false;
        boolean canSubstituteFluids = false;
        boolean hasFluidSubstitutedInput = false;

        if (isAssembler) {
            var assembler = (IAssemblerPattern) unwrapped;
            canSubstitute = Boolean.TRUE.equals(
                CraftingCalculation.readPatternDescriptor(pattern, assembler::canSubstitute));
            canSubstituteFluids = Boolean.TRUE.equals(
                CraftingCalculation.readPatternDescriptor(pattern, assembler::canSubstituteFluids));
            if (nativeDescriptor && canSubstituteFluids && unwrapped instanceof AECraftingPattern nativeCrafting) {
                hasFluidSubstitutedInput = nativeCrafting.hasFluidSubstitutedInput();
            }
        }

        var rawInputs = CraftingCalculation.patternInputs(pattern);
        var rawOutputs = CraftingCalculation.readPatternDescriptor(pattern, pattern::getOutputs);

        var slotSpecs = new ObjectArrayList<SlotSpec>(rawInputs == null ? 0 : rawInputs.length);
        var consumed = KeyCounter.checked();
        var outputs = KeyCounter.checked();
        var remainders = KeyCounter.checked();
        var delta = new AEKey2LongMap.CheckedOpenHashMap();

        boolean hasExplicitAssemblerRemainders = isAssembler
            && defaultAssemblerRemainders != null
            && hasPositiveEntry(defaultAssemblerRemainders);

        boolean multiOrInvalidCandidate = false;
        boolean hasSlotRemainder = false;
        boolean invalidOutput = false;

        int inputCount = rawInputs == null ? 0 : rawInputs.length;
        for (int i = 0; i < inputCount; i++) {
            var input = rawInputs[i];
            if (input == null) {
                multiOrInvalidCandidate = true;
                slotSpecs.add(new SlotSpec(i, List.of(), 0L, canSubstitute, false));
                continue;
            }
            var possible = input.possibleInputs();
            long multiplier = input.getMultiplier();
            int possibleCount = possible == null ? 0 : possible.length;
            var declared = new ObjectArrayList<GenericStack>(possibleCount);
            boolean slotHasFluidCandidate = false;
            boolean hasNullCandidate = false;

            for (int j = 0; j < possibleCount; j++) {
                var candidate = possible[j];
                if (candidate == null) {
                    hasNullCandidate = true;
                    continue;
                }
                declared.add(candidate);
                if (candidate.what() instanceof AEFluidKey) {
                    slotHasFluidCandidate = true;
                }
            }

            boolean slotAllowsSubstitution = canSubstitute || declared.size() > 1;
            boolean slotFluidSubstitution = canSubstituteFluids && (slotHasFluidCandidate || !nativeDescriptor);
            slotSpecs.add(new SlotSpec(i, declared, multiplier, slotAllowsSubstitution, slotFluidSubstitution));

            if (possibleCount != 1 || hasNullCandidate || multiplier <= 0L
                || possible[0] == null || possible[0].amount() <= 0L) {
                multiOrInvalidCandidate = true;
            }

            if (possibleCount > 0 && possible[0] != null && possible[0].amount() > 0L && multiplier > 0L) {
                var primary = possible[0];
                long amount = KeyAmounts.multiply(primary.what(), primary.amount(), multiplier);
                consumed.add(primary.what(), amount);
                delta.addTo(primary.what(), -amount);

                if (!hasExplicitAssemblerRemainders) {
                    var remainingKey = input.getRemainingKey(primary.what());
                    if (remainingKey != null) {
                        hasSlotRemainder = true;
                        remainders.add(remainingKey, multiplier);
                        delta.addTo(remainingKey, multiplier);
                    }
                }
            }
        }

        if (defaultAssemblerRemainders != null && !defaultAssemblerRemainders.isEmpty()) {
            defaultAssemblerRemainders.forEach((key, amount) -> {
                if (amount > 0L) {
                    remainders.add(key, amount);
                    delta.addTo(key, amount);
                }
            });
        }

        if (rawOutputs == null || rawOutputs.isEmpty()) {
            invalidOutput = true;
        } else if (rawOutputs instanceof RandomAccess) {
            for (int i = 0, size = rawOutputs.size(); i < size; i++) {
                var out = rawOutputs.get(i);
                if (out == null || out.amount() <= 0L) {
                    invalidOutput = true;
                    continue;
                }
                outputs.add(out.what(), out.amount());
                delta.addTo(out.what(), out.amount());
            }
        } else {
            for (var out : rawOutputs) {
                if (out == null || out.amount() <= 0L) {
                    invalidOutput = true;
                    continue;
                }
                outputs.add(out.what(), out.amount());
                delta.addTo(out.what(), out.amount());
            }
        }

        removeZeroEntries(delta);

        boolean hasRemainders = hasSlotRemainder || hasPositiveEntry(remainders);

        final Batchability batchability;
        final String reason;
        if (pseudo) {
            batchability = Batchability.DYNAMIC_SIMULATE;
            reason = "pseudo-pattern";
        } else if (!nativeDescriptor) {
            batchability = Batchability.UNKNOWN_CONSERVATIVE;
            reason = "foreign-assembler-conservative";
        } else if (isAssembler && canSubstitute) {
            batchability = Batchability.DYNAMIC_SIMULATE;
            reason = "substitutable-assembler";
        } else if (isAssembler && canSubstituteFluids && hasFluidSubstitutedInput) {
            batchability = Batchability.DYNAMIC_SIMULATE;
            reason = "fluid-substitutable-assembler";
        } else if (isAssembler && !fixedAssemblerResult) {
            batchability = Batchability.DYNAMIC_SIMULATE;
            reason = "unverified-assembler-result";
        } else if (multiOrInvalidCandidate) {
            batchability = Batchability.DYNAMIC_SIMULATE;
            reason = "multi-or-invalid-candidate";
        } else if (hasRemainders) {
            batchability = Batchability.DYNAMIC_SIMULATE;
            reason = "has-remainders";
        } else if (invalidOutput) {
            batchability = Batchability.DYNAMIC_SIMULATE;
            reason = "invalid-output";
        } else {
            batchability = Batchability.FIXED_BATCHABLE;
            reason = isAssembler ? "fixed-native-assembler" : "fixed-processing";
        }

        long effectiveRecipeVersion = recipeVersion == 0L
            ? RecipeVersionTracker.versionForPattern(pattern)
            : recipeVersion;
        var token = PlanVersionToken.forPattern(pattern, null, networkRevision, effectiveRecipeVersion);

        return new RecipeTransition(
            pattern,
            List.copyOf(slotSpecs),
            consumed,
            outputs,
            remainders,
            new AEKey2LongMap.UnmodifiableMap(delta),
            batchability,
            reason,
            token);
    }

    public IPatternDetails pattern() {
        return this.pattern;
    }

    public List<SlotSpec> slots() {
        return this.slots;
    }

    public KeyCounter defaultConsumed() {
        return copyCounter(this.defaultConsumed);
    }

    public KeyCounter defaultOutputs() {
        return copyCounter(this.defaultOutputs);
    }

    public KeyCounter defaultRemainders() {
        return copyCounter(this.defaultRemainders);
    }

    public AEKey2LongMap netDelta() {
        return this.netDelta;
    }

    public Batchability batchability() {
        return this.batchability;
    }

    public String batchabilityReason() {
        return this.batchabilityReason;
    }

    public boolean canBatch() {
        return this.batchability == Batchability.FIXED_BATCHABLE;
    }

    public boolean isUnknownConservative() {
        return this.batchability == Batchability.UNKNOWN_CONSERVATIVE;
    }

    public PlanVersionToken versionToken() {
        return this.versionToken;
    }

    private static boolean hasPositiveEntry(KeyCounter counter) {
        if (counter.isEmpty()) {
            return false;
        }
        return counter.anyMatch((key, amount) -> amount > 0L);
    }

    private static void removeZeroEntries(AEKey2LongMap map) {
        for (var it = Object2LongMaps.fastIterator(map); it.hasNext(); ) {
            if (it.next().getLongValue() == 0L) {
                it.remove();
            }
        }
    }

    private static KeyCounter copyCounter(KeyCounter source) {
        var copy = KeyCounter.checked();
        if (!source.isEmpty()) {
            copy.addAll(source);
        }
        return copy;
    }
}
