package me.pipi.codexmeter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.Context;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowJobService;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class, shadows = {
        WidgetRefreshStatusTest.Job.class, ReleaseUpdateJobServiceTest.ReleaseServer.class,
        ReleaseUpdateJobServiceTest.Completions.class})
public class ReleaseUpdateJobServiceTest {
    private ServiceController<ReleaseUpdateJobService> controller;
    private ReleaseUpdateJobService service;
    private JobParameters initial;
    private JobParameters periodic;

    @Before
    public void scheduleChecks() {
        Context app = RuntimeEnvironment.getApplication();
        UpdatePreferences.setAutomaticChecks(app, true);
        assertTrue(ReleaseUpdateScheduler.ensureScheduled(app));
        JobScheduler jobs = app.getSystemService(JobScheduler.class);
        initial = parameters(jobs.getPendingJob(73401));
        periodic = parameters(jobs.getPendingJob(73400));
        ReleaseServer.calls.set(0);
        ReleaseServer.started = new CountDownLatch(1);
        ReleaseServer.interrupted = new CountDownLatch(1);
        ReleaseServer.release = new CountDownLatch(1);
        Completions.finished.clear();
        controller = Robolectric.buildService(ReleaseUpdateJobService.class).create();
        service = controller.get();
    }

    @After
    public void stopChecks() {
        ReleaseServer.release.countDown();
        controller.destroy();
        WidgetRefreshStatusTest.Job.jobs.clear();
    }

    @Test
    public void overlappingChecksBothReportCompletion() throws Exception {
        startBoth(2);
        ReleaseServer.release.countDown();
        assertTrue(Completions.expected.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(initial, periodic), Completions.finished);
    }

    @Test
    public void stoppingInitialLeavesPeriodicCheckQueued() throws Exception {
        JobParameters stop = parameters(WidgetRefreshStatusTest.Job.jobs.get(initial));
        startBoth(1);
        assertTrue(service.onStopJob(stop));
        assertTrue(ReleaseServer.interrupted.await(5, TimeUnit.SECONDS));
        assertTrue(Completions.expected.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(periodic), Completions.finished);
        assertEquals(2, ReleaseServer.calls.get());
    }

    private void startBoth(int completions) throws Exception {
        Completions.expected = new CountDownLatch(completions);
        assertTrue(service.onStartJob(initial));
        assertTrue(ReleaseServer.started.await(5, TimeUnit.SECONDS));
        assertTrue(service.onStartJob(periodic));
    }

    private static JobParameters parameters(JobInfo job) {
        JobParameters params = Shadow.newInstanceOf(JobParameters.class);
        WidgetRefreshStatusTest.Job.jobs.put(params, job);
        return params;
    }

    @Implements(value = ReleaseUpdateClient.class, isInAndroidSdk = false)
    public static class ReleaseServer {
        static final AtomicInteger calls = new AtomicInteger();
        static CountDownLatch started;
        static CountDownLatch interrupted;
        static CountDownLatch release;

        @Implementation
        protected static List<GitHubRelease> check(Context context) throws Exception {
            if (calls.incrementAndGet() == 1) {
                started.countDown();
                try {
                    assertTrue(release.await(8, TimeUnit.SECONDS));
                } catch (InterruptedException stopped) {
                    interrupted.countDown();
                    throw stopped;
                }
            }
            return Collections.emptyList();
        }
    }

    @Implements(JobService.class)
    public static class Completions extends ShadowJobService {
        static final List<JobParameters> finished = new CopyOnWriteArrayList<>();
        static CountDownLatch expected;

        @Override
        @Implementation
        protected void jobFinished(JobParameters params, boolean retry) {
            finished.add(params);
            expected.countDown();
        }
    }
}
