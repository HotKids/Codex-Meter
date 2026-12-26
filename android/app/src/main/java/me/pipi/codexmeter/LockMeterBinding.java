package me.pipi.codexmeter;

import dev.bennett.codexmeter.UsageSnapshot;
import dev.bennett.codexmeter.UsageWindow;
import dev.bennett.codexmeter.WidgetMeters;

import android.content.Context;
import java.util.ArrayList;
import java.util.List;

/**
 * The usage meters a Samsung lock widget shows in its (at most two) slots. The primary slot is
 * always filled; the secondary one is {@code null} for single-meter widgets.
 */
final class LockMeterBinding {
    /** One meter as drawn on a lock widget face. */
    static final class Slot {
        final String label;
        /** Remaining percent clamped to 0-100, or -1 when the window is unknown. */
        final int remaining;
        final long resetAtMillis;
        final int iconRes;

        Slot(String label, int remaining, long resetAtMillis, int iconRes) {
            this.label = label;
            this.remaining = remaining;
            this.resetAtMillis = resetAtMillis;
            this.iconRes = iconRes;
        }
    }

    final Slot primary;
    final Slot secondary;
    final int primaryRemaining;
    final int secondaryRemaining;
    final boolean showPrimary;
    final boolean showSecondary;
    /** Face labels used when a slot is empty. */
    private final String defaultPrimaryLabel;
    private final String defaultSecondaryLabel;

    private LockMeterBinding(Context context, Slot primary, Slot secondary) {
        this.defaultPrimaryLabel = context.getString(R.string.dashboard_lock_face_five_hour);
        this.defaultSecondaryLabel = context.getString(R.string.dashboard_lock_face_weekly);
        this.primary = primary;
        this.secondary = secondary;
        this.showPrimary = primary != null;
        this.showSecondary = secondary != null;
        this.primaryRemaining = primary == null ? -1 : primary.remaining;
        this.secondaryRemaining = secondary == null ? -1 : secondary.remaining;
    }

    /** Resolves the widget's saved meter selection against what the snapshot offers. */
    static LockMeterBinding bind(Context context, UsageSnapshot snapshot,
            LockWidgetOptions options) {
        List<String> available = WidgetMeters.availableKeys(snapshot);
        String metricMode = options == null ? WidgetOptions.METRIC_BOTH : options.metricMode;
        String visibleCsv = options == null ? "" : options.effectiveVisibleMeters();
        List<String> usageKeys = new ArrayList<>();
        for (String key : WidgetMeters.resolveVisibleForWidget(visibleCsv, available, metricMode)) {
            if (WidgetMeters.FIVE_HOUR.equals(key) || WidgetMeters.WEEKLY.equals(key)) {
                usageKeys.add(key);
            }
        }
        usageKeys = new ArrayList<>(WidgetMeters.cap(usageKeys, WidgetMeters.lockSlotCapacity()));
        if (usageKeys.isEmpty()) {
            usageKeys.add(WidgetMeters.FIVE_HOUR);
        }
        long now = System.currentTimeMillis();
        Slot primary = slot(context, usageKeys.get(0), snapshot, now);
        Slot secondary = usageKeys.size() > 1
                ? slot(context, usageKeys.get(1), snapshot, now) : null;
        return new LockMeterBinding(context, primary, secondary);
    }

    boolean singleMetric() {
        return showPrimary && !showSecondary;
    }

    String primaryLabel() {
        return primary == null ? defaultPrimaryLabel : primary.label;
    }

    String secondaryLabel() {
        return secondary == null ? defaultSecondaryLabel : secondary.label;
    }

    int primaryIconRes() {
        return primary == null ? R.drawable.ic_ms_schedule : primary.iconRes;
    }

    int secondaryIconRes() {
        return secondary == null ? R.drawable.ic_ms_calendar_today : secondary.iconRes;
    }

    static Slot slot(Context context, String key, UsageSnapshot snapshot, long now) {
        long fetchedAt = snapshot == null ? 0L : snapshot.fetchedAtMillis;
        UsageWindow window = PhoneUsageWindows.currentWindow(
                WidgetMeters.meterWindow(key, snapshot), fetchedAt, now);
        int remaining = window == null ? -1 : window.remainingPercent();
        long resetAt = window == null ? 0L : window.effectiveResetAtMillis(fetchedAt);
        if (WidgetMeters.FIVE_HOUR.equals(key)) {
            return new Slot(context.getString(R.string.dashboard_lock_face_five_hour),
                    remaining, resetAt, R.drawable.ic_ms_schedule);
        }
        if (WidgetMeters.WEEKLY.equals(key)) {
            String label = context.getString(WidgetMeters.weeklyMeterIsMonthly(snapshot)
                    ? R.string.dashboard_lock_face_monthly : R.string.dashboard_lock_face_weekly);
            return new Slot(label, remaining, resetAt, R.drawable.ic_ms_calendar_today);
        }
        throw new IllegalArgumentException("Unsupported lock widget meter: " + key);
    }
}
