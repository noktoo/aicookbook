package cookbook;

import com.fasterxml.jackson.databind.JsonNode;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Usage, cost and tracing for every LLM call: OpenTelemetry GenAI spans plus a listener hook (e.g.
 * UsageMeter). Without an OpenTelemetry SDK registered the spans are no-ops; with one they follow
 * the GenAI semantic conventions: span "{operation} {model}", kind CLIENT, gen_ai.provider.name,
 * gen_ai.operation.name, gen_ai.request.model, gen_ai.usage.input_tokens / output_tokens.
 */
public final class Telemetry {
    private static final List<Consumer<LlmCall>> LISTENERS = new CopyOnWriteArrayList<>();

    private Telemetry() {}

    public record LlmCall(
            String provider,
            String model,
            String operation,
            String schemaName,
            Long inputTokens,
            Long outputTokens,
            double durationMs,
            String error) {}

    public static final class Usage {
        private Long inputTokens;
        private Long outputTokens;

        public void set(Long input, Long output) {
            this.inputTokens = input;
            this.outputTokens = output;
        }
    }

    public static void addListener(Consumer<LlmCall> listener) {
        LISTENERS.add(listener);
    }

    public static void removeListener(Consumer<LlmCall> listener) {
        LISTENERS.remove(listener);
    }

    private static Tracer tracer() {
        return GlobalOpenTelemetry.getTracer("polyglot-ai-cookbook");
    }

    /**
     * Times the call, records the usage the callback sets, emits a span and notifies listeners
     * (also on errors).
     */
    public static <T> T observe(
            String provider,
            String model,
            String operation,
            String schemaName,
            Function<Usage, T> call) {
        Span span =
                tracer().spanBuilder(operation + " " + model)
                        .setSpanKind(SpanKind.CLIENT)
                        .setAttribute("gen_ai.provider.name", provider)
                        .setAttribute("gen_ai.operation.name", operation)
                        .setAttribute("gen_ai.request.model", model)
                        .startSpan();
        Usage usage = new Usage();
        long start = System.nanoTime();
        String error = null;
        try (Scope ignored = span.makeCurrent()) {
            return call.apply(usage);
        } catch (RuntimeException e) {
            error = e instanceof LlmException llm ? llm.code() : e.getClass().getSimpleName();
            span.setAttribute("error.type", error);
            span.setStatus(StatusCode.ERROR);
            throw e;
        } finally {
            if (usage.inputTokens != null)
                span.setAttribute("gen_ai.usage.input_tokens", usage.inputTokens);
            if (usage.outputTokens != null)
                span.setAttribute("gen_ai.usage.output_tokens", usage.outputTokens);
            span.end();
            LlmCall record =
                    new LlmCall(
                            provider,
                            model,
                            operation,
                            schemaName,
                            usage.inputTokens,
                            usage.outputTokens,
                            (System.nanoTime() - start) / 1_000_000.0,
                            error);
            for (Consumer<LlmCall> listener : LISTENERS) listener.accept(record);
        }
    }

    public record ModelPrice(double inputPerMtok, double outputPerMtok) {}

    public record Pricing(String asOf, Map<String, ModelPrice> models) {}

    public record UsageRow(
            int calls, int errors, long inputTokens, long outputTokens, Double costUsd) {}

    public record UsageSummary(
            Map<String, UsageRow> byModel, int calls, Double costUsd, String pricesAsOf) {}

    public static Pricing loadPricing() {
        JsonNode node = Recipe.readJsonFile(Recipe.recipesDir().resolve("pricing.json"));
        Map<String, ModelPrice> models = new LinkedHashMap<>();
        node.path("models")
                .properties()
                .forEach(
                        e ->
                                models.put(
                                        e.getKey(),
                                        new ModelPrice(
                                                e.getValue().path("input_per_mtok").asDouble(),
                                                e.getValue().path("output_per_mtok").asDouble())));
        return new Pricing(node.path("as_of").asText(), models);
    }

    /**
     * USD for one call from the list prices; null if the model is not in the table or tokens are
     * unknown.
     */
    public static Double costUsd(LlmCall call, Pricing pricing) {
        ModelPrice price = pricing.models().get(call.provider() + "/" + call.model());
        if (price == null) price = pricing.models().get(call.provider() + "/*");
        if (price == null || call.inputTokens() == null) return null;
        long output = call.outputTokens() == null ? 0 : call.outputTokens();
        return (call.inputTokens() * price.inputPerMtok() + output * price.outputPerMtok())
                / 1_000_000;
    }

    /**
     * Collects calls while registered; summary() totals them per provider/model with an estimated
     * cost.
     */
    public static final class UsageMeter implements Consumer<LlmCall> {
        private final List<LlmCall> calls = new CopyOnWriteArrayList<>();

        @Override
        public void accept(LlmCall call) {
            calls.add(call);
        }

        public List<LlmCall> calls() {
            return List.copyOf(calls);
        }

        public UsageSummary summary() {
            return summary(loadPricing());
        }

        public UsageSummary summary(Pricing pricing) {
            Map<String, UsageRow> rows = new LinkedHashMap<>();
            for (LlmCall call : calls) {
                String key = call.provider() + "/" + call.model();
                UsageRow row = rows.getOrDefault(key, new UsageRow(0, 0, 0, 0, 0.0));
                Double cost = costUsd(call, pricing);
                rows.put(
                        key,
                        new UsageRow(
                                row.calls() + 1,
                                row.errors() + (call.error() == null ? 0 : 1),
                                row.inputTokens()
                                        + (call.inputTokens() == null ? 0 : call.inputTokens()),
                                row.outputTokens()
                                        + (call.outputTokens() == null ? 0 : call.outputTokens()),
                                cost == null || row.costUsd() == null
                                        ? null
                                        : row.costUsd() + cost));
            }
            List<UsageRow> values = new ArrayList<>(rows.values());
            Double total =
                    values.stream().anyMatch(r -> r.costUsd() == null)
                            ? null
                            : values.stream().mapToDouble(UsageRow::costUsd).sum();
            return new UsageSummary(rows, calls.size(), total, pricing.asOf());
        }
    }
}
