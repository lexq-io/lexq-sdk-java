package io.lexq.sdk;

import java.util.function.LongSupplier;

/**
 * The circuit breaker of one client, which every call through that client shares. It counts calls,
 * not attempts.
 */
final class Breaker {
    /** What a call holds while it runs: an ordinary pass, or the one trial after a cool-down. */
    enum Permit {
        CLOSED,
        TRIAL
    }

    private final int threshold;
    private final long cooldownNanos;
    private final LongSupplier nanoClock;
    private int count;
    private boolean open;
    private long openedAt;
    private boolean trialRunning;

    Breaker(int threshold, long cooldownNanos, LongSupplier nanoClock) {
        this.threshold = threshold;
        this.cooldownNanos = cooldownNanos;
        this.nanoClock = nanoClock;
    }

    /** How the call may go out, or {@code null} when it goes straight to the fallback. */
    synchronized Permit admit() {
        if (!open) {
            return Permit.CLOSED;
        }
        if (trialRunning || nanoClock.getAsLong() - openedAt < cooldownNanos) {
            return null;
        }
        trialRunning = true;
        return Permit.TRIAL;
    }

    /**
     * Records how an admitted call ended. A counted call adds one, and any other call resets the
     * count. The trial closes the breaker unless it is counted.
     */
    synchronized void record(Permit permit, boolean counted) {
        if (counted) {
            if (count < Integer.MAX_VALUE) {
                count++;
            }
            if (permit == Permit.TRIAL || !open && count >= threshold) {
                open = true;
                openedAt = nanoClock.getAsLong();
            }
        } else {
            count = 0;
            if (permit == Permit.TRIAL) {
                open = false;
            }
        }
        if (permit == Permit.TRIAL) {
            trialRunning = false;
        }
    }

    /**
     * Frees the permit of a call that made no attempt, was canceled, or failed on a defect in the
     * client, without changing the count. A trial it held goes to the next call.
     */
    synchronized void release(Permit permit) {
        if (permit == Permit.TRIAL) {
            trialRunning = false;
        }
    }
}
