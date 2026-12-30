package ph.sti.elmscache;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Network-constrained daily GitHub release check. */
public final class UpdateCheckJobService extends JobService {
    @Override
    public boolean onStartJob(JobParameters params) {
        UpdateChecker.check(getApplicationContext(), false, () -> jobFinished(params, false));
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
