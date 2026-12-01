package cookbook.knowledge;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;
import cookbook.blocks.Tools.ExecutedTool;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Agentic RAG: the model searches the notes itself (list_files, grep, read_file) and submits a
 * cited answer. Spec: recipes/knowledge/agentic-rag
 */
public final class AgenticRag {
    private static final Logger LOG = Logger.getLogger(AgenticRag.class.getName());
    private static final Recipe RECIPE = new Recipe("knowledge/agentic-rag");

    private AgenticRag() {}

    public record Input(String question) {}

    public record Citation(String file, int line, String quote) {}

    public record Result(
            String status,
            String answer,
            List<Citation> citations,
            boolean grounded,
            int steps,
            List<ExecutedTool> toolCalls) {}

    public record Config(
            String notesDir,
            int maxSteps,
            int maxPatternLength,
            int grepDefaultResults,
            int grepMaxResults,
            int grepMaxContext,
            int readMaxLines) {}

    /**
     * The tools over one notes folder. Every result is a JSON object; errors are {"error"}, never
     * exceptions.
     */
    public static final class NotesTools {
        private static final Pattern WHITESPACE = Pattern.compile("(?U)\\s+");
        private final Path root;
        private final Config config;

        public NotesTools(Path root, Config config) {
            try {
                this.root = root.toRealPath();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            this.config = config;
        }

        private static ObjectNode error(String message) {
            return Recipe.JSON.createObjectNode().put("error", message);
        }

        private static List<String> splitLines(String text) {
            List<String> lines =
                    new ArrayList<>(Arrays.asList(text.replace("\r\n", "\n").split("\n", -1)));
            if (!lines.isEmpty() && lines.get(lines.size() - 1).isEmpty())
                lines.remove(lines.size() - 1);
            return lines;
        }

        // Markdown emphasis and code marks are ignored when comparing quotes
        private static String normalize(String text) {
            return WHITESPACE
                    .matcher(text.replace("*", "").replace("`", ""))
                    .replaceAll(" ")
                    .strip();
        }

        private static Pattern globRegex(String pattern) {
            StringBuilder body = new StringBuilder();
            for (char c : pattern.toCharArray()) {
                body.append(c == '*' ? ".*" : c == '?' ? "." : Pattern.quote(String.valueOf(c)));
            }
            return Pattern.compile(
                    "^" + body + "$", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
        }

        private List<String> files() {
            try (Stream<Path> paths = Files.list(root)) {
                return paths.filter(Files::isRegularFile)
                        .map(p -> p.getFileName().toString())
                        .sorted()
                        .toList();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static List<String> read(Path file) {
            try {
                return splitLines(Files.readString(file, StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** Sandbox: the model supplies the path, code decides whether it is allowed. */
        private Path resolvePath(String path) {
            if (path == null || path.isEmpty()) return null;
            try {
                Path target = root.resolve(path).normalize();
                if (Files.exists(target)) target = target.toRealPath();
                return root.equals(target.getParent()) ? target : null;
            } catch (InvalidPathException | IOException e) {
                return null;
            }
        }

        private record Lines(List<String> lines, ObjectNode error) {}

        private Lines readLines(String path) {
            Path target = resolvePath(path);
            if (target == null)
                return new Lines(null, error("path is outside the notes directory: " + path));
            if (!Files.isRegularFile(target))
                return new Lines(null, error("file not found: " + path));
            return new Lines(read(target), null);
        }

        public ObjectNode listFiles(String pattern) {
            String glob = pattern == null || pattern.isEmpty() ? "*.md" : pattern;
            if (glob.contains("/") || glob.contains("\\") || glob.contains("..")) {
                return error("pattern must be a file name glob without path separators");
            }
            Pattern rx = globRegex(glob);
            ObjectNode result = Recipe.JSON.createObjectNode();
            ArrayNode files = result.putArray("files");
            files().stream().filter(name -> rx.matcher(name).matches()).forEach(files::add);
            return result;
        }

        public ObjectNode grep(String pattern, Integer maxResults, Integer context) {
            int max = maxResults != null ? maxResults : config.grepDefaultResults();
            int ctx = context != null ? context : 0;
            if (pattern == null || pattern.isEmpty()) return error("pattern must not be empty");
            if (pattern.length() > config.maxPatternLength()) {
                return error(
                        "pattern must be at most " + config.maxPatternLength() + " characters");
            }
            if (max < 1 || max > config.grepMaxResults()) {
                return error("max_results must be between 1 and " + config.grepMaxResults());
            }
            if (ctx < 0 || ctx > config.grepMaxContext()) {
                return error("context must be between 0 and " + config.grepMaxContext());
            }
            Pattern rx;
            try {
                rx = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            } catch (PatternSyntaxException e) {
                return error("invalid pattern: " + pattern);
            }

            ObjectNode result = Recipe.JSON.createObjectNode();
            ArrayNode output = result.putArray("matches");
            int found = 0;
            for (String name : files()) {
                if (!name.endsWith(".md")) continue;
                List<String> lines = read(root.resolve(name));
                List<Integer> hits = new ArrayList<>();
                for (int i = 0; i < lines.size(); i++) {
                    if (!rx.matcher(lines.get(i)).find()) continue;
                    found++;
                    if (found <= max) hits.add(i);
                }
                Set<Integer> emitted = new HashSet<>();
                for (int i : hits) {
                    for (int j = Math.max(0, i - ctx);
                            j <= Math.min(lines.size() - 1, i + ctx);
                            j++) {
                        if (!emitted.add(j)) continue;
                        String sep = hits.contains(j) ? ":" : "-";
                        String text = lines.get(j).strip();
                        output.add(name + sep + (j + 1) + sep + (text.isEmpty() ? "" : " " + text));
                    }
                }
            }
            result.put("truncated", found > max);
            return result;
        }

        public ObjectNode readFile(String path, Integer offset, Integer limit) {
            int maxLines = config.readMaxLines();
            int start = offset != null ? offset : 1;
            int count = limit != null ? limit : maxLines;
            Lines read = readLines(path);
            if (read.error() != null) return read.error();
            List<String> lines = read.lines();
            if (start < 1) return error("offset must be 1 or greater");
            if (count < 1 || count > maxLines)
                return error("limit must be between 1 and " + maxLines);
            if (start > lines.size()) {
                return error(
                        "offset "
                                + start
                                + " is past the end of "
                                + path
                                + " ("
                                + lines.size()
                                + " lines)");
            }
            int end = Math.min(start + count - 1, lines.size());
            List<String> numbered = new ArrayList<>();
            for (int n = start; n <= end; n++) numbered.add(n + ": " + lines.get(n - 1));
            return Recipe.JSON
                    .createObjectNode()
                    .put("path", path)
                    .put("total_lines", lines.size())
                    .put("start", start)
                    .put("end", end)
                    .put("content", String.join("\n", numbered));
        }

        /** Grounding check: every quote must really be in that file at that line. */
        public ArrayNode verify(List<Citation> citations) {
            ArrayNode problems = Recipe.JSON.createArrayNode();
            for (int index = 0; index < citations.size(); index++) {
                Citation citation = citations.get(index);
                String reason = check(citation);
                if (reason != null) {
                    problems.addObject()
                            .put("index", index)
                            .put("file", citation.file())
                            .put("line", citation.line())
                            .put("reason", reason);
                }
            }
            return problems;
        }

        private String check(Citation citation) {
            Lines read = readLines(citation.file());
            if (read.error() != null) return "unknown file";
            String quote = normalize(citation.quote());
            if (quote.isEmpty()) return "empty quote";
            List<String> lines = read.lines();
            int line = citation.line();
            if (line < 1 || line > lines.size()) return "line out of range";
            int span = citation.quote().strip().split("\n", -1).length;
            String window =
                    normalize(
                            String.join(
                                    " ",
                                    lines.subList(
                                            line - 1, Math.min(lines.size(), line - 1 + span))));
            return window.contains(quote) ? null : "quote not found at that line";
        }

        private static String text(JsonNode args, String name) {
            JsonNode v = args.get(name);
            return v != null && v.isTextual() ? v.asText() : null;
        }

        private static Integer integer(JsonNode args, String name) {
            JsonNode v = args.get(name);
            return v != null && v.isNumber() ? v.asInt() : null;
        }

        public ObjectNode execute(String name, JsonNode args) {
            return switch (name) {
                case "list_files" -> listFiles(text(args, "pattern"));
                case "grep" ->
                        grep(
                                text(args, "pattern"),
                                integer(args, "max_results"),
                                integer(args, "context"));
                case "read_file" ->
                        readFile(
                                text(args, "path"),
                                integer(args, "offset"),
                                integer(args, "limit"));
                case "submit_answer" -> {
                    JsonNode list = args.get("citations");
                    List<Citation> citations =
                            list != null && list.isArray()
                                    ? Recipe.JSON.convertValue(
                                            list, new TypeReference<List<Citation>>() {})
                                    : List.of();
                    ArrayNode problems = verify(citations);
                    if (problems.isEmpty())
                        yield Recipe.JSON.createObjectNode().put("accepted", true);
                    ObjectNode error =
                            error("some citations could not be verified; fix or drop them");
                    error.set("unverified", problems);
                    yield error;
                }
                default -> error("unknown tool: " + name);
            };
        }
    }

    public static NotesTools tools() {
        Config config = RECIPE.config(Config.class);
        return new NotesTools(RECIPE.root().resolve(config.notesDir()), config);
    }

    public static Result run(LlmClient llm, Input input) {
        NotesTools notes = tools();
        String system = RECIPE.prompt("system");
        List<Chat.ToolDefinition> definitions =
                Recipe.JSON.convertValue(
                        RECIPE.readAsset("tools.json"),
                        new TypeReference<List<Chat.ToolDefinition>>() {});
        int maxSteps = RECIPE.config(Config.class).maxSteps();
        List<Chat.Message> messages = new ArrayList<>(List.of(Chat.Message.user(input.question())));
        List<ExecutedTool> executed = new ArrayList<>();

        for (int step = 1; step <= maxSteps; step++) {
            Chat.Turn turn = llm.chat(system, messages, definitions);
            if (turn.toolCalls().isEmpty()) {
                // Prose instead of the answer tool: ask once more for the structured, cited answer
                String text =
                        turn.text() == null || turn.text().isEmpty() ? "(no answer)" : turn.text();
                messages.add(Chat.Message.assistant(text));
                messages.add(Chat.Message.user(RECIPE.prompt("reminder")));
                continue;
            }

            messages.add(Chat.Message.assistantToolCalls(turn.text(), turn.toolCalls()));
            JsonNode answer = null;
            for (Chat.ToolCall call : turn.toolCalls()) {
                ObjectNode result = notes.execute(call.name(), call.arguments());
                int current = step;
                LOG.info(
                        () ->
                                "step "
                                        + current
                                        + ": "
                                        + call.name()
                                        + "("
                                        + call.arguments()
                                        + ") -> "
                                        + result);
                executed.add(new ExecutedTool(call.name(), call.arguments(), result));
                messages.add(Chat.Message.toolResult(call.id(), result.toString()));
                if (call.name().equals("submit_answer") && result.has("accepted") && answer == null)
                    answer = call.arguments();
            }
            if (answer != null) {
                List<Citation> citations =
                        Recipe.JSON.convertValue(
                                answer.get("citations"), new TypeReference<List<Citation>>() {});
                return new Result(
                        "answered",
                        answer.get("answer").asText(),
                        citations,
                        !citations.isEmpty(),
                        step,
                        List.copyOf(executed));
            }
        }

        LOG.warning("max steps reached");
        return new Result(
                "max_steps_reached", null, List.of(), false, maxSteps, List.copyOf(executed));
    }
}
