package cookbook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cookbook.workflows.Registry;

/**
 * Run a recipe against a real provider.
 *
 * <pre>
 *   mvn -q compile exec:java -Dexec.args="01-prompt-chaining"
 *   mvn -q compile exec:java -Dexec.args="02-routing '{\"user_input\": \"Move my 1:1 to Friday\"}'"
 *   LLM_PROVIDER=openai mvn -q compile exec:java -Dexec.args="03-parallelization"
 *   mvn -q compile exec:java -Dexec.args="eval-routing-accuracy"     # runs the golden set
 *   mvn -q compile exec:java -Dexec.args="serve"                     # HTTP API for the UI
 * </pre>
 */
public final class Cli {
    private Cli() {}

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("serve")) {
            Server.main(args);
            return;
        }
        if (args.length == 0 || !Registry.WORKFLOWS.containsKey(args[0])) {
            System.err.println(
                    "usage: cookbook <"
                            + String.join("|", Registry.WORKFLOWS.keySet())
                            + "> [input-json]");
            System.exit(1);
        }
        JsonNode input;
        if (args.length > 1) {
            input = Recipe.JSON.readTree(args[1]);
        } else if (args[0].startsWith("eval-")) {
            input = Recipe.JSON.createObjectNode(); // evals default to their golden set
        } else {
            ObjectNode example =
                    (ObjectNode)
                            new Recipe(Registry.recipePath(args[0]))
                                    .cases()
                                    .get(0)
                                    .input()
                                    .deepCopy();
            example.remove("today"); // live runs use the real date
            input = example;
        }
        Telemetry.UsageMeter meter = new Telemetry.UsageMeter();
        Telemetry.addListener(meter);
        System.out.println(
                Recipe.JSON.writeValueAsString(
                        Registry.WORKFLOWS.get(args[0]).run(LlmClient.create(), input)));
        // Usage and estimated cost on stderr, so stdout stays pure JSON
        System.err.println(
                Recipe.JSON.writeValueAsString(java.util.Map.of("usage", meter.summary())));
    }
}
