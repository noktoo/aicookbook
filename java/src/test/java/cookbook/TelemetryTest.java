package cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Usage capture, cost estimation and the listener hook. */
class TelemetryTest {

    @Test
    void recordsUsageForAProviderCall() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/",
                exchange -> {
                    byte[] body =
                            ("{\"model\":\"qwen3:8b\",\"message\":{\"role\":\"assistant\",\"content\":\"{\\\"ok\\\":"
                                 + " true}\"},"
                                 + "\"done\":true,\"prompt_eval_count\":120,\"eval_count\":30}")
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        Telemetry.UsageMeter meter = new Telemetry.UsageMeter();
        Telemetry.addListener(meter);
        try {
            new OllamaLlmClient("qwen3:8b", "http://127.0.0.1:" + server.getAddress().getPort())
                    .completeJson(
                            "s",
                            "u",
                            "telemetry-probe",
                            Recipe.JSON.readTree("{\"type\":\"object\"}"));
        } finally {
            Telemetry.removeListener(meter);
            server.stop(0);
        }
        List<Telemetry.LlmCall> calls =
                meter.calls().stream()
                        .filter(c -> "telemetry-probe".equals(c.schemaName()))
                        .toList();
        assertEquals(1, calls.size());
        Telemetry.LlmCall call = calls.get(0);
        assertEquals(
                List.of("ollama", "qwen3:8b", "chat"),
                List.of(call.provider(), call.model(), call.operation()));
        assertEquals(
                List.of(120L, 30L),
                java.util.Arrays.asList(call.inputTokens(), call.outputTokens()));
        assertNull(call.error());
    }

    @Test
    void pricesKnownModelsWildcardsAndUnknownOnes() {
        Telemetry.Pricing pricing = Telemetry.loadPricing();
        assertEquals(
                (1200 * 2.0 + 1200 * 10.0) / 1_000_000,
                Telemetry.costUsd(
                        new Telemetry.LlmCall(
                                "anthropic",
                                "claude-sonnet-5-5",
                                "chat",
                                null,
                                1200L,
                                1200L,
                                0,
                                null),
                        pricing),
                1e-12);
        assertEquals(
                0.0,
                Telemetry.costUsd(
                        new Telemetry.LlmCall(
                                "ollama", "anything", "chat", null, 5000L, 5000L, 0, null),
                        pricing));
        assertNull(
                Telemetry.costUsd(
                        new Telemetry.LlmCall(
                                "openai", "some-future-model", "chat", null, 10L, 10L, 0, null),
                        pricing));
        assertNull(
                Telemetry.costUsd(
                        new Telemetry.LlmCall(
                                "openai", "gpt-5.4-mini", "chat", null, null, null, 0, null),
                        pricing));
    }
}
