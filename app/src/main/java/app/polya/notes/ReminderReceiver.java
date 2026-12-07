package app.polya.notes;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Build;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public final class ReminderReceiver extends BroadcastReceiver {
    static final String ACTION="app.polya.notes.REMINDER";
    static final String NOTE="reminder_note";
    private static final String CHANNEL="note-reminders";
    private static final ThreadPoolExecutor DELIVERY=new ThreadPoolExecutor(
        0,1,10,TimeUnit.SECONDS,new LinkedBlockingQueue<>());
    private static final long GRACE=TimeUnit.HOURS.toMillis(1);

    static long next(String anchor,int repeat,long after) {
        if (anchor.isEmpty() || repeat<0 || repeat>4) return 0;
        try {
            ZoneId zone=ZoneId.systemDefault();
            LocalDateTime start=LocalDateTime.parse(anchor);
            long first=start.atZone(zone).toInstant().toEpochMilli();
            if (first>after) return first;
            if (repeat==0) return 0;
            LocalDateTime threshold=Instant.ofEpochMilli(after).atZone(zone).toLocalDateTime();
            ChronoUnit unit=repeat==1 ? ChronoUnit.DAYS : repeat==2 ? ChronoUnit.WEEKS :
                repeat==3 ? ChronoUnit.MONTHS : ChronoUnit.YEARS;
            long step=Math.max(0,unit.between(start,threshold));
            LocalDateTime candidate=start.plus(step,unit);
            long time=candidate.atZone(zone).toInstant().toEpochMilli();
            return time>after ? time : start.plus(step+1,unit).atZone(zone).toInstant().toEpochMilli();
        } catch (RuntimeException invalid) { return 0; }
    }

    static boolean active(NotesStore.Note note) {
        return note.state!=NotesStore.TRASH && next(note.reminder,note.repeat,System.currentTimeMillis())>0;
    }

    private static PendingIntent operation(Context context,String id,int flags,long due,NotesStore.Note note) {
        Intent intent=new Intent(context,ReminderReceiver.class).setAction(ACTION)
            .setData(Uri.fromParts("graphite-reminder",id,null)).putExtra("due",due);
        if (note!=null) intent.putExtra("anchor",note.reminder).putExtra("repeat",note.repeat);
        return PendingIntent.getBroadcast(context,0,intent,flags|PendingIntent.FLAG_IMMUTABLE);
    }

    static void cancel(Context context,String id) {
        PendingIntent pending=operation(context,id,PendingIntent.FLAG_NO_CREATE,0,null);
        if (pending!=null) {
            context.getSystemService(AlarmManager.class).cancel(pending);
            pending.cancel();
        }
        context.getSystemService(NotificationManager.class).cancel(id,1);
        delivered(context).edit().remove(id).apply();
    }

    private static SharedPreferences delivered(Context context) {
        return context.getSharedPreferences("reminder-delivered",Context.MODE_PRIVATE);
    }

    private static String occurrence(NotesStore.Note note,long due) {
        return note.reminder+"|"+note.repeat+"|"+due;
    }

    static boolean exactAvailable(Context context) {
        return Build.VERSION.SDK_INT<31 || context.getSystemService(AlarmManager.class).canScheduleExactAlarms();
    }

    static void schedule(Context context,NotesStore.Note note) {
        if (note.state==NotesStore.TRASH || note.reminder.isEmpty()) { cancel(context,note.id); return; }
        queue(context,note,next(note.reminder,note.repeat,System.currentTimeMillis()));
    }

    static void refresh(Context context) {
        Context app=context.getApplicationContext();
        DELIVERY.execute(() -> reconcile(app));
    }

    private static void reconcile(Context context) {
        try (NotesStore store=new NotesStore(context)) {
            long now=System.currentTimeMillis();
            for (NotesStore.Note note:store.reminderNotes()) {
                long due=next(note.reminder,note.repeat,now-GRACE);
                if (due>0 && due<=now && !occurrence(note,due).equals(delivered(context).getString(note.id,"")))
                    queue(context,note,due);
                else queue(context,note,next(note.reminder,note.repeat,now));
            }
        } catch (Exception failure) {
            android.util.Log.w("Graphite","Could not restore scheduled reminders");
        }
    }

    private static void queue(Context context,NotesStore.Note note,long due) {
        if (due<=0) {
            PendingIntent pending=operation(context,note.id,PendingIntent.FLAG_NO_CREATE,0,null);
            if (pending!=null) pending.cancel();
            return;
        }
        AlarmManager alarms=context.getSystemService(AlarmManager.class);
        PendingIntent pending=operation(context,note.id,PendingIntent.FLAG_UPDATE_CURRENT,due,note);
        if (exactAvailable(context)) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,due,pending);
                return;
            } catch (SecurityException denied) {
                // The special access can be revoked between the check and scheduling.
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,due,pending);
    }

    static boolean permitted(Context ctx) {
        return ctx.getSystemService(NotificationManager.class).areNotificationsEnabled()
            && (Build.VERSION.SDK_INT<33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            ==android.content.pm.PackageManager.PERMISSION_GRANTED);
    }

    private static void notify(Context context,String id) {
        if (!permitted(context)) return;
        Context localized=AppLanguage.localize(context);
        NotificationManager manager=context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,localized.getString(R.string.ui_reminder_generic),
            NotificationManager.IMPORTANCE_DEFAULT));
        Intent open=new Intent(context,MainActivity.class).setAction(ACTION)
            .setData(Uri.fromParts("graphite-reminder",id,null)).putExtra(NOTE,id)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap=PendingIntent.getActivity(context,0,open,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification notification=new Notification.Builder(context,CHANNEL).setSmallIcon(R.drawable.notification_bell)
            .setContentTitle(localized.getString(R.string.launcher_name))
            .setContentText(localized.getString(R.string.ui_reminder_generic))
            .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(tap).setAutoCancel(true).build();
        manager.notify(id,1,notification);
    }

    private static void finishOccurrence(Context context,NotesStore.Note note,long due,long now) {
        String occurrence=occurrence(note,due);
        if (permitted(context) && !occurrence.equals(delivered(context).getString(note.id,""))) {
            notify(context,note.id);
            delivered(context).edit().putString(note.id,occurrence).apply();
        }
        queue(context,note,next(note.reminder,note.repeat,now));
    }

    @Override public void onReceive(Context context,Intent intent) {
        Context app=context.getApplicationContext();
        PendingResult result=goAsync();
        DELIVERY.execute(() -> {
            try {
                if (!ACTION.equals(intent.getAction())) {
                    reconcile(app);
                    return;
                }
                try (NotesStore store=new NotesStore(app)) {
                    Uri uri=intent.getData();
                    if (uri==null) return;
                    String id=NotesStore.uuid(uri.getSchemeSpecificPart());
                    NotesStore.Note note=store.byId(id);
                    if (note==null || note.state==NotesStore.TRASH) { cancel(app,id); return; }
                    long due=intent.getLongExtra("due",0), now=System.currentTimeMillis();
                    String anchor=intent.getStringExtra("anchor");
                    // An alarm from the previous release can still be registered after an update.
                    if (anchor!=null && (!note.reminder.equals(anchor) || note.repeat!=intent.getIntExtra("repeat",-1))) return;
                    if (due<=0 || next(note.reminder,note.repeat,due-1)!=due) return;
                    if (due>now) { queue(app,note,due); return; }
                    finishOccurrence(app,note,due,now);
                    // One idle wake-up can deliver reminders already due for other notes.
                    for (NotesStore.Note waiting:store.reminderNotes()) {
                        if (id.equals(waiting.id)) continue;
                        long ready=next(waiting.reminder,waiting.repeat,now-GRACE);
                        if (ready>0 && ready<=now && !occurrence(waiting,ready).equals(delivered(app).getString(waiting.id,"")))
                            finishOccurrence(app,waiting,ready,now);
                    }
                }
            } catch (Exception ignored) {
                android.util.Log.w("Graphite","Could not process reminder");
            } finally { result.finish(); }
        });
    }
}
