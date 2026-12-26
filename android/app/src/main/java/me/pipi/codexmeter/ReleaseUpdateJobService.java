package me.pipi.codexmeter;

import android.app.job.JobParameters;
import android.app.job.JobService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

/** Executes persisted release checks without keeping an Activity alive. */
public final class ReleaseUpdateJobService extends JobService {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ConcurrentMap<Integer, JobRun> active = new ConcurrentHashMap<>();

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!UpdatePreferences.automaticChecks(this)) {
            DiagnosticLog.info(this, "scheduler", "release_job_skipped_disabled");
            return false;
        }
        DiagnosticLog.info(this, "scheduler", "release_job_started",
                "job_id", params.getJobId());
        JobRun run = new JobRun(params);
        JobRun previous = active.put(params.getJobId(), run);
        if (previous != null) previous.task.cancel(true);
        try {
            executor.execute(run.task);
        } catch (RuntimeException exception) {
            active.remove(params.getJobId(), run);
            run.task.cancel(true);
            throw exception;
        }
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        DiagnosticLog.warn(this, "scheduler", "release_job_stopped",
                "job_id", params.getJobId());
        JobRun run = active.remove(params.getJobId());
        if (run != null) run.task.cancel(true);
        return UpdatePreferences.automaticChecks(this);
    }

    @Override
    public void onDestroy() {
        for (JobRun run : active.values()) {
            if (active.remove(run.params.getJobId(), run)) run.task.cancel(true);
        }
        executor.shutdownNow();
        super.onDestroy();
    }

    private final class JobRun implements Runnable {
        private final JobParameters params;
        private final FutureTask<Void> task = new FutureTask<>(this, null);

        JobRun(JobParameters params) {
            this.params = params;
        }

        @Override
        public void run() {
            boolean retry = false;
            try {
                ReleaseUpdateClient.check(getApplicationContext());
            } catch (Exception exception) {
                if (active.get(params.getJobId()) == this) {
                    DiagnosticLog.error(getApplicationContext(), "scheduler",
                            "release_job_failed", exception, "job_id", params.getJobId());
                    retry = true;
                }
            } finally {
                // A stopped or replaced check no longer owns the completion callback.
                if (active.remove(params.getJobId(), this)) jobFinished(params, retry);
            }
        }
    }
}
