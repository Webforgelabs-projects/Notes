package app.polya.notes;

import android.app.job.JobScheduler;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class BackupJob {
    static final int EVERY_LAUNCH=0, TWELVE_HOURS=-12;
    private static boolean launchCheck;
    private static final int JOB=302, LEGACY_RETRY=303;
    private static final long FIRST_RETRY=TimeUnit.MINUTES.toMillis(15), MAX_RETRY=TimeUnit.HOURS.toMillis(2);
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static Run active;
    private static MainActivity foreground;
    private static Runnable listener, scheduled;
    private static BooleanSupplier prepare;

    private static final class Run {
        volatile boolean started, stopped;
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("automatic-backup",Context.MODE_PRIVATE);
    }

    static boolean enabled(Context context) { return prefs(context).getBoolean("enabled",false); }
    static String destination(Context context) { return prefs(context).getString("tree",""); }
    static int days(Context context) { return normalizeDays(prefs(context).getInt("days",1)); }

    static int normalizeDays(int days) {
        switch (days) {
            case EVERY_LAUNCH: case TWELVE_HOURS: case 1: case 3: case 7: return days;
            case 5: return 3;
            default: return 1;
        }
    }
    static boolean active() { return active!=null; }
    static void resume(MainActivity activity,BooleanSupplier beforeSnapshot,Runnable observer) {
        foreground=activity;
        launchCheck=true;
        SharedPreferences values=prefs(activity);
        int saved=values.getInt("days",1);
        if (normalizeDays(saved)!=saved) values.edit().putInt("days",normalizeDays(saved)).apply();
        prepare=beforeSnapshot;
        listener=observer;
        cancelLegacyJobs(activity);
        schedule(activity);
    }

    static void pause(MainActivity activity) {
        if (foreground!=activity) return;
        foreground=null;
        if (active!=null && !active.started) active.stopped=true;
        prepare=null;
        listener=null;
        cancelSchedule();
    }

    private static void cancelLegacyJobs(Context context) {
        JobScheduler scheduler=context.getSystemService(JobScheduler.class);
        scheduler.cancel(JOB);
        scheduler.cancel(LEGACY_RETRY);
    }

    private static void cancelSchedule() {
        if (scheduled!=null) MAIN.removeCallbacks(scheduled);
        scheduled=null;
    }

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
        launchCheck=true;
        schedule(context);
    }

    static void interval(Context context,int interval) {
        prefs(context).edit().putInt("days",interval).apply();
        launchCheck=true;
        schedule(context);
    }

    static void disable(Context context) {
        prefs(context).edit().putBoolean("enabled",false).putString("epoch",UUID.randomUUID().toString()).apply();
        if (active!=null) active.stopped=true;
        cancelSchedule();
    }

    static long dueAt(long now,long lastCheck,int days,long retryAt,boolean manual) {
        if (manual) return 0;
        if (retryAt>now && retryAt-now<=MAX_RETRY) return retryAt;
        if (retryAt!=0 || lastCheck<=0 || lastCheck>now) return 0;
        int period=normalizeDays(days);
        if (period==EVERY_LAUNCH) return Long.MAX_VALUE;
        long next=lastCheck+(period==TWELVE_HOURS ? TimeUnit.HOURS.toMillis(12) : TimeUnit.DAYS.toMillis(period));
        return next>now ? next : 0;
    }

    private static long dueAt(SharedPreferences values,long now) {
        int interval=normalizeDays(values.getInt("days",1));
        long retry=values.getLong("retryAt",0);
        return dueAt(now,values.getLong("checkedAt",values.getLong("last",0)),interval,retry,
            values.getBoolean("requested",false) || (interval==EVERY_LAUNCH && launchCheck && retry==0));
    }

    private static void schedule(Context context) {
        cancelSchedule();
        if (foreground==null || !enabled(context) || destination(context).isEmpty() || active!=null) return;
        SharedPreferences values=prefs(context);
        String state=values.getString("status","");
        if (state.equals("permission") || state.equals("conflict")) return;
        long now=System.currentTimeMillis();
        long due=dueAt(values,now);
        if (due==Long.MAX_VALUE) return;
        scheduled=() -> {
            scheduled=null;
            if (foreground==null) return;
            if (dueAt(values,System.currentTimeMillis())!=0) schedule(context);
            else if (prepare.getAsBoolean()) start(context.getApplicationContext());
            else {
                scheduled=() -> schedule(context);
                MAIN.postDelayed(scheduled,2000);
            }
        };
        MAIN.postDelayed(scheduled,due==0 ? 0 : Math.max(0,due-now));
    }

    static void protectionChanged(Context context) {
        prefs(context).edit().remove("revision").remove("checkedAt").remove("retryAt").remove("status")
            .putBoolean("requested",true).apply();
        schedule(context);
    }

    static void manual(Context context) {
        if (!enabled(context) || active!=null) return;
        prefs(context).edit().putBoolean("requested",true).remove("status").apply();
        schedule(context);
    }

    private static void start(Context context) {
        SharedPreferences values=prefs(context);
        String tree=destination(context), owner=values.getString("owner","");
        String epoch=values.getString("epoch","");
        boolean manual=values.getBoolean("requested",false);
        launchCheck=false;
        Run run=new Run();
        active=run;
        changed();
        MainActivity.IO.execute(() -> {
            AutomaticBackup.Result result=null;
            String status;
            try {
                run.started=true;
                if (run.stopped) throw new CancellationException();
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
                        if (completed.written) edit.putLong("last",now);
                    } else if (outcome.equals("unavailable")) {
                        int failures=Math.min(4,values.getInt("failures",0)+1);
                        edit.putInt("failures",failures).putLong("retryAt",now+Math.min(MAX_RETRY,FIRST_RETRY<<(failures-1)));
                    }
                    edit.apply();
                }
                active=null;
                if (foreground!=null) schedule(foreground);
                changed();
            });
        });
    }
}
