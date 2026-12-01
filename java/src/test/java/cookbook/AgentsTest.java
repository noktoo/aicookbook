package cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cookbook.workflows.Registry;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * Agent runtime details the fixtures do not show directly: context isolation and the shared tool
 * budget.
 */
class AgentsTest {

    @Test
    void subagentSeesOnlyItsTask() {
        Recipe recipe = new Recipe("agents/multi-agent");
        Recipe.FixtureCase fixture =
                recipe.cases().stream()
                        .filter(c -> c.id().equals("research-refund-draft-review"))
                        .findFirst()
                        .orElseThrow();
        MockLlmClient llm = new MockLlmClient(fixture.mock());
        Registry.WORKFLOWS.get("agent-multi-agent").run(llm, fixture.input());
        String task = fixture.mock().at("/chat/0/tool_calls/0/arguments/task").asText();
        List<Chat.Message> researcher = llm.chatCalls().get(1);
        assertEquals(1, researcher.size());
        assertEquals(task, researcher.get(0).content());
        Chat.Message back = llm.chatCalls().get(4).get(llm.chatCalls().get(4).size() - 1);
        assertEquals("tool", back.role());
        assertFalse(back.content().contains("check_payment_gateway"));
    }

    @Test
    void enforcesTheToolBudget() {
        Recipe.FixtureCase fixture =
                new Recipe("agents/harness")
                        .cases().stream()
                                .filter(c -> c.id().equals("invented-refund-id-is-rejected"))
                                .findFirst()
                                .orElseThrow();
        ObjectNode flood = Recipe.JSON.createObjectNode();
        flood.putNull("text");
        ArrayNode calls = flood.putArray("tool_calls");
        for (int i = 0; i < 25; i++) {
            ObjectNode call = calls.addObject().put("id", "c" + i).put("name", "list_files");
            call.putObject("arguments").putNull("pattern");
        }
        ObjectNode mock = Recipe.JSON.createObjectNode();
        ArrayNode chat = mock.putArray("chat");
        chat.add(flood);
        JsonNode original = fixture.mock().get("chat");
        chat.add(original.get(original.size() - 1));
        JsonNode result =
                Registry.WORKFLOWS
                        .get("agent-harness")
                        .run(new MockLlmClient(mock), fixture.input());
        for (int i = 0; i < 25; i++)
            assertEquals(
                    i < 20 ? "executed" : "blocked",
                    result.at("/tool_calls/" + i + "/decision").asText());
        assertEquals(
                "tool call budget of 20 exhausted; finish now",
                result.at("/tool_calls/20/result/error").asText());
        assertEquals("finished", result.get("status").asText());
    }
}
