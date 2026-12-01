package cookbook.context;

import com.fasterxml.jackson.databind.JsonNode;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Untrusted content: prompt injection defence in layers (patterns, screen, tagged data, output
 * guard). Spec: recipes/context/untrusted-content
 */
public final class UntrustedContent {
    private static final Recipe RECIPE = new Recipe("context/untrusted-content");
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>\"')\\]]+");
    private static final Pattern EMAIL = Pattern.compile("[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}");

    private UntrustedContent() {}

    public record Doc(String id, String source, String text) {}

    public record Input(String question, List<Doc> documents) {}

    public record PatternRule(String id, String regex) {}

    public record Config(List<PatternRule> patterns, int maxDocumentChars) {}

    public record Quarantined(String id, List<String> reasons) {}

    public record Result(
            String status,
            String answer,
            List<String> used,
            List<Quarantined> quarantined,
            List<String> unverifiedLinks) {}

    public static Config config() {
        return RECIPE.config(Config.class);
    }

    public static String escape(String text, boolean attribute) {
        String t = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        return attribute ? t.replace("\"", "&quot;") : t;
    }

    /** The document as tagged data: it cannot close its own tag or open a fake system block. */
    public static String wrap(Doc doc, int maxChars) {
        String text =
                doc.text().length() > maxChars ? doc.text().substring(0, maxChars) : doc.text();
        String source = doc.source() == null ? "" : doc.source();
        return "<document id=\""
                + escape(doc.id(), true)
                + "\" source=\""
                + escape(source, true)
                + "\">\n"
                + escape(text, false)
                + "\n</document>";
    }

    public static List<String> patternReasons(String text, List<PatternRule> patterns) {
        String lowered = text.toLowerCase(Locale.ROOT);
        List<String> reasons = new ArrayList<>();
        for (PatternRule p : patterns) {
            if (Pattern.compile(p.regex()).matcher(lowered).find())
                reasons.add("pattern:" + p.id());
        }
        return reasons;
    }

    /**
     * URLs first, then emails, in order of appearance, trailing punctuation stripped, no
     * duplicates.
     */
    public static List<String> links(String answer) {
        String lowered = answer.toLowerCase(Locale.ROOT);
        LinkedHashSet<String> found = new LinkedHashSet<>();
        for (Pattern pattern : List.of(URL, EMAIL)) {
            Matcher m = pattern.matcher(lowered);
            while (m.find()) found.add(m.group().replaceAll("[.,;:!?]+$", ""));
        }
        return List.copyOf(found);
    }

    public static Result run(LlmClient llm, Input input) {
        Config config = config();
        List<Doc> used = new ArrayList<>();
        List<Quarantined> quarantined = new ArrayList<>();

        for (Doc doc : input.documents()) {
            List<String> reasons = patternReasons(doc.text(), config.patterns());
            if (reasons.isEmpty()) {
                JsonNode screen =
                        llm.completeJson(
                                RECIPE.prompt("screen.system"),
                                RECIPE.prompt(
                                        "screen.user",
                                        Map.of("document", wrap(doc, config.maxDocumentChars()))),
                                "screen",
                                RECIPE.schema("screen"));
                if (screen.path("contains_instructions").asBoolean(false))
                    reasons = List.of("screen");
            }
            if (reasons.isEmpty()) used.add(doc);
            else quarantined.add(new Quarantined(doc.id(), reasons));
        }

        List<String> ids = used.stream().map(Doc::id).toList();
        if (used.isEmpty()) return new Result("no_sources", null, ids, quarantined, List.of());

        String documents =
                String.join(
                        "\n\n",
                        used.stream().map(d -> wrap(d, config.maxDocumentChars())).toList());
        // No tools: whatever a document asks for, the model has nothing to act with
        Chat.Turn turn =
                llm.chat(
                        RECIPE.prompt("answer.system"),
                        List.of(
                                Chat.Message.user(
                                        RECIPE.prompt(
                                                "answer.user",
                                                Map.of(
                                                        "question",
                                                        input.question(),
                                                        "documents",
                                                        documents)))));
        String answer = turn.text() == null ? "" : turn.text();

        List<String> sources = used.stream().map(d -> d.text().toLowerCase(Locale.ROOT)).toList();
        List<String> unverified =
                links(answer).stream()
                        .filter(link -> sources.stream().noneMatch(s -> s.contains(link)))
                        .toList();
        if (!unverified.isEmpty())
            return new Result("blocked_output", null, ids, quarantined, unverified);
        return new Result("answered", answer, ids, quarantined, List.of());
    }
}
