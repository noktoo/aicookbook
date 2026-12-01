package cookbook;

import java.util.Set;

/**
 * The provider failed or did not return a usable answer. {@link #retryable()} marks transient
 * errors.
 */
public class LlmException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public static final Set<String> RETRYABLE_CODES =
            Set.of("overloaded", "rate_limited", "timeout");

    private final String code;
    private final boolean retryable;

    public LlmException(String message) {
        this(message, "llm_error", false);
    }

    public LlmException(String message, String code, boolean retryable) {
        super(message);
        this.code = code;
        this.retryable = retryable;
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }
}
