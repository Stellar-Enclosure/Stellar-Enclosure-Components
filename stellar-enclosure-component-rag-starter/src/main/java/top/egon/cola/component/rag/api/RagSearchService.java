package top.egon.cola.component.rag.api;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import top.egon.cola.component.rag.common.exception.RagValidationException;
import top.egon.cola.component.rag.fusion.ReciprocalRankFusion;

/**
 * Provider-neutral ranking over a single authorized search scope. The caller supplies comparable
 * scores within each embedding space and a stable, revision-specific identity. Backend access occurs
 * only through the supplied retrievers and reranker.
 */
public final class RagSearchService {
    private static final int K = 60;
    private static final double EXACT_BOOST = 0.0035;
    private RagSearchService() {}

    public record Candidate<T>(String key, T value, Double vectorScore, Double lexicalScore, boolean exactMatch) {
        public Candidate {
            if (key == null || key.isBlank() || value == null
                    || (vectorScore != null && !Double.isFinite(vectorScore))
                    || (lexicalScore != null && !Double.isFinite(lexicalScore))) {
                throw new RagValidationException("Invalid candidate identity, payload or score");
            }
        }

        private Candidate<T> combine(Candidate<T> other) {
            return new Candidate<>(key, value, maximum(vectorScore, other.vectorScore),
                    maximum(lexicalScore, other.lexicalScore), exactMatch || other.exactMatch);
        }

        private static Double maximum(Double a, Double b) {
            if (a == null) return b;
            return b == null ? a : Math.max(a,b);
        }
    }

    public record Query(String searchMode, int topK, double minScore, double vectorWeight,
                        double lexicalWeight, boolean rerankEnabled) {
        public Query {
            if (searchMode == null || !Set.of("VECTOR","KEYWORD","HYBRID").contains(searchMode)
                    || topK < 1 || topK > 1000 || !Double.isFinite(minScore) || minScore < 0 || minScore > 1
                    || !Double.isFinite(vectorWeight + lexicalWeight) || vectorWeight < 0 || lexicalWeight < 0
                    || vectorWeight + lexicalWeight <= 0) {
                throw new RagValidationException("Invalid retrieval mode, limit, threshold or weights");
            }
        }
    }

    public record RerankItem(int index, double score) {}
    public record Hit<T>(T value, Double vectorScore, Double lexicalScore, Double fusionScore,
                         Double rerankScore, double finalScore, String scoreType, List<String> matchedChannels) {
        public Hit { matchedChannels = List.copyOf(matchedChannels); }
    }
    public record Result<T>(List<Hit<T>> hits, boolean reranked, boolean degraded, String degradationReason) {
        public Result { hits = List.copyOf(hits); }
    }

    /** Callers bind the same immutable authorization scope to both retrieval channels. */
    @FunctionalInterface
    public interface Retriever<S,T> {
        List<Candidate<T>> retrieve(S authorizedScope, int limit);
    }

    public static <S,T> Result<T> retrieve(Query query, S authorizedScope, Retriever<S,T> vector,
                                            Retriever<S,T> lexical, Function<List<T>, List<RerankItem>> reranker,
                                            Function<T,String> embeddingSpace) {
        if (authorizedScope == null) throw new RagValidationException("Missing authorized scope");
        int limit = Math.max(40, query.topK() * 4);
        var candidates = new ArrayList<Candidate<T>>();
        if (!"KEYWORD".equals(query.searchMode())) {
            append(candidates, vector, authorizedScope, limit, true);
        }
        if (!"VECTOR".equals(query.searchMode())) {
            append(candidates, lexical, authorizedScope, limit, false);
        }
        return search(query, candidates, reranker, embeddingSpace);
    }

    private static <S,T> void append(List<Candidate<T>> candidates, Retriever<S,T> source,
                                      S scope, int limit, boolean dense) {
        if (source == null) throw new RagValidationException("Requested retrieval channel is missing");
        var rows = source.retrieve(scope, limit);
        if (rows == null) throw new RagValidationException("Retrieval channel returned no result object");
        for (var row : rows.subList(0, Math.min(limit, rows.size()))) {
            candidates.add(new Candidate<>(row.key(), row.value(), dense ? row.vectorScore() : null,
                    dense ? null : row.lexicalScore(), row.exactMatch()));
        }
    }

    public static <T> Result<T> search(Query query, List<Candidate<T>> candidates,
                                       Function<List<T>, List<RerankItem>> reranker) {
        return search(query, candidates, reranker, ignored -> "default");
    }

    /** Distances from different embedding models are incomparable. Rank each route independently. */
    public static <T> Result<T> search(Query query, List<Candidate<T>> candidates,
                                       Function<List<T>, List<RerankItem>> reranker,
                                       Function<T, String> embeddingSpace) {
        Map<String,Candidate<T>> distinct = new LinkedHashMap<>();
        for (Candidate<T> candidate : candidates) {
            distinct.merge(candidate.key(), candidate, Candidate::combine);
        }
        var vector = ordered(distinct, Candidate::vectorScore, !"KEYWORD".equals(query.searchMode()));
        var lexical = ordered(distinct, Candidate::lexicalScore, !"VECTOR".equals(query.searchMode()));
        var fused = ReciprocalRankFusion.fuse(vector, lexical, Candidate::key, K,
                query.vectorWeight(), query.lexicalWeight());
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Integer> localRanks = new LinkedHashMap<>();
        for (var row : vector) {
            String space = embeddingSpace.apply(row.value());
            if (space == null || space.isBlank()) throw new RagValidationException("Missing embedding space");
            localRanks.put(row.key(), counts.merge(space, 1, Integer::sum));
        }
        boolean multipleSpaces = counts.size() > 1;
        // RRF is a rank statistic. The denominator is the largest possible rank-one score,
        // independent of the number of rows returned by the caller.
        double maxScore = (query.vectorWeight() + query.lexicalWeight()) / (K + 1) + EXACT_BOOST;
        List<Hit<T>> sorted = new ArrayList<>(fused.size());
        for (var ranked : fused.stream().sorted(Comparator.comparing(ReciprocalRankFusion.Ranked::key)).toList()) {
            var c = ranked.value();
            var channels = new ArrayList<String>(3);
            if (ranked.vectorRank() != null) channels.add("VECTOR");
            if (ranked.lexicalRank() != null) channels.add("KEYWORD");
            if (c.exactMatch()) channels.add("EXACT");
            boolean hybrid = "HYBRID".equals(query.searchMode());
            double fusion = ranked.score();
            if (multipleSpaces && ranked.vectorRank() != null) {
                fusion = ReciprocalRankFusion.contribution(localRanks.get(c.key()), K, query.vectorWeight())
                        + (ranked.lexicalRank() == null ? 0 : ReciprocalRankFusion.contribution(
                                ranked.lexicalRank(), K, query.lexicalWeight()));
            }
            boolean spaceRank = multipleSpaces && "VECTOR".equals(query.searchMode());
            double score = switch (query.searchMode()) {
                case "VECTOR" -> spaceRank
                        ? (K + 1.0) / (K + localRanks.get(c.key())) : c.vectorScore() + (c.exactMatch() ? .1 : 0);
                case "KEYWORD" -> c.lexicalScore() + ReciprocalRankFusion.contribution(ranked.lexicalRank(), K, 1)
                        + (c.exactMatch() ? .1 : 0);
                default -> Math.min(1.0, (fusion + (c.exactMatch() ? EXACT_BOOST : 0)) / maxScore);
            };
            sorted.add(new Hit<>(c.value(), c.vectorScore(), c.lexicalScore(), hybrid ? fusion : null,
                    null, score, hybrid ? "NORMALIZED_RRF" : spaceRank ? "SPACE_RANK" : query.searchMode(), channels));
        }
        // Equal scores retain stable identity order across embedding spaces.
        sorted.sort(Comparator.comparingDouble(Hit<T>::finalScore).reversed());
        boolean rerank = query.rerankEnabled() && sorted.size() > 1;
        if (rerank && reranker != null) {
            int poolSize = Math.min(sorted.size(), Math.max(query.topK(), Math.min(25, query.topK() * 3)));
            var pool = sorted.subList(0, poolSize);
            var response = reranker.apply(pool.stream().map(Hit::value).toList());
            var checked = validateRanking(pool, response, Math.min(poolSize,query.topK()));
            if (!checked.isEmpty()) return result(query, checked, true, false);
        }
        return result(query, sorted, false, rerank);
    }

    private static <T> List<Candidate<T>> ordered(Map<String,Candidate<T>> candidates,
                                                   Function<Candidate<T>,Double> score, boolean enabled) {
        if (!enabled) return List.of();
        return candidates.values().stream().filter(c -> score.apply(c) != null)
                .sorted(Comparator.comparing(score).reversed().thenComparing(Candidate::key)).toList();
    }

    private static <T> List<Hit<T>> validateRanking(List<Hit<T>> pool, List<RerankItem> response, int required) {
        if (response == null || response.size() < required || response.size() > pool.size()) return List.of();
        Set<Integer> seen = new HashSet<>();
        List<Hit<T>> output = new ArrayList<>(response.size());
        for (var item : response) {
            if (item == null || item.index() < 0 || item.index() >= pool.size() || !seen.add(item.index())
                    || !Double.isFinite(item.score())) return List.of();
            Hit<T> base = pool.get(item.index());
            var channels = new ArrayList<>(base.matchedChannels());
            channels.add("RERANK");
            output.add(new Hit<>(base.value(), base.vectorScore(), base.lexicalScore(), base.fusionScore(),
                    item.score(), item.score(), "RERANK", channels));
        }
        output.sort(Comparator.comparingDouble(Hit<T>::finalScore).reversed());
        return output;
    }

    private static <T> Result<T> result(Query query, List<Hit<T>> hits, boolean reranked, boolean degraded) {
        return new Result<>(hits.stream().filter(h -> h.finalScore() >= query.minScore())
                .limit(query.topK()).toList(), reranked, degraded, degraded ? "RERANK_UNAVAILABLE" : null);
    }
}
