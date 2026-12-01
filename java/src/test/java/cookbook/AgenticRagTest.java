package cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.knowledge.AgenticRag;
import cookbook.workflows.Registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/** The agentic-rag tools against the shared tool fixtures, plus the reminder flow. */
class AgenticRagTest {
    private static final Recipe RECIPE = new Recipe("knowledge/agentic-rag");

    static Stream<Arguments> toolCases() {
        return StreamSupport.stream(RECIPE.readAsset("fixtures/tools.json").spliterator(), false)
                .map(c -> Arguments.of(c.get("id").asText(), c));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toolCases")
    void toolCase(String id, JsonNode c) {
        JsonNode result = AgenticRag.tools().execute(c.get("tool").asText(), c.get("arguments"));
        assertEquals(c.get("expect"), result, id);
    }

    @Test
    void proseAnswerTriggersTheReminder() {
        Recipe.FixtureCase fixture =
                RECIPE.cases().stream()
                        .filter(c -> c.id().equals("prose-answer-gets-one-reminder"))
                        .findFirst()
                        .orElseThrow();
        MockLlmClient llm = new MockLlmClient(fixture.mock());
        Registry.WORKFLOWS.get("kb-agentic-rag").run(llm, fixture.input());
        List<Chat.Message> third = llm.chatCalls().get(2);
        Chat.Message last = third.get(third.size() - 1);
        assertEquals("user", last.role());
        assertEquals(RECIPE.prompt("reminder"), last.content());
    }
}
