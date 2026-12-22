package com.foobnix.drive.kosync;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.foobnix.android.utils.LOG;

/** Sends the positions of books left; tried again until the server has answered. */
public class KosyncWorker extends Worker {

    public KosyncWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull @Override public Result doWork() {
        try {
            return Kosync.sync(getApplicationContext()).send() == KosyncSync.Sent.LATER ? Result.retry() : Result.success();
        } catch (Exception e) {
            LOG.e(e);
            // Not a failure: that would take the work queued behind this one with it
            return Result.success();
        }
    }
}
