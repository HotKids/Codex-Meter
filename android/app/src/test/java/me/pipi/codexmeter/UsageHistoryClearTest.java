package me.pipi.codexmeter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import androidx.appcompat.app.AlertDialog;
import dev.bennett.codexmeter.UsageHistory;
import dev.bennett.codexmeter.UsageSnapshot;
import dev.bennett.codexmeter.UsageWindow;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class UsageHistoryClearTest {
    private final Context app = RuntimeEnvironment.getApplication();
    private final CountDownLatch read = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);

    @Test
    public void clearingWhileRecordingInvalidatesTheWholeSampleAndAllowsNewOnes() throws Exception {
        UsageHistoryRecorder.record(app, snapshot(36, 0));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ActivityController<UsageHistoryActivity> controller = Robolectric
                .buildActivity(UsageHistoryActivity.class).setup()) {
            UsageHistoryActivity activity = controller.get();
            ArrayList<View> buttons = new ArrayList<>();
            activity.getWindow().getDecorView().findViewsWithText(buttons,
                    activity.getString(R.string.dashboard_history_clear), View.FIND_VIEWS_WITH_TEXT);
            assertEquals(1, buttons.size());
            assertTrue(buttons.get(0).performClick());
            AlertDialog dialog = (AlertDialog) ShadowDialog.getLatestDialog();
            Future<?> writer = worker.submit(() -> {
                synchronized (UsageApi.NETWORK_LOCK) {
                    UsageApi.session().commit(() -> UsageHistoryRecorder.record(
                            pausedAfterReadingHistory(), snapshot(44, 1)));
                }
                return null;
            });
            assertTrue(read.await(5, TimeUnit.SECONDS));
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(AppPreferences.loadUsageHistory(app, UsageHistory.FIVE_HOUR).samples.isEmpty());
            resume.countDown();
            writer.get(5, TimeUnit.SECONDS);

            UsageHistoryRecorder.record(app, snapshot(57, 2));
            for (String kind : new String[] {
                    UsageHistory.FIVE_HOUR, UsageHistory.WEEKLY, UsageHistory.MONTHLY}) {
                UsageHistory history = AppPreferences.loadUsageHistory(app, kind);
                assertEquals(kind, 1, history.samples.size());
                assertEquals(57, history.samples.get(0).usedPercent);
            }
        } finally {
            resume.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private Context pausedAfterReadingHistory() {
        return new ContextWrapper(app) {
            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                SharedPreferences prefs = super.getSharedPreferences(name, mode);
                return (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> {
                            Object result = method.invoke(prefs, args);
                            if ("getString".equals(method.getName())
                                    && "usage_history_five_hour".equals(args[0])) {
                                read.countDown();
                                assertTrue(resume.await(8, TimeUnit.SECONDS));
                            }
                            return result;
                        });
            }
        };
    }

    private static UsageSnapshot snapshot(int used, int minutes) {
        return new UsageSnapshot("plus", true, false,
                new UsageWindow(used, 18_000L, 3600L, 0L),
                new UsageWindow(used, 604_800L, 3600L, 0L),
                new UsageWindow(used, 2_592_000L, 3600L, 0L),
                null, null, 0, UsageCardFixtures.NOW + TimeUnit.MINUTES.toMillis(minutes));
    }
}
