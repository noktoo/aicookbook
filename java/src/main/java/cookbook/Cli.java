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
 * </pre>
 */
public final class Cli {
    private Cli() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || !Registry.WORKFLOWS.containsKey(args[0])) {
            System.err.println("usage: cookbook <" + String.join("|", Registry.WORKFLOWS.keySet()) + "> [input-json]");
            System.exit(1);
        }
        JsonNode input;
        if (args.length > 1) {
            input = Recipe.JSON.readTree(args[1]);
        } else {
            ObjectNode example = (ObjectNode) new Recipe("workflows/" + args[0]).cases().get(0).input().deepCopy();
            example.remove("today"); // live runs use the real date
            input = example;
        }
        System.out.println(Recipe.JSON.writeValueAsString(Registry.WORKFLOWS.get(args[0]).run(LlmClient.create(), input)));
    }
}
