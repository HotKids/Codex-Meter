package me.pipi.codexmeter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.job.JobParameters;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import androidx.appcompat.app.AlertDialog;
import dev.bennett.codexmeter.DashboardSections;
import dev.bennett.codexmeter.UsageSnapshot;
import dev.bennett.codexmeter.UsageWindow;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowDialog;

/** Uses the production refresh job and redemption flow with only the network and account faked. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class, shadows = {
        SettingsAccountCardTest.InMemoryTokenStore.class, UsageAndCreditRefreshTest.Backend.class,
        UsageSessionCancellationTest.Job.class})
public class UsageAndCreditRefreshTest {
    private Application app;
    private long now;

    @Before
    public void signIn() {
        app = RuntimeEnvironment.getApplication();
        SettingsAccountCardTest.InMemoryTokenStore.syntheticTokens = new AuthTokens(
                "synthetic", "synthetic", "", Long.MAX_VALUE, "account", "user@example.test");
        now = System.currentTimeMillis();
        // Robolectric instruments UsageApi for the HTTP shadow, but the activity uses JVM time.
        android.os.SystemClock.setCurrentTimeMillis(now);
        AppPreferences.completeOnboarding(app);
        AppPreferences.setRefreshOnLaunch(app, false);
        UpdatePreferences.setAutomaticChecks(app, false);
        AppPreferences.saveSnapshot(app, new UsageSnapshot("plus", true, false,
                new UsageWindow(36, 18000L, 3600L, 0L), null, 2, now));
        Backend.requests.clear();
        Backend.listFailures = 0;
        Backend.usageFails = false;
        Backend.outcome = ResetConsumeResult.RESET;
        Backend.payload = null;
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    public void dashboardReceivesBackgroundUsageEvenIfCreditListFails() throws Exception {
        Backend.listFailures = 1;
        var job = Robolectric.buildService(UsageRefreshJobService.class).create();
        try (var dashboard = Robolectric.buildActivity(MainActivity.class).setup()) {
            assertTrue(remaining(dashboard.get()).contains("64%"));
            assertTrue(job.get().onStartJob(Shadow.newInstanceOf(JobParameters.class)));
            awaitWorker(job.get());
            assertTrue(Shadows.shadowOf(job.get()).getIsJobFinished());
            assertEquals(88, AppPreferences.loadSnapshot(app).fiveHour.remainingPercent());
            assertTrue("No usage update broadcast", Shadows.shadowOf(app).getBroadcastIntents()
                    .stream().anyMatch(intent -> AppConstants.ACTION_USAGE_UPDATED.equals(
                            intent.getAction())));
            assertTrue(remaining(dashboard.get()), remaining(dashboard.get()).contains("88%"));
            assertFalse(AppPreferences.getResetCreditsError(app).isEmpty());
        } finally {
            job.destroy();
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    public void missingDetailsExplainServerChoiceAndReloadOnlyOnce() throws Exception {
        Backend.listFailures = 1;
        try (var page = Robolectric.buildActivity(ResetCreditActivity.class).setup()) {
            awaitWorker(page.get());
            Field button = ResetCreditActivity.class.getDeclaredField("useButton");
            button.setAccessible(true);
            assertTrue(((Button) button.get(page.get())).performClick());
            AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
            String message = message(dialog);
            assertTrue(message, message.contains("OpenAI"));
            assertFalse(message, message.contains("最早到期"));
            confirm(dialog, page.get());
            assertFalse(Backend.payload.has("credit_id"));
            assertEquals(List.of("reset_credit_list", "reset_credit_consume", "usage",
                    "reset_credit_list"), Backend.requests);
            assertTrue(page.get().isFinishing());
        }
    }

    @Test
    public void expiryNotificationConfirmsAndUsesSoonestCredit() throws Exception {
        AppPreferences.saveResetCredits(app, new ResetCreditsSnapshot(2,
                List.of(credit("later", now + 120000), credit("first", now + 60000)), now));
        Intent prompt = new Intent(app, ResetCreditActivity.class)
                .putExtra(AppConstants.EXTRA_PROMPT_USE_RESET, true);
        try (var page = Robolectric.buildActivity(ResetCreditActivity.class, prompt).setup()) {
            AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
            assertEquals(app.getString(R.string.alerts_reset_credits_confirm_message),
                    message(dialog));
            confirm(dialog, page.get());
            assertEquals("first", Backend.payload.getString("credit_id"));
            assertEquals(List.of("reset_credit_consume", "usage", "reset_credit_list"),
                    Backend.requests);
            assertEquals(1, AppPreferences.loadResetCredits(app).availableCount);
        }
    }

    @Test
    @Config(qualifiers = "zh-rCN")
    public void undatedCreditUsesIdWithoutPromisingAnExpiryOrder() throws Exception {
        AppPreferences.saveResetCredits(app, new ResetCreditsSnapshot(1,
                List.of(credit("undated", 0)), now));
        Intent prompt = new Intent(app, ResetCreditActivity.class)
                .putExtra(AppConstants.EXTRA_PROMPT_USE_RESET, true);
        try (var page = Robolectric.buildActivity(ResetCreditActivity.class, prompt).setup()) {
            AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
            assertFalse(message(dialog).contains("最早到期"));
            assertFalse(message(dialog).contains("OpenAI"));
            confirm(dialog, page.get());
            assertEquals("undated", Backend.payload.getString("credit_id"));
        }
    }

    @Test
    public void retriesOnlyFailedDetailsAfterAppliedReset() throws Exception {
        Backend.listFailures = 1;
        ResetConsumeResult result = ResetCreditApi.consumeBestAvailable(app);
        assertTrue(result.applied());
        assertEquals("", result.refreshWarning);
        assertEquals(List.of("reset_credit_consume", "usage", "reset_credit_list",
                "reset_credit_list"), Backend.requests);
        assertEquals("", AppPreferences.getResetCreditsError(app));
        assertEquals(1, AppPreferences.loadResetCredits(app).availableCount);
    }

    @Test
    public void failedDetailRetryKeepsSuccessfulRedemptionAndRecordedError() throws Exception {
        Backend.listFailures = 2;
        ResetConsumeResult result = ResetCreditApi.consumeBestAvailable(app);
        assertTrue(result.applied());
        assertFalse(AppPreferences.getResetCreditsError(app).isEmpty());
        assertEquals(88, AppPreferences.loadSnapshot(app).fiveHour.remainingPercent());
        assertEquals(List.of("reset_credit_consume", "usage", "reset_credit_list",
                "reset_credit_list"), Backend.requests);
    }

    @Test
    public void appliedResetStillFetchesDetailsWhenUsageFails() throws Exception {
        Backend.usageFails = true;
        ResetConsumeResult result = ResetCreditApi.consumeBestAvailable(app);
        assertTrue(result.applied());
        assertEquals(app.getString(R.string.auth_reset_usage_reload_failed), result.refreshWarning);
        assertEquals(List.of("reset_credit_consume", "usage", "reset_credit_list"),
                Backend.requests);
        assertEquals(1, AppPreferences.loadResetCredits(app).availableCount);
    }

    @Test
    public void unappliedResetOnlyRefreshesCredits() throws Exception {
        Backend.outcome = ResetConsumeResult.NOTHING_TO_RESET;
        assertFalse(ResetCreditApi.consumeBestAvailable(app).applied());
        assertEquals(List.of("reset_credit_consume", "reset_credit_list"), Backend.requests);
    }

    private static String remaining(MainActivity dashboard) {
        ViewGroup card = dashboard.findViewById(R.id.dashboard_content)
                .findViewWithTag(DashboardSections.FIVE_HOUR);
        return card.getChildAt(0).getContentDescription().toString();
    }

    private static String message(AlertDialog dialog) {
        return ((TextView) dialog.findViewById(android.R.id.message)).getText().toString();
    }

    private static RateLimitResetCredit credit(String id, long expiry) {
        return new RateLimitResetCredit(id, "both", "available", 0, expiry, "", "");
    }

    private static void confirm(AlertDialog dialog, ResetCreditActivity page) throws Exception {
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        awaitWorker(page);
    }

    private static void awaitWorker(Object owner) throws Exception {
        Field worker = owner.getClass().getDeclaredField("executor");
        worker.setAccessible(true);
        ((ExecutorService) worker.get(owner)).submit(() -> {}).get(10, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Implements(value = UsageApi.class, isInAndroidSdk = false)
    public static class Backend {
        static final List<String> requests = new ArrayList<>();
        static int listFailures;
        static boolean usageFails;
        static String outcome;
        static JSONObject payload;

        @Implementation
        protected static UsageApi.Response send(Context context, String operation, String method,
                String url, AuthTokens tokens, byte[] body, boolean logBytes) throws Exception {
            requests.add(operation);
            switch (operation) {
                case "usage":
                    if (usageFails) throw new IOException("offline");
                    return new UsageApi.Response(200, "{\"plan_type\":\"plus\",\"rate_limit\":{"
                            + "\"primary_window\":{\"used_percent\":12,\"limit_window_seconds\":18000,"
                            + "\"reset_after_seconds\":7200}}}");
                case "reset_credit_list":
                    if (listFailures > 0) {
                        listFailures--;
                        throw new IOException("offline");
                    }
                    return new UsageApi.Response(200, "{\"credits\":[],\"available_count\":1}");
                case "reset_credit_consume":
                    payload = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    return new UsageApi.Response(200, "{\"code\":\"" + outcome + "\"}");
                default:
                    throw new AssertionError(operation);
            }
        }
    }
}
