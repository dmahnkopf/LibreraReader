package com.foobnix.drive.kosync;

import android.content.Context;

import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import com.foobnix.android.utils.LOG;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** The one {@link KosyncSync} of the app, and the work that sends what it has written down. */
public final class Kosync {

    /** A product name, the same in every language. */
    public static final String NAME = "KOReader (kosync)";
    private static final String STATE_FILE = "kosync-state.json";
    private static final String WORK = "kosync-send";

    static final ExecutorService executor = Executors.newSingleThreadExecutor(r -> new Thread(r, "@T Kosync"));

    private static KosyncSync sync;

    private Kosync() {
    }

    static synchronized KosyncSync sync(Context context) {
        if (sync == null) {
            final Context c = context.getApplicationContext();
            final KosyncAccount account = KosyncAccount.get(c);
            sync = new KosyncSync(new File(c.getFilesDir(), STATE_FILE), account, account.client(), () -> account.save(c));
        }
        return sync;
    }

    /** Takes over an account just signed in to, or switched on or off. */
    static synchronized void change(Context c, KosyncAccount account) {
        if (!KosyncAccount.get(c).server.equals(account.server)) {
            // What is to be sent and was answered is about the other server
            new File(c.getFilesDir(), STATE_FILE).delete();
        }
        account.save(c);
        sync = null;
    }

    /** Sends in the background as soon as there is a connection, also after the app is gone. */
    static void sendSoon(Context c) {
        try {
            WorkManager.getInstance(c).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE,
                    new OneTimeWorkRequest.Builder(KosyncWorker.class)
                            .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                            .build());
        } catch (Exception e) {
            LOG.e(e);
        }
    }
}
