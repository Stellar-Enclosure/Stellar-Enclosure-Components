package top.egon.cola.component.rag.index;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import top.egon.cola.component.rag.common.exception.RagValidationException;

/** One call is confined to a single host-selected embedding route. No shared cache or implicit fallback. */
public final class RagEmbeddingBatch {
    private RagEmbeddingBatch() {}

    public static List<float[]> embed(String model, String space, int dimensions, List<String> texts,
                                      int batchSize, Function<List<String>,List<float[]>> embedder) {
        if (model == null || model.isBlank() || space == null || space.isBlank()
                || dimensions < 1 || batchSize < 1 || texts == null || embedder == null) {
            throw new RagValidationException("A bound model, space, dimensions and batch are required");
        }
        List<float[]> output = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size();) {
            int end = start + Math.min(batchSize, texts.size() - start);
            var batch = List.copyOf(texts.subList(start, end));
            List<float[]> vectors = embedder.apply(batch);
            if (vectors == null || vectors.size() != batch.size()) {
                throw new RagValidationException("Embedding count mismatch");
            }
            for (float[] vector : vectors) {
                if (vector == null || vector.length != dimensions) {
                    throw new RagValidationException("Embedding dimension mismatch");
                }
                boolean zero = true;
                for (float value : vector) {
                    if (!Float.isFinite(value)) {
                        throw new RagValidationException("Non-finite embedding component");
                    }
                    if (value != 0) zero = false;
                }
                if (zero) throw new RagValidationException("Empty embedding");
                output.add(vector.clone());
            }
            start = end;
        }
        return List.copyOf(output);
    }
}
