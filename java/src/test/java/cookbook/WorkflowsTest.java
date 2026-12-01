package cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.workflows.Registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Runs every shared fixture case against the Java implementation with the mock client. */
class WorkflowsTest {

    static Stream<Arguments> cases() {
        return Registry.WORKFLOWS.keySet().stream()
                .sorted()
                .flatMap(
                        id ->
                                new Recipe(Registry.recipePath(id))
                                        .cases().stream().map(c -> Arguments.of(id, c.id(), c)));
    }

    @ParameterizedTest(name = "{0}/{1}")
    @MethodSource("cases")
    void fixtureCase(String recipeId, String caseId, Recipe.FixtureCase fixture) {
        JsonNode result =
                Registry.WORKFLOWS
                        .get(recipeId)
                        .run(new MockLlmClient(fixture.mock()), fixture.input());
        assertSubset(fixture.expect(), result, "$");
    }

    @Test
    void workerSeesPreviousSections() {
        Recipe.FixtureCase fixture = new Recipe("workflows/04-orchestrator-workers").cases().get(0);
        MockLlmClient llm = new MockLlmClient(fixture.mock());
        Registry.WORKFLOWS.get("04-orchestrator-workers").run(llm, fixture.input());
        List<MockLlmClient.Call> workers =
                llm.calls().stream().filter(c -> c.schemaName().equals("section_content")).toList();
        assertTrue(workers.get(0).user().contains("This is the first section."));
        assertTrue(workers.get(1).user().contains("=== Introduction ==="));
    }

    @Test
    void generatorSeesPreviousFeedback() {
        Recipe.FixtureCase fixture = new Recipe("workflows/05-evaluator-optimizer").cases().get(0);
        MockLlmClient llm = new MockLlmClient(fixture.mock());
        Registry.WORKFLOWS.get("05-evaluator-optimizer").run(llm, fixture.input());
        List<MockLlmClient.Call> generators =
                llm.calls().stream().filter(c -> c.schemaName().equals("draft")).toList();
        assertTrue(generators.get(0).user().contains("None yet."));
        assertTrue(
                generators
                        .get(1)
                        .user()
                        .contains(
                                fixture.mock().get("evaluation").get(0).get("feedback").asText()));
    }

    @Test
    void toolsLoopReturnsToolResultsToTheModel() {
        Recipe.FixtureCase fixture = new Recipe("building-blocks/03-tools").cases().get(0);
        MockLlmClient llm = new MockLlmClient(fixture.mock());
        Registry.WORKFLOWS.get("bb-03-tools").run(llm, fixture.input());
        List<Chat.Message> second = llm.chatCalls().get(1);
        assertEquals(
                List.of("user", "assistant", "tool"),
                second.stream().map(Chat.Message::role).toList());
        assertEquals("call_1", second.get(2).toolCallId());
        assertTrue(second.get(2).content().contains("shipped"));
    }

    @Test
    void renderFailsOnMissingVariable() {
        assertThrows(
                IllegalArgumentException.class, () -> Recipe.render("Hello {{name}}", Map.of()));
    }

    @Test
    void todayTextIsLocaleIndependent() {
        assertEquals("Monday, November 30, 2026", Recipe.todayText(LocalDate.of(2026, 11, 30)));
    }

    static void assertSubset(JsonNode expected, JsonNode actual, String path) {
        if (expected == null || expected.isNull()) {
            assertTrue(actual == null || actual.isNull(), path + ": expected null, got " + actual);
        } else if (expected.isObject()) {
            assertTrue(
                    actual != null && actual.isObject(), path + ": expected object, got " + actual);
            expected.properties()
                    .forEach(
                            e -> {
                                assertTrue(
                                        actual.has(e.getKey()),
                                        path + "." + e.getKey() + ": missing");
                                assertSubset(
                                        e.getValue(),
                                        actual.get(e.getKey()),
                                        path + "." + e.getKey());
                            });
        } else if (expected.isArray()) {
            assertTrue(
                    actual != null && actual.isArray() && actual.size() == expected.size(),
                    path + ": expected " + expected + ", got " + actual);
            for (int i = 0; i < expected.size(); i++)
                assertSubset(expected.get(i), actual.get(i), path + "[" + i + "]");
        } else if (expected.isNumber()) {
            assertTrue(
                    actual != null
                            && actual.isNumber()
                            && expected.doubleValue() == actual.doubleValue(),
                    path + ": expected " + expected + ", got " + actual);
        } else {
            assertEquals(expected, actual, path);
        }
    }
}
