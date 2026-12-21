package com.cassette.recorder;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Фоновая задача отправки. Запускается, когда есть сеть; работает в отдельном потоке. */
public class SyncJob extends JobService {

    private volatile boolean stopped;

    @Override
    public boolean onStartJob(JobParameters params) {
        stopped = false;
        new Thread(() -> {
            boolean again = Sync.run(getApplicationContext(), () -> stopped);
            if (!stopped) jobFinished(params, again);
        }, "cloud-sync").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        stopped = true; // сеть пропала или система попросила — повторим позже
        return true;
    }
}
