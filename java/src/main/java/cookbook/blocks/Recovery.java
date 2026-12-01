package cookbook.blocks;

import cookbook.LlmClient;
import cookbook.LlmException;
import cookbook.Recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * Building block 06 · Recovery: retry transient errors, degrade or fall back. Spec:
 * recipes/building-blocks/06-recovery
 */
public final class Recovery {
    private static final Logger LOG = Logger.getLogger(Recovery.class.getName());
    private static final Recipe RECIPE = new Recipe("building-blocks/06-recovery");

    private Recovery() {}

    public record Input(String text) {}

    public record UserInfo(String name, String email, Integer age) {}

    public record Result(
            String status, int attempts, String message, UserInfo data, List<String> errors) {}

    record Config(int maxAttempts, int backoffMs, String fallbackMessage) {}

    public static Result run(LlmClient llm, Input input) {
        Config config = RECIPE.config(Config.class);
        List<String> errors = new ArrayList<>();

        for (int attempt = 1; ; attempt++) {
            UserInfo data;
            try {
                data =
                        llm.ask(
                                RECIPE,
                                RECIPE.prompt("system"),
                                input.text(),
                                "user_info",
                                UserInfo.class);
            } catch (LlmException error) {
                errors.add(error.code());
                if (!error.retryable() || attempt == config.maxAttempts()) {
                    int attempts = attempt;
                    LOG.warning(
                            () -> "giving up after " + attempts + " attempt(s): " + error.code());
                    return new Result(
                            "fallback",
                            attempt,
                            config.fallbackMessage(),
                            null,
                            List.copyOf(errors));
                }
                long delay = config.backoffMs() * (1L << (attempt - 1));
                LOG.info(() -> "retryable error " + error.code() + ", retrying in " + delay + "ms");
                sleep(delay);
                continue;
            }

            // Success, but optional data may be missing: degrade instead of failing
            return data.age() == null
                    ? new Result(
                            "degraded",
                            attempt,
                            "User " + data.name() + " has email " + data.email(),
                            data,
                            List.copyOf(errors))
                    : new Result(
                            "ok",
                            attempt,
                            data.name() + " is " + data.age() + " years old",
                            data,
                            List.copyOf(errors));
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("interrupted during backoff");
        }
    }
}
