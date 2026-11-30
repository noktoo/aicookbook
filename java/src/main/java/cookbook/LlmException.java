package cookbook;

/** The provider answered, but not with usable structured output. */
public class LlmException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public LlmException(String message) {
        super(message);
    }
}
