package app.polya.notes;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.lang.ref.WeakReference;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public final class TrashCleanup extends JobService {
    private static final int ID=301;
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static WeakReference<MainActivity> listener=new WeakReference<>(null);
    private Future<?> running;
    private int generation;

    static void schedule(Context context) {
        JobScheduler jobs=context.getSystemService(JobScheduler.class);
        if (jobs.getPendingJob(ID)!=null) return;
        JobInfo daily=new JobInfo.Builder(ID,new ComponentName(context,TrashCleanup.class))
            .setPersisted(true).setPeriodic(TimeUnit.DAYS.toMillis(1),TimeUnit.HOURS.toMillis(6)).build();
        jobs.schedule(daily);
    }

    static void listen(MainActivity activity) { listener=new WeakReference<>(activity); }

    static void unlisten(MainActivity activity) {
        if (listener.get()==activity) listener.clear();
    }

    static boolean prune(Context context) {
        try (NotesStore store=new NotesStore(context)) {
            Set<String> expired=store.pruneTrash(System.currentTimeMillis());
            if (!expired.isEmpty()) MAIN.post(() -> {
                MainActivity activity=listener.get();
                if (activity!=null) activity.expiredTrash(expired);
            });
            return true;
        } catch (Exception error) {
            android.util.Log.w("Polya","Trash cleanup could not finish");
            return false;
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        int request=++generation;
        running=MainActivity.IO.submit(() -> {
            boolean success=prune(getApplicationContext());
            MAIN.post(() -> {
                if (generation!=request) return;
                running=null;
                jobFinished(params,!success);
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        generation++;
        if (running!=null) running.cancel(false);
        running=null;
        return true;
    }
}
