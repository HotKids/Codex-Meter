package me.pipi.codexmeter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.AlarmManager;
import android.app.Application;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.Intent;
import android.os.SystemClock;
import android.view.View;
import android.widget.Chronometer;
import android.widget.FrameLayout;
import android.widget.TextView;
import dev.bennett.codexmeter.UsageSnapshot;
import dev.bennett.codexmeter.UsageWindow;
import java.util.Collections;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlarmManager;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class,
        shadows = SettingsAccountCardTest.InMemoryTokenStore.class)
public class ResetWindowRecoveryTest {
    private static final int IMMEDIATE = 73101;
    private static final int RESET = 73102;
    private Application app;
    private JobScheduler jobs;
    private long fetchedAt;

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        jobs = app.getSystemService(JobScheduler.class);
        jobs.cancelAll();
        ShadowAlarmManager.setAutoSchedule(false);
        SettingsAccountCardTest.InMemoryTokenStore.syntheticTokens = new AuthTokens(
                "synthetic", "synthetic", "", Long.MAX_VALUE, "fixture", "fixture@example.test");
        AppPreferences.setAutomaticRefresh(app, false);
        AppPreferences.setRefreshMinutes(app, 30);
        UpdatePreferences.setAutomaticChecks(app, false);
        fetchedAt = System.currentTimeMillis() - 600_000L;
    }

    @After
    public void tearDown() {
        jobs.cancelAll();
        SettingsAccountCardTest.InMemoryTokenStore.syntheticTokens = null;
    }

    @Test
    public void bootRestoresNextRefreshWithoutEnablingNotifications() {
        assertFalse(ResetAlertPreferences.enabled(app));
        save(new UsageWindow(10, 18_000, 3_600, 0), null);
        long before = System.currentTimeMillis();
        new BootReceiver().onReceive(app, new Intent(Intent.ACTION_BOOT_COMPLETED));
        JobInfo job = jobs.getPendingJob(RESET);
        assertNotNull(job);
        assertEquals("reset", RefreshScheduler.reason(job.getExtras()));
        long deadline = fetchedAt + 3_605_000L;
        assertTrue(job.getMinLatencyMillis() >= deadline - System.currentTimeMillis());
        assertTrue(job.getMinLatencyMillis() <= deadline - before);
        assertTrue(alarms().isEmpty());
    }

    @Test
    public void packageUpgradeDoesNotScheduleFromSignedOutCache() {
        save(new UsageWindow(10, 18_000, 3_600, 0), null);
        SettingsAccountCardTest.InMemoryTokenStore.syntheticTokens = null;
        new BootReceiver().onReceive(app, new Intent(Intent.ACTION_MY_PACKAGE_REPLACED));
        assertNull(jobs.getPendingJob(RESET));
    }

    @Test
    public void monthlyReminderUsesObservationTimeAndSkipsExpiredWindows() {
        ResetAlertPreferences.save(app, ResetAlertPreferences.STYLE_NOTIFICATION,
                ResetAlertPreferences.METRIC_BOTH, 25);
        UsageSnapshot snapshot = new UsageSnapshot("free", true, false,
                new UsageWindow(10, 18_000, 60, 0), null,
                new UsageWindow(30, 2_592_000, 3_600, 0), Collections.emptyList(), null, 0,
                fetchedAt);
        ResetAlertScheduler.scheduleFromSnapshot(app, snapshot);
        assertEquals(1, alarms().size());
        ShadowAlarmManager.ScheduledAlarm alarm = alarms().get(0);
        Intent pending = Shadows.shadowOf(alarm.operation).getSavedIntent();
        assertEquals(ResetAlertScheduler.WINDOW_MONTHLY,
                pending.getStringExtra(ResetAlertScheduler.EXTRA_METRIC));
        assertEquals(fetchedAt + 3_600_000L,
                pending.getLongExtra(ResetAlertScheduler.EXTRA_RESET_AT, 0L));
        assertEquals(fetchedAt + 3_603_000L, alarm.getTriggerAtMs());
    }

    @Test
    public void receiverIgnoresSupersededResetButAcceptsMatchingOne() {
        ResetAlertPreferences.save(app, ResetAlertPreferences.STYLE_NOTIFICATION,
                ResetAlertPreferences.METRIC_BOTH, 25);
        save(null, new UsageWindow(10, 604_800, 600, 0));
        Intent intent = new Intent(AppConstants.ACTION_RESET_ALERT)
                .putExtra(ResetAlertScheduler.EXTRA_METRIC, ResetAlertScheduler.WINDOW_WEEKLY)
                .putExtra(ResetAlertScheduler.EXTRA_RESET_AT, fetchedAt);
        ResetAlertReceiver receiver = new ResetAlertReceiver();
        receiver.onReceive(app, intent);
        assertNull(jobs.getPendingJob(IMMEDIATE));
        receiver.onReceive(app, intent.putExtra(ResetAlertScheduler.EXTRA_RESET_AT,
                fetchedAt + 600_000L));
        assertNotNull(jobs.getPendingJob(IMMEDIATE));
    }

    @Test
    public void lockBarsAndCombinedCountdownUseEarliestEffectiveReset() {
        long explicit = (fetchedAt + 7_200_000L) / 1000L;
        save(new UsageWindow(10, 18_000, 3_600, 0), new UsageWindow(25, 604_800, 900, explicit));
        long before = System.currentTimeMillis();
        View bars = lock(SamsungLockWidgetSupport.Style.BARS);
        assertCountdown(bars, R.id.lock_primary_countdown, fetchedAt + 3_600_000L, before);
        assertCountdown(bars, R.id.lock_secondary_countdown, explicit * 1000L, before);
        assertCountdown(lock(SamsungLockWidgetSupport.Style.NUMBERS), R.id.lock_countdown,
                fetchedAt + 3_600_000L, before);
    }

    @Test
    public void expiredLockValueKeepsItsSlotAndUnknownDeadlineKeepsItsValue() {
        save(new UsageWindow(99, 18_000, 300, 0), new UsageWindow(25, 604_800, 0, 0));
        View bars = lock(SamsungLockWidgetSupport.Style.BARS);
        assertEquals("—", ((TextView) bars.findViewById(R.id.lock_bar_primary_value)).getText());
        assertEquals("75", ((TextView) bars.findViewById(R.id.lock_bar_secondary_value)).getText());
        assertEquals(View.GONE, bars.findViewById(R.id.lock_primary_countdown).getVisibility());
        assertEquals(View.GONE, bars.findViewById(R.id.lock_secondary_countdown).getVisibility());
        View dial = SamsungLockWidgetSupport.buildViews(app, null, 0,
                SamsungLockWidgetSupport.Shape.SQUARE, SamsungLockWidgetSupport.Style.DIALS,
                SamsungLockWidgetSupport.Metric.FIVE_HOUR).apply(app, new FrameLayout(app));
        assertEquals(app.getString(R.string.dashboard_lock_single_five_hour, "—"),
                dial.getContentDescription().toString());
    }

    private void save(UsageWindow fiveHour, UsageWindow weekly) {
        assertTrue(AppPreferences.saveSnapshot(app,
                new UsageSnapshot("plus", true, false, fiveHour, weekly, fetchedAt)));
    }

    private List<ShadowAlarmManager.ScheduledAlarm> alarms() {
        return Shadows.shadowOf(app.getSystemService(AlarmManager.class)).getScheduledAlarms();
    }

    private View lock(SamsungLockWidgetSupport.Style style) {
        return SamsungLockWidgetSupport.buildViews(app, SamsungLockWidgetSupport.Shape.WIDE, style)
                .apply(app, new FrameLayout(app));
    }

    private static void assertCountdown(View root, int id, long resetAt, long before) {
        Chronometer countdown = root.findViewById(id);
        assertEquals(View.VISIBLE, countdown.getVisibility());
        long remaining = countdown.getBase() - SystemClock.elapsedRealtime();
        assertTrue(remaining >= resetAt - System.currentTimeMillis());
        assertTrue(remaining <= resetAt - before);
    }
}
