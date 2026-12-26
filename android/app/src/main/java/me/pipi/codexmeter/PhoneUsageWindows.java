package me.pipi.codexmeter;

import dev.bennett.codexmeter.UsageSnapshot;
import dev.bennett.codexmeter.UsageWindow;

/** Filters expired usage windows while preserving cached observation timestamps. */
final class PhoneUsageWindows {
    private PhoneUsageWindows() {}

    static boolean hasExpiredQuota(UsageSnapshot snapshot, long now) {
        long fetchedAt = snapshot.fetchedAtMillis;
        return expired(snapshot.fiveHour, fetchedAt, now)
                || expired(snapshot.weekly, fetchedAt, now)
                || expired(snapshot.monthly, fetchedAt, now);
    }

    static UsageWindow currentWindow(UsageWindow window, long now) {
        return currentWindow(window, 0L, now);
    }

    static UsageWindow currentWindow(UsageWindow window, long observedAtMillis, long now) {
        return expired(window, observedAtMillis, now) ? null : window;
    }

    private static boolean expired(UsageWindow window, long observedAtMillis, long now) {
        if (window == null) return false;
        long resetAt = window.effectiveResetAtMillis(observedAtMillis);
        return resetAt > 0L && resetAt <= now;
    }
}
