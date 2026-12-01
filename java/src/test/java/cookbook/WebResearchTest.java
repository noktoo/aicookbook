package cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.context.WebResearch;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/** The web research tools against the shared tool fixtures (offline snapshot backend). */
class WebResearchTest {

    static Stream<Arguments> toolCases() {
        return StreamSupport.stream(
                        new Recipe("context/web-research")
                                .readAsset("fixtures/tools.json")
                                .spliterator(),
                        false)
                .map(c -> Arguments.of(c.get("id").asText(), c));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toolCases")
    void toolCase(String id, JsonNode c) {
        if (c.get("tool").asText().equals("html_to_text")) {
            assertEquals(
                    c.get("expect").asText(),
                    WebResearch.htmlToText(c.at("/arguments/html").asText()),
                    id);
        } else {
            JsonNode result =
                    new WebResearch.Research(new WebResearch.OfflineWeb())
                            .execute(c.get("tool").asText(), c.get("arguments"))
                            .result();
            assertEquals(c.get("expect"), result, id);
        }
    }
}
