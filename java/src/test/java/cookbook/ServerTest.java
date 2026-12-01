package cookbook;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.function.Function;

/** The HTTP server against the shared contract: listing, runs, errors and Server-Sent Events. */
class ServerTest {
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static HttpResponse<String> call(String url, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url));
        if (body != null) request.POST(HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String start(HttpServer server) {
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/recipes";
    }

    private static HttpServer server(Function<String, LlmClient> factory) throws Exception {
        return Server.create("127.0.0.1", 0, factory);
    }

    @Test
    void listsRecipesRunsOneAndMapsErrors() throws Exception {
        Recipe.FixtureCase c = new Recipe("workflows/03-parallelization").cases().get(0);
        HttpServer server = server(id -> new MockLlmClient(c.mock().deepCopy()));
        try {
            String url = start(server);
            JsonNode recipes = Recipe.JSON.readTree(call(url, null).body());
            assertEquals("01-prompt-chaining", recipes.get(0).path("id").asText());
            HttpResponse<String> run =
                    call(
                            url + "/03-parallelization/run",
                            Recipe.JSON.writeValueAsString(c.input()));
            assertEquals(200, run.statusCode());
            assertTrue(Recipe.JSON.readTree(run.body()).path("valid").asBoolean());
            assertEquals(400, call(url + "/03-parallelization/run", "{").statusCode());
            assertEquals(404, call(url + "/99-nope/run", "{}").statusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamsDeltasThenDone() throws Exception {
        JsonNode mock = Recipe.JSON.readTree("{\"stream\": [[\"Hel\", \"lo\"]]}");
        HttpServer server = server(id -> new MockLlmClient(mock.deepCopy()));
        try {
            HttpResponse<String> response =
                    call(start(server) + "/bb-08-streaming/stream", "{\"prompt\": \"hi\"}");
            assertEquals(200, response.statusCode());
            assertTrue(
                    response.headers()
                            .firstValue("content-type")
                            .orElse("")
                            .startsWith("text/event-stream"));
            assertEquals(
                    "event: delta\n"
                            + "data: {\"text\":\"Hel\"}\n\n"
                            + "event: delta\n"
                            + "data: {\"text\":\"lo\"}\n\n"
                            + "event: done\n"
                            + "data: {\"result\":{\"answer\":\"Hello\",\"chunks\":2}}\n\n",
                    response.body());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void providerErrorBeforeTheFirstDeltaIsA502() throws Exception {
        JsonNode mock = Recipe.JSON.readTree("{\"stream\": [{\"$error\": \"overloaded\"}]}");
        HttpServer server = server(id -> new MockLlmClient(mock.deepCopy()));
        try {
            assertEquals(
                    502,
                    call(start(server) + "/bb-08-streaming/stream", "{\"prompt\": \"hi\"}")
                            .statusCode());
        } finally {
            server.stop(0);
        }
    }
}
