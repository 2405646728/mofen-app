package com.molin.mofen;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.os.Handler;
import android.os.Looper;

/**
 * 夜间备份任务。JobScheduler 会尽量在 2:05 之后、联网时执行。
 */
public class CloudSyncJobService extends JobService {

    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public boolean onStartJob(final JobParameters params) {
        if (!CloudSync.isConfigured(this)) {
            CloudSync.scheduleNext(this, true);
            jobFinished(params, false);
            return false;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                CloudSync.sync(getApplicationContext());
                main.post(new Runnable() {
                    @Override public void run() {
                        jobFinished(params, false);
                        CloudSync.scheduleNext(getApplicationContext(), true);
                    }
                });
            }
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
