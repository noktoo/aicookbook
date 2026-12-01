package cookbook;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Loads the shared, language-neutral recipe assets (prompts, schemas, config, fixtures). */
public final class Recipe {

    /**
     * snake_case on the wire, camelCase in Java: matches the shared schemas and the HTTP contract.
     */
    public static final ObjectMapper JSON =
            new ObjectMapper()
                    .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
                    .enable(SerializationFeature.INDENT_OUTPUT);

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{(\\w+)\\}\\}");
    private static final DateTimeFormatter TODAY =
            DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.US);

    public record FixtureCase(String id, JsonNode input, JsonNode mock, JsonNode expect) {}

    private final Path root;

    public Recipe(String path) {
        this.root = recipesDir().resolve(path);
        if (!Files.isDirectory(root))
            throw new IllegalStateException("Recipe folder not found: " + root);
    }

    public static Path recipesDir() {
        String fromEnv = System.getenv("COOKBOOK_RECIPES_DIR");
        return fromEnv != null
                ? Path.of(fromEnv)
                : Path.of("..", "recipes").toAbsolutePath().normalize();
    }

    public Path root() {
        return root;
    }

    public String prompt(String name) {
        return prompt(name, Map.of());
    }

    public String prompt(String name, Map<String, ?> variables) {
        return render(read(root.resolve("prompts").resolve(name + ".md")).strip(), variables);
    }

    public JsonNode schema(String name) {
        return readJson(root.resolve("schemas").resolve(name + ".json"));
    }

    public <T> T config(Class<T> type) {
        return JSON.convertValue(readJson(root.resolve("config.json")), type);
    }

    public List<FixtureCase> cases() {
        List<FixtureCase> cases = new ArrayList<>();
        for (JsonNode node : readJson(root.resolve("fixtures").resolve("cases.json"))) {
            cases.add(JSON.convertValue(node, FixtureCase.class));
        }
        return cases;
    }

    /** Any other JSON asset of the recipe, e.g. an eval's golden set. */
    public JsonNode readAsset(String relative) {
        return readJson(root.resolve(relative));
    }

    /** Replaces {{name}} placeholders. Unknown placeholders are an error, not silently kept. */
    public static String render(String template, Map<String, ?> variables) {
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String key = matcher.group(1);
            if (!variables.containsKey(key))
                throw new IllegalArgumentException("Missing template variable: " + key);
            matcher.appendReplacement(
                    out, Matcher.quoteReplacement(String.valueOf(variables.get(key))));
        }
        return matcher.appendTail(out).toString();
    }

    /** Formats a date like "Monday, November 30, 2026" regardless of the default locale. */
    public static String todayText(LocalDate date) {
        return TODAY.format(date);
    }

    public static String todayText() {
        return todayText(LocalDate.now());
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A JSON file outside any one recipe, e.g. recipes/pricing.json. */
    public static JsonNode readJsonFile(Path path) {
        return readJson(path);
    }

    private static JsonNode readJson(Path path) {
        try {
            return JSON.readTree(read(path));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
