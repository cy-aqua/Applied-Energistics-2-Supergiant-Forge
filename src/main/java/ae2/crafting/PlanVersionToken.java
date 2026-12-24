package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/**
 * Immutable version token tying a crafting transition, search state, or allocation plan to the
 * network revision, pattern shape, stock fingerprint, and recipe version under which it was derived.
 */
public final class PlanVersionToken {
    public static final long UNKNOWN_VERSION = -1L;
    public static final PlanVersionToken EMPTY = new PlanVersionToken(0L, 0, 0L, 0L);

    private static final long GOLDEN_GAMMA = 0x9E3779B97F4A7C15L;
    private static final long MIX_MUL_1 = 0xBF58476D1CE4E5B9L;
    private static final long MIX_MUL_2 = 0x94D049BB133111EBL;

    private final long networkRevision;
    private final int patternHash;
    private final long stockHash;
    private final long recipeVersion;

    private PlanVersionToken(long networkRevision, int patternHash, long stockHash, long recipeVersion) {
        this.networkRevision = networkRevision;
        this.patternHash = patternHash;
        this.stockHash = stockHash;
        this.recipeVersion = recipeVersion;
    }

    public static PlanVersionToken of(long networkRevision, int patternHash, long stockHash, long recipeVersion) {
        if (networkRevision == 0L && patternHash == 0 && stockHash == 0L && recipeVersion == 0L) {
            return EMPTY;
        }
        return new PlanVersionToken(networkRevision, patternHash, stockHash, recipeVersion);
    }

    public static PlanVersionToken forPattern(IPatternDetails pattern, @Nullable KeyCounter stock,
                                              long networkRevision, long recipeVersion) {
        Objects.requireNonNull(pattern, "pattern");
        return of(networkRevision, hashPattern(pattern), hashStock(stock), recipeVersion);
    }

    public static PlanVersionToken forPlan(Object2LongMap<IPatternDetails> patternTimes, @Nullable KeyCounter stock,
                                           long networkRevision, long recipeVersion) {
        Objects.requireNonNull(patternTimes, "patternTimes");
        long xorAcc = 0L;
        long sumAcc = 0L;
        long count = 0L;
        for (var it = Object2LongMaps.fastIterator(patternTimes); it.hasNext(); ) {
            var entry = it.next();
            long times = entry.getLongValue();
            if (times <= 0L) {
                continue;
            }
            var pattern = entry.getKey();
            if (pattern == null) {
                continue;
            }
            long entryMix = mixPair(hashPattern(pattern), times);
            xorAcc ^= entryMix;
            sumAcc += entryMix;
            count++;
        }
        int combinedPatternHash = count == 0L ? 0 : fold64To32(finalizeCommutative(xorAcc, sumAcc, count));
        return of(networkRevision, combinedPatternHash, hashStock(stock), recipeVersion);
    }

    /**
     * Computes an order-independent 64-bit fingerprint over all positive entries in {@code stock}.
     * Zero or negative entries are ignored so absent keys and zero-count keys hash identically.
     */
    public static long hashStock(@Nullable KeyCounter stock) {
        if (stock == null || stock.isEmpty()) {
            return 0L;
        }
        long[] state = new long[3];
        stock.forEach((key, amount) -> {
            if (amount <= 0L) {
                return;
            }
            int keyHash = key == null ? 0 : key.hashCode();
            long entryMix = mixPair(keyHash, amount);
            state[0] ^= entryMix;
            state[1] += entryMix;
            state[2]++;
        });
        if (state[2] == 0L) {
            return 0L;
        }
        return finalizeCommutative(state[0], state[1], state[2]);
    }

    public long networkRevision() {
        return this.networkRevision;
    }

    public int patternHash() {
        return this.patternHash;
    }

    public long stockHash() {
        return this.stockHash;
    }

    public long recipeVersion() {
        return this.recipeVersion;
    }

    public boolean matches(@Nullable PlanVersionToken other) {
        return other != null
            && this.networkRevision == other.networkRevision
            && this.patternHash == other.patternHash
            && this.stockHash == other.stockHash
            && this.recipeVersion == other.recipeVersion;
    }

    public boolean isCompatibleStructure(@Nullable PlanVersionToken other) {
        return other != null
            && this.networkRevision == other.networkRevision
            && this.patternHash == other.patternHash
            && this.recipeVersion == other.recipeVersion;
    }

    /**
     * True when this token carries a positive tracked recipe generation rather than {@link #UNKNOWN_VERSION}
     * or unset zero.
     */
    public boolean hasVerifiableRecipeVersion() {
        return this.recipeVersion > 0L;
    }

    /**
     * True when both network revision and recipe generation are non-negative/positive verifiable values.
     */
    public boolean isFullyVerifiable() {
        return this.networkRevision >= 0L && this.recipeVersion > 0L;
    }

    /**
     * Conservative full validation against a live token: returns {@code false} whenever either side carries
     * an unknown/unverifiable version ({@code < 0} or unset recipe version {@code <= 0}) or any field differs.
     */
    public boolean isValidAgainst(@Nullable PlanVersionToken live) {
        return live != null && this.isFullyVerifiable() && live.isFullyVerifiable() && matches(live);
    }

    /**
     * Conservative structural validation (network revision, pattern shape, and recipe generation) ignoring stock hash.
     * Used during dispatch so normal consumption of a job's own inputs does not cause self-induced invalidation,
     * while external network/recipe mutations or unknown external recipes still trigger conservative fallback.
     */
    public boolean isStructureValidAgainst(@Nullable PlanVersionToken live) {
        return live != null && this.isFullyVerifiable() && live.isFullyVerifiable() && isCompatibleStructure(live);
    }

    @Override
    public boolean equals(Object obj) {
        return this == obj || (obj instanceof PlanVersionToken other && matches(other));
    }

    @Override
    public int hashCode() {
        int result = Long.hashCode(this.networkRevision);
        result = 31 * result + this.patternHash;
        result = 31 * result + Long.hashCode(this.stockHash);
        result = 31 * result + Long.hashCode(this.recipeVersion);
        return result;
    }

    @Override
    public String toString() {
        return "PlanVersionToken[networkRevision=" + this.networkRevision
            + ", patternHash=" + this.patternHash
            + ", stockHash=" + this.stockHash
            + ", recipeVersion=" + this.recipeVersion + ']';
    }

    private static int hashPattern(IPatternDetails pattern) {
        boolean pseudo = PseudoPatternDetails.isPseudo(pattern);
        boolean nativeDescriptor = CraftingCalculation.isNativePatternDescriptor(pattern);
        var unwrapped = PseudoPatternDetails.unwrap(pattern);
        var definition = CraftingCalculation.readPatternDescriptor(pattern, pattern::getDefinition);
        var inputs = CraftingCalculation.patternInputs(pattern);
        var outputs = CraftingCalculation.readPatternDescriptor(pattern, pattern::getOutputs);

        long h = 0x517CC1B727220A95L;
        h = mixStep(h, pseudo ? 1L : 0L);
        h = mixStep(h, nativeDescriptor ? 1L : 0L);
        h = mixStep(h, definition == null ? 0L : definition.hashCode());

        if (unwrapped instanceof IAssemblerPattern assembler) {
            boolean canSub = Boolean.TRUE.equals(
                CraftingCalculation.readPatternDescriptor(pattern, assembler::canSubstitute));
            boolean canSubFluids = Boolean.TRUE.equals(
                CraftingCalculation.readPatternDescriptor(pattern, assembler::canSubstituteFluids));
            h = mixStep(h, (canSub ? 2L : 0L) | (canSubFluids ? 1L : 0L) | 4L);
        }

        int inputCount = inputs == null ? 0 : inputs.length;
        h = mixStep(h, inputCount);
        for (int i = 0; i < inputCount; i++) {
            var input = inputs[i];
            if (input == null) {
                h = mixStep(h, -1L);
                continue;
            }
            h = mixStep(h, input.getMultiplier());
            var possible = input.possibleInputs();
            int possibleCount = possible == null ? 0 : possible.length;
            h = mixStep(h, possibleCount);
            for (int j = 0; j < possibleCount; j++) {
                h = mixGenericStack(h, possible[j]);
            }
        }

        if (outputs == null) {
            h = mixStep(h, -1L);
        } else {
            int outputCount = outputs.size();
            h = mixStep(h, outputCount);
            if (outputs instanceof RandomAccess) {
                for (int i = 0; i < outputCount; i++) {
                    h = mixGenericStack(h, outputs.get(i));
                }
            } else {
                for (var out : outputs) {
                    h = mixGenericStack(h, out);
                }
            }
        }

        return fold64To32(mix64(h));
    }

    private static long mixGenericStack(long acc, @Nullable GenericStack stack) {
        if (stack == null) {
            return mixStep(acc, -2L);
        }
        acc = mixStep(acc, stack.what().hashCode());
        return mixStep(acc, stack.amount());
    }

    private static long mixStep(long acc, long value) {
        return mix64(acc ^ (value + GOLDEN_GAMMA));
    }

    private static long mixPair(int left, long right) {
        long combined = (((long) left) << 32) ^ (left & 0xFFFFFFFFL);
        return mix64(combined ^ mix64(right + GOLDEN_GAMMA));
    }

    private static long finalizeCommutative(long xorAcc, long sumAcc, long count) {
        return mix64(xorAcc ^ (sumAcc * GOLDEN_GAMMA) ^ (count * MIX_MUL_1));
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * MIX_MUL_1;
        z = (z ^ (z >>> 27)) * MIX_MUL_2;
        return z ^ (z >>> 31);
    }

    private static int fold64To32(long value) {
        return (int) (value ^ (value >>> 32));
    }
}
