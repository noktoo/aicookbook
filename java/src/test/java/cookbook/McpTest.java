package cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.mcp.Agent;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * The support server, tested through a real MCP client connection over stdio (server as a
 * subprocess).
 */
class McpTest {

    @Test
    @SuppressWarnings("unchecked")
    void supportServerMatchesFixtures() throws Exception {
        McpSyncClient client = Agent.connect();
        try {
            for (JsonNode c : new Recipe("mcp/support-server").readAsset("fixtures/cases.json")) {
                if (c.has("list_tools")) {
                    List<McpSchema.Tool> tools = client.listTools().tools();
                    assertEquals(
                            Recipe.JSON.convertValue(c.get("list_tools"), List.class),
                            tools.stream().map(McpSchema.Tool::name).sorted().toList(),
                            c.get("id").asText());
                    tools.forEach(
                            t ->
                                    assertTrue(
                                            !((List<?>) t.inputSchema().get("required")).isEmpty(),
                                            t.name()));
                } else {
                    McpSchema.CallToolResult result =
                            client.callTool(
                                    new McpSchema.CallToolRequest(
                                            c.at("/call/tool").asText(),
                                            Recipe.JSON.convertValue(
                                                    c.at("/call/arguments"), Map.class)));
                    String text = ((McpSchema.TextContent) result.content().get(0)).text();
                    assertEquals(c.get("expect"), Recipe.JSON.readTree(text), c.get("id").asText());
                }
            }
        } finally {
            client.closeGracefully();
        }
    }

    @Test
    void strictSchemaNormalisesSdkOutput() throws Exception {
        JsonNode schema =
                Recipe.JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\",\"title\":\"x\"}}}");
        assertEquals(
                Recipe.JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"order_id\":{\"type\":\"string\"}},\"required\":[\"order_id\"],\"additionalProperties\":false}"),
                Agent.strictSchema(schema));
    }
}
