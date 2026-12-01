package cookbook.mcp;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.Recipe;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Tool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MCP support server: two read-only tools over local data. Spec: recipes/mcp/support-server
 *
 * <p>Run over stdio: {@code java -cp <classpath> cookbook.mcp.SupportServer}. Logs must go to
 * stderr, because stdout carries the protocol.
 */
public final class SupportServer {
    private static final Recipe RECIPE = new Recipe("mcp/support-server");
    private static final Pattern WORD = Pattern.compile("[a-z0-9]+");

    private SupportServer() {}

    record Config(String name, String version, int maxFaqResults, int minTokenLength) {}

    private static Config config() {
        return RECIPE.config(Config.class);
    }

    private static Set<String> tokens(String text) {
        Set<String> tokens = new HashSet<>();
        Matcher matcher = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            if (matcher.group().length() >= config().minTokenLength()) tokens.add(matcher.group());
        }
        return tokens;
    }

    public static JsonNode getOrderStatus(String orderId) {
        for (JsonNode order : RECIPE.readAsset("data/orders.json")) {
            if (order.path("order_id").asText().equals(orderId)) return order;
        }
        return Recipe.JSON.valueToTree(Map.of("error", "order not found: " + orderId));
    }

    public static JsonNode searchFaq(String query) {
        record Scored(JsonNode entry, int index, long score) {}
        Set<String> queryTokens = tokens(query);
        List<Scored> scored = new ArrayList<>();
        int index = 0;
        for (JsonNode entry : RECIPE.readAsset("data/faq.json")) {
            Set<String> entryTokens =
                    tokens(entry.path("question").asText() + " " + entry.path("answer").asText());
            scored.add(
                    new Scored(
                            entry,
                            index++,
                            queryTokens.stream().filter(entryTokens::contains).count()));
        }
        List<JsonNode> results =
                scored.stream()
                        .filter(s -> s.score() > 0)
                        .sorted(
                                Comparator.comparingLong(Scored::score)
                                        .reversed()
                                        .thenComparingInt(Scored::index))
                        .limit(config().maxFaqResults())
                        .map(Scored::entry)
                        .toList();
        return Recipe.JSON.valueToTree(Map.of("results", results));
    }

    // Results are one text block with JSON, so every client parses them the same way
    private static CallToolResult json(JsonNode value) {
        return CallToolResult.builder().addTextContent(value.toString()).isError(false).build();
    }

    private static Map<String, Object> stringParameter(String name) {
        return Map.of(
                "type",
                "object",
                "properties",
                Map.of(name, Map.of("type", "string")),
                "required",
                List.of(name));
    }

    public static List<SyncToolSpecification> tools() {
        return List.of(
                SyncToolSpecification.builder()
                        .tool(
                                Tool.builder("get_order_status", stringParameter("order_id"))
                                        .description(
                                                "Look up the current status of an order by its ID"
                                                        + " (format like A-1001).")
                                        .build())
                        .callHandler(
                                (exchange, request) ->
                                        json(
                                                getOrderStatus(
                                                        String.valueOf(
                                                                request.arguments()
                                                                        .get("order_id")))))
                        .build(),
                SyncToolSpecification.builder()
                        .tool(
                                Tool.builder("search_faq", stringParameter("query"))
                                        .description(
                                                "Search the shop FAQ (returns, shipping, payment,"
                                                        + " refunds, warranty).")
                                        .build())
                        .callHandler(
                                (exchange, request) ->
                                        json(
                                                searchFaq(
                                                        String.valueOf(
                                                                request.arguments().get("query")))))
                        .build());
    }

    public static void main(String[] args) {
        McpSyncServer server =
                McpServer.sync(new StdioServerTransportProvider(McpJsonDefaults.getMapper()))
                        .serverInfo(config().name(), config().version())
                        .capabilities(ServerCapabilities.builder().tools(false).build())
                        .tools(tools())
                        .build();
        System.err.println("support-server running on stdio");
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
    }
}
