package cookbook;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic, offline embeddings: feature hashing of tokens. Not semantic; for tests and offline
 * demos. Each token is hashed with FNV-1a 32; index = h % dim, sign = -1 if bit 16 of h is set,
 * else +1. L2-normalised.
 */
public final class HashEmbedder implements LlmClient.Embedder {
    private final int dim;

    public HashEmbedder() {
        this(256);
    }

    public HashEmbedder(int dim) {
        this.dim = dim;
    }

    @Override
    public List<double[]> embed(List<String> texts) {
        List<double[]> vectors = new ArrayList<>();
        for (String text : texts) {
            double[] v = new double[dim];
            for (String token : TextTools.tokenize(text)) {
                long h = TextTools.fnv1a32(token);
                v[(int) (h % dim)] += ((h >> 16) & 1) == 1 ? -1.0 : 1.0;
            }
            double norm = 0;
            for (double x : v) norm += x * x;
            norm = Math.sqrt(norm);
            if (norm > 0) for (int i = 0; i < dim; i++) v[i] /= norm;
            vectors.add(v);
        }
        return vectors;
    }
}
