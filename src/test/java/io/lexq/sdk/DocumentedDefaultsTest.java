package io.lexq.sdk;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The documentation of the public classes and the README state the values of Defaults and of LexQ's
 * constants, so a test fails when the generated Contract.java moves away from what they say.
 */
class DocumentedDefaultsTest {

    /** The source's text with each comment line's leading {@code *} removed, so a sentence reads on. */
    private static String documentation(String className) throws IOException {
        String source = Files.readString(Path.of("src/main/java/io/lexq/sdk", className + ".java"));
        return source.replaceAll("\\s*\\n\\s*\\*\\s?", " ").replaceAll("\\s*\\n\\s*", " ");
    }

    private static String seconds(long millis) {
        return BigDecimal.valueOf(millis, 3).stripTrailingZeros().toPlainString();
    }

    private static void states(String className, List<String> phrases) throws IOException {
        String text = documentation(className);
        for (String phrase : phrases) {
            assertTrue(text.contains(phrase), className + " does not say: " + phrase);
        }
    }

    @Test
    void theClientsDocumentationStatesTheDefaults() throws IOException {
        List<Contract.Range> backoff = Contract.BACKOFF;
        states("LexqClient", List.of(
                "Defaults to {@code " + Contract.BASE_URL + "}",
                "not the fallback. Defaults to " + seconds(Contract.DEADLINE_MS) + " seconds.",
                "Defaults to " + seconds(Contract.ATTEMPT_TIMEOUT_MS) + " seconds, so an attempt that hangs",
                "A call makes at most " + Contract.MAX_ATTEMPTS + " attempts.",
                "waits a random time from " + backoff.get(0).minMs() + " to " + backoff.get(0).maxMs() + " ms, then "
                        + backoff.get(1).minMs() + " to " + backoff.get(1).maxMs() + " ms, then " + backoff.get(2).minMs()
                        + " to " + backoff.get(2).maxMs() + " ms.",
                "or " + seconds(Contract.RATE_LIMIT_WAIT.minMs()) + " to " + seconds(Contract.RATE_LIMIT_WAIT.maxMs())
                        + " seconds without one",
                "after {@code I-002}, " + seconds(Contract.KEY_IN_USE_WAIT.minMs()) + " to "
                        + seconds(Contract.KEY_IN_USE_WAIT.maxMs()) + " seconds.",
                "After " + Contract.BREAKER_THRESHOLD + " counted calls in a row, calls go straight to the fallback for "
                        + seconds(Contract.BREAKER_COOLDOWN_MS) + " seconds",
                "open the breaker. Defaults to " + Contract.BREAKER_THRESHOLD + ".",
                "before a trial call goes through. Defaults to " + seconds(Contract.BREAKER_COOLDOWN_MS) + " seconds.",
                "within " + Contract.REPLAY_RETENTION_HOURS + " hours"));
        assertTrue(Contract.BACKOFF.size() == 3 && Contract.MAX_ATTEMPTS == Contract.BACKOFF.size() + 1,
                "the sentence on backoffs names three waits, one before each attempt after the first");
    }

    @Test
    void theRequestsAndTheErrorsDocumentationStateLexqsLimits() throws IOException {
        states("ExecuteRequest", List.of(
                "LexQ accepts up to " + Contract.IDEMPOTENCY_KEY_MAX_LENGTH + " characters",
                "within " + Contract.REPLAY_RETENTION_HOURS + " hours"));
        states("LexqException", List.of(
                "a code only when it is 1 to " + Contract.MAX_ERROR_CODE_LENGTH
                        + " ASCII letters, digits, hyphens, or underscores",
                "a trace ID only when it is 1 to " + Contract.MAX_TRACE_ID_LENGTH
                        + " ASCII letters, digits, hyphens, or underscores",
                "within " + Contract.REPLAY_RETENTION_HOURS + " hours"));
    }

    @Test
    void theReadmeStatesTheDefaults() throws IOException {
        String readme = Files.readString(Path.of("README.md")).replaceAll("\\s+", " ");
        for (String phrase : List.of(
                "By default a call has a " + seconds(Contract.DEADLINE_MS) + "-second deadline and "
                        + seconds(Contract.ATTEMPT_TIMEOUT_MS) + " seconds per attempt.",
                "By default, after " + Contract.BREAKER_THRESHOLD + " counted calls in a row, calls go straight to the"
                        + " fallback for " + seconds(Contract.BREAKER_COOLDOWN_MS) + " seconds",
                "within " + Contract.REPLAY_RETENTION_HOURS + " hours")) {
            assertTrue(readme.contains(phrase), "README.md does not say: " + phrase);
        }
    }
}
