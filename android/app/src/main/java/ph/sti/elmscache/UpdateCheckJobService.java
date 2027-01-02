package ph.sti.elmscache;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Network-constrained daily GitHub release check. */
public final class UpdateCheckJobService extends JobService {
    // true = async; jobFinished() fires from the completion callback.
    @Override
    public boolean onStartJob(JobParameters params) {
        UpdateChecker.check(getApplicationContext(), false, () -> jobFinished(params, false));
        return true;
    }

    // true = reschedule if preempted.
    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
