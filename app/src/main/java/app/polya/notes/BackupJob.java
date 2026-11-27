package app.polya.notes;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

public final class BackupJob extends JobService {
    private static final int JOB=302, LEGACY_RETRY=303;
    private static final long FIRST_RETRY=TimeUnit.MINUTES.toMillis(15), MAX_RETRY=TimeUnit.HOURS.toMillis(2);
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static Run active;
    private static Runnable listener;

    private static final class Run {
        final int jobId;
        volatile boolean stopped;

        Run(int jobId) { this.jobId=jobId; }
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("automatic-backup",MODE_PRIVATE);
    }

    static boolean enabled(Context context) { return prefs(context).getBoolean("enabled",false); }
    static String destination(Context context) { return prefs(context).getString("tree",""); }
    static int days(Context context) { return prefs(context).getInt("days",1); }
    static boolean active() { return active!=null; }
    static void observe(Runnable callback) { listener=callback; }

    private static void changed() {
        if (listener!=null) listener.run();
    }

    static void setDestination(Context context,Uri tree,String label,int interval) throws IOException {
        SharedPreferences values=prefs(context);
        String owner=values.getString("owner","");
        if (owner.isEmpty()) owner=UUID.randomUUID().toString();
        if (!values.edit().putBoolean("enabled",true).putString("tree",tree.toString())
            .putString("label",label).putString("owner",owner).putInt("days",interval)
            .putString("epoch",UUID.randomUUID().toString()).remove("last").remove("checkedAt")
            .remove("commit").remove("revision").remove("retryAt").remove("failures").remove("requested").remove("status").commit())
            throw new IOException("Could not save backup settings");
        schedule(context,true);
    }

    static void interval(Context context,int interval) {
        prefs(context).edit().putInt("days",interval).apply();
        schedule(context,false);
    }

    static void disable(Context context) {
        prefs(context).edit().putBoolean("enabled",false).putString("epoch",UUID.randomUUID().toString()).apply();
        JobScheduler scheduler=context.getSystemService(JobScheduler.class);
        scheduler.cancel(JOB);
        scheduler.cancel(LEGACY_RETRY);
    }

    static long dueAt(long now,long lastCheck,int days,long retryAt,boolean manual) {
        if (manual) return 0;
        if (retryAt>now && retryAt-now<=MAX_RETRY) return retryAt;
        if (retryAt!=0 || lastCheck<=0 || lastCheck>now) return 0;
        long next=lastCheck+TimeUnit.DAYS.toMillis(days);
        return next>now ? next : 0;
    }

    private static long dueAt(SharedPreferences values,long now) {
        return dueAt(now,values.getLong("checkedAt",values.getLong("last",0)),values.getInt("days",1),
            values.getLong("retryAt",0),values.getBoolean("requested",false));
    }

    static void schedule(Context context,boolean replace) {
        SharedPreferences values=prefs(context);
        if (!enabled(context) || destination(context).isEmpty() || active!=null) return;
        JobScheduler scheduler=context.getSystemService(JobScheduler.class);
        if (scheduler.getPendingJob(LEGACY_RETRY)!=null) scheduler.cancel(LEGACY_RETRY);
        String state=values.getString("status","");
        if (state.equals("permission") || state.equals("conflict")) {
            scheduler.cancel(JOB);
            return;
        }
        long now=System.currentTimeMillis();
        long due=dueAt(values,now);
        JobInfo existing=scheduler.getPendingJob(JOB);
        if (!replace && existing!=null && !existing.isPeriodic()
            && existing.getExtras().getLong("due",-1)==due
            && values.getString("epoch","").equals(existing.getExtras().getString("epoch"))) return;
        PersistableBundle extras=new PersistableBundle();
        extras.putLong("due",due);
        extras.putString("epoch",values.getString("epoch",""));
        JobInfo.Builder job=new JobInfo.Builder(JOB,new ComponentName(context,BackupJob.class))
            .setPersisted(true).setExtras(extras).setMinimumLatency(due==0 ? 0 : Math.max(0,due-now))
            .setBackoffCriteria(FIRST_RETRY,JobInfo.BACKOFF_POLICY_EXPONENTIAL);
        if (due==0) job.setOverrideDeadline(0);
        if (scheduler.schedule(job.build())!=JobScheduler.RESULT_SUCCESS)
            values.edit().putString("status","schedule").apply();
    }

    static void manual(Context context) {
        if (!enabled(context) || active!=null) return;
        prefs(context).edit().putBoolean("requested",true).remove("status").apply();
        schedule(context,true);
    }

    @Override public boolean onStartJob(JobParameters params) {
        SharedPreferences values=prefs(this);
        if (!enabled(this) || destination(this).isEmpty() || active!=null) return false;
        if (params.getJobId()!=JOB || dueAt(values,System.currentTimeMillis())!=0) {
            MAIN.post(() -> schedule(this,true));
            return false;
        }
        Context context=getApplicationContext();
        String tree=destination(context), owner=values.getString("owner","");
        String epoch=values.getString("epoch","");
        boolean manual=values.getBoolean("requested",false);
        Run run=new Run(params.getJobId());
        active=run;
        changed();
        MainActivity.IO.execute(() -> {
            AutomaticBackup.Result result=null;
            String status;
            try {
                Uri uri=Uri.parse(tree);
                boolean permitted=false;
                for (UriPermission grant:context.getContentResolver().getPersistedUriPermissions()) {
                    if (grant.getUri().equals(uri) && grant.isReadPermission() && grant.isWritePermission()) {
                        permitted=true;
                        break;
                    }
                }
                if (!permitted) throw new SecurityException("Backup folder access was revoked");
                result=AutomaticBackup.update(context,uri,owner,manual ? -1 : values.getLong("revision",-1),
                    values.getString("commit",""),new NotesArchive.Progress() {
                        @Override public void check() {
                            if (run.stopped || !epoch.equals(values.getString("epoch","")))
                                throw new CancellationException();
                        }
                        @Override public void update(long done,long total) { check(); }
                    });
                status=result.written ? "saved" : "current";
            } catch (CancellationException canceled) { status=""; }
            catch (SecurityException revoked) { status="permission"; }
            catch (AutomaticBackup.DestinationConflict conflict) { status="conflict"; }
            catch (Exception error) { status="unavailable"; }
            String outcome=status;
            AutomaticBackup.Result completed=result;
            MAIN.post(() -> {
                boolean same=epoch.equals(values.getString("epoch","")) && enabled(context);
                if (same && !run.stopped && !outcome.isEmpty()) {
                    long now=System.currentTimeMillis();
                    SharedPreferences.Editor edit=values.edit().putString("status",outcome).remove("requested");
                    if (completed!=null) {
                        edit.putLong("checkedAt",now).putLong("revision",completed.revision)
                            .putString("commit",completed.commit).remove("failures").remove("retryAt");
                        if (completed.changedDuringWrite) edit.putLong("retryAt",now+FIRST_RETRY);
                        if (completed.written || values.getLong("last",0)==0) edit.putLong("last",now);
                    } else if (outcome.equals("unavailable")) {
                        int failures=Math.min(4,values.getInt("failures",0)+1);
                        edit.putInt("failures",failures).putLong("retryAt",now+Math.min(MAX_RETRY,FIRST_RETRY<<(failures-1)));
                    }
                    edit.apply();
                }
                active=null;
                if (!run.stopped) jobFinished(params,false);
                schedule(context,!run.stopped);
                changed();
            });
        });
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (active!=null && active.jobId==params.getJobId()) active.stopped=true;
        return enabled(this);
    }
}
