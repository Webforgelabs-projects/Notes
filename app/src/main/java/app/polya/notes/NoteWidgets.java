package app.polya.notes;

import android.app.Activity;
import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;
import android.widget.ListView;
import android.widget.RemoteViews;
import java.util.ArrayList;
import java.util.Map;
import java.util.HashSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

public final class NoteWidgets {
    static final String CREATE="app.polya.notes.widget.CREATE";
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static long revision;
    private static Runnable queued;
    private static final HashSet<String> redacted=new HashSet<>();
    private static final ExecutorService WORKER=Executors.newSingleThreadExecutor();

    private NoteWidgets() {}

    private static SharedPreferences settings(Context c) {
        return c.getSharedPreferences("note_widgets",Context.MODE_PRIVATE);
    }

    private static AppWidgetManager manager(Context c) { return AppWidgetManager.getInstance(c); }

    private static PendingIntent launch(Context c,String action,int id,String note) {
        Intent intent=new Intent(c,MainActivity.class).setAction(action)
            .setData(Uri.parse("graphite://widget/"+id))
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (note!=null) intent.putExtra(ReminderReceiver.NOTE,note);
        return PendingIntent.getActivity(c,id,intent,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
    }

    public static final class Quick extends AppWidgetProvider {
        @Override public void onUpdate(Context c,AppWidgetManager m,int[] ids) {
            for (int id:ids) {
                RemoteViews v=new RemoteViews(c.getPackageName(),R.layout.widget_quick);
                v.setOnClickPendingIntent(R.id.widget_root,launch(c,CREATE,id,null));
                m.updateAppWidget(id,v);
            }
        }
    }

    public static final class Preview extends AppWidgetProvider {
        @Override public void onUpdate(Context c,AppWidgetManager m,int[] ids) {
            for (int id:ids) {
                if (!settings(c).contains(Integer.toString(id))) m.updateAppWidget(id,unconfigured(c,id));
            }
            refresh(c);
        }
        @Override public void onReceive(Context c,Intent intent) {
            super.onReceive(c,intent);
            if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) refresh(c);
        }
        @Override public void onAppWidgetOptionsChanged(Context c,AppWidgetManager m,int id,Bundle options) { refresh(c); }
        @Override public void onDeleted(Context c,int[] ids) {
            SharedPreferences.Editor edit=settings(c).edit();
            for (int id:ids) edit.remove(Integer.toString(id));
            edit.apply();
        }
        @Override public void onRestored(Context c,int[] oldIds,int[] newIds) {
            SharedPreferences p=settings(c);
            SharedPreferences.Editor edit=p.edit();
            for (int i=0;i<oldIds.length;i++) edit.remove(Integer.toString(oldIds[i]));
            for (int i=0;i<newIds.length;i++)
                edit.putString(Integer.toString(newIds[i]),p.getString(Integer.toString(oldIds[i]),null));
            edit.apply();
            refresh(c);
        }
    }

    private static RemoteViews unconfigured(Context c,int id) {
        Intent intent=new Intent(c,Configure.class).setAction(AppWidgetManager.ACTION_APPWIDGET_CONFIGURE)
            .setData(Uri.parse("graphite://configure/"+id))
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id);
        PendingIntent configure=PendingIntent.getActivity(c,id,intent,
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        RemoteViews view=new RemoteViews(c.getPackageName(),R.layout.widget_note);
        view.setTextViewText(R.id.widget_title,c.getString(R.string.widget_choose_note));
        view.setOnClickPendingIntent(R.id.widget_root,configure);
        return view;
    }

    private static RemoteViews preview(Context c,int id,NotesStore.Note note) {
        RemoteViews v=new RemoteViews(c.getPackageName(),R.layout.widget_note);
        boolean visible=note!=null && !note.protectedNote() && note.state!=NotesStore.TRASH;
        v.setTextViewText(R.id.widget_title,visible && !note.title.trim().isEmpty() ?
            excerpt(note.title,160) : c.getString(visible ? R.string.widget_untitled : R.string.widget_unavailable));
        v.setTextViewText(R.id.widget_body,visible ? excerpt(note.body,1400) : "");
        v.setOnClickPendingIntent(R.id.widget_root,launch(c,ReminderReceiver.ACTION,id,visible ? note.id : null));
        return v;
    }

    private static String excerpt(String value,int limit) {
        if (value.length()<=limit) return value;
        android.icu.text.BreakIterator chars=android.icu.text.BreakIterator.getCharacterInstance();
        chars.setText(value);
        return value.substring(0,Math.max(0,chars.preceding(limit+1)))+"…";
    }

    static synchronized void redact(Context c,String noteId) {
        Map<String,?> choices=settings(c).getAll();
        if (!choices.containsValue(noteId)) return;
        redacted.add(noteId);
        revision++;
        for (int id:manager(c).getAppWidgetIds(new ComponentName(c,Preview.class))) {
            if (noteId.equals(choices.get(Integer.toString(id))))
                manager(c).updateAppWidget(id,preview(c,id,null));
        }
    }

    static synchronized void refresh(Context context) {
        Context c=context.getApplicationContext();
        long version=++revision;
        if (queued!=null) MAIN.removeCallbacks(queued);
        if (settings(c).getAll().isEmpty()) return;
        queued=() -> WORKER.execute(() -> {
            synchronized (NoteWidgets.class) { if (version!=revision) return; }
            try (NotesStore store=new NotesStore(c)) {
                for (int id:manager(c).getAppWidgetIds(new ComponentName(c,Preview.class))) {
                    String noteId=settings(c).getString(Integer.toString(id),null);
                    NotesStore.Note note=noteId==null ? null : store.byId(noteId);
                    synchronized (NoteWidgets.class) {
                        if (version!=revision) return;
                        if (noteId!=null && (note==null || note.protectedNote() || note.state==NotesStore.TRASH))
                            redacted.remove(noteId);
                        manager(c).updateAppWidget(id,preview(c,id,redacted.contains(noteId) ? null : note));
                    }
                }
            } catch (RuntimeException ignored) {
                // A later store change or host update retries.
            }
        });
        MAIN.post(queued);
    }

    public static final class Configure extends Activity {
        private final ArrayList<Choice> choices=new ArrayList<>(), visible=new ArrayList<>();
        private Design design;
        private EditText search;
        private ListView list;
        private TextView empty;
        private int widgetId;
        private boolean selecting;

        @Override protected void onCreate(Bundle state) {
            super.onCreate(state);
            widgetId=getIntent().getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,AppWidgetManager.INVALID_APPWIDGET_ID);
            Intent result=new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,widgetId);
            setResult(RESULT_CANCELED,result);
            if (widgetId<=AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return; }
            android.appwidget.AppWidgetProviderInfo info=manager(this).getAppWidgetInfo(widgetId);
            if (info!=null && !new ComponentName(this,Preview.class).equals(info.provider)) { finish(); return; }
            setTitle(R.string.widget_choose_note);
            boolean night=(getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                ==Configuration.UI_MODE_NIGHT_YES;
            showPicker(new Design(this,night,false));
            if (state!=null) search.setText(state.getString("widget_query",""));
            loadChoices(night);
        }

        @Override protected void onSaveInstanceState(Bundle state) {
            super.onSaveInstanceState(state);
            if (search!=null) state.putString("widget_query",search.getText().toString());
        }

        private void loadChoices(boolean night) {
            WORKER.execute(() -> {
                ArrayList<Choice> loaded=new ArrayList<>();
                String theme="dark";
                try (NotesStore store=new NotesStore(this)) {
                    theme=store.option("theme","dark");
                    for (NotesStore.Note note:store.load()) {
                        if (!available(note)) continue;
                        String title=note.title.trim();
                        loaded.add(new Choice(note.id,title.isEmpty() ? getString(R.string.widget_untitled) : excerpt(title,160),
                            excerpt(note.body.trim(),240)));
                    }
                } catch (RuntimeException error) {
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        list.setVisibility(View.GONE);
                        empty.setText(R.string.ui_storage_unavailable);
                        empty.setVisibility(View.VISIBLE);
                    });
                    return;
                }
                boolean dark="dark".equals(theme) || "system".equals(theme) && night;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    String query=search.getText().toString();
                    if (dark!=design.dark) {
                        showPicker(new Design(this,dark,false));
                        search.setText(query);
                    }
                    choices.addAll(loaded);
                    filter();
                });
            });
        }

        private void showPicker(Design d) {
            design=d;
            LinearLayout root=d.column();
            root.setFocusableInTouchMode(true);
            root.setBackgroundColor(d.background);
            LinearLayout header=d.row();
            header.setPadding(d.dp(8),d.dp(8),d.dp(16),d.dp(8));
            header.addView(d.button("back",getString(R.string.ui_back),d.text,this::finish),
                new LinearLayout.LayoutParams(d.dp(48),d.dp(48)));
            TextView title=d.heading(getString(R.string.widget_choose_note),25,d.text);
            title.setAccessibilityHeading(true);
            title.setPadding(d.dp(8),0,0,0);
            header.addView(title,new LinearLayout.LayoutParams(0,-2,1));
            root.addView(header,new LinearLayout.LayoutParams(-1,-2));

            LinearLayout field=d.row();
            field.setBackground(d.shape(d.inset,16,0));
            field.addView(new Design.Glyph(d.context,"search",d.muted),new LinearLayout.LayoutParams(d.dp(44),d.dp(48)));
            search=new EditText(d.context);
            search.setBackgroundColor(Color.TRANSPARENT);
            search.setSingleLine();
            search.setTextSize(16);
            search.setTextColor(d.text);
            search.setHintTextColor(d.muted);
            search.setHint(R.string.ui_search_notes);
            search.setPadding(0,0,d.dp(12),0);
            d.tuneInput(search);
            field.addView(search,new LinearLayout.LayoutParams(0,d.dp(48),1));
            LinearLayout.LayoutParams fieldParams=new LinearLayout.LayoutParams(-1,-2);
            fieldParams.setMargins(d.dp(16),0,d.dp(16),d.dp(8));
            root.addView(field,fieldParams);

            FrameLayout content=new FrameLayout(d.context);
            root.addView(content,new LinearLayout.LayoutParams(-1,0,1));
            list=new ListView(d.context);
            list.setPadding(d.dp(16),d.dp(4),d.dp(16),d.dp(12));
            list.setClipToPadding(false);
            list.setDivider(null);
            list.setAdapter(new Rows());
            list.setVisibility(View.INVISIBLE);
            content.addView(list,new FrameLayout.LayoutParams(-1,-1));
            empty=d.label("",15,d.muted,Design.MEDIUM);
            empty.setPadding(d.dp(24),d.dp(16),d.dp(24),d.dp(16));
            empty.setGravity(Gravity.CENTER);
            content.addView(empty,new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER));
            list.setOnItemClickListener((parent,view,position,id) -> select(visible.get(position).id));
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
                @Override public void onTextChanged(CharSequence s,int start,int before,int count) { filter(); }
                @Override public void afterTextChanged(Editable s) {}
            });
            setContentView(root);
            applyInsets(root,d);
            root.requestFocus();
            root.requestApplyInsets();
        }

        private void applyInsets(View root,Design d) {
            android.view.Window window=getWindow();
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            if (Build.VERSION.SDK_INT>=30) {
                window.setDecorFitsSystemWindows(false);
                root.setOnApplyWindowInsetsListener((view,insets) -> {
                    Insets safe=insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                    view.setPadding(safe.left,safe.top,safe.right,safe.bottom);
                    return WindowInsets.CONSUMED;
                });
                WindowInsetsController bars=window.getInsetsController();
                int mask=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                if (bars!=null) bars.setSystemBarsAppearance(d.dark ? 0 : mask,mask);
            } else {
                window.setStatusBarColor(d.background);
                window.setNavigationBarColor(d.background);
                window.getDecorView().setSystemUiVisibility(d.dark ? 0 :
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
        }

        private void filter() {
            String query=search.getText().toString().trim().toLowerCase(Locale.ROOT);
            visible.clear();
            for (Choice choice:choices)
                if (choice.searchable.contains(query)) visible.add(choice);
            ((BaseAdapter)list.getAdapter()).notifyDataSetChanged();
            list.setVisibility(visible.isEmpty() ? View.GONE : View.VISIBLE);
            empty.setText(choices.isEmpty() ? R.string.widget_no_notes : R.string.ui_no_matches);
            empty.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
        }

        private void select(String id) {
            if (selecting) return;
            selecting=true;
            WORKER.execute(() -> {
                boolean allowed=false;
                try (NotesStore store=new NotesStore(this)) { allowed=available(store.byId(id)); }
                catch (RuntimeException ignored) {}
                boolean valid=allowed;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    selecting=false;
                    if (!valid || !isPreviewWidget()) {
                        if (valid) { finish(); return; }
                        choices.removeIf(choice -> choice.id.equals(id));
                        filter();
                        return;
                    }
                    AppWidgetManager widgets=manager(this);
                    synchronized (NoteWidgets.class) {
                        widgets.updateAppWidget(widgetId,preview(this,widgetId,null));
                        settings(this).edit().putString(Integer.toString(widgetId),id).apply();
                        refresh(this);
                    }
                    setResult(RESULT_OK,new Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,widgetId));
                    finish();
                });
            });
        }

        private boolean isPreviewWidget() {
            ComponentName provider=new ComponentName(this,Preview.class);
            for (int id:manager(this).getAppWidgetIds(provider)) if (id==widgetId) return true;
            return false;
        }

        private final class Rows extends BaseAdapter {
            @Override public int getCount() { return visible.size(); }
            @Override public Choice getItem(int position) { return visible.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position,View recycled,ViewGroup parent) {
                if (recycled==null) {
                    LinearLayout cell=design.column();
                    cell.setPadding(0,0,0,design.dp(8));
                    LinearLayout card=design.column();
                    card.setMinimumHeight(design.dp(60));
                    card.setGravity(Gravity.CENTER_VERTICAL);
                    card.setPadding(design.dp(15),design.dp(11),design.dp(15),design.dp(11));
                    card.setBackground(design.touch(design.paper,16));
                    TextView title=design.label("",17,design.text,Design.DISPLAY);
                    title.setMaxLines(2);
                    title.setEllipsize(TextUtils.TruncateAt.END);
                    card.addView(title,new LinearLayout.LayoutParams(-1,-2));
                    TextView text=design.label("",14,design.muted,Design.SANS);
                    text.setMaxLines(2);
                    text.setEllipsize(TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams snippet=new LinearLayout.LayoutParams(-1,-2);
                    snippet.topMargin=design.dp(5);
                    card.addView(text,snippet);
                    cell.addView(card,new LinearLayout.LayoutParams(-1,-2));
                    recycled=cell;
                }
                LinearLayout card=(LinearLayout)((LinearLayout)recycled).getChildAt(0);
                Choice choice=getItem(position);
                ((TextView)card.getChildAt(0)).setText(choice.title);
                TextView body=(TextView)card.getChildAt(1);
                body.setText(choice.body);
                body.setVisibility(choice.body.isEmpty() ? View.GONE : View.VISIBLE);
                return recycled;
            }
        }

        private static boolean available(NotesStore.Note note) {
            return note!=null && !note.protectedNote() && note.state!=NotesStore.TRASH;
        }

        private static final class Choice {
            final String id,title,body,searchable;
            Choice(String id,String title,String body) {
                this.id=id; this.title=title; this.body=body;
                searchable=(title+"\n"+body).toLowerCase(Locale.ROOT);
            }
        }
    }
}
