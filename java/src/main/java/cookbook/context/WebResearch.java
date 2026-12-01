package cookbook.context;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cookbook.Chat;
import cookbook.LlmClient;
import cookbook.Recipe;
import cookbook.TextTools;
import cookbook.agents.AgentRuntime;
import cookbook.knowledge.HybridRetrieval;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Web research: internal handbook + web search + page fetch, with a domain allowlist and verified
 * citations. Spec: recipes/context/web-research
 */
public final class WebResearch {
    static final Recipe RECIPE = new Recipe("context/web-research");
    private static final Pattern SCRIPT_STYLE =
            Pattern.compile(
                    "<(script|style)\\b[^>]*>[\\s\\S]*?</\\1\\s*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern COMMENT = Pattern.compile("<!--[\\s\\S]*?-->");
    private static final Pattern BREAK =
            Pattern.compile(
                    "<br\\s*/?>|</(p|div|h[1-6]|li|tr|title|article|section|main|nav|header|footer|ul|ol|table)\\s*>",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG = Pattern.compile("<[^>]*>");
    private static final Pattern TITLE =
            Pattern.compile("<title[^>]*>([\\s\\S]*?)</title\\s*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern SPACES = Pattern.compile("[ \\t\\r\\f\\u000B]+");
    private static final Pattern WHITESPACE = Pattern.compile("(?U)\\s+");
    private static final String[][] ENTITIES = {
        {"&nbsp;", " "},
        {"&lt;", "<"},
        {"&gt;", ">"},
        {"&quot;", "\""},
        {"&#39;", "'"},
        {"&amp;", "&"}
    };

    private WebResearch() {}

    public record Input(String question) {}

    public record Config(
            int maxSteps,
            List<String> allowedDomains,
            int handbookResults,
            int searchResults,
            int maxPageChars,
            int fetchTimeoutSeconds,
            int maxFetchBytes) {}

    public record SearchResult(String title, String url, String snippet) {}

    public record Sources(List<String> handbook, List<String> web) {}

    public record Result(
            String status,
            String answer,
            JsonNode citations,
            boolean grounded,
            int steps,
            Sources sources,
            List<AgentRuntime.LoggedCall> toolCalls) {}

    /**
     * Scripts, styles and comments removed; block ends become line breaks; tags removed; a few
     * entities decoded.
     */
    public static String htmlToText(String html) {
        String text = COMMENT.matcher(SCRIPT_STYLE.matcher(html).replaceAll(" ")).replaceAll(" ");
        text = BREAK.matcher(text).replaceAll("\n");
        text = TAG.matcher(text).replaceAll("");
        for (String[] e : ENTITIES) text = text.replace(e[0], e[1]);
        List<String> lines = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            String cleaned = SPACES.matcher(line).replaceAll(" ").strip();
            if (!cleaned.isEmpty()) lines.add(cleaned);
        }
        return String.join("\n", lines);
    }

    public static String pageTitle(String html) {
        Matcher m = TITLE.matcher(html);
        return m.find() ? htmlToText(m.group(1)) : "";
    }

    static String normalize(String text) {
        return WHITESPACE.matcher(text.replace("*", "").replace("`", "")).replaceAll(" ").strip();
    }

    static List<String> terms(Set<String> stopwords, String text) {
        return TextTools.tokenize(text).stream().filter(t -> !stopwords.contains(t)).toList();
    }

    public interface WebBackend {
        List<SearchResult> search(String query, int count) throws Exception;

        String fetch(String url) throws Exception;
    }

    public static final class PageNotFound extends Exception {
        private static final long serialVersionUID = 1L;

        public PageNotFound(String url) {
            super(url);
        }
    }

    /**
     * A fixed snapshot of a few pages (web/pages.json): deterministic tests and demos without
     * network or keys.
     */
    public static final class OfflineWeb implements WebBackend {
        private final JsonNode pages = RECIPE.readAsset("web/pages.json");
        private final List<String> urls = new ArrayList<>();
        private final Map<String, String> texts = new LinkedHashMap<>();
        private final Set<String> stopwords;
        private final HybridRetrieval.Bm25 bm25;

        public OfflineWeb() {
            pages.fieldNames().forEachRemaining(urls::add);
            urls.sort(null);
            urls.forEach(u -> texts.put(u, htmlToText(pages.get(u).path("html").asText())));
            HybridRetrieval.Config config =
                    HybridRetrieval.RECIPE.config(HybridRetrieval.Config.class);
            stopwords = new HashSet<>(config.stopwords());
            bm25 =
                    new HybridRetrieval.Bm25(
                            urls.stream().map(u -> terms(stopwords, texts.get(u))).toList(),
                            config.bm25().k1(),
                            config.bm25().b());
        }

        @Override
        public List<SearchResult> search(String query, int count) {
            List<String> ranked =
                    HybridRetrieval.rank(urls, bm25.scores(terms(stopwords, query)), true);
            return ranked.subList(0, Math.min(count, ranked.size())).stream()
                    .map(
                            u -> {
                                String text = texts.get(u);
                                return new SearchResult(
                                        pages.get(u).path("title").asText(),
                                        u,
                                        text.length() > 200 ? text.substring(0, 200) : text);
                            })
                    .toList();
        }

        @Override
        public String fetch(String url) throws PageNotFound {
            if (!pages.has(url)) throw new PageNotFound(url);
            return pages.get(url).path("html").asText();
        }
    }

    /**
     * Real HTTP fetches and Brave Search (BRAVE_API_KEY). Redirects are not followed; size and time
     * are capped.
     */
    public static final class LiveWeb implements WebBackend {
        // A redirect could leave the allowlist, so it is not followed
        private final HttpClient http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        private final Duration timeout;
        private final int maxBytes;

        public LiveWeb(Duration timeout, int maxBytes) {
            this.timeout = timeout;
            this.maxBytes = maxBytes;
        }

        @Override
        public List<SearchResult> search(String query, int count) throws Exception {
            String key = System.getenv("BRAVE_API_KEY");
            if (key == null || key.isEmpty())
                throw new IllegalStateException(
                        "web_search needs BRAVE_API_KEY (or WEB_BACKEND=offline)");
            URI uri =
                    URI.create(
                            "https://api.search.brave.com/res/v1/web/search?q="
                                    + URLEncoder.encode(query, StandardCharsets.UTF_8)
                                    + "&count="
                                    + count);
            HttpResponse<String> response =
                    http.send(
                            HttpRequest.newBuilder(uri)
                                    .timeout(timeout)
                                    .header("Accept", "application/json")
                                    .header("X-Subscription-Token", key)
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 300)
                throw new IOException("HTTP " + response.statusCode());
            List<SearchResult> results = new ArrayList<>();
            for (JsonNode r : Recipe.JSON.readTree(response.body()).path("web").path("results")) {
                results.add(
                        new SearchResult(
                                r.path("title").asText(""),
                                r.path("url").asText(""),
                                htmlToText(r.path("description").asText(""))));
            }
            return results;
        }

        @Override
        public String fetch(String url) throws Exception {
            HttpResponse<InputStream> response =
                    http.send(
                            HttpRequest.newBuilder(URI.create(url))
                                    .timeout(timeout)
                                    .header("User-Agent", "polyglot-ai-cookbook/1.0")
                                    .build(),
                            HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() == 404) throw new PageNotFound(url);
                if (response.statusCode() >= 300)
                    throw new IOException("HTTP " + response.statusCode());
                return new String(body.readNBytes(maxBytes), StandardCharsets.UTF_8);
            }
        }
    }

    /**
     * The tools of one research run: handbook search, web search and fetch, and the citation check.
     */
    public static final class Research {
        public final Config config = RECIPE.config(Config.class);
        public final List<String> allowed;
        public final List<HybridRetrieval.Chunk> sections;
        public final Map<String, String> fetched = new LinkedHashMap<>();
        public final List<String> usedSections = new ArrayList<>();
        private final Map<String, HybridRetrieval.Chunk> byId = new LinkedHashMap<>();
        private final WebBackend web;
        private final Set<String> stopwords;
        private final HybridRetrieval.Bm25 bm25;

        public Research(WebBackend web) {
            this.web = web;
            String env = System.getenv("WEB_ALLOWED_DOMAINS");
            this.allowed =
                    env != null && !env.isEmpty()
                            ? java.util.Arrays.stream(env.split(","))
                                    .map(d -> d.strip().toLowerCase(Locale.ROOT))
                                    .toList()
                            : config.allowedDomains();
            HybridRetrieval.Config hc = HybridRetrieval.RECIPE.config(HybridRetrieval.Config.class);
            this.stopwords = new HashSet<>(hc.stopwords());
            try {
                this.sections =
                        HybridRetrieval.chunkMarkdown(
                                "handbook.md",
                                Files.readString(
                                        RECIPE.root().resolve("handbook.md"),
                                        StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            sections.forEach(s -> byId.put(s.id(), s));
            this.bm25 =
                    new HybridRetrieval.Bm25(
                            sections.stream().map(s -> terms(stopwords, s.text())).toList(),
                            hc.bm25().k1(),
                            hc.bm25().b());
        }

        /**
         * Egress control in code: https only, and the host must be an allowed domain or a subdomain
         * of one.
         */
        public String checkUrl(String url) {
            if (url.length() < 8 || !url.substring(0, 8).equalsIgnoreCase("https://"))
                return "only https URLs are allowed";
            String host;
            try {
                host = new URI(url).getHost();
            } catch (URISyntaxException e) {
                return "invalid url: " + url;
            }
            if (host == null || host.isEmpty()) return "invalid url: " + url;
            String h = host.toLowerCase(Locale.ROOT);
            return allowed.stream().anyMatch(d -> h.equals(d) || h.endsWith("." + d))
                    ? null
                    : "domain not allowed: " + h;
        }

        public ObjectNode searchHandbook(String query) {
            List<String> ranked =
                    HybridRetrieval.rank(
                            sections.stream().map(HybridRetrieval.Chunk::id).toList(),
                            bm25.scores(terms(stopwords, query)),
                            true);
            List<String> top = ranked.subList(0, Math.min(config.handbookResults(), ranked.size()));
            top.forEach(
                    id -> {
                        if (!usedSections.contains(id)) usedSections.add(id);
                    });
            ObjectNode result = Recipe.JSON.createObjectNode();
            ArrayNode list = result.putArray("sections");
            top.forEach(
                    id ->
                            list.addObject()
                                    .put("id", id)
                                    .put("title", byId.get(id).title())
                                    .put("text", byId.get(id).body()));
            return result;
        }

        public ObjectNode webSearch(String query) {
            List<SearchResult> results;
            try {
                results = web.search(query, config.searchResults());
            } catch (Exception e) {
                return Recipe.JSON
                        .createObjectNode()
                        .put("error", "web search failed: " + e.getMessage());
            }
            ObjectNode result = Recipe.JSON.createObjectNode();
            ArrayNode list = result.putArray("results");
            int kept = 0;
            for (SearchResult r : results) {
                if (checkUrl(r.url()) != null) continue;
                list.addObject()
                        .put("title", r.title())
                        .put("url", r.url())
                        .put("snippet", r.snippet());
                kept++;
            }
            result.put("filtered", results.size() - kept);
            return result;
        }

        public ObjectNode fetchPage(String url) {
            String problem = checkUrl(url);
            if (problem != null) return Recipe.JSON.createObjectNode().put("error", problem);
            String html;
            try {
                html = web.fetch(url);
            } catch (PageNotFound e) {
                return Recipe.JSON.createObjectNode().put("error", "page not found: " + url);
            } catch (Exception e) {
                return Recipe.JSON
                        .createObjectNode()
                        .put("error", "fetch failed: " + e.getMessage());
            }
            String text = htmlToText(html);
            int limit = config.maxPageChars();
            String shown = text.length() > limit ? text.substring(0, limit) : text;
            fetched.put(url, shown);
            return Recipe.JSON
                    .createObjectNode()
                    .put("url", url)
                    .put("title", pageTitle(html))
                    .put("text", shown)
                    .put("truncated", text.length() > limit);
        }

        public AgentRuntime.Outcome execute(String name, JsonNode args) {
            ObjectNode result =
                    switch (name) {
                        case "search_handbook" -> searchHandbook(args.path("query").asText(""));
                        case "web_search" -> webSearch(args.path("query").asText(""));
                        case "fetch_page" -> fetchPage(args.path("url").asText(""));
                        default -> null;
                    };
            if (result == null)
                return new AgentRuntime.Outcome(
                        Recipe.JSON.createObjectNode().put("error", "unknown tool: " + name),
                        "blocked");
            return new AgentRuntime.Outcome(result, result.has("error") ? "blocked" : "executed");
        }

        /**
         * Grounding check: handbook quotes against the section, web quotes against a page fetched
         * in this run.
         */
        public List<String> verify(JsonNode answer) {
            List<String> problems = new ArrayList<>();
            int i = 0;
            for (JsonNode c : answer.path("citations")) {
                String quote = normalize(c.path("quote").asText(""));
                String ref = c.path("ref").asText("");
                if (quote.isEmpty()) {
                    problems.add("citation " + i + ": empty quote");
                } else if (c.path("source").asText().equals("handbook")) {
                    HybridRetrieval.Chunk section = byId.get(ref);
                    if (section == null)
                        problems.add("citation " + i + ": unknown handbook section " + ref);
                    else if (!normalize(section.text()).contains(quote))
                        problems.add("citation " + i + ": quote not found in section " + ref);
                } else if (!fetched.containsKey(ref)) {
                    problems.add(
                            "citation " + i + ": page " + ref + " was not fetched in this run");
                } else if (!normalize(fetched.get(ref)).contains(quote)) {
                    problems.add("citation " + i + ": quote not found on page " + ref);
                }
                i++;
            }
            return problems;
        }
    }

    /**
     * WEB_BACKEND: offline (default; the snapshot in web/pages.json) or live (HTTP + Brave Search).
     */
    public static WebBackend createWeb() {
        Config config = RECIPE.config(Config.class);
        return "live".equalsIgnoreCase(System.getenv("WEB_BACKEND"))
                ? new LiveWeb(
                        Duration.ofSeconds(config.fetchTimeoutSeconds()), config.maxFetchBytes())
                : new OfflineWeb();
    }

    public static Result run(LlmClient llm, Input input) {
        Research research = new Research(createWeb());
        List<Chat.ToolDefinition> tools =
                Recipe.JSON.convertValue(
                        RECIPE.readAsset("tools.json"),
                        new TypeReference<List<Chat.ToolDefinition>>() {});
        AgentRuntime.LoopOutcome outcome =
                AgentRuntime.runLoop(
                        llm,
                        RECIPE.prompt("system"),
                        input.question(),
                        tools,
                        research::execute,
                        research.config.maxSteps(),
                        "submit_answer",
                        research::verify,
                        RECIPE.prompt("reminder"));
        JsonNode finalValue = outcome.finalValue();
        JsonNode citations =
                finalValue != null ? finalValue.path("citations") : Recipe.JSON.createArrayNode();
        String answer = finalValue != null ? finalValue.path("answer").asText() : null;
        return new Result(
                outcome.status(),
                answer,
                citations,
                citations.size() > 0,
                outcome.steps(),
                new Sources(
                        List.copyOf(research.usedSections), List.copyOf(research.fetched.keySet())),
                outcome.toolCalls());
    }
}
