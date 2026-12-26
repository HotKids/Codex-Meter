package me.pipi.codexmeter;

import dev.bennett.codexmeter.UsageHistory;
import dev.bennett.codexmeter.UsageSnapshot;
import dev.bennett.codexmeter.UsageWindow;

import android.content.Context;

/** UsageApi serializes refreshes, but the user can clear history while a sample is prepared. */
final class UsageHistoryRecorder {
    private UsageHistoryRecorder() {
    }

    static void record(Context context, UsageSnapshot snapshot) {
        if (context == null || snapshot == null) return;
        long generation = AppPreferences.historyGeneration();
        long fetched = snapshot.fetchedAtMillis;
        AppPreferences.saveUsageHistory(context, generation,
                append(context, UsageHistory.FIVE_HOUR, snapshot.fiveHour, fetched),
                append(context, UsageHistory.WEEKLY, snapshot.weekly, fetched),
                append(context, UsageHistory.MONTHLY, snapshot.monthly, fetched));
    }

    private static UsageHistory append(Context context, String kind, UsageWindow window,
            long observedAtMillis) {
        if (window == null) return null;
        return AppPreferences.loadUsageHistory(context, kind).append(window, observedAtMillis);
    }
}
