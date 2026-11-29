package io.lexq.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/** The waits of Defaults in spec/SPEC.md. */
class WaitsTest {

    /** Picks the lowest or the highest value of the range it is asked for. */
    private static RandomGenerator picking(boolean highest) {
        return new RandomGenerator() {
            @Override
            public long nextLong() {
                throw new AssertionError("Waits asks for a value in a range");
            }

            @Override
            public long nextLong(long origin, long bound) {
                return highest ? bound - 1 : origin;
            }
        };
    }

    private static final RandomGenerator LOWEST = picking(false);
    private static final RandomGenerator HIGHEST = picking(true);

    private static long nanos(long millis) {
        return TimeUnit.MILLISECONDS.toNanos(millis);
    }

    @Test
    void eachBackoffIsARandomTimeInItsRangeWithBothEndsIncluded() {
        for (int failed = 1; failed <= Contract.BACKOFF.size(); failed++) {
            Contract.Range range = Contract.BACKOFF.get(failed - 1);
            assertEquals(nanos(range.minMs()), Waits.backoff(failed, LOWEST));
            assertEquals(nanos(range.maxMs()), Waits.backoff(failed, HIGHEST));
        }
        assertEquals(List.of(new Contract.Range(50, 100), new Contract.Range(100, 200), new Contract.Range(200, 400)),
                Contract.BACKOFF);
    }

    @Test
    void theWaitsAfterI002AndAfterA429WithoutRetryAfterAreLongerThanABackoff() {
        assertEquals(nanos(Contract.KEY_IN_USE_WAIT.minMs()), Waits.keyInUse(LOWEST));
        assertEquals(nanos(Contract.KEY_IN_USE_WAIT.maxMs()), Waits.keyInUse(HIGHEST));
        assertEquals(nanos(Contract.RATE_LIMIT_WAIT.minMs()), Waits.rateLimit(null, 0, LOWEST));
        assertEquals(nanos(Contract.RATE_LIMIT_WAIT.maxMs()), Waits.rateLimit("not a wait", 0, HIGHEST));
        assertEquals(nanos(2000), Waits.rateLimit("2", 0, LOWEST));
    }

    @Test
    void retryAfterIsReadAsAWholeNumberOfSeconds() {
        assertEquals(OptionalLong.of(0), Waits.retryAfter("0", 0));
        assertEquals(OptionalLong.of(nanos(5000)), Waits.retryAfter("5", 0));
        assertEquals(OptionalLong.of(nanos(7000)), Waits.retryAfter(" \t7 ", 0));
        assertEquals(OptionalLong.of(nanos(7000)), Waits.retryAfter("00000000000000000000007", 0));
        // So many seconds stop at the longest wait a long holds, which is past any deadline.
        assertEquals(OptionalLong.of(Long.MAX_VALUE), Waits.retryAfter("99999999999999999999", 0));
        for (String value : List.of("", " ", "-1", "+1", "1.5", "1e3", "5s", "0x10", "\u0661")) {
            assertEquals(OptionalLong.empty(), Waits.retryAfter(value, 0), value);
        }
    }

    @Test
    void retryAfterIsReadAsAnHttpDateInTheThreeFormsOfRfc9110() {
        long now = ZonedDateTime.of(2026, 11, 10, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli();
        OptionalLong fiveSeconds = OptionalLong.of(nanos(5000));
        assertEquals(fiveSeconds, Waits.retryAfter("Tue, 10 Nov 2026 00:00:05 GMT", now));
        assertEquals(fiveSeconds, Waits.retryAfter("Tuesday, 10-Nov-26 00:00:05 GMT", now));
        assertEquals(fiveSeconds, Waits.retryAfter("Tue Nov 10 00:00:05 2026", now));
        OptionalLong oneDay = OptionalLong.of(nanos(86_400_000 + 5000));
        assertEquals(oneDay, Waits.retryAfter("Wed, 11 Nov 2026 00:00:05 GMT", now));
        // asctime writes a day before the 10th with a space in front of it.
        assertEquals(OptionalLong.of(nanos(5000)), Waits.retryAfter("Sun Nov  1 00:00:05 2026",
                ZonedDateTime.of(2026, 11, 1, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli()));
        // A date in the past asks for no wait.
        assertEquals(OptionalLong.of(0), Waits.retryAfter("Mon, 09 Nov 2026 23:59:59 GMT", now));
        // 60 is a leap second, one second after 23:59:59.
        assertEquals(OptionalLong.of(nanos(1000)), Waits.retryAfter("Mon, 09 Nov 2026 23:59:60 GMT", now - 1000));
    }

    @Test
    void aTwoDigitYearMoreThan50YearsAheadIsTheMostRecentPastYearWithThoseDigits() {
        long now = ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli();
        long in2076 = ZonedDateTime.of(2076, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli();
        assertEquals(OptionalLong.of(nanos(in2076 - now)), Waits.retryAfter("Wednesday, 01-Jan-76 00:00:00 GMT", now));
        // 2077 would be 51 years ahead, so the date is in 1977, in the past.
        assertEquals(OptionalLong.of(0), Waits.retryAfter("Saturday, 01-Jan-77 00:00:00 GMT", now));
    }

    @Test
    void aDateInNoneOfTheThreeFormsCountsAsNoRetryAfter() {
        for (String value : List.of("Tue, 10 Nov 2026 00:00:05 UTC", "tue, 10 Nov 2026 00:00:05 GMT",
                "Tue, 10 nov 2026 00:00:05 GMT", "Tue, 1 Nov 2026 00:00:05 GMT", "Tue,  10 Nov 2026 00:00:05 GMT",
                "Tue, 31 Feb 2026 00:00:05 GMT", "Tue, 10 Nov 2026 24:00:00 GMT", "Tue, 10 Nov 2026 00:60:00 GMT",
                "Tue, 10 Nov 2026 00:00:61 GMT", "Tue, 10 Nov 2026 00:00:05 +0000", "2026-11-10T00:00:05Z",
                "Tue Nov 1 00:00:05 2026", "Tue, 10-Nov-26 00:00:05 GMT", "Tuesday, 10 Nov 2026 00:00:05 GMT")) {
            assertEquals(OptionalLong.empty(), Waits.retryAfter(value, 0), value);
        }
    }
}
