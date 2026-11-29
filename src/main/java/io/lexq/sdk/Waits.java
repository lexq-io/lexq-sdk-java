package io.lexq.sdk;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** How long a call waits before its next attempt, in nanoseconds. */
final class Waits {
    private Waits() {}

    private static final Pattern SECONDS = Pattern.compile("[0-9]+");
    private static final String DAY = "(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun)";
    private static final String MONTH = "(Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Oct|Nov|Dec)";
    private static final String TIME = "([0-9]{2}):([0-9]{2}):([0-9]{2})";
    /** IMF-fixdate, such as {@code Sun, 06 Nov 1994 08:49:37 GMT}. */
    private static final Pattern IMF_FIXDATE =
            Pattern.compile(DAY + ", ([0-9]{2}) " + MONTH + " ([0-9]{4}) " + TIME + " GMT");
    /** The RFC 850 form, such as {@code Sunday, 06-Nov-94 08:49:37 GMT}. */
    private static final Pattern RFC_850 = Pattern.compile(
            "(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday), ([0-9]{2})-" + MONTH + "-([0-9]{2}) "
                    + TIME + " GMT");
    /** The asctime form, such as {@code Sun Nov  6 08:49:37 1994}. */
    private static final Pattern ASCTIME =
            Pattern.compile(DAY + " " + MONTH + " ([0-9]{2}| [0-9]) " + TIME + " ([0-9]{4})");
    private static final String MONTHS = "JanFebMarAprMayJunJulAugSepOctNovDec";

    /** The wait after {@code failedAttempts} attempts have failed. */
    static long backoff(int failedAttempts, RandomGenerator random) {
        return within(Contract.BACKOFF.get(failedAttempts - 1), random);
    }

    /** The wait after {@code I-002}, which is longer than a backoff. */
    static long keyInUse(RandomGenerator random) {
        return within(Contract.KEY_IN_USE_WAIT, random);
    }

    /**
     * The wait after a {@code 429}: what {@code Retry-After} asks for, or else a longer wait than a
     * backoff.
     */
    static long rateLimit(String retryAfter, long nowMillis, RandomGenerator random) {
        OptionalLong asked = retryAfter == null ? OptionalLong.empty() : retryAfter(retryAfter, nowMillis);
        return asked.isPresent() ? asked.getAsLong() : within(Contract.RATE_LIMIT_WAIT, random);
    }

    /**
     * The wait that a {@code Retry-After} value asks for, measured from {@code nowMillis}: a whole
     * number of seconds, or an HTTP date in any of the three forms RFC 9110 has a recipient accept.
     * A date in the past asks for a wait of zero. A value in none of these forms returns empty.
     */
    static OptionalLong retryAfter(String value, long nowMillis) {
        String text = trimmed(value);
        if (SECONDS.matcher(text).matches()) {
            int zeros = 0;
            while (zeros < text.length() - 1 && text.charAt(zeros) == '0') {
                zeros++;
            }
            String number = text.substring(zeros);
            // TimeUnit stops at Long.MAX_VALUE instead of overflowing, and so many seconds are past
            // any deadline anyway.
            long seconds = number.length() > 18 ? Long.MAX_VALUE : Long.parseLong(number);
            return OptionalLong.of(TimeUnit.SECONDS.toNanos(seconds));
        }
        OptionalLong at = epochSecond(text, nowMillis);
        if (at.isEmpty()) {
            return OptionalLong.empty();
        }
        // A four-digit year keeps the product within a long.
        long waitMillis = at.getAsLong() * 1000 - nowMillis;
        return OptionalLong.of(waitMillis <= 0 ? 0 : TimeUnit.MILLISECONDS.toNanos(waitMillis));
    }

    /** The date as seconds since 1970 in UTC, or nothing when it is in none of the three forms. */
    private static OptionalLong epochSecond(String text, long nowMillis) {
        int year;
        int month;
        int day;
        int time;
        Matcher match;
        if ((match = IMF_FIXDATE.matcher(text)).matches()) {
            day = Integer.parseInt(match.group(1));
            month = month(match.group(2));
            year = Integer.parseInt(match.group(3));
            time = 4;
        } else if ((match = RFC_850.matcher(text)).matches()) {
            day = Integer.parseInt(match.group(1));
            month = month(match.group(2));
            year = fullYear(Integer.parseInt(match.group(3)), nowMillis);
            time = 4;
        } else if ((match = ASCTIME.matcher(text)).matches()) {
            month = month(match.group(1));
            day = Integer.parseInt(match.group(2).trim());
            year = Integer.parseInt(match.group(6));
            time = 3;
        } else {
            return OptionalLong.empty();
        }
        int hour = Integer.parseInt(match.group(time));
        int minute = Integer.parseInt(match.group(time + 1));
        // RFC 9110 allows 60 for a leap second.
        int second = Integer.parseInt(match.group(time + 2));
        if (hour > 23 || minute > 59 || second > 60) {
            return OptionalLong.empty();
        }
        try {
            long epochDay = LocalDate.of(year, month, day).toEpochDay();
            return OptionalLong.of(epochDay * 86_400 + hour * 3_600L + minute * 60L + second);
        } catch (DateTimeException e) {
            return OptionalLong.empty();
        }
    }

    /**
     * The year of a two-digit RFC 850 year. RFC 9110 reads a year that appears to be more than 50
     * years in the future as the most recent past year with the same last two digits.
     */
    private static int fullYear(int twoDigits, long nowMillis) {
        int thisYear = LocalDate.ofEpochDay(Math.floorDiv(nowMillis, 86_400_000L)).getYear();
        int year = thisYear - Math.floorMod(thisYear, 100) + twoDigits;
        return year > thisYear + 50 ? year - 100 : year;
    }

    private static int month(String name) {
        return MONTHS.indexOf(name) / 3 + 1;
    }

    /** The value without the spaces and tabs that HTTP allows around it. */
    private static String trimmed(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && (value.charAt(start) == ' ' || value.charAt(start) == '\t')) {
            start++;
        }
        while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) {
            end--;
        }
        return value.substring(start, end);
    }

    /**
     * A random time in the range, ends included. The random part keeps many clients from retrying at
     * the same moment.
     */
    private static long within(Contract.Range range, RandomGenerator random) {
        long min = TimeUnit.MILLISECONDS.toNanos(range.minMs());
        long max = TimeUnit.MILLISECONDS.toNanos(range.maxMs());
        return random.nextLong(min, max + 1);
    }
}
