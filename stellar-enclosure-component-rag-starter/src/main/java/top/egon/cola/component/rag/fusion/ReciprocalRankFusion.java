package top.egon.cola.component.rag.fusion;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import top.egon.cola.component.rag.common.exception.RagValidationException;

/** Combines ordered, pre-authorized lists. Keys belong to the host (e.g. chunk revision or resource). */
public final class ReciprocalRankFusion {
    private ReciprocalRankFusion() {}

    public record Ranked<T>(String key, T value, Integer vectorRank, Integer lexicalRank, double score) {}

    public static double contribution(int rank, int k, double weight) {
        if (rank <= 0 || k <= 0 || !Double.isFinite(weight) || weight < 0) {
            throw new RagValidationException("Invalid rank, RRF constant or weight");
        }
        return weight / (k + (double) rank);
    }

    public static <T> List<Ranked<T>> fuse(List<T> vector, List<T> lexical, Function<T, String> key,
                                           int k, double vectorWeight, double lexicalWeight) {
        if (!Double.isFinite(vectorWeight + lexicalWeight) || vectorWeight + lexicalWeight <= 0
                || vectorWeight < 0 || lexicalWeight < 0 || k <= 0) {
            throw new RagValidationException("Invalid RRF parameters");
        }
        Map<String,T> values = new LinkedHashMap<>();
        var vectorRanks = ranks(vector, key, values);
        var lexicalRanks = ranks(lexical, key, values);
        List<Ranked<T>> fused = new ArrayList<>(values.size());
        values.forEach((id, value) -> {
            Integer vr = vectorRanks.get(id);
            Integer lr = lexicalRanks.get(id);
            double score = (vr == null ? 0 : contribution(vr, k, vectorWeight))
                    + (lr == null ? 0 : contribution(lr, k, lexicalWeight));
            fused.add(new Ranked<>(id, value, vr, lr, score));
        });
        fused.sort(Comparator.comparingDouble(Ranked<T>::score).reversed().thenComparing(Ranked::key));
        return List.copyOf(fused);
    }

    private static <T> Map<String,Integer> ranks(List<T> candidates, Function<T,String> key,
                                                  Map<String,T> values) {
        Map<String,Integer> result = new LinkedHashMap<>();
        int rank = 0;
        for (T candidate : candidates) {
            String id = key.apply(Objects.requireNonNull(candidate));
            if (id == null || id.isBlank()) {
                throw new RagValidationException("Candidate identity is required");
            }
            values.putIfAbsent(id, candidate);
            result.putIfAbsent(id, ++rank);
        }
        return result;
    }
}
