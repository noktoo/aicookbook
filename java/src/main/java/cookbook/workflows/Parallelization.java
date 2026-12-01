package cookbook.workflows;

import static cookbook.workflows.Types.*;

import cookbook.LlmClient;
import cookbook.Recipe;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * 03 · Parallelization: independent guardrails run concurrently. Spec:
 * recipes/workflows/03-parallelization
 */
public final class Parallelization {
    private static final Logger LOG = Logger.getLogger(Parallelization.class.getName());
    private static final Recipe RECIPE = new Recipe("workflows/03-parallelization");

    private Parallelization() {}

    public static ParallelizationResult run(LlmClient llm, ParallelizationInput input) {
        // Both checks are independent: total latency ~ the slower one, not the sum. Virtual threads
        // suit blocking I/O.
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<CalendarValidation> calendarFuture =
                    CompletableFuture.supplyAsync(
                            () ->
                                    check(
                                            llm,
                                            "calendar_validation",
                                            input.userInput(),
                                            CalendarValidation.class),
                            executor);
            CompletableFuture<SecurityCheck> securityFuture =
                    CompletableFuture.supplyAsync(
                            () ->
                                    check(
                                            llm,
                                            "security_check",
                                            input.userInput(),
                                            SecurityCheck.class),
                            executor);

            CalendarValidation calendar = join(calendarFuture);
            SecurityCheck security = join(securityFuture);

            boolean valid =
                    calendar.isCalendarRequest()
                            && calendar.confidenceScore()
                                    >= RECIPE.config(ThresholdConfig.class).confidenceThreshold()
                            && security.isSafe();
            if (!valid) LOG.warning(() -> "validation failed: " + calendar + " " + security);
            return new ParallelizationResult(valid, calendar, security);
        }
    }

    private static <T> T check(LlmClient llm, String name, String userInput, Class<T> type) {
        return llm.ask(RECIPE, RECIPE.prompt(name + ".system"), userInput, name, type);
    }

    /** Unwraps CompletionException so callers see the original LlmException. */
    private static <T> T join(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw e;
        }
    }
}
