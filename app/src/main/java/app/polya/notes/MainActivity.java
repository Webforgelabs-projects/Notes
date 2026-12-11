package app.polya.notes;

import static app.polya.notes.AppLanguage.t;

import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.provider.OpenableColumns;
import android.text.*;
import android.text.style.BackgroundColorSpan;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import androidx.biometric.BiometricManager;
import androidx.biometric.BiometricPrompt;
import androidx.fragment.app.FragmentActivity;
import javax.crypto.Cipher;
import java.io.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.BiConsumer;

public final class MainActivity extends FragmentActivity {
    static final int PICK_FILE=10, PICK_IMAGE=11, SAVE_BACKUP=12, RESTORE_BACKUP=13, EXPORT=14, SAVE_NOTE=15, BACKUP_TREE=16, RESTORE_TREE=17, IMPORT_NOTES=18, IMPORT_TREE=19;

    private static final android.view.animation.Interpolator PANEL_ENTER=new android.view.animation.PathInterpolator(.22f,.12f,.26f,1f);
    private static final android.view.animation.Interpolator PANEL_EXIT=new android.view.animation.PathInterpolator(.28f,.08f,.57f,.82f);

    static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final ExecutorService IMAGES = Executors.newFixedThreadPool(2);
    private final android.util.LruCache<String,Bitmap> thumbnails = new android.util.LruCache<String,Bitmap>(16 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount(); }
    };
    private final Handler handler = new Handler(Looper.getMainLooper());
    private NotesStore store;
    Design d;
    EditorPane editor;
    private final ArrayList<NotesStore.Note> notes = new ArrayList<>();
    private final Set<String> selected = new LinkedHashSet<>(), pendingWrites = new HashSet<>();
    private TreeSet<String> folders, tags;
    private FrameLayout host;
    private LinearLayout root;
    private LinearLayout snackbar;
    private ListView list;
    private EditText search;
    private FrameLayout dock;
    private View departingDock, departingScreen, departingPanel;
    private final int[] tabPositions=new int[3], tabOffsets=new int[3];
    private TextView selectionCount, selectionActions;
    private Design.Glyph selectionAll;
    private boolean selecting, enteringSelection;
    private GlassBackdrop dockBackdrop, createBackdrop;
    private int previousTab=-1;
    private boolean keyboardVisible;
    private final Set<String> animatedNotes=new LinkedHashSet<>();
    private LinearLayout resultArea;
    private String tab = "notes", section = "", filter = "", query = "", screen = "";
    private String theme, sort;
    private boolean motion;
    private boolean gallery, vibrate, systemDark, busy;
    private boolean previewGallery;
    private boolean homeFoldersExpanded, folderFromHome, animateFolders;
    private int homeListPosition, homeListOffset;
    private int size;
    private int listPosition, listOffset;
    private String pendingAttachmentId;
    private PendingExport pendingExport;
    private int selectedBackupDays=1;
    private final Set<String> persisted = new HashSet<>();
    private final Set<Dialog> privacyDialogs=new HashSet<>();
    private final Map<String,NotesStore.Note> pendingProtected=new LinkedHashMap<>();
    private byte[] editorKey;
    private BiometricPrompt biometricPrompt;
    private Runnable biometricCleanup;
    private PasswordForm submittedPassword;
    private int privacyEpoch;
    private boolean paused, applyingProtection;


    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.localize(base));
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        try {
            store = new NotesStore(this);
            try { store.recoverPrivacy(); }
            catch (Exception error) { android.util.Log.w("Polya","Protected storage cleanup pending"); }
            load();
            readPreferences();
        } catch (RuntimeException e) {
            android.util.Log.e("Polya","Unable to load local data ("+e.getClass().getSimpleName()+")");
            theme="dark";
            applyDesign();
            shell();
            Dialog dialog=new Dialog(d.context);
            dialog.setCancelable(false);
            LinearLayout panel=dialogPanel(t(R.string.ui_storage_unavailable));
            panel.addView(d.label(t(R.string.ui_notes_couldn_t_open_its_local),15,d.muted,Design.SANS),lp(-1,-2));
            gap(panel,12);
            panel.addView(d.action(t(R.string.ui_close),this::finish),lp(-1,-2));
            presentBottom(dialog,panel);
            return;
        }
        if (saved != null) {
            tab = saved.getString("tab","notes"); section = saved.getString("section","");
            filter = saved.getString("filter",""); query = saved.getString("query","");
            screen = saved.getString("screen","");
            listPosition = saved.getInt("listPosition"); listOffset = saved.getInt("listOffset");
            folderFromHome = saved.getBoolean("folderFromHome");
            homeListPosition = saved.getInt("homeListPosition");
            homeListOffset = saved.getInt("homeListOffset");
            pendingAttachmentId = saved.getString("pending");
            selectedBackupDays=saved.getInt("backupDays",1);
        }
        applyDesign();
        shell();
        NotesStore.Note previous = saved == null ? null : find(saved.getString("note"));
        if (saved != null && saved.getString("draft") != null) {
            try {
                NotesStore.Note draft=NotesStore.Note.parse(new org.json.JSONObject(saved.getString("draft")));
                if (previous!=null) {
                    notes.set(notes.indexOf(previous),draft);
                }
                draft.inheritedTag=saved.getString("inheritedTag","");
                draft.newDraft=saved.getBoolean("newDraft");
                if (!draft.emptyDraft() && (previous!=null || draft.hasContent())) pendingWrites.add(draft.id);
                previous=draft;
            } catch (org.json.JSONException ignored) {}
        }
        if (previous == null) showHome(false);
        else {
            previous.newDraft=saved.getBoolean("newDraft");
            previous.inheritedTag=saved.getString("inheritedTag","");
            open(previous,false);
        }
        try { TrashCleanup.schedule(this); }
        catch (RuntimeException error) { android.util.Log.w("Polya","Unable to schedule trash cleanup"); }
        TrashCleanup.listen(this);
        handler.post(() -> openReminder(getIntent()));
        Context application=getApplicationContext();
        IO.execute(() -> {
            try (NotesStore housekeeping=new NotesStore(application)) { housekeeping.recoverIncompleteRestores(); }
            catch (RuntimeException error) { android.util.Log.w("Graphite","Restore cleanup pending"); }
            File[] abandoned=application.getCacheDir().listFiles((folder,name) ->
                name.matches("graphite-(import|input|index)-[0-9]+\\.(zip|manifest)"));
            if (abandoned!=null) for (File item:abandoned) item.delete();
            TrashCleanup.prune(application);
        });
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handler.post(() -> openReminder(intent));
    }

    private void openReminder(Intent intent) {
        if (store==null || intent==null || paused || busy) return;
        if (NoteWidgets.CREATE.equals(intent.getAction())) {
            intent.setAction(null);
            if (editor==null) createNote();
            else if (!persisted.contains(editor.note.id)) editor.focusNewNote();
            else {
                editor.flush();
                if (pendingWrites.contains(editor.note.id)) return;
                if (editorKey!=null) resetProtectedEditor(false);
                else { editor=null; showHome(false); }
                createNote();
            }
            return;
        }
        if (!ReminderReceiver.ACTION.equals(intent.getAction())) return;
        String id=intent.getStringExtra(ReminderReceiver.NOTE);
        if (id==null || paused || busy) return;
        boolean widget=intent.getData()!=null && "graphite".equals(intent.getData().getScheme());
        NotesStore.Note target=widget ? store.byId(id) : find(id);
        if (target==null || target.state==NotesStore.TRASH || widget && target.protectedNote()) return;
        if (editor!=null) {
            if (!widget) {
                closeEditor();
                if (editor!=null) return;
            } else {
                if (editor.note.id.equals(id)) { intent.removeExtra(ReminderReceiver.NOTE); return; }
                editor.flush();
                if (pendingWrites.contains(editor.note.id)) return;
                if (editorKey!=null) resetProtectedEditor(false);
                else { editor=null; showHome(false); }
            }
        }
        intent.removeExtra(ReminderReceiver.NOTE);
        open(target,false);
    }

    private void readPreferences() {
        theme = store.option("theme","dark");
        motion=Boolean.parseBoolean(store.option("interfaceMotion","true"));
        String viewMode=store.option("gallery","false");
        gallery=!"false".equals(viewMode);
        previewGallery="preview".equals(viewMode);
        homeFoldersExpanded=Boolean.parseBoolean(store.option("homeFoldersExpanded","true"));
        sort = store.option("sort","modified");
        vibrate = Boolean.parseBoolean(store.option("haptic","true"));
        size = Integer.parseInt(store.option("size","18"));
    }

    private void load() {
        ArrayList<NotesStore.Note> loaded = store.load();
        TreeSet<String> loadedFolders = store.names("folders"), loadedTags = store.names("tags");
        notes.clear(); notes.addAll(loaded);
        folders = loadedFolders; tags = loadedTags;
        persisted.clear(); for (NotesStore.Note n : notes) persisted.add(n.id);
    }
    private void applyDesign() {
        systemDark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        d = new Design(this, theme.equals("dark") || theme.equals("system") && systemDark,motion);
        setTheme(d.dark ? R.style.AppTheme : R.style.LightControls);
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Build.VERSION.SDK_INT < 30 ? d.background : Color.TRANSPARENT);
        window.setStatusBarContrastEnforced(false);
        window.setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false);
        updateSystemBars();
    }

    private void updateSystemBars() {
        Window window=getWindow();
        if (Build.VERSION.SDK_INT>=30) {
            View decor=window.peekDecorView();
            if (decor==null) return;
            WindowInsetsController bars=decor.getWindowInsetsController();
            int mask=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            if (bars!=null) bars.setSystemBarsAppearance(d.dark ? 0 : mask,mask);
        } else {
            View decor=window.getDecorView();
            int mask=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            int flags=decor.getSystemUiVisibility() & ~mask;
            flags|=View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
            if (!d.dark) flags|=mask;
            if (flags!=decor.getSystemUiVisibility()) decor.setSystemUiVisibility(flags);
        }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && d!=null) updateSystemBars();
    }

    private void shell() {
        clearPanelTransition();
        host = new FrameLayout(this);
        host.setBackgroundColor(d.background);
        root=d.column();
        root.setFocusableInTouchMode(true);
        host.addView(root,new FrameLayout.LayoutParams(-1,-1));
        setContentView(host);
        host.setOnApplyWindowInsetsListener((v,insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets keyboard = insets.getInsets(WindowInsets.Type.ime());
                keyboardVisible=insets.isVisible(WindowInsets.Type.ime());
                if (dock != null) dock.setVisibility(keyboardVisible && tab.equals("search") ? View.GONE : View.VISIBLE);
                host.setPadding(bars.left,bars.top,bars.right,Math.max(bars.bottom,keyboard.bottom));
                if (editor != null) editor.setKeyboard(insets.isVisible(WindowInsets.Type.ime()));
            } else {
                host.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        FrameLayout insetHost=host;
        if (Build.VERSION.SDK_INT>=30) insetHost.setWindowInsetsAnimationCallback(new WindowInsetsAnimation.Callback(
            WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            @Override public WindowInsets onProgress(WindowInsets insets,List<WindowInsetsAnimation> running) {
                if (host!=insetHost || editor==null) return insets;
                for (WindowInsetsAnimation animation : running) {
                    if ((animation.getTypeMask() & WindowInsets.Type.ime())==0) continue;
                    int current=Math.max(insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).bottom,
                        insets.getInsets(WindowInsets.Type.ime()).bottom);
                    editor.moveToolsWithIme(insetHost.getPaddingBottom()-current);
                    break;
                }
                return insets;
            }
            @Override public void onEnd(WindowInsetsAnimation animation) {
                if (host==insetHost && editor!=null && (animation.getTypeMask() & WindowInsets.Type.ime())!=0)
                    editor.moveToolsWithIme(0);
            }
        });
        host.requestApplyInsets();
        host.post(this::updateSystemBars);
        if (Build.VERSION.SDK_INT < 30) host.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            Rect visible = new Rect();
            host.getWindowVisibleDisplayFrame(visible);
            if (editor != null) editor.setKeyboard(host.getRootView().getHeight()-visible.bottom > d.dp(130));
        });
    }

    @Override public void onConfigurationChanged(Configuration next) {
        super.onConfigurationChanged(next);
        if (store == null || host == null) return;
        boolean newDark = (next.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        if (newDark != systemDark && theme.equals("system")) recreate();
        else if (editor == null && screen.isEmpty() && !tab.equals("search")) { saveListPosition(); showHome(false); }
    }
    @Override protected void onResume() {
        super.onResume();
        paused=false;
        if (store!=null) {
            boolean exact=ReminderReceiver.exactAvailable(this);
            if (lastExactAccess==null || lastExactAccess!=exact) ReminderReceiver.refresh(this);
            lastExactAccess=exact;
        }
        retryProtectedWrites();
        handler.post(() -> openReminder(getIntent()));
        BackupJob.resume(this,this::prepareAutomaticBackup,() -> { if (screen.equals("backup")) showHome(false); });
        protectRecents();
        if (editorKey==null && host!=null) host.postOnAnimation(() -> host.postOnAnimation(() -> {
            if (!paused && editorKey==null && !applyingProtection) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }));
    }
    private boolean prepareAutomaticBackup() {
        if (busy || paused || biometricPrompt!=null || privacyDialogs.stream().anyMatch(Dialog::isShowing)) return false;
        if (editor!=null) editor.flush();
        retryProtectedWrites();
        return pendingWrites.isEmpty();
    }

    @Override protected void onPause() {
        paused=true;
        clearPanelTransition();
        clearScreenTransition();
        BackupJob.pause(this);
        privacyEpoch++;
        cancelBiometric();
        for (Dialog dialog:new ArrayList<>(privacyDialogs)) if (dialog.isShowing()) dialog.dismiss();
        privacyDialogs.clear();
        if (editor != null) {
            if (editorKey!=null) endProtectedEditor(false);
            else editor.flush();
        }
        Vault.forget(exportMenuKey);
        exportMenuKey=null;
        super.onPause();
    }
    @Override protected void onStop() {
        if (editor!=null) editor.flush();
        super.onStop();
    }
    @Override protected void onDestroy() {
        TrashCleanup.unlisten(this);
        Vault.forget(exportKey);
        Vault.forget(exportMenuKey);
        if (pendingExport!=null) { pendingExport.clear(); pendingExport=null; }
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if (editor != null) {
            editor.flush();
            if (editorKey==null) {
                state.putString("note",editor.note.id);
                if (!persisted.contains(editor.note.id) || pendingWrites.contains(editor.note.id))
                    state.putString("draft",editor.note.json().toString());
                state.putString("inheritedTag",editor.note.inheritedTag);
                state.putBoolean("newDraft",editor.note.newDraft);
            }
        } else saveListPosition();
        state.putString("tab",tab); state.putString("section",section); state.putString("filter",filter);
        state.putString("query",query); state.putString("screen",screen);
        state.putInt("listPosition",listPosition); state.putInt("listOffset",listOffset);
        state.putBoolean("folderFromHome",folderFromHome);
        state.putInt("homeListPosition",homeListPosition); state.putInt("homeListOffset",homeListOffset);
        state.putString("pending",pendingAttachmentId);
        state.putInt("backupDays",selectedBackupDays);
        super.onSaveInstanceState(state);
    }

    int editorSize() { return size; }
    private int dp(float x) { return d.dp(x); }
    private int contentMargin() { return dp(Math.max(22,(getResources().getConfiguration().screenWidthDp-760)/2)); }
    private int dockHeight() {
        float font=android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
            15,getResources().getDisplayMetrics());
        return Math.max(dp(61),dp(39)+Math.round(font));
    }
    private LinearLayout.LayoutParams lp(int w,int h) { return new LinearLayout.LayoutParams(w,h); }
    private void gap(LinearLayout l, int h) { l.addView(new View(this),lp(1,dp(h))); }
    void showKeyboard(View v) { ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(v,InputMethodManager.SHOW_IMPLICIT); }
    void hideKeyboard() {
        if (host==null) return;
        if (Build.VERSION.SDK_INT>=30) {
            WindowInsetsController controller=host.getWindowInsetsController();
            if (controller!=null) { controller.hide(WindowInsets.Type.ime()); return; }
        }
        ((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(host.getWindowToken(),0);
    }
    void haptic(View v) {
        if (!vibrate) return;
        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK,HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
    }
    private void onLongPress(View view,View.OnLongClickListener action) {
        view.setHapticFeedbackEnabled(false);
        view.setOnLongClickListener(clicked -> {
            if (vibrate) clicked.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS,HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            return action.onLongClick(clicked);
        });
    }

    private NotesStore.Note find(String id) {
        if (editor != null && editor.note.id.equals(id)) return editor.note;
        for (NotesStore.Note n : notes) if (n.id.equals(id)) return n;
        return null;
    }
    private void saveListPosition() {
        if (list == null || list.getChildCount() == 0) return;
        listPosition=list.getFirstVisiblePosition(); listOffset=list.getChildAt(0).getTop();
    }
    private void resetList() { listPosition=listOffset=0; }
    private void clearScreenTransition() {
        if (departingScreen==null) return;
        View old=departingScreen;
        departingScreen=null;
        old.animate().cancel();
        host.removeView(old);
    }

    private void depart(View old,float x,float y,long duration) {
        if (old==null || !d.animate()) return;
        FrameLayout frame=host;
        FrameLayout overlay=new FrameLayout(this) {
            @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) { return false; }
        };
        departingScreen=overlay;
        overlay.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        old.animate().cancel();
        overlay.setTranslationX(old.getTranslationX());
        overlay.setTranslationY(old.getTranslationY());
        old.setTranslationX(0f);
        old.setTranslationY(0f);
        overlay.addView(old,new FrameLayout.LayoutParams(-1,-1));
        frame.addView(overlay,1,new FrameLayout.LayoutParams(-1,-1));
        overlay.animate().translationX(x).translationY(y).setDuration(duration).setInterpolator(Design.EASE)
            .withEndAction(() -> {
                frame.removeView(overlay);
                if (departingScreen==overlay) departingScreen=null;
            }).start();
    }

    private void clearPanelTransition() {
        if (departingPanel==null) return;
        View old=departingPanel;
        departingPanel=null;
        old.animate().cancel();
        host.getOverlay().remove(old);
    }

    private int panelTravel() {
        int height;
        if (Build.VERSION.SDK_INT>=30) height=getWindowManager().getCurrentWindowMetrics().getBounds().height();
        else {
            Point available=new Point();
            getWindowManager().getDefaultDisplay().getSize(available);
            height=available.y;
        }
        return Math.max(host.getHeight(),height)-root.getTop()+1;
    }

    private void dismissPanel(View content,boolean editorPanel,Runnable reveal) {
        if (!d.animate() || root.getWidth()==0 || root.getHeight()==0) { reveal.run(); return; }
        FrameLayout window=host;
        int left=root.getLeft(), top=root.getTop(), width=root.getWidth(), height=root.getHeight();
        int travel=editorPanel ? panelTravel() : dp(18);
        FrameLayout layer=new FrameLayout(this);
        layer.setBackgroundColor(editorPanel ? d.paper : d.background);
        layer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        if (content!=null) {
            content.animate().cancel();
            layer.setTranslationY(content.getTranslationY());
            layer.setAlpha(content.getAlpha());
            content.setTranslationY(0);
            content.setAlpha(1);
        }
        reveal.run();
        if (content!=null) layer.addView(content,new FrameLayout.LayoutParams(width,height));
        int layerHeight=editorPanel ? travel : height;
        layer.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(layerHeight,View.MeasureSpec.EXACTLY));
        layer.layout(left,top,left+width,top+layerHeight);
        departingPanel=layer;
        window.getOverlay().add(layer);
        layer.animate().translationY(travel).alpha(editorPanel ? 1f : 0f)
            .setDuration(editorPanel ? 265 : 205).setInterpolator(PANEL_EXIT).withEndAction(() -> {
                window.getOverlay().remove(layer);
                if (departingPanel==layer) departingPanel=null;
            }).start();
    }

    private void clearBody() {
        clearPanelTransition();
        clearScreenTransition();
        clearDockTransition();
        if (snackbar != null) host.removeView(snackbar);
        if (dock != null) { host.removeView(dock); dock=null; }
        root.removeAllViews(); list=null; search=null; resultArea=null;
        dockBackdrop=null; createBackdrop=null;
        selectionCount=null; selectionActions=null; selectionAll=null;
        host.setBackgroundColor(d.background);
        root.setBackgroundColor(d.background);
    }

    private void showHome(boolean animate) { showHome(animate,6); }

    private void showHome(boolean animate,int motion) {
        if (editor != null) return;
        clearBody();
        switch (screen) {
            case "settings": settings(animate); return;
            case "about": aboutPage(animate); return;
            case "privacy": privacyPage(animate); return;
            case "license": licensePage(animate,false); return;
            case "components": licensePage(animate,true); return;
            case "backup": backupPage(animate); return;
        }
        root.setFocusableInTouchMode(true); root.requestFocus();
        LinearLayout column=d.column();
        root.addView(column,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout head=d.row();
        boolean shortScreen=getResources().getConfiguration().screenHeightDp<490;
        int margin=contentMargin();
        head.setPadding(margin,dp(shortScreen ? 5 : 15),Math.max(dp(8),margin-dp(10)),dp(shortScreen ? 4 : 10));
        String name = tab.equals("search") ? t(R.string.ui_search) : tab.equals("organize") ? t(R.string.ui_collections) : sectionTitle();
        boolean subsection=tab.equals("notes") && !section.isEmpty();
        if (subsection) {
            head.setPadding(Math.max(dp(6),margin-dp(14)),dp(10),Math.max(dp(8),margin-dp(10)),dp(8));
            if (!selecting) head.addView(d.button("back",folderFromHome ? t(R.string.ui_back_to_notes) : t(R.string.ui_back_to_collections),d.text,this::leaveSection));
        }
        TextView title=d.heading(name,subsection ? 25 : shortScreen ? 30 : 35,d.text);
        title.setMaxLines(subsection ? 1 : 2); title.setEllipsize(TextUtils.TruncateAt.END);
        if (subsection) {
            title.setAutoSizeTextTypeUniformWithConfiguration(14,25,1,android.util.TypedValue.COMPLEX_UNIT_SP);
            title.setTooltipText(name);
        }
        LinearLayout.LayoutParams titleSize=new LinearLayout.LayoutParams(0,-2,1);
        if (subsection && !selecting) titleSize.setMarginEnd(dp(8));
        head.addView(title,titleSize);
        if (!selecting && !tab.equals("search")) {
            Design.Glyph settings=d.button("settings",t(R.string.ui_settings),d.text,() -> {
                saveListPosition();
                screen="settings";
                showHome(true);
            });
            settings.setBackground(d.touch(d.inset,17));
            head.addView(settings,lp(dp(48),dp(48)));
        }
        column.addView(head,lp(-1,-2));
        if (tab.equals("search")) {
            buildSearch(column);
        } else if (tab.equals("organize")) {
            buildOrganization(column);
        } else {
            if (section.equals("trash")) {
                TextView retention=d.label(t(R.string.ui_notes_in_trash_are_automatically_deleted),13,d.muted,Design.SANS);
                retention.setPadding(margin,dp(3),margin,dp(10));
                column.addView(retention,lp(-1,-2));
                if (!selecting && !filtered().isEmpty()) {
                    LinearLayout actions=d.row();
                    actions.setGravity(Gravity.END);
                    actions.addView(d.action(t(R.string.ui_empty_trash), () -> deleteForever(filtered(),true)));
                    column.addView(actions,lp(-1,-2));
                }
            } else if (!filtered().isEmpty()) {
                LinearLayout controls=d.row();
                controls.setPadding(margin,0,Math.max(dp(8),margin-dp(10)),0);
                TextView count=d.label(noteCount(filtered().size()),13,d.muted,Design.MEDIUM);
                controls.addView(count,new LinearLayout.LayoutParams(0,-2,1));
                if (!selecting) {
                    LinearLayout tools=d.row();
                    tools.setBackground(d.shape(d.inset,17,0));
                    tools.addView(d.button(gallery ? "grid" : "list",t(R.string.ui_note_view),
                        d.text,this::chooseViewMode),lp(dp(48),dp(48)));
                    View divider=new View(this);
                    divider.setBackgroundColor(d.line);
                    tools.addView(divider,lp(1,dp(18)));
                    tools.addView(d.button("more",t(R.string.ui_sort_and_select),d.text,this::listActions),lp(dp(48),dp(48)));
                    controls.addView(tools,lp(-2,-2));
                }
                controls.setMinimumHeight(dp(48));
                column.addView(controls,lp(-1,-2));
            }
            resultArea=d.column();
            column.addView(resultArea,new LinearLayout.LayoutParams(-1,0,1));
            showResults();
        }
        if (selecting) navigationSelection(column); else navigation(column);
        if (animate) d.enter(column,dp(motion));
        host.requestApplyInsets();
    }

    private String noteCount(int count) {
        return getResources().getQuantityString(R.plurals.note_count,count,count);
    }
    private void navigate(String where) {
        int from=navIndex(tab), to=navIndex(where);
        if (from==to && section.isEmpty() && screen.isEmpty()) return;
        boolean horizontal=from!=to && screen.isEmpty() && d.animate() && root.getWidth()>0;
        View outgoing=horizontal ? root.getChildAt(0) : null;
        if (screen.isEmpty() && section.isEmpty()) {
            saveListPosition();
            tabPositions[from]=listPosition;
            tabOffsets[from]=listOffset;
        } else if (folderFromHome) {
            tabPositions[0]=homeListPosition;
            tabOffsets[0]=homeListOffset;
        }
        hideKeyboard();
        previousTab=from;
        tab=where; section=""; filter=""; screen=""; folderFromHome=false; selecting=false; selected.clear();
        listPosition=tabPositions[to];
        listOffset=tabOffsets[to];
        showHome(!horizontal);
        if ("search".equals(where) && search!=null) {
            EditText field=search;
            field.requestFocus();
            field.post(() -> {
                if (field==search && field.isShown() && field.hasFocus()) showKeyboard(field);
            });
        }
        if (horizontal) {
            float distance=root.getWidth()*(to>from ? 1 : -1);
            View incoming=root.getChildAt(0);
            incoming.setTranslationX(distance);
            incoming.animate().translationX(0).setInterpolator(Design.EASE).setDuration(300).start();
            depart(outgoing,-distance,0,300);
        }
    }
    private void navigateFilter(String kind,String name) {
        navigateFilter(kind,name,false);
    }
    private void navigateFilter(String kind,String name,boolean fromHome) {
        if (fromHome) {
            saveListPosition();
            homeListPosition=listPosition;
            homeListOffset=listOffset;
        }
        folderFromHome=fromHome;
        tab="notes"; section=kind; filter=name; selecting=false; selected.clear(); resetList(); showHome(true);
    }

    private void leaveSection() {
        if (!folderFromHome) { navigate("organize"); return; }
        folderFromHome=false;
        section="";
        filter="";
        listPosition=homeListPosition;
        listOffset=homeListOffset;
        showHome(true,-4);
    }

    private boolean showHomeFolders() {
        return tab.equals("notes") && section.isEmpty() && !selecting && !folders.isEmpty();
    }

    private View folderHeader() {
        LinearLayout header=d.row();
        header.setPadding(dp(10),0,dp(5),0);
        TextView label=d.label(t(R.string.ui_folders),15,d.text,Design.DISPLAY);
        label.setAccessibilityHeading(true);
        header.addView(label,new LinearLayout.LayoutParams(0,-2,1));
        Design.Glyph chevron=new Design.Glyph(this,"down",d.muted);
        chevron.scale=17;
        chevron.setRotation(homeFoldersExpanded ? 0 : -90);
        header.addView(chevron,lp(dp(42),dp(48)));
        header.setContentDescription(homeFoldersExpanded ? t(R.string.ui_collapse_folders) : t(R.string.ui_expand_folders));
        header.setBackground(d.touch(Color.TRANSPARENT,12));
        header.setFocusable(true);
        header.setOnClickListener(v -> {
            boolean next=!homeFoldersExpanded;
            try { store.optionSave("homeFoldersExpanded",Boolean.toString(next)); }
            catch (RuntimeException error) { failure(t(R.string.ui_couldn_t_save_the_setting),error); return; }
            haptic(v);
            homeFoldersExpanded=next;
            animateFolders=true;
            saveListPosition();
            showResults();
        });
        return header;
    }

    private View folderCard(FolderTile folder,boolean grid) {
        LinearLayout container=d.column();
        container.setClipChildren(false);
        LinearLayout tile=grid ? d.column() : d.row();
        tile.setPadding(dp(grid ? 15 : 13),dp(13),dp(grid ? 15 : 10),dp(13));
        tile.setMinimumHeight(dp(grid ? 132 : 91));
        tile.setBackground(grid ? d.noteCard(18,false) : d.touch(Color.TRANSPARENT,12));
        if (grid) tile.setElevation(dp(d.dark ? 3 : 2));
        Design.Glyph icon=new Design.Glyph(this,"folder",d.text);
        icon.scale=grid ? 27 : 25;
        tile.addView(icon,lp(dp(grid ? 29 : 34),dp(30)));
        LinearLayout text=d.column();
        text.setPadding(grid ? 0 : dp(9),0,0,0);
        if (grid) {
            tile.addView(new View(this),new LinearLayout.LayoutParams(1,dp(7),1));
            tile.addView(text,lp(-1,-2));
        } else tile.addView(text,new LinearLayout.LayoutParams(0,-2,1));
        TextView name=d.label(folder.name,17,d.text,Design.DISPLAY);
        name.setLetterSpacing(-.016f);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(name,lp(-1,-2));
        TextView count=d.label(noteCount(folder.count),12,d.muted,Design.MEDIUM);
        count.setPadding(0,dp(4),0,0);
        text.addView(count,lp(-1,-2));
        if (!grid) {
            Design.Glyph more=new Design.Glyph(this,"next",d.muted);
            more.scale=15;
            tile.addView(more,lp(dp(26),dp(28)));
        }
        container.addView(tile,lp(-1,-2));
        if (!grid) {
            LinearLayout.LayoutParams line=lp(-1,1);
            line.setMargins(dp(56),0,dp(10),0);
            container.addView(d.rule(),line);
        }
        tile.setContentDescription(folder.name+" · "+noteCount(folder.count));
        tile.setTooltipText(folder.name);
        tile.setFocusable(true);
        d.press(tile,.992f);
        tile.setOnClickListener(v -> navigateFilter("folder",folder.name,true));
        onLongPress(tile,view -> { collectionActions("folders",folder.name); return true; });
        return container;
    }

    private static final class FolderTile {
        final String name;
        final int count;
        FolderTile(String name,int count) { this.name=name; this.count=count; }
    }

    private static final class FolderRow {
        final List<FolderTile> tiles=new ArrayList<>();
    }
    private static final Object FOLDER_HEADER=new Object();

    private String sectionTitle() {
        switch (section) {
            case "pin": return t(R.string.ui_pinned);
            case "favorite": return t(R.string.ui_favorites);
            case "archive": return t(R.string.ui_archive);
            case "trash": return t(R.string.ui_recently_deleted);
            case "folder": return filter;
            case "tag": return "#" + filter;
            default: return getString(R.string.launcher_name);
        }
    }
    private int navIndex(String key) { return key.equals("notes") ? 0 : key.equals("organize") ? 1 : 2; }

    private void navigation(View source) {
        LinearLayout bar=d.row();
        bar.setPadding(dp(14),dp(7),dp(14),dp(9));
        bar.setClipChildren(false); bar.setClipToPadding(false);
        FrameLayout footer=new FrameLayout(this);
        dock=footer;
        footer.setClipChildren(false);
        View bottomFade=new View(this);
        bottomFade.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int neutral=d.background & 0x00ffffff;
        bottomFade.setBackground(new android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{neutral,neutral|0xac000000,d.background}));
        footer.addView(bottomFade,new FrameLayout.LayoutParams(-1,dockHeight()+dp(16),Gravity.BOTTOM));
        FrameLayout.LayoutParams centered=new FrameLayout.LayoutParams(-1,-2,Gravity.CENTER);
        footer.addView(bar,centered);
        host.addView(footer,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
        if (keyboardVisible && tab.equals("search")) footer.setVisibility(View.GONE);
        footer.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            int width=Math.min(r-l,dp(530));
            if (width > 0 && centered.width != width) { centered.width=width; bar.setLayoutParams(centered); }
        });
        FrameLayout glass=new FrameLayout(this);
        dockBackdrop=d.floatingSurface(glass,source,d.background,27,false);
        LinearLayout menu=d.row();
        menu.setPadding(dp(4),dp(4),dp(4),dp(4));
        View indicator=new View(this);
        indicator.setBackground(d.shape(d.dark ? 0xa4515158 : 0xb9ffffff,22,d.dark ? 0x335c5c66 : 0xffdadbe1));
        LinearLayout.LayoutParams dockParams=new LinearLayout.LayoutParams(0,dockHeight(),1);
        bar.addView(glass,dockParams);
        glass.addView(indicator,new FrameLayout.LayoutParams(0,0));
        glass.addView(menu,new FrameLayout.LayoutParams(-1,-1));
        navItem(menu,"notes","note",t(R.string.ui_notes));
        navItem(menu,"organize","folder",t(R.string.ui_folders));
        navItem(menu,"search","search",t(R.string.ui_search));
        int from=previousTab;
        previousTab=-1;
        menu.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            private boolean first=true;
            @Override public void onLayoutChange(View v,int l,int t,int r,int b,int ol,int ot,int or,int ob) {
                View active=menu.getChildAt(navIndex(tab));
                if (active.getWidth()==0 || (!first && r-l==or-ol && b-t==ob-ot)) return;
                FrameLayout.LayoutParams frame=new FrameLayout.LayoutParams(active.getWidth(),active.getHeight());
                frame.topMargin=active.getTop();
                indicator.setLayoutParams(frame);
                indicator.animate().cancel();
                if (first && from>=0 && from!=navIndex(tab) && d.animate()) {
                    indicator.setTranslationX(menu.getChildAt(from).getLeft());
                    indicator.animate().translationX(active.getLeft()).setDuration(270).setInterpolator(Design.EASE).start();
                } else indicator.setTranslationX(active.getLeft());
                first=false;
            }
        });
        FrameLayout compose=new FrameLayout(this) {
            @Override public CharSequence getAccessibilityClassName() { return android.widget.Button.class.getName(); }
        };
        compose.setContentDescription(t(R.string.ui_new_note));
        compose.setFocusable(true);
        FrameLayout face=new FrameLayout(this);
        face.setDuplicateParentStateEnabled(true);
        face.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        createBackdrop=d.floatingSurface(face,source,d.background,23,true);
        Design.Glyph create=new Design.Glyph(this,"edit",d.onAccent);
        create.scale=25;
        face.addView(create,new FrameLayout.LayoutParams(-1,-1));
        face.setForeground(d.touch(Color.TRANSPARENT,23));
        d.press(face,.93f);
        compose.addView(face,new FrameLayout.LayoutParams(-1,-1));
        compose.setOnClickListener(v -> createNote());
        LinearLayout.LayoutParams action=lp(dp(58),dp(58));
        action.leftMargin=dp(10);
        bar.addView(compose,action);
    }

    private void navItem(LinearLayout menu,String key,String glyph,String label) {
        boolean active=tab.equals(key);
        LinearLayout item=d.column();
        item.setGravity(Gravity.CENTER);
        item.setContentDescription(label);
        item.setSelected(active); item.setFocusable(true);
        item.setPadding(dp(2),dp(3),dp(2),dp(3));
        item.setMinimumHeight(dp(48)); item.setBackground(d.touch(Color.TRANSPARENT,23));
        int ink=active ? d.text : d.muted;
        Design.Glyph icon=new Design.Glyph(this,glyph,ink);
        icon.setSelected(active);
        item.addView(icon,lp(dp(28),dp(24)));
        TextView text=d.label(label,11.5f,ink,active ? Design.MEDIUM : Design.SANS);
        text.setMaxLines(1); text.setEllipsize(TextUtils.TruncateAt.END); text.setGravity(Gravity.CENTER);
        text.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        item.addView(text,new LinearLayout.LayoutParams(-1,-2));
        d.press(item,.93f);
        item.setOnClickListener(v -> {
            if (tab.equals(key) && section.isEmpty() && screen.isEmpty()) return;
            haptic(v);
            navigate(key);
        });
        menu.addView(item,new LinearLayout.LayoutParams(0,-2,1));
    }
    private void navigationSelection(View source) {
        FrameLayout footer=new FrameLayout(this);
        dock=footer;
        FrameLayout capsule=new FrameLayout(this);
        dockBackdrop=d.floatingSurface(capsule,source,d.background,25,false);
        LinearLayout actions=d.row();
        actions.setPadding(dp(4),dp(3),dp(4),dp(3));
        Design.Glyph exitSelection=d.button("close",t(R.string.ui_exit_selection),d.text,this::exitSelection);
        exitSelection.scale=19;
        actions.addView(exitSelection,lp(dp(48),dp(48)));
        selectionCount=d.label("",14,d.text,Design.MEDIUM);
        selectionCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        selectionCount.setMaxLines(2);
        actions.addView(selectionCount,new LinearLayout.LayoutParams(0,-2,1));
        selectionAll=d.button("select-all",t(R.string.ui_select_all),d.text,this::toggleAll);
        selectionAll.scale=19;
        actions.addView(selectionAll,lp(dp(48),dp(48)));
        selectionActions=d.action(t(R.string.ui_actions),this::batchActions);
        selectionActions.setPadding(dp(10),0,dp(10),0);
        actions.addView(selectionActions,lp(-2,-2));
        capsule.addView(actions,new FrameLayout.LayoutParams(-1,-1));
        FrameLayout.LayoutParams frame=new FrameLayout.LayoutParams(-1,Math.max(dp(56),dockHeight()),Gravity.CENTER);
        frame.setMargins(dp(14),dp(7),dp(14),dp(9));
        footer.addView(capsule,frame);
        host.addView(footer,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
        footer.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            int width=Math.min(r-l-dp(28),dp(460));
            if (width>0 && frame.width!=width) { frame.width=width; capsule.setLayoutParams(frame); }
        });
        updateSelection();
        if (enteringSelection && departingDock==null) d.enter(capsule,dp(4),.975f);
        enteringSelection=false;
    }

    private void startSelection() {
        if (selecting) return;
        saveListPosition();
        hideKeyboard();
        selecting=true;
        enteringSelection=true;
        switchDock(true);
    }

    private void exitSelection() {
        saveListPosition();
        selected.clear();
        selecting=false;
        switchDock(false);
    }

    private void switchDock(boolean entering) {
        clearDockTransition();
        FrameLayout before=dock;
        if (before==null || before.getVisibility()!=View.VISIBLE || !before.isLaidOut() ||
            before.getWidth()<=0 || before.getHeight()<=0 || !d.animate()) {
            showHome(false);
            return;
        }
        FrameLayout frame=host;
        android.graphics.Bitmap image=android.graphics.Bitmap.createBitmap(before.getWidth(),before.getHeight(),
            android.graphics.Bitmap.Config.ARGB_8888);
        before.draw(new android.graphics.Canvas(image));
        ImageView snapshot=new ImageView(this);
        snapshot.setImageBitmap(image);
        snapshot.layout(before.getLeft(),before.getTop(),before.getRight(),before.getBottom());
        showHome(false);
        departingDock=snapshot;
        frame.getOverlay().add(snapshot);
        snapshot.animate().alpha(0f).scaleX(entering ? 1.018f : .975f).scaleY(.98f)
            .setDuration(190).setInterpolator(Design.EASE).withEndAction(() -> {
                frame.getOverlay().remove(snapshot);
                if (departingDock==snapshot) departingDock=null;
            }).start();
    }

    private void clearDockTransition() {
        if (departingDock==null) return;
        View before=departingDock;
        departingDock=null;
        before.animate().cancel();
        host.getOverlay().remove(before);
    }

    private void toggleAll() {
        List<NotesStore.Note> visible=filtered();
        boolean all=!visible.isEmpty() && visible.stream().allMatch(note -> selected.contains(note.id));
        for (NotesStore.Note note : visible) {
            if (all) selected.remove(note.id);
            else selected.add(note.id);
        }
        updateSelection();
    }

    private void updateSelection() {
        if (selectionCount!=null) {
            selectionCount.setText(t(R.string.ui_selected)+selected.size());
            selectionActions.setEnabled(!selected.isEmpty());
            selectionActions.setAlpha(selected.isEmpty() ? .48f : 1f);
            List<NotesStore.Note> visible=filtered();
            boolean all=!visible.isEmpty() && visible.stream().allMatch(note -> selected.contains(note.id));
            selectionAll.setSelected(all);
            selectionAll.invalidate();
            selectionAll.setContentDescription(all ? t(R.string.ui_deselect_all) : t(R.string.ui_select_all));
        }
        if (list!=null) refreshSelectionRows(list);
    }

    private void refreshSelectionRows(View view) {
        if (view instanceof NoteCard) ((NoteCard)view).updateSelection();
        else if (view instanceof PreviewCard) ((PreviewCard)view).updateSelection();
        else if (view instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)view;
            for (int i=0;i<group.getChildCount();i++) refreshSelectionRows(group.getChildAt(i));
        }
    }

    private void buildSearch(LinearLayout parent) {
        LinearLayout wrap=d.row();
        wrap.setPadding(dp(8),0,dp(5),0);
        wrap.setBackground(d.shape(d.inset,16,0));
        wrap.addView(new Design.Glyph(this,"search",d.muted),lp(dp(40),dp(48)));
        search=new EditText(d.context);
        d.tuneInput(search);
        search.setContentDescription(t(R.string.ui_search_query));
        search.setEnabled(!selecting);
        search.setTextColor(d.text); search.setHintTextColor(d.muted); search.setTextSize(16);
        search.setSingleLine(true); search.setPadding(0,dp(8),0,dp(8));
        search.setTypeface(Design.SANS);
        search.setBackgroundColor(Color.TRANSPARENT);
        search.setHint(t(R.string.ui_title_text_tag_or_folder));
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((view,id,event) -> { hideKeyboard(); view.clearFocus(); return true; });
        search.setText(query);
        search.setSelection(query.length());
        wrap.addView(search,new LinearLayout.LayoutParams(0,-2,1));
        wrap.addView(d.button("close",t(R.string.ui_clear_search),d.muted,() -> search.setText("")));
        LinearLayout.LayoutParams box=lp(-1,-2); box.setMargins(contentMargin(),0,contentMargin(),dp(8)); parent.addView(wrap,box);
        resultArea=d.column();
        parent.addView(resultArea,new LinearLayout.LayoutParams(-1,0,1));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s,int a,int c,int n) {}
            @Override public void onTextChanged(CharSequence s,int a,int before,int n) { query=s.toString(); resetList(); showResults(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        showResults();
    }

    private boolean include(NotesStore.Note n) {
        if (tab.equals("search")) {
            String q=query.trim().toLowerCase(Locale.ROOT);
            return !n.locked() && !q.isEmpty() && n.state != NotesStore.TRASH && (contains(n.title,q) || contains(n.body,q) ||
                contains(n.folder,q) || n.tags.stream().anyMatch(tag -> contains("#"+tag,q)) ||
                n.attachments.stream().anyMatch(a -> contains(a.name,q)));
        }
        switch (section) {
            case "archive": return n.state == NotesStore.ARCHIVE;
            case "trash": return n.state == NotesStore.TRASH;
            case "pin": return n.state == NotesStore.ACTIVE && n.pinned;
            case "favorite": return n.state != NotesStore.TRASH && n.favorite;
            case "tag": return n.state != NotesStore.TRASH && n.tags.stream().anyMatch(tag -> tag.equalsIgnoreCase(filter));
            case "folder": return n.state != NotesStore.TRASH && n.folder.equalsIgnoreCase(filter);
            default: return n.state == NotesStore.ACTIVE;
        }
    }
    private boolean contains(String value,String normalized) { return value.toLowerCase(Locale.ROOT).contains(normalized); }
    private List<NotesStore.Note> filtered() {
        ArrayList<NotesStore.Note> result=new ArrayList<>();
        for (NotesStore.Note n : notes) if (include(n)) result.add(n);
        Comparator<NotesStore.Note> cmp;
        if (sort.equals("title")) cmp=Comparator.comparing(NotesStore.Note::label,String.CASE_INSENSITIVE_ORDER);
        else if (sort.equals("created")) cmp=Comparator.comparingLong((NotesStore.Note n) -> n.created).reversed();
        else cmp=Comparator.comparingLong((NotesStore.Note n) -> n.modified).reversed();
        if (section.isEmpty() && tab.equals("notes")) cmp=Comparator.comparing((NotesStore.Note n) -> !n.pinned).thenComparing(cmp);
        result.sort(cmp);
        return result;
    }

    private void showResults() {
        if (resultArea == null) return;
        if (dockBackdrop!=null) dockBackdrop.refresh();
        if (createBackdrop!=null) createBackdrop.refresh();
        boolean hadContent=resultArea.getChildCount()>0;
        boolean wasEmpty=list==null;
        list=null;
        resultArea.removeAllViews();
        List<NotesStore.Note> rows=filtered();
        if (rows.isEmpty() && !showHomeFolders()) {
            View blank=emptyResults();
            resultArea.addView(blank,lp(-1,-1));
            if (hadContent && !wasEmpty) d.enter(blank,dp(3),.995f);
            return;
        }
        list=new ListView(this);
        list.setDivider(null); list.setDividerHeight(0); list.setCacheColorHint(Color.TRANSPARENT);
        list.setVerticalScrollBarEnabled(false); list.setClipToPadding(false);
        if (!d.dark && gallery && tab.equals("notes")) list.setClipChildren(false);
        list.setSelector(android.R.color.transparent);
        int side=contentMargin()-dp(6);
        list.setPadding(side,0,side,dockHeight()+dp(25));
        list.setAdapter(new NoteRows(rows, gallery && tab.equals("notes")));
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view,int state) {}
            @Override public void onScroll(AbsListView view,int first,int visible,int total) {
                if (list!=view) return;
                if (dockBackdrop!=null) dockBackdrop.refresh();
                if (createBackdrop!=null) createBackdrop.refresh();
            }
        });
        resultArea.addView(list,lp(-1,-1));
        if (hadContent && wasEmpty) d.enter(list,dp(3),.995f);
        if (listPosition > 0 || listOffset != 0) list.setSelectionFromTop(listPosition,listOffset);
        if (animateFolders) {
            animateFolders=false;
            ListView visible=list;
            visible.setAlpha(.84f);
            if (d.animate()) visible.animate().alpha(1).setInterpolator(Design.EASE).setDuration(190).start();
            else visible.setAlpha(1);
        }
        if (!animatedNotes.isEmpty()) {
            ListView rendered=list;
            Set<String> changes=new HashSet<>(animatedNotes);
            animatedNotes.clear();
            rendered.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override public boolean onPreDraw() {
                    rendered.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (rendered==list)
                        for (int i=0;i<rendered.getChildCount();i++) animateChanged(rendered.getChildAt(i),changes);
                    return true;
                }
            });
        }
    }

    private void animateChanged(View view,Set<String> changes) {
        if (view instanceof NoteCard) {
            NoteCard card=(NoteCard)view;
            if (card.bound!=null && changes.contains(card.bound.id)) d.enter(card.row,dp(4));
        } else if (view instanceof ViewGroup) {
            ViewGroup group=(ViewGroup)view;
            for (int i=0;i<group.getChildCount();i++) animateChanged(group.getChildAt(i),changes);
        }
    }

    private View emptyResults() {
        if (tab.equals("search")) return query.trim().isEmpty()
            ? empty(t(R.string.ui_search_notes),"","search")
            : empty(t(R.string.ui_no_matches),t(R.string.ui_try_another_search_or_part_of),"search");
        switch (section) {
            case "trash": return empty(t(R.string.ui_trash_is_empty),t(R.string.ui_deleted_notes_will_appear_here),"trash");
            case "archive": return empty(t(R.string.ui_archive_is_empty),t(R.string.ui_archived_notes_will_appear_here),"archive");
            case "favorite": return empty(t(R.string.ui_no_favorites_yet),t(R.string.ui_add_a_note_to_favorites_from),"star");
            case "pin": return empty(t(R.string.ui_no_pinned_notes),t(R.string.ui_pin_an_important_note_from_its),"pin");
            case "folder": return empty(t(R.string.ui_this_folder_is_empty),t(R.string.ui_create_a_note_here_or_move),"folder");
            case "tag": return empty(t(R.string.ui_no_notes_with_this_tag),t(R.string.ui_add_a_tag_from_a_note),"tag");
            default: return empty(t(R.string.ui_no_notes_yet),t(R.string.ui_tap_the_pencil_below_to_start),"note");
        }
    }

    private View empty(String title,String caption,String icon) {
        ScrollView scroll=new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout framing=d.column();
        framing.setGravity(Gravity.CENTER);
        framing.setPadding(dp(30),dp(12),dp(30),dockHeight()+dp(20));
        scroll.addView(framing,new ScrollView.LayoutParams(-1,-2));
        Design.Glyph drawing=new Design.Glyph(this,icon,d.muted);
        drawing.scale=29;
        framing.addView(drawing,lp(dp(42),dp(43)));
        gap(framing,10);
        TextView heading=d.label(title,19,d.text,Design.DISPLAY);
        heading.setAccessibilityHeading(true);
        heading.setGravity(Gravity.CENTER);
        heading.setMaxWidth(dp(340));
        framing.addView(heading,lp(-2,-2));
        if (!caption.isEmpty()) {
            gap(framing,7);
            TextView details=d.label(caption,13,d.muted,Design.SANS);
            details.setGravity(Gravity.CENTER);
            details.setMaxWidth(dp(260));
            details.setLineSpacing(dp(2),1f);
            framing.addView(details,lp(-2,-2));
        }
        return scroll;
    }

    private final class NoteRows extends BaseAdapter {
        private final ArrayList<Object> rows=new ArrayList<>();
        private final boolean grid;
        private final int columns;
        NoteRows(List<NotesStore.Note> notes,boolean grid) {
            this.grid=grid;
            Configuration config=getResources().getConfiguration();
            columns=grid && previewGallery ? 2 : config.screenWidthDp<310 || (config.screenWidthDp<440 && config.fontScale>=1.45f) ? 1 : 2;
            if (showHomeFolders()) {
                rows.add(FOLDER_HEADER);
                if (homeFoldersExpanded) {
                    Map<String,Integer> counts=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    for (NotesStore.Note note:MainActivity.this.notes) {
                        if (note.state!=NotesStore.TRASH) counts.merge(note.folder,1,Integer::sum);
                    }
                    FolderRow row=null;
                    for (String name:folders) {
                        if (row==null || row.tiles.size()==(grid ? columns : 1)) {
                            row=new FolderRow();
                            rows.add(row);
                        }
                        row.tiles.add(new FolderTile(name,counts.getOrDefault(name,0)));
                    }
                }
            }
            boolean split=tab.equals("notes") && section.isEmpty() && !sort.equals("title");
            String prev=null;
            ArrayList<NotesStore.Note> pair=null;
            for (NotesStore.Note n : notes) {
                String group = tab.equals("notes") && section.isEmpty() && n.pinned ? t(R.string.ui_pinned) :
                    split ? timeGroup(sort.equals("created") ? n.created : n.modified) : "";
                if (!group.equals(prev)) {
                    if (!group.isEmpty()) rows.add(group);
                    prev=group; pair=null;
                }
                if (!grid) rows.add(n);
                else {
                    if (pair == null || pair.size() == columns) { pair=new ArrayList<>(); rows.add(pair); }
                    pair.add(n);
                }
            }
        }
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public int getViewTypeCount() { return 5; }
        @Override public int getItemViewType(int i) {
            Object item=getItem(i);
            if (item==FOLDER_HEADER) return 3;
            if (item instanceof FolderRow) return 4;
            return item instanceof String ? 0 : grid ? 2 : 1;
        }
        @Override public boolean isEnabled(int i) { return false; }
        @Override public View getView(int i,View old,ViewGroup parent) {
            Object item=getItem(i);
            if (item==FOLDER_HEADER) return old==null ? folderHeader() : old;
            if (item instanceof FolderRow) {
                FolderRow folders=(FolderRow)item;
                if (!grid) return folderCard(folders.tiles.get(0),false);
                LinearLayout row=old instanceof LinearLayout ? (LinearLayout)old : d.row();
                row.removeAllViews();
                row.setGravity(Gravity.TOP);
                row.setClipChildren(false);
                for (int index=0;index<columns;index++) {
                    LinearLayout.LayoutParams tile=new LinearLayout.LayoutParams(0,-2,1);
                    tile.setMargins(dp(4),dp(4),dp(4),dp(4));
                    row.addView(index<folders.tiles.size() ? folderCard(folders.tiles.get(index),true) : new View(MainActivity.this),tile);
                }
                return row;
            }
            if (item instanceof String) {
                TextView heading=old instanceof TextView ? (TextView)old : d.label("",13,d.muted,Design.MEDIUM);
                heading.setPadding(dp(8),dp(17),dp(8),dp(8));
                heading.setLetterSpacing(.019f); heading.setText((String)item);
                heading.setAccessibilityHeading(true); return heading;
            }
            if (!grid) {
                NoteCard card=old instanceof NoteCard ? (NoteCard)old : new NoteCard(false);
                card.bind((NotesStore.Note)item);
                return card;
            }
            @SuppressWarnings("unchecked") ArrayList<NotesStore.Note> pair=(ArrayList<NotesStore.Note>) item;
            LinearLayout row;
            if (old instanceof LinearLayout) row=(LinearLayout)old;
            else {
                row=d.row(); row.setGravity(Gravity.TOP);
                row.setClipChildren(false);
                for (int j=0;j<columns;j++) {
                    LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);
                    p.setMargins(dp(4),dp(4),dp(4),dp(4));
                    row.addView(previewGallery ? new PreviewCard() : new NoteCard(true),p);
                }
            }
            for (int j=0;j<columns;j++) {
                View card=row.getChildAt(j);
                card.setVisibility(j < pair.size() ? View.VISIBLE : View.INVISIBLE);
                if (j < pair.size()) {
                    if (card instanceof PreviewCard) ((PreviewCard)card).bind(pair.get(j));
                    else ((NoteCard)card).bind(pair.get(j));
                }
            }
            return row;
        }
    }

    private final class PreviewCard extends LinearLayout {
        final FrameLayout paper;
        final TextView excerpt, title, date;
        final ImageView previewImage;
        final Design.Glyph lock, selection, reminder;
        final View fade;
        NotesStore.Note bound;

        PreviewCard() {
            super(MainActivity.this);
            setOrientation(VERTICAL);
            setPadding(dp(1),dp(2),dp(1),dp(8));
            if (!d.dark) { setClipChildren(false); setClipToPadding(false); }
            paper=new FrameLayout(MainActivity.this) {
                @Override protected void onMeasure(int width, int height) {
                    int side=View.MeasureSpec.getSize(width);
                    super.onMeasure(width,View.MeasureSpec.makeMeasureSpec(side,View.MeasureSpec.EXACTLY));
                }
            };
            paper.setClipToOutline(true);
            if (!d.dark) paper.setElevation(dp(2));
            excerpt=d.label("",12,d.text,Design.SANS);
            excerpt.setGravity(Gravity.TOP);
            excerpt.setPadding(dp(12),dp(12),dp(12),dp(14));
            paper.addView(excerpt,new FrameLayout.LayoutParams(-1,-1));
            previewImage=new ImageView(MainActivity.this);
            previewImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
            FrameLayout.LayoutParams imageParams=new FrameLayout.LayoutParams(-1,dp(62),Gravity.BOTTOM);
            imageParams.setMargins(dp(8),0,dp(8),dp(8));
            previewImage.setBackground(d.shape(d.inset,9,0));
            previewImage.setClipToOutline(true);
            paper.addView(previewImage,imageParams);
            fade=new View(MainActivity.this);
            paper.addView(fade,new FrameLayout.LayoutParams(-1,dp(25),Gravity.BOTTOM));
            lock=new Design.Glyph(MainActivity.this,"lock",d.muted);
            lock.scale=25;
            paper.addView(lock,new FrameLayout.LayoutParams(dp(48),dp(48),Gravity.CENTER));
            selection=new Design.Glyph(MainActivity.this,"selection",d.text);
            selection.scale=18;
            reminder=new Design.Glyph(MainActivity.this,"bell",d.muted);
            reminder.scale=15;
            reminder.setContentDescription(t(R.string.ui_reminder_generic));
            paper.addView(selection,new FrameLayout.LayoutParams(dp(34),dp(34),Gravity.TOP|Gravity.END));
            addView(paper,lp(-1,-2));
            title=d.label("",14,d.text,Design.MEDIUM);
            title.setPadding(dp(3),dp(7),dp(3),0);
            title.setMaxLines(2); title.setEllipsize(TextUtils.TruncateAt.END);
            addView(title,lp(-1,-2));
            date=d.label("",12,d.muted,Design.SANS);
            date.setPadding(dp(3),dp(3),dp(3),0);
            LinearLayout foot=d.row();
            foot.addView(date,new LinearLayout.LayoutParams(0,-2,1));
            foot.addView(reminder,lp(dp(20),dp(18)));
            addView(foot,lp(-1,-2));
            for (View view:new View[]{excerpt,title,date,previewImage,lock,selection,fade})
                view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void bind(NotesStore.Note note) {
            bound=note;
            boolean locked=note.protectedNote();
            updateSelection();
            lock.setVisibility(locked ? VISIBLE : GONE);
            reminder.setVisibility(ReminderReceiver.active(note) ? VISIBLE : GONE);
            excerpt.setVisibility(locked ? GONE : VISIBLE);
            fade.setVisibility(!locked && note.body.length()>240 ? VISIBLE : GONE);
            previewImage.setTag(null);
            previewImage.setImageDrawable(null);
            previewImage.setVisibility(GONE);
            if (locked) excerpt.setText("");
            else {
                int length=Math.min(note.body.length(),1000);
                if (length>0 && Character.isHighSurrogate(note.body.charAt(length-1))) length--;
                SpannableStringBuilder text=RichText.preview(note.body.substring(0,length),note.styles,d);
                if (!note.attachments.isEmpty() && note.body.length()<240) {
                    NotesStore.Attachment first=note.attachments.get(0);
                    if (text.length()>0) text.append("\n\n");
                    text.append(first.name);
                    if (note.attachments.size()>1) text.append("  +").append(Integer.toString(note.attachments.size()-1));
                    if (first.mime.startsWith("image/") && note.body.length()<84
                        && getResources().getConfiguration().screenWidthDp>=310) {
                        previewImage.setVisibility(VISIBLE);
                        loadImage(first,previewImage,240);
                    }
                }
                excerpt.setText(text);
            }
            title.setText(locked ? t(R.string.ui_locked_note) : note.label());
            date.setText(shortDate(sort.equals("created") ? note.created : note.modified));
            setContentDescription(title.getText()+", "+date.getText());
            setOnClickListener(view -> { if (selecting) toggleSelection(note); else open(note,false); });
            onLongPress(this,view -> { if (selecting) toggleSelection(note); else noteActions(note); return true; });
        }

        void updateSelection() {
            if (bound==null) return;
            boolean marked=selected.contains(bound.id);
            setSelected(marked);
            paper.setBackground(bound.protectedNote() ? d.shape(marked ? d.selection : d.inset,18,d.line) : d.noteCard(18,marked,true));
            selection.setVisibility(selecting ? VISIBLE : GONE);
            selection.setSelected(marked);
            selection.invalidate();
            int surface=marked ? d.selection : d.panel;
            fade.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,new int[]{surface & 0x00ffffff,surface}));
        }
    }

    private final class NoteCard extends LinearLayout {
        final TextView title, body, meta, listDate;
        final ImageView image;
        final Design.Glyph state, lock, selectionMark, reminder;
        final LinearLayout row;
        final boolean tiled;
        NotesStore.Note bound;
        NoteCard(boolean tiled) {
            super(MainActivity.this); this.tiled=tiled;
            setOrientation(VERTICAL);
            row=tiled ? d.column() : d.row();
            android.graphics.drawable.StateListDrawable surface=new android.graphics.drawable.StateListDrawable();
            int radius=tiled ? 18 : 12;
            surface.addState(new int[]{android.R.attr.state_selected},tiled ? d.noteCard(radius,true,true) : d.touch(d.inset,12));
            surface.addState(new int[0],tiled ? d.noteCard(radius,false,true) : d.touch(Color.TRANSPARENT,12));
            row.setBackground(surface);
            if (tiled) {
                row.setElevation(dp(d.dark ? 3 : 2));
                if (!d.dark) setClipChildren(false);
            }
            row.setMinimumHeight(dp(tiled ? 132 : 91));
            row.setPadding(dp(tiled ? 15 : 13),dp(13),dp(tiled ? 15 : 10),dp(13));
            LinearLayout content=d.column();
            LinearLayout headline=d.row();
            title=d.label("",17,d.text,Design.DISPLAY); title.setLetterSpacing(-.016f); title.setLineSpacing(dp(2),1f); title.setMaxLines(tiled || getResources().getConfiguration().screenWidthDp < 380 ? 2 : 1); title.setEllipsize(TextUtils.TruncateAt.END);
            headline.addView(title,new LinearLayout.LayoutParams(0,-2,1));
            state=new Design.Glyph(MainActivity.this,"star",d.muted); state.scale=15;
            headline.addView(state,lp(dp(25),dp(21)));
            reminder=new Design.Glyph(MainActivity.this,"bell",d.muted);
            reminder.scale=15;
            reminder.setContentDescription(t(R.string.ui_reminder_generic));
            headline.addView(reminder,lp(dp(24),dp(21)));
            lock=new Design.Glyph(MainActivity.this,"lock",d.muted); lock.scale=15;
            headline.addView(lock,lp(dp(25),dp(21)));
            selectionMark=new Design.Glyph(MainActivity.this,"selection",d.accent);
            selectionMark.scale=18;
            headline.addView(selectionMark,lp(dp(27),dp(21)));
            listDate=tiled ? null : d.label("",11.5f,d.muted,Design.SANS);
            if (listDate!=null) {
                listDate.setSingleLine(true);
                listDate.setEllipsize(TextUtils.TruncateAt.END);
                listDate.setMaxWidth(dp(70));
                LinearLayout.LayoutParams end=lp(-2,-2);
                end.leftMargin=dp(7);
                headline.addView(listDate,end);
            }
            content.addView(headline,lp(-1,-2));
            body=d.label("",14,d.muted,Design.SANS); body.setLineSpacing(dp(2),1.05f); body.setEllipsize(TextUtils.TruncateAt.END); body.setMaxLines(tiled ? 2 : 1);
            body.setPadding(0,dp(5),0,dp(5)); content.addView(body,lp(-1,-2));
            meta=d.label("",11.5f,d.muted,Design.MEDIUM); meta.setMaxLines(1); meta.setEllipsize(TextUtils.TruncateAt.END);
            content.addView(meta,lp(-1,-2));
            row.addView(content,tiled ? lp(-1,-2) : new LinearLayout.LayoutParams(0,-2,1));
            image=new ImageView(MainActivity.this);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP); image.setBackground(d.shape(d.inset,10,0));
            image.setClipToOutline(true);
            LinearLayout.LayoutParams thumb=tiled ? lp(-1,dp(54)) : lp(dp(61),dp(61));
            if (tiled) thumb.topMargin=dp(10); else thumb.leftMargin=dp(10);
            row.addView(image,thumb);
            addView(row,lp(-1,-2));
            if (!tiled) {
                LinearLayout.LayoutParams rule=lp(-1,1);
                rule.setMargins(dp(13),0,dp(10),0);
                addView(d.rule(),rule);
            }
            row.setFocusable(true);
            d.press(row,.992f);
            row.setOnClickListener(v -> {
                if (!selecting) { saveListPosition(); hideKeyboard(); open(bound,false,tab.equals("search") ? query : ""); }
                else toggleSelection(bound);
            });
            onLongPress(row,v -> { if (!selecting) noteActions(bound); else toggleSelection(bound); return true; });
            final float[] down = new float[2];
            row.setOnTouchListener((v,e) -> {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) { down[0]=e.getX(); down[1]=e.getY(); }
                if (e.getActionMasked() == MotionEvent.ACTION_UP && Math.abs(e.getY()-down[1]) < dp(22) &&
                    Math.abs(e.getX()-down[0]) > dp(55) && down[0] > dp(25) && down[0] < v.getWidth()-dp(25) && !selecting) {
                    v.setPressed(false);
                    noteActions(bound); return true;
                }
                return false;
            });
        }
        void bind(NotesStore.Note n) {
            row.animate().cancel();
            row.setAlpha(1f);
            row.setTranslationY(0f);
            bound=n;
            reminder.setVisibility(ReminderReceiver.active(n) ? VISIBLE : GONE);
            title.setText(hit(n.label(),false));
            body.setText(hit(snippet(n),true));
            String date=shortDate(sort.equals("created") ? n.created : n.modified);
            String tags=n.tags.isEmpty() ? "" : "#" + String.join("  #",n.tags);
            int files=n.attachments.size();
            String fileText=files==0 ? "" : getResources().getQuantityString(R.plurals.file_count,files,files);
            String details=tags.isEmpty() ? fileText : fileText.isEmpty() ? tags : tags+"  ·  "+fileText;
            meta.setText(tiled ? date+(details.isEmpty() ? "" : "  ·  "+details) : details);
            meta.setVisibility(tiled || !details.isEmpty() ? View.VISIBLE : View.GONE);
            if (listDate!=null) listDate.setText(date);
            updateSelection();
            row.setContentDescription(n.label()+" · "+snippet(n));
            image.setTag(null); image.setImageDrawable(null); image.setVisibility(View.GONE);
            for (NotesStore.Attachment a : n.attachments) if (a.mime.startsWith("image/")) {
                image.setVisibility(View.VISIBLE); loadImage(a,image,220); break;
            }
        }
        void updateSelection() {
            if (bound==null) return;
            boolean chosen=selected.contains(bound.id);
            state.setVisibility(!selecting && !bound.locked() && bound.favorite ? View.VISIBLE : View.GONE);
            lock.setVisibility(!selecting && bound.locked() ? View.VISIBLE : View.GONE);
            selectionMark.setVisibility(selecting ? View.VISIBLE : View.GONE);
            selectionMark.setSelected(chosen);
            selectionMark.invalidate();
            row.setSelected(chosen);
        }
    }
    private void toggleSelection(NotesStore.Note n) {
        if (!selected.add(n.id)) selected.remove(n.id);
        if (!selecting) startSelection();
        else updateSelection();
    }
    private String snippet(NotesStore.Note n) {
        if (n.locked()) return t(R.string.ui_password_required);
        String text=n.body.trim().replaceAll("\\s+"," ");
        if (text.isEmpty()) return n.attachments.isEmpty() ? t(R.string.ui_no_text) : n.attachments.get(0).name;
        if (tab.equals("search")) {
            int index=text.toLowerCase(Locale.ROOT).indexOf(query.trim().toLowerCase(Locale.ROOT));
            if (index>36) text="…"+text.substring(index-26);
        }
        return text.length()>175 ? text.substring(0,174)+"…" : text;
    }
    private CharSequence hit(String value,boolean secondary) {
        if (!tab.equals("search") || query.trim().isEmpty()) return value;
        String needle=query.trim().toLowerCase(Locale.ROOT);
        int position=value.toLowerCase(Locale.ROOT).indexOf(needle);
        if (position < 0 || position+needle.length() > value.length()) return value;
        SpannableString text=new SpannableString(value);
        text.setSpan(new BackgroundColorSpan(d.highlight),position,position+needle.length(),33);
        return text;
    }

    private String timeGroup(long timestamp) {
        long age=java.time.temporal.ChronoUnit.DAYS.between(local(timestamp),LocalDate.now());
        if (age <= 0) return t(R.string.ui_today);
        if (age == 1) return t(R.string.ui_yesterday);
        if (age <= 7) return t(R.string.ui_last_7_days);
        if (age <= 30) return t(R.string.ui_last_30_days);
        return t(R.string.ui_earlier);
    }
    private LocalDate local(long timestamp) { return Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()).toLocalDate(); }
    private Locale locale() { return getResources().getConfiguration().getLocales().get(0); }

    String fullDate(long time) {
        return java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM,java.text.DateFormat.SHORT,locale())
            .format(new Date(time));
    }

    private String shortDate(long time) {
        return (LocalDate.now().equals(local(time))
            ? java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT,locale())
            : java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM,locale())).format(new Date(time));
    }

    private void buildOrganization(LinearLayout parent) {
        ScrollView scroll=new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content=d.column();
        content.setPadding(contentMargin(),0,contentMargin(),dockHeight()+dp(25));
        scroll.addView(content,new ScrollView.LayoutParams(-1,-2));
        parent.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout library=settingGroup(content,t(R.string.ui_library));
        collectionRow(library,"note",t(R.string.ui_all_notes),count(n -> n.state==NotesStore.ACTIVE),() -> navigate("notes"),null);
        collectionRow(library,"pin",t(R.string.ui_pinned),count(n -> n.state==NotesStore.ACTIVE && n.pinned),() -> navigateFilter("pin",""),null);
        collectionRow(library,"star",t(R.string.ui_favorites),count(n -> n.state!=NotesStore.TRASH && n.favorite),() -> navigateFilter("favorite",""),null);
        collectionRow(library,"archive",t(R.string.ui_archive),count(n -> n.state==NotesStore.ARCHIVE),() -> navigateFilter("archive",""),null);
        collectionRow(library,"trash",t(R.string.ui_recently_deleted),count(n -> n.state==NotesStore.TRASH),() -> navigateFilter("trash",""),null);
        LinearLayout folderGroup=collectionGroup(content,t(R.string.ui_folders),t(R.string.ui_new_folder),() -> nameEdit("folders",null,null));
        if (folders.isEmpty()) groupHint(folderGroup,t(R.string.ui_no_folders_yet));
        for (String name : folders) collectionRow(folderGroup,"folder",name,count(n -> n.state!=NotesStore.TRASH && n.folder.equalsIgnoreCase(name)),
            () -> navigateFilter("folder",name),() -> collectionActions("folders",name));
        LinearLayout tagGroup=collectionGroup(content,t(R.string.ui_tags),t(R.string.ui_new_tag),() -> nameEdit("tags",null,null));
        if (tags.isEmpty()) groupHint(tagGroup,t(R.string.ui_no_tags_yet));
        for (String name : tags) collectionRow(tagGroup,"tag",name,count(n -> n.state!=NotesStore.TRASH && n.tags.stream().anyMatch(t -> t.equalsIgnoreCase(name))),
            () -> navigateFilter("tag",name),() -> collectionActions("tags",name));
    }
    private int count(java.util.function.Predicate<NotesStore.Note> condition) {
        int count=0; for (NotesStore.Note n : notes) if (condition.test(n)) count++; return count;
    }
    private LinearLayout collectionGroup(LinearLayout content,String name,String addition,Runnable action) {
        LinearLayout header=d.row();
        header.setPadding(dp(14),dp(5),dp(4),0);
        TextView title=d.label(name,13,d.muted,Design.MEDIUM);
        title.setLetterSpacing(.02f); title.setAccessibilityHeading(true);
        header.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        Design.Glyph add=d.button("plus",addition,d.accent,action);
        add.scale=19;
        header.addView(add,lp(dp(48),dp(48)));
        content.addView(header,lp(-1,-2));
        return settingSurface(content);
    }
    private void groupHint(LinearLayout parent,String value) {
        TextView hint=d.label(value,14,d.muted,Design.SANS);
        hint.setMinHeight(dp(54)); hint.setGravity(Gravity.CENTER_VERTICAL);
        hint.setPadding(dp(16),dp(8),dp(16),dp(8)); parent.addView(hint,lp(-1,-2));
    }
    private void collectionRow(LinearLayout parent,String glyph,String title,int number,Runnable action,Runnable more) {
        addSettingDivider(parent);
        LinearLayout entry=d.row();
        LinearLayout main=menuRow(glyph,title,Integer.toString(number),d.text,action);
        main.setMinimumHeight(dp(54));
        main.setPadding(dp(8),dp(4),dp(more==null ? 8 : 2),dp(4));
        entry.addView(main,new LinearLayout.LayoutParams(0,-2,1));
        if (more == null) {
            Design.Glyph next=new Design.Glyph(this,"next",d.muted);
            next.scale=15;
            main.addView(next,lp(dp(30),dp(40)));
        } else {
            Design.Glyph options=d.button("more",t(R.string.ui_manage)+title,d.muted,more);
            options.scale=19;
            entry.addView(options,lp(dp(48),dp(48)));
            onLongPress(main,v -> { more.run(); return true; });
        }
        parent.addView(entry,lp(-1,-2));
    }
    private void collectionActions(String key,String name) {
        sheet(name,item("edit",t(R.string.ui_rename),() -> nameEdit(key,name,null)),
            danger("trash",t(R.string.ui_delete),() -> {
                if (key.equals("folders")) confirmFolderTrash(name);
                else confirm(t(R.string.ui_delete_named,name),t(R.string.ui_this_tag_will_be_removed_from),
                    t(R.string.ui_delete),() -> renameCollection(key,name,null));
            }));
    }

    private boolean belongsToFolder(NotesStore.Note note,String folder) {
        return note.state!=NotesStore.TRASH && folder.equalsIgnoreCase(note.folder);
    }

    private void confirmFolderTrash(String folder) {
        int count=0;
        for (NotesStore.Note note:notes) if (belongsToFolder(note,folder)) count++;
        String detail=count==0 ? t(R.string.ui_delete_empty_folder)
            : getResources().getQuantityString(R.plurals.folder_trash_count,count,count);
        confirm(t(R.string.ui_delete_named,folder),detail,t(R.string.ui_delete),() -> {
            retryProtectedWrites();
            boolean locked=false;
            for (NotesStore.Note note:notes) if (belongsToFolder(note,folder)) {
                if (pendingWrites.contains(note.id)) return;
                locked|=note.protectedNote();
            }
            if (locked) authorize(t(R.string.ui_delete_named,folder),t(R.string.ui_confirm_to_move_protected_notes_to),
                t(R.string.ui_delete),key -> trashFolder(folder,key.clone()));
            else trashFolder(folder,null);
        });
    }

    private void trashFolder(String folder,byte[] key) {
        background(t(R.string.ui_delete),() -> {
            try { return store.trashFolder(folder,key); }
            finally { if (key!=null) Vault.forget(key); }
        },result -> {
            @SuppressWarnings("unchecked") List<NotesStore.Note> moved=(List<NotesStore.Note>)result;
            moved.forEach(row -> { replaceRow(row); ReminderReceiver.cancel(this,row.id); });
            folders.remove(folder);
            if (section.equals("folder") && filter.equalsIgnoreCase(folder)) leaveSection();
            else showHome(true);
            message(t(R.string.ui_folder_deleted));
        },error -> failure(t(R.string.ui_couldn_t_update_the_collection),error));
    }

    private void nameEdit(String key,String old,Consumer<String> callback) {
        boolean folder=key.equals("folders");
        String name = old == null ? folder ? t(R.string.ui_new_folder) : t(R.string.ui_new_tag) : t(R.string.ui_rename);
        input(name,folder ? t(R.string.ui_folder_name) : t(R.string.ui_tag_name),old == null ? "" : old,value -> {
            String clean=value.trim();
            if (!folder && clean.startsWith("#")) clean=clean.substring(1);
            if (clean.isEmpty() || clean.length()>70 || !folder && !clean.matches("[\\p{L}\\p{N}_-]+(/[\\p{L}\\p{N}_-]+)*")) {
                message(folder ? t(R.string.ui_enter_a_name_up_to_70) : t(R.string.ui_use_letters_numbers_hyphens_underscores_or));
                return;
            }
            TreeSet<String> names=folder ? folders : tags;
            if (names.contains(clean) && (old == null || !old.equalsIgnoreCase(clean))) {
                if (callback != null) callback.accept(names.ceiling(clean));
                else message(t(R.string.ui_that_name_is_already_in_use));
                return;
            }
            if (renameCollection(key,old,clean) && callback != null) callback.accept(clean);
        });
    }
    private boolean renameCollection(String key,String old,String next) {
        TreeSet<String> names=key.equals("folders") ? folders : tags;
        TreeSet<String> updated=new TreeSet<>(names);
        if (old != null) updated.remove(old);
        if (next != null) updated.add(next);
        ArrayList<NotesStore.Note> changed=new ArrayList<>();
        if (old != null) for (NotesStore.Note n : notes) {
            if (key.equals("folders")) {
                if (n.folder.equalsIgnoreCase(old)) {
                    n.folder=next == null ? "" : next; changed.add(n);
                }
            } else if (n.tags.removeIf(t -> t.equalsIgnoreCase(old))) {
                if (next != null) n.tags.add(next); changed.add(n);
            }
        }
        try {
            store.namesSave(key,updated,changed,old,next);
            if (key.equals("folders")) folders=updated; else tags=updated;
        } catch (RuntimeException e) {
            load(); failure(t(R.string.ui_couldn_t_update_the_collection),e); return false;
        }
        if (editor == null) showHome(old==null && next!=null); else editor.refreshDetails();
        return true;
    }

    private void createNote() {
        saveListPosition();
        NotesStore.Note draft=new NotesStore.Note();
        draft.newDraft=true;
        if (section.equals("folder")) draft.folder=filter;
        if (section.equals("tag")) { draft.inheritedTag=filter; draft.tags.add(filter); }
        open(draft,true);
    }
    private void open(NotesStore.Note note, boolean fresh) { open(note,fresh,""); }

    private void open(NotesStore.Note note, boolean fresh,String find) {
        if (note.locked()) { requestOpen(note); return; }
        if (note.protectedNote() && editorKey==null) return;
        clearBody();
        editor=new EditorPane(this,note,note.protectedNote() ? "" : find);
        root.addView(editor,lp(-1,-1));
        EditorPane opened=editor;
        if (d.animate() && root.getHeight()>0) {
            opened.setTranslationY(panelTravel());
            opened.animate().translationY(0).setDuration(310).setInterpolator(PANEL_ENTER)
                .withEndAction(() -> {
                    if (editor!=opened) return;
                    host.setBackgroundColor(d.paper);
                    root.setBackgroundColor(d.paper);
                    if (fresh && !paused) opened.focusNewNote();
                }).start();
        } else {
            host.setBackgroundColor(d.paper);
            root.setBackgroundColor(d.paper);
            if (fresh) opened.focusNewNote();
        }
        host.requestApplyInsets();
    }

    void closeEditor() {
        if (editor == null) return;
        if (editorKey!=null) { endProtectedEditor(true); return; }
        editor.flush();
        if (pendingWrites.contains(editor.note.id)) return;
        EditorPane closed=editor;
        dismissPanel(closed,true,() -> {
            editor=null;
            hideKeyboard();
            showHome(false);
        });
    }
    void saveDraft(NotesStore.Note n,boolean changed,boolean cursorChanged) {
        if (n.emptyDraft()) {
            try {
                if (persisted.contains(n.id)) {
                    store.remove(Collections.singletonList(n),null);
                    persisted.remove(n.id);
                    notes.removeIf(row -> row.id.equals(n.id));
                }
                pendingWrites.remove(n.id);
            } catch (Exception error) {
                pendingWrites.add(n.id);
                failure(t(R.string.ui_couldn_t_save_the_note_free),error);
            }
            return;
        }
        if (!changed && !cursorChanged && !pendingWrites.contains(n.id)) return;
        if (!persisted.contains(n.id) && !n.hasContent()) return;
        if (changed) n.modified=System.currentTimeMillis();
        persist(n);
    }
    private boolean persist(NotesStore.Note note) {
        try {
            NotesStore.Note row=storageRow(note);
            if (row!=note) pendingProtected.put(note.id,row);
            store.save(row);
            pendingProtected.remove(note.id);
            replaceRow(row);
            pendingWrites.remove(note.id);
            return true;
        } catch (Exception e) {
            pendingWrites.add(note.id);
            failure(t(R.string.ui_couldn_t_save_the_note_free),e);
            return false;
        }
    }
    private NotesStore.Note storageRow(NotesStore.Note note) throws Exception {
        if (!note.protectedNote() || note.locked()) return note;
        if (editorKey==null) throw new IllegalStateException("Protected session expired");
        return store.sealNote(note,editorKey);
    }

    private void replaceRow(NotesStore.Note row) {
        persisted.add(row.id);
        for (int i=0;i<notes.size();i++) {
            if (row.id.equals(notes.get(i).id)) {
                notes.set(i,row);
                return;
            }
        }
        notes.add(row);
    }

    private void retryProtectedWrites() {
        Iterator<NotesStore.Note> entries=pendingProtected.values().iterator();
        while (entries.hasNext()) {
            NotesStore.Note row=entries.next();
            try {
                store.save(row);
                replaceRow(row);
                entries.remove();
                pendingWrites.remove(row.id);
            } catch (RuntimeException error) {
                failure(t(R.string.ui_couldn_t_save_the_latest_changes),error);
                break;
            }
        }
    }

    private void endProtectedEditor(boolean animate) {
        editor.flush();
        resetProtectedEditor(animate);
    }

    private void resetProtectedEditor(boolean animate) {
        privacyEpoch++;
        for (Dialog dialog:new ArrayList<>(privacyDialogs)) if (dialog.isShowing()) dialog.dismiss();
        privacyDialogs.clear();
        hideKeyboard();
        EditorPane closing=editor;
        editor=null;
        if (closing!=null) closing.discardPrivate();
        Vault.forget(editorKey);
        editorKey=null;
        if (animate) dismissPanel(null,true,() -> showHome(false));
        else showHome(false);
        host.postOnAnimation(() -> host.postOnAnimation(() -> {
            if (!paused && editorKey==null && !applyingProtection) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }));
    }

    private void keepPrivate(Dialog dialog) {
        privacyDialogs.removeIf(previous -> !previous.isShowing() && previous!=dialog);
        privacyDialogs.add(dialog);
        Window window=dialog.getWindow();
        if (window!=null) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    private void requestOpen(NotesStore.Note locked) {
        retryProtectedWrites();
        NotesStore.Note current=find(locked.id);
        if (current==null || !current.locked()) return;
        authorize(t(R.string.ui_protected_note),t(R.string.ui_password_for_protected_notes),t(R.string.ui_open_2),key -> {
            NotesStore.Note opened=store.openNote(current,key);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            editorKey=key.clone();
            open(opened,false);
        });
    }

    private void authorize(String title,String subtitle,String action,KeyAction operation) {
        if (paused || busy || biometricPrompt!=null) return;
        final int epoch=privacyEpoch;
        Consumer<byte[]> authorized=key -> {
            try {
                if (!paused && epoch==privacyEpoch && !isFinishing() && !isDestroyed()) operation.run(key);
            } catch (Exception error) {
                failure(t(R.string.ui_couldn_t_complete_the_protected_action),error);
            } finally { Vault.forget(key); }
        };
        Runnable password=() -> passwordDialog(title,subtitle,action,new String[]{t(R.string.ui_password)},-1,
            fields -> passwordWork(t(R.string.ui_checking_password),fields,() -> store.authenticate(fields[0]),
                value -> authorized.accept((byte[])value)));
        if (!biometricEnabled()) { password.run(); return; }
        int availability=BiometricVault.availability(this);
        if (availability!=BiometricManager.BIOMETRIC_SUCCESS) {
            password.run();
            return;
        }
        try {
            byte[] envelope=BiometricVault.wrapped(store);
            promptBiometric(title,subtitle,t(R.string.ui_use_password),BiometricVault.unlock(envelope),result -> {
                byte[] key;
                try { key=BiometricVault.unwrap(result,envelope); }
                catch (Exception error) { password.run(); return; }
                authorized.accept(key);
            },password,() -> {});
        } catch (Exception error) {
            password.run();
        }
    }

    private boolean biometricEnabled() { return !store.option(BiometricVault.OPTION,"").isEmpty(); }

    private void clearBiometric() {
        try {
            store.optionSave(BiometricVault.OPTION,"");
            BiometricVault.delete();
        } catch (Exception error) { android.util.Log.w("Polya","Biometric credential cleanup incomplete"); }
    }

    private void cancelBiometric() {
        BiometricPrompt previous=biometricPrompt;
        if (previous==null) return;
        finishBiometric();
        previous.cancelAuthentication();
    }

    private void finishBiometric() {
        biometricPrompt=null;
        Runnable cleanup=biometricCleanup;
        biometricCleanup=null;
        if (cleanup!=null) cleanup.run();
    }

    private void promptBiometric(String title,String subtitle,String negative,Cipher cipher,
                                 Consumer<Cipher> success,Runnable alternative,Runnable cleanup) {
        final int epoch=privacyEpoch;
        final BiometricPrompt[] request=new BiometricPrompt[1];
        request[0]=new BiometricPrompt(this,getMainExecutor(),new BiometricPrompt.AuthenticationCallback() {
            @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                if (biometricPrompt!=request[0]) return;
                try {
                    if (!paused && epoch==privacyEpoch) success.accept(BiometricVault.authenticatedCipher(result));
                } catch (Exception error) {
                    alternative.run();
                } finally { finishBiometric(); }
            }
            @Override public void onAuthenticationError(int code,CharSequence error) {
                if (biometricPrompt!=request[0]) return;
                finishBiometric();
                if (!paused && epoch==privacyEpoch && code!=BiometricPrompt.ERROR_USER_CANCELED
                    && code!=BiometricPrompt.ERROR_CANCELED) alternative.run();
            }
        });
        biometricPrompt=request[0];
        biometricCleanup=cleanup;
        try {
            request[0].authenticate(new BiometricPrompt.PromptInfo.Builder().setTitle(title).setSubtitle(subtitle)
                .setNegativeButtonText(negative).setAllowedAuthenticators(BiometricVault.AUTHENTICATORS)
                .setConfirmationRequired(true).build(),new BiometricPrompt.CryptoObject(cipher));
        } catch (RuntimeException error) {
            finishBiometric();
            alternative.run();
        }
    }

    private void settingsBiometric() {
        if (biometricEnabled()) {
            passwordDialog(t(R.string.ui_turn_off_biometrics),t(R.string.ui_confirm_your_shared_notes_password),t(R.string.ui_turn_off),
                new String[]{t(R.string.ui_password)},-1,fields -> passwordWork(t(R.string.ui_checking_password),fields,() -> {
                    Vault.forget(store.authenticate(fields[0]));
                    return null;
                },ignored -> {
                    clearBiometric();
                    showHome(false);
                    message(t(R.string.ui_biometrics_turned_off));
                }));
            return;
        }
        int availability=BiometricVault.availability(this);
        if (availability!=BiometricManager.BIOMETRIC_SUCCESS) {
            message(t(availability==BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED
                ? R.string.ui_biometric_enrollment_required : R.string.ui_biometric_unavailable));
            return;
        }
        final int epoch=privacyEpoch;
        passwordDialog(t(R.string.ui_turn_on_biometrics),t(R.string.ui_confirm_your_shared_notes_password),t(R.string.ui_continue),
            new String[]{t(R.string.ui_password)},-1,fields -> passwordWork(t(R.string.ui_checking_password),fields,
                () -> store.authenticate(fields[0]),value -> {
                    byte[] master=(byte[])value;
                    if (paused || epoch!=privacyEpoch) { Vault.forget(master); return; }
                    try {
                        Cipher cipher=BiometricVault.enroll();
                        promptBiometric(t(R.string.ui_turn_on_biometrics),t(R.string.ui_confirm_your_biometrics_for_protected_notes),t(R.string.ui_cancel),
                            cipher,authenticated -> {
                                try {
                                    store.optionSave(BiometricVault.OPTION,Vault.encode(BiometricVault.wrap(authenticated,master)));
                                    showHome(false);
                                    message(t(R.string.ui_biometrics_turned_on));
                                } catch (Exception error) {
                                    failure(t(R.string.ui_couldn_t_turn_on_biometrics),error);
                                }
                            },() -> {},() -> {
                                Vault.forget(master);
                                if (!biometricEnabled()) clearBiometric();
                            });
                    } catch (Exception error) {
                        Vault.forget(master);
                        clearBiometric();
                        failure(t(R.string.ui_couldn_t_turn_on_biometrics),error);
                    }
                }));
    }

    private interface KeyAction { void run(byte[] key) throws Exception; }

    private void protectRecents() {
        if (Build.VERSION.SDK_INT>=33 && folders!=null && store.hasPassword()) setRecentsScreenshotEnabled(false);
    }

    private void releaseProtectingWindow() {
        applyingProtection=false;
        protectRecents();
        host.postOnAnimation(() -> host.postOnAnimation(() -> {
            if (!paused && editorKey==null && !applyingProtection) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }));
    }

    private void requestProtect(NotesStore.Note note) {
        if (editor!=null) {
            closeEditor();
            if (editor!=null) return;
        }
        boolean configured=store.hasPassword();
        Consumer<Object> protectedNote=result -> {
            for (NotesStore.Attachment asset:note.attachments)
                revokeUriPermission(attachmentUri(asset),Intent.FLAG_GRANT_READ_URI_PERMISSION);
            thumbnails.evictAll();
            replaceRow((NotesStore.Note)result);
            pendingWrites.remove(note.id);
            showHome(true);
            releaseProtectingWindow();
            background(t(R.string.ui_finishing_protection),() -> {
                store.recoverPrivacy();
                return null;
            },ignored -> message(t(R.string.ui_note_locked)),error ->
                failure(t(R.string.ui_the_note_is_encrypted_storage_cleanup),error));
        };
        if (configured) {
            authorize(t(R.string.ui_lock_note),t(R.string.ui_confirm_to_protect_this_note),t(R.string.ui_lock),key -> {
                applyingProtection=true;
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                byte[] master=key.clone();
                background(t(R.string.ui_encrypting_note),() -> {
                    try { return store.protectNote(note,master); }
                    finally { Vault.forget(master); }
                },protectedNote,error -> {
                    releaseProtectingWindow();
                    failure(t(R.string.ui_couldn_t_lock_the_note),error);
                });
            });
            return;
        }
        passwordDialog(t(R.string.ui_set_password),t(R.string.ui_one_password_protects_your_locked_notes)
            +t(R.string.ui_if_you_forget_it_you_won),t(R.string.ui_lock),
            new String[]{t(R.string.ui_new_password),t(R.string.ui_repeat_password)},0,fields -> {
                applyingProtection=true;
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                passwordWork(t(R.string.ui_encrypting_note),fields,() -> {
                    byte[] key=store.createPassword(fields[0]);
                    try { return store.protectNote(note,key); }
                    finally { Vault.forget(key); }
                },protectedNote,this::releaseProtectingWindow);
            });
    }

    private void protectionActions(NotesStore.Note note) {
        if (note.locked()) sheet(t(R.string.ui_note_protection),
            item("unlock",t(R.string.ui_open_note),() -> requestOpen(note)),
            item("lock",t(R.string.ui_remove_protection),() -> requestUnprotect(note.id)));
        else sheet(t(R.string.ui_note_protection),
            item("lock",t(R.string.ui_lock_now),this::closeEditor),
            item("unlock",t(R.string.ui_remove_protection),() -> requestUnprotect(note.id)));
    }

    private void requestUnprotect(String id) {
        if (editorKey!=null) closeEditor();
        NotesStore.Note row=find(id);
        if (row==null || !row.locked() || pendingProtected.containsKey(id)) return;
        authorize(t(R.string.ui_remove_protection),t(R.string.ui_this_note_and_its_attachments_will),t(R.string.ui_remove_protection),key -> {
            byte[] master=key.clone();
            background(t(R.string.ui_removing_protection),() -> {
                try { return store.unprotectNote(row,master); }
                finally { Vault.forget(master); }
            },result -> {
                replaceRow((NotesStore.Note)result);
                showHome(true);
                message(t(R.string.ui_protection_removed));
            });
        });
    }

    private void settingsPassword() {
        boolean configured=store.hasPassword();
        boolean biometricWasOn=biometricEnabled();
        passwordDialog(configured ? t(R.string.ui_change_password) : t(R.string.ui_set_password),
            configured ? t(R.string.ui_older_backups_still_require_the_password)
                : t(R.string.ui_this_password_protects_selected_notes_if),
            t(R.string.ui_save),configured ? new String[]{t(R.string.ui_current_password),t(R.string.ui_new_password),t(R.string.ui_repeat_password)}
                : new String[]{t(R.string.ui_new_password),t(R.string.ui_repeat_password)},configured ? 1 : 0,
            fields -> passwordWork(t(R.string.ui_saving_password),fields,() -> {
                if (configured) {
                    store.changePassword(fields[0],fields[1]);
                    try { BiometricVault.delete(); }
                    catch (Exception ignored) { /* No wrapped master remains. */ }
                }
                else Vault.forget(store.createPassword(fields[0]));
                return null;
            },ignored -> {
                protectRecents();
                showHome(false);
                message(configured ? (biometricWasOn ? t(R.string.ui_password_changed_you_can_turn_biometrics) : t(R.string.ui_password_changed)) : t(R.string.ui_password_set));
            }));
    }

    private final class PasswordForm {
        final Dialog dialog;
        final TextView error, action;
        final EditText[] inputs;
        final View[] visibility;
        final String actionLabel;
        boolean checking;

        PasswordForm(Dialog dialog,TextView error,TextView action,EditText[] inputs,View[] visibility,String actionLabel) {
            this.dialog=dialog; this.error=error; this.action=action;
            this.inputs=inputs; this.visibility=visibility; this.actionLabel=actionLabel;
        }
        void status(boolean pending,String label) {
            checking=pending;
            action.setText(pending ? label : actionLabel);
            action.setEnabled(!pending);
            action.setAlpha(pending ? .73f : 1f);
            for (int i=0;i<inputs.length;i++) {
                inputs[i].setEnabled(!pending);
                visibility[i].setEnabled(!pending);
            }
        }
        void issue(String issue) {
            error.setText(issue);
            error.setVisibility(View.VISIBLE);
        }
    }

    private void passwordDialog(String title,String detail,String action,String[] labels,int newPassword,Consumer<char[][]> handler) {
        passwordDialog(title,detail,action,labels,newPassword,handler,null,false);
    }

    private void passwordDialog(String title,String detail,String action,String[] labels,int newPassword,
                                Consumer<char[][]> handler,Runnable skip,boolean incorrect) {
        if (busy || paused) return;
        Dialog dialog=new Dialog(d.context);
        keepPrivate(dialog);
        LinearLayout panel=d.column();
        panel.setPadding(dp(22),dp(19),dp(22),dp(13));
        panel.setBackground(d.surface(26,false));
        panel.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        LinearLayout heading=d.row();
        TextView name=d.heading(title,21,d.text);
        name.setMaxLines(2);
        heading.addView(name,new LinearLayout.LayoutParams(0,-2,1));
        Design.Glyph lock=new Design.Glyph(this,"lock",d.muted);
        lock.scale=20;
        lock.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        heading.addView(lock,lp(dp(31),dp(28)));
        panel.addView(heading,lp(-1,-2));
        if (!detail.isEmpty()) {
            TextView summary=d.label(detail,13.5f,d.muted,Design.SANS);
            summary.setLineSpacing(dp(2),1);
            gap(panel,5);
            panel.addView(summary,lp(-1,-2));
        }
        gap(panel,15);
        EditText[] inputs=new EditText[labels.length];
        View[] toggles=new View[labels.length];
        for (int i=0;i<labels.length;i++) {
            LinearLayout entry=d.row();
            entry.setBackground(d.shape(d.inset,13,0));
            EditText field=new EditText(d.context);
            field.setSingleLine(true);
            field.setTextSize(16);
            field.setTextColor(d.text);
            field.setHintTextColor(d.muted);
            field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
            field.setTypeface(Design.SANS);
            field.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING |
                (i==labels.length-1 ? android.view.inputmethod.EditorInfo.IME_ACTION_DONE : android.view.inputmethod.EditorInfo.IME_ACTION_NEXT));
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            field.setSaveEnabled(false);
            field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(256)});
            field.setContentDescription(labels[i]);
            field.setHint(labels[i]);
            field.setMinimumHeight(dp(49));
            field.setBackgroundColor(Color.TRANSPARENT);
            field.setPadding(dp(13),dp(9),0,dp(9));
            entry.addView(field,new LinearLayout.LayoutParams(0,-2,1));
            FrameLayout toggle=new FrameLayout(this);
            Design.Glyph hidden=new Design.Glyph(this,"eye",d.muted);
            Design.Glyph visible=new Design.Glyph(this,"eye-off",d.muted);
            hidden.scale=visible.scale=20;
            toggle.addView(hidden,new FrameLayout.LayoutParams(-1,-1));
            toggle.addView(visible,new FrameLayout.LayoutParams(-1,-1));
            visible.setVisibility(View.GONE);
            toggle.setContentDescription(t(R.string.ui_show_password));
            toggle.setFocusable(true);
            toggle.setBackground(d.touch(Color.TRANSPARENT,13));
            toggle.setOnClickListener(v -> {
                boolean reveal=visible.getVisibility()!=View.VISIBLE;
                int start=field.getSelectionStart(), end=field.getSelectionEnd();
                field.setTransformationMethod(reveal ? null : android.text.method.PasswordTransformationMethod.getInstance());
                if (start>=0 && end>=0) field.setSelection(start,end);
                hidden.setVisibility(reveal ? View.GONE : View.VISIBLE);
                visible.setVisibility(reveal ? View.VISIBLE : View.GONE);
                toggle.setContentDescription(reveal ? t(R.string.ui_hide_password) : t(R.string.ui_show_password));
            });
            entry.addView(toggle,lp(dp(48),dp(49)));
            panel.addView(entry,lp(-1,-2));
            if (i<labels.length-1) gap(panel,8);
            inputs[i]=field;
            toggles[i]=toggle;
        }
        TextView error=d.label("",13,d.danger,Design.MEDIUM);
        error.setPadding(0,dp(7),0,0);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        error.setVisibility(View.GONE);
        panel.addView(error,lp(-1,-2));
        gap(panel,10);
        LinearLayout actions=d.row();
        TextView cancel=d.action(t(skip==null ? R.string.ui_cancel : R.string.ui_skip_protected),() -> {
            dialog.dismiss();
            if (skip!=null) skip.run();
        });
        cancel.setBackground(d.touch(d.inset,13));
        TextView apply=primaryAction(action,() -> {});
        actions.addView(cancel,new LinearLayout.LayoutParams(0,-2,1));
        actions.addView(apply,new LinearLayout.LayoutParams(0,-2,1.55f));
        panel.addView(actions,lp(-1,-2));
        PasswordForm form=new PasswordForm(dialog,error,apply,inputs,toggles,action);
        if (incorrect) form.issue(t(R.string.ui_incorrect_password));
        Runnable submit=() -> {
            if (busy || form.checking || !dialog.isShowing()) return;
            char[][] values=new char[inputs.length][];
            String issue=null;
            for (int i=0;i<inputs.length;i++) {
                Editable value=inputs[i].getText();
                values[i]=new char[value.length()];
                TextUtils.getChars(value,0,value.length(),values[i],0);
                if (values[i].length==0) issue=t(R.string.ui_fill_in_all_fields);
            }
            if (issue==null && newPassword>=0) {
                if (values[newPassword].length<8) issue=t(R.string.ui_use_at_least_8_characters);
                else if (!Arrays.equals(values[newPassword],values[newPassword+1])) issue=t(R.string.ui_the_new_passwords_don_t_match);
            }
            if (issue!=null) {
                for (char[] value:values) Vault.forget(value);
                form.issue(issue);
                return;
            }
            error.setVisibility(View.GONE);
            submittedPassword=form;
            try { handler.accept(values); }
            finally { submittedPassword=null; }
            if (!form.checking) dialog.dismiss();
        };
        apply.setOnClickListener(v -> submit.run());
        inputs[inputs.length-1].setOnEditorActionListener((v,id,event) -> { submit.run(); return true; });
        dialog.setOnDismissListener(dialogInterface -> {
            for (EditText input:inputs) input.getText().clear();
            privacyDialogs.remove(dialog);
        });
        ScrollView viewport=new ScrollView(this);
        viewport.setVerticalScrollBarEnabled(false);
        viewport.addView(panel,new ScrollView.LayoutParams(-1,-2));
        showDialog(dialog,viewport,true);
        if (dialog.getWindow()!=null)
            dialog.getWindow().setLayout(Math.min(getResources().getDisplayMetrics().widthPixels-dp(32),dp(404)),-2);
        inputs[0].requestFocus();
        inputs[0].post(() -> { if (dialog.isShowing()) showKeyboard(inputs[0]); });
    }

    private void passwordWork(String label,char[][] fields,Work work,Consumer<Object> complete) {
        passwordWork(label,fields,work,complete,() -> {});
    }

    private void passwordWork(String label,char[][] fields,Work work,Consumer<Object> complete,Runnable recover) {
        if (busy) {
            for (char[] value:fields) Vault.forget(value);
            recover.run();
            return;
        }
        PasswordForm form=submittedPassword;
        Work protectedWork=() -> {
            try { return work.run(); }
            finally { for (char[] value:fields) Vault.forget(value); }
        };
        if (form==null) {
            background(label,protectedWork,complete,error -> {
                recover.run();
                failure(t(R.string.ui_couldn_t_complete_the_protected_action),error);
            });
            return;
        }
        busy=true;
        form.status(true,label);
        executeWork(protectedWork,(value,error) -> {
            busy=false;
            if (error!=null) {
                recover.run();
                if (!form.dialog.isShowing()) return;
                form.status(false,label);
                form.issue(error instanceof Vault.WrongPassword ? t(R.string.ui_incorrect_password) : t(R.string.ui_couldn_t_confirm_the_action));
                EditText first=form.inputs[0];
                first.requestFocus();
                first.selectAll();
                first.post(() -> { if (form.dialog.isShowing()) showKeyboard(first); });
                return;
            }
            if (!form.dialog.isShowing() && value instanceof byte[]) {
                Vault.forget((byte[])value);
                return;
            }
            form.dialog.dismiss();
            complete.accept(value);
        });
    }

    private boolean backupEncrypted() { return !store.option(BackupCipher.OPTION,"").isEmpty(); }

    private void confirmPassword(String title,Consumer<byte[]> action) {
        int epoch=privacyEpoch;
        passwordDialog(title,t(R.string.ui_confirm_your_shared_notes_password),t(R.string.ui_continue),
            new String[]{t(R.string.ui_password)},-1,fields -> passwordWork(t(R.string.ui_checking_password),fields,
                () -> store.authenticate(fields[0]),result -> {
                    byte[] key=(byte[])result;
                    try { if (!paused && epoch==privacyEpoch && !isDestroyed()) action.accept(key); }
                    finally { Vault.forget(key); }
                }));
    }

    private void configureBackupEncryption(boolean enabled) {
        boolean create=!store.hasPassword();
        passwordDialog(create ? t(R.string.ui_set_password) : t(R.string.ui_encrypt_backups),
            create ? t(R.string.ui_this_password_protects_selected_notes_if) : t(R.string.ui_confirm_your_shared_notes_password),
            t(R.string.ui_save),create ? new String[]{t(R.string.ui_new_password),t(R.string.ui_repeat_password)}
                : new String[]{t(R.string.ui_password)},create ? 0 : -1,fields -> {
                    passwordWork(t(R.string.ui_saving_password),fields,() -> {
                        store.setBackupEncryption(fields[0],enabled);
                        return null;
                    },ignored -> {
                        BackupJob.protectionChanged(this);
                        protectRecents();
                        showHome(false);
                    });
                });
    }

    private byte[] exportKey, exportMenuKey;
    private boolean exportApproved;

    private void massExport() {
        boolean protectedNotes=notes.stream().anyMatch(note -> note.locked() && note.state!=NotesStore.TRASH);
        if (backupEncrypted()) confirmPassword(t(R.string.ui_export_notes),key -> {
            if (protectedNotes) exportOptions(key);
            else chooseExport(null);
        });
        else if (protectedNotes) exportOptions(null);
        else chooseExport(null);
    }

    private void exportOptions(byte[] key) {
        byte[] authorized=key==null ? null : key.clone();
        Dialog options=sheet(t(R.string.ui_export_notes),under(t(R.string.ui_export_warning),
            item("share",t(R.string.ui_export_everything),() -> {
                if (authorized!=null) chooseExport(authorized);
                else confirmPassword(t(R.string.ui_export_notes),this::chooseExport);
            })),item("note",t(R.string.ui_export_public),() -> chooseExport(null)));
        if (authorized!=null) {
            exportMenuKey=authorized;
            options.setOnDismissListener(dialog -> {
                if (exportMenuKey==authorized) exportMenuKey=null;
                Vault.forget(authorized);
            });
        }
    }

    private void chooseExport(byte[] key) {
        Vault.forget(exportKey);
        exportKey=key==null ? null : key.clone();
        exportApproved=true;
        byte[] approved=exportKey;
        if (approved!=null) handler.postDelayed(() -> {
            if (exportKey!=approved) return;
            Vault.forget(exportKey);
            exportKey=null;
            exportApproved=false;
        },120_000);
        if (!document(EXPORT,"application/zip",getString(R.string.export_filename))) {
            exportApproved=false;
            Vault.forget(exportKey);
            exportKey=null;
        }
    }

    private void restoreLibrary(Uri uri,char[] backupPassword,char[] currentPassword) {
        restoreLibrary(uri,backupPassword,currentPassword,false);
    }

    private void restoreLibrary(Uri uri,char[] backupPassword,char[] currentPassword,boolean automatic) {
        restoreLibrary(uri,backupPassword,currentPassword,automatic,false);
    }

    private void restoreLibrary(Uri uri,char[] backupPassword,char[] currentPassword,boolean automatic,boolean skipProtected) {
        restoreLibrary(uri,backupPassword,currentPassword,automatic,skipProtected,backupPassword);
    }

    private void restoreLibrary(Uri uri,char[] backupPassword,char[] currentPassword,boolean automatic,boolean skipProtected,
                                char[] protectedPassword) {
        if (busy) { Vault.forget(backupPassword); Vault.forget(currentPassword); Vault.forget(protectedPassword); return; }
        archiveOperation(t(R.string.ui_restoring_notes),progress -> {
            File bridge=null;
            try {
                if (automatic) {
                    bridge=File.createTempFile("automatic-restore-",".zip",getCacheDir());
                    try (OutputStream out=new FileOutputStream(bridge)) {
                        AutomaticBackup.writeRestoreZip(this,uri,out,progress);
                    }
                }
                try (InputStream source=automatic ? new FileInputStream(bridge) : getContentResolver().openInputStream(uri)) {
                    if (source==null) throw new IOException("Unavailable backup");
                    progress.additions=new ArrayList<>();
                    store.mergeBackup(progress.input(source),backupPassword,currentPassword,skipProtected,progress,false,protectedPassword);
                    return progress.additions;
                }
            } finally {
                if (bridge!=null) bridge.delete();
                Vault.forget(backupPassword); Vault.forget(currentPassword); Vault.forget(protectedPassword);
            }
        },result -> {
            @SuppressWarnings("unchecked") List<NotesStore.Note> additions=(List<NotesStore.Note>)result;
            additions.forEach(this::replaceRow);
            for (NotesStore.Note note:additions) {
                persisted.add(note.id);
                if (!note.reminder.isEmpty()) ReminderReceiver.schedule(this,note);
                else ReminderReceiver.cancel(this,note.id);
            }
            folders=store.names("folders");
            tags=store.names("tags");
            readPreferences();
            applyDesign(); shell(); protectRecents(); showHome(false);
            String summary=t(R.string.ui_added)+noteCount(additions.size());
            if (skipProtected) summary+=". "+t(R.string.ui_protected_restore_skipped);
            message(summary);
            IO.execute(() -> TrashCleanup.prune(getApplicationContext()));
        },error -> {
            if (error instanceof java.util.concurrent.CancellationException) message(t(R.string.ui_restore_canceled));
            else if (error instanceof BackupCipher.PasswordRequired || error instanceof BackupCipher.Invalid) {
                passwordDialog(t(R.string.ui_restore_from_backup_2),t(error instanceof BackupCipher.Invalid
                    ? R.string.ui_backup_invalid : R.string.ui_backup_unlock),t(R.string.ui_restore),
                    new String[]{t(R.string.ui_backup_password)},-1,
                    fields -> restoreLibrary(uri,fields[0],null,automatic));
            }
            else if (error instanceof NotesStore.BackupPasswordRequired) {
                NotesStore.BackupPasswordRequired request=(NotesStore.BackupPasswordRequired)error;
                if (request.encrypted && !request.current) {
                    passwordDialog(t(R.string.ui_restore_protected_notes),t(R.string.ui_backup_nested),
                        t(R.string.ui_restore),new String[]{t(R.string.ui_backup_password),t(R.string.ui_backup_protection_password)},
                        -1,fields -> restoreLibrary(uri,fields[0],null,automatic,false,fields[1]),null,request.incorrect);
                } else passwordDialog(t(R.string.ui_restore_protected_notes),
                    t(request.current ? R.string.ui_restore_protected_current : R.string.ui_restore_protected_backup),
                    t(R.string.ui_restore),
                    request.current ? new String[]{t(R.string.ui_backup_password),t(R.string.ui_current_password)}
                        : new String[]{t(R.string.ui_backup_password)},-1,
                    fields -> restoreLibrary(uri,fields[0],request.current ? fields[1] : null,automatic),
                    request.encrypted ? null : () -> restoreLibrary(uri,null,null,automatic,true),request.incorrect);
            }
            else if (error instanceof AutomaticBackup.DestinationConflict)
                message(t(R.string.ui_select_the_specific_notes_backup_folder));
            else failure(t(R.string.ui_couldn_t_restore_data_from_this),error);
        });
    }

    private boolean mutate(List<NotesStore.Note> targets,Consumer<NotesStore.Note> change) {
        ArrayList<NotesStore.Note> valid=new ArrayList<>();
        for (NotesStore.Note n : targets) {
            change.accept(n);
            if (n.hasContent() || persisted.contains(n.id)) valid.add(n);
        }
        try {
            ArrayList<NotesStore.Note> safe=new ArrayList<>();
            for (NotesStore.Note n:valid) safe.add(storageRow(n));
            store.saveAll(safe);
            for (NotesStore.Note n:safe) { replaceRow(n); pendingProtected.remove(n.id); }
        } catch (Exception e) {
            failure(t(R.string.ui_couldn_t_apply_the_changes),e);
            if (editor == null) load(); else pendingWrites.add(editor.note.id);
            return false;
        }
        if (editor != null) editor.refreshDetails();
        else {
            if (!selecting) saveListPosition(); else resetList();
            selecting=false;
            selected.clear();
            for (NotesStore.Note n : targets) if (include(n)) animatedNotes.add(n.id);
            showHome(targets.stream().anyMatch(n -> !include(n)));
        }
        return true;
    }

    void copyNote(NotesStore.Note note) {
        if (!canExport(note) || note.body.isEmpty()) return;
        android.content.ClipboardManager clipboard=getSystemService(android.content.ClipboardManager.class);
        android.content.ClipData clip=android.content.ClipData.newPlainText(t(R.string.ui_note),note.body);
        if (note.protectedNote()) {
            PersistableBundle flags=new PersistableBundle();
            flags.putBoolean("android.content.extra.IS_SENSITIVE",true);
            clip.getDescription().setExtras(flags);
        }
        clipboard.setPrimaryClip(clip);
        message(t(R.string.ui_copied));
    }

    private void shareNote(NotesStore.Note note) {
        if (!canExport(note)) return;
        if (backupEncrypted()) authorize(t(R.string.ui_share_note),t(R.string.ui_confirm_note_action),
            t(R.string.ui_continue),key -> shareAuthorized(note));
        else shareAuthorized(note);
    }

    private void shareAuthorized(NotesStore.Note note) {
        if (!canExport(note)) return;
        if (note.protectedNote()) {
            confirm(t(R.string.ui_share_unencrypted),t(R.string.ui_share_private_detail),t(R.string.ui_share_note),
                () -> sendNote(note));
        } else sendNote(note);
    }

    private void sendNote(NotesStore.Note note) {
        if (!canExport(note)) return;
        editor.flush();
        if (pendingWrites.contains(note.id)) return;
        Intent send=new Intent(Intent.ACTION_SEND).setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT,note.label());
        send.putExtra(Intent.EXTRA_TEXT,RichText.text(note));
        try { startActivity(Intent.createChooser(send,t(R.string.ui_share_note))); }
        catch (ActivityNotFoundException unavailable) { message(t(R.string.ui_no_share_app)); }
    }

    private boolean canExport(NotesStore.Note note) {
        return !paused && editor!=null && editor.note==note && !note.locked()
            && (!note.protectedNote() || editorKey!=null);
    }

    private enum NoteFormat {
        TXT("txt","text/plain"), MARKDOWN("md","text/markdown"), PDF("pdf","application/pdf");
        final String extension, mime;
        NoteFormat(String extension,String mime) { this.extension=extension; this.mime=mime; }
    }

    private static final class PendingExport {
        final NotesStore.Note snapshot;
        final NoteFormat format;
        final byte[] key;

        PendingExport(NotesStore.Note snapshot,NoteFormat format,byte[] key) {
            this.snapshot=snapshot; this.format=format; this.key=key;
        }
        void clear() { Vault.forget(key); }
    }

    private void saveNoteAs(NotesStore.Note note) {
        sheet(t(R.string.ui_save_as),item("text",t(R.string.ui_text_file_txt),() -> saveNote(note,NoteFormat.TXT)),
            item("note","Markdown (.md)",() -> saveNote(note,NoteFormat.MARKDOWN)),
            item("note",t(R.string.ui_pdf_document_pdf),() -> saveNote(note,NoteFormat.PDF)));
    }

    private void saveNote(NotesStore.Note note,NoteFormat format) {
        if (!canExport(note)) return;
        if (backupEncrypted()) authorize(t(R.string.ui_save_as),t(R.string.ui_confirm_note_action),
            t(R.string.ui_continue),key -> saveAuthorized(note,format));
        else saveAuthorized(note,format);
    }

    private void saveAuthorized(NotesStore.Note note,NoteFormat format) {
        if (!canExport(note)) return;
        if (note.protectedNote()) {
            confirm(t(R.string.ui_save_without_encryption),t(R.string.ui_anyone_with_access_to_the_chosen),
                t(R.string.ui_save),() -> prepareNoteExport(note,format));
        } else prepareNoteExport(note,format);
    }

    private void prepareNoteExport(NotesStore.Note note,NoteFormat format) {
        if (!canExport(note)) return;
        byte[] key=null;
        try {
            editor.flush();
            key=note.protectedNote() ? editorKey.clone() : null;
            NotesStore.Note snapshot=key==null ? NotesStore.Note.parse(note.json()) : store.sealNote(note,key);
            if (pendingExport!=null) pendingExport.clear();
            PendingExport pending=new PendingExport(snapshot,format,key);
            pendingExport=pending;
            handler.postDelayed(() -> {
                if (pendingExport==pending) { pendingExport=null; pending.clear(); }
            },300_000);
            String name=key==null ? NotesArchive.filename(note.label(),80) : t(R.string.ui_protected_note);
            if (!document(SAVE_NOTE,format.mime,name+"."+format.extension)) {
                pendingExport=null; pending.clear();
            }
        } catch (Exception error) {
            Vault.forget(key);
            failure(t(R.string.ui_couldn_t_prepare_the_note),error);
        }
    }

    private void saveNoteDocument(Uri uri,PendingExport pending) {
        if (pending==null || busy) {
            if (pending!=null) pending.clear();
            discardDocument(uri);
            message(t(R.string.ui_save_interrupted_open_the_note_and));
            return;
        }
        Design printDesign=new Design(this,false);
        background(t(R.string.ui_saving_note),() -> {
            try (OutputStream out=output(uri)) {
                NotesStore.Note note=pending.key==null ? pending.snapshot : store.openNote(pending.snapshot,pending.key);
                switch (pending.format) {
                    case TXT: out.write(RichText.plain(note).getBytes(java.nio.charset.StandardCharsets.UTF_8)); break;
                    case MARKDOWN: out.write(RichText.markdown(note).getBytes(java.nio.charset.StandardCharsets.UTF_8)); break;
                    case PDF: PdfExport.write(note,pending.key==null ? store.files : store.protectedFiles,
                        printDesign,out,pending.key); break;
                }
                return null;
            } catch (Exception error) {
                discardDocument(uri);
                throw error;
            } finally { pending.clear(); }
        },result -> message(t(R.string.ui_note_saved)));
    }

    private void discardDocument(Uri uri) {
        try { android.provider.DocumentsContract.deleteDocument(getContentResolver(),uri); }
        catch (Exception ignored) { /* Some document providers do not implement deletion. */ }
    }

    void noteActions(NotesStore.Note n) {
        if (n.state == NotesStore.TRASH) {
            Item restore=item("undo",t(R.string.ui_restore),() -> restore(Collections.singletonList(n)));
            Item delete=danger("trash",t(R.string.ui_delete_permanently),() -> deleteForever(Collections.singletonList(n)));
            if (editor==null) sheet(n.label(),item("box",t(R.string.ui_select_note),() -> toggleSelection(n)),restore,delete);
            else sheet(n.label(),item("share",t(R.string.ui_share_note),() -> shareNote(n)),
                item("share",t(R.string.ui_save_as),() -> saveNoteAs(n)),restore,delete);
            return;
        }
        ArrayList<Item> actions=new ArrayList<>();
        if (editor==null) actions.add(item("box",t(R.string.ui_select_note),() -> toggleSelection(n)));
        actions.add(item("pin",n.pinned ? t(R.string.ui_unpin) : t(R.string.ui_pin),() -> mutate(Collections.singletonList(n),a -> a.pinned=!a.pinned)));
        actions.add(item("star",n.favorite ? t(R.string.ui_remove_from_favorites) : t(R.string.ui_add_to_favorites),() -> mutate(Collections.singletonList(n),a -> a.favorite=!a.favorite)));
        if (editor==null) actions.add(item("bell",t(R.string.ui_remind_me),() -> handler.post(() -> reminderSheet(n))));
        actions.add(groupStart(item("folder",t(R.string.ui_move_to_folder),() -> move(Collections.singletonList(n)))));
        if (editor!=null) {
            actions.add(item("share",t(R.string.ui_share_note),() -> shareNote(n)));
            actions.add(item("share",t(R.string.ui_save_as),() -> saveNoteAs(n)));
            actions.add(item("tag",t(R.string.ui_tags),() -> noteTags(n)));
            if (n.hasContent() || persisted.contains(n.id)) actions.add(item("archive",
                n.state==NotesStore.ARCHIVE ? t(R.string.ui_unarchive) : t(R.string.ui_archive_2),
                () -> archive(Collections.singletonList(n),n.state!=NotesStore.ARCHIVE)));
        }
        if (n.hasContent() || persisted.contains(n.id)) {
            actions.add(n.protectedNote()
                ? item("lock",t(R.string.ui_manage_protection),() -> protectionActions(n))
                : item("lock",t(R.string.ui_lock_note),() -> requestProtect(n)));
            actions.add(danger("trash",t(R.string.ui_move_to_trash),() -> trash(Collections.singletonList(n))));
        }
        sheet(n.label(),actions.toArray(new Item[0]));
    }
    private static final int REMINDER_NOTIFICATIONS=74;
    private Boolean lastExactAccess;

    private void reminderSheet(NotesStore.Note note) { new ReminderDraft(note).show(); }

    private final class ReminderDraft {
        final NotesStore.Note note;
        final int[] repeatLabels={R.string.ui_reminder_once,R.string.ui_reminder_daily,R.string.ui_reminder_weekly,
            R.string.ui_reminder_monthly,R.string.ui_reminder_yearly};
        java.time.LocalDateTime chosen;
        int repeat, preset=-1;

        ReminderDraft(NotesStore.Note note) {
            this.note=note;
            repeat=note.repeat;
            long next=ReminderReceiver.next(note.reminder,note.repeat,System.currentTimeMillis());
            if (next>0) chosen=java.time.LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(next),java.time.ZoneId.systemDefault());
            else { chosen=java.time.LocalDateTime.now().plusHours(1).withSecond(0).withNano(0); preset=0; }
        }

        void show() {
            Dialog dialog=new Dialog(d.context);
            LinearLayout panel=dialogPanel(t(R.string.ui_remind_me));
            addPanelClose(panel,dialog);
            LinearLayout date=menuRow("calendar",fullDate(reminderMillis(chosen)),"",d.text,() -> afterSheet(dialog,this::pickDate));
            date.setBackground(d.touch(d.inset,14));
            date.setMinimumHeight(dp(54));
            panel.addView(date,lp(-1,-2));
            gap(panel,10);

            LinearLayout presets=d.row();
            String[] icons={"clock","sun","week"};
            int[] labels={R.string.ui_reminder_hour,R.string.ui_reminder_tomorrow,R.string.ui_reminder_week};
            View[] tiles=new View[labels.length];
            TextView dateLabel=(TextView)date.getChildAt(1);
            for (int i=0;i<labels.length;i++) {
                int option=i;
                LinearLayout tile=d.column();
                tile.setGravity(Gravity.CENTER);
                tile.setMinimumHeight(dp(67));
                tile.setPadding(dp(3),dp(6),dp(3),dp(6));
                Design.Glyph icon=new Design.Glyph(d.context,icons[i],d.text);
                icon.scale=18;
                tile.addView(icon,lp(dp(25),dp(25)));
                TextView label=d.label(t(labels[i]),12,d.text,Design.MEDIUM);
                label.setGravity(Gravity.CENTER);
                tile.addView(label,lp(-1,-2));
                tile.setFocusable(true);
                d.press(tile,.98f);
                tiles[i]=tile;
                presetStyle(tile,preset==i);
                tile.setOnClickListener(view -> {
                    haptic(tile);
                    java.time.LocalDateTime now=java.time.LocalDateTime.now();
                    chosen=(option==0 ? now.plusHours(1) : option==1 ? now.toLocalDate().plusDays(1).atTime(9,0)
                        : now.plusWeeks(1)).withSecond(0).withNano(0);
                    preset=option;
                    dateLabel.setText(fullDate(reminderMillis(chosen)));
                    for (int j=0;j<tiles.length;j++) presetStyle(tiles[j],j==option);
                });
                LinearLayout.LayoutParams cell=new LinearLayout.LayoutParams(0,-2,1);
                if (i>0) cell.setMarginStart(dp(6));
                presets.addView(tile,cell);
            }
            panel.addView(presets,lp(-1,-2));
            gap(panel,8);
            panel.addView(menuRow("repeat",t(R.string.ui_reminder_repeat),t(repeatLabels[repeat]),d.text,
                () -> afterSheet(dialog,this::pickRepeat)),lp(-1,-2));
            TextView error=d.label("",13,d.danger,Design.MEDIUM);
            error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            error.setVisibility(View.GONE);
            panel.addView(error,lp(-1,-2));
            gap(panel,8);
            panel.addView(primaryAction(t(R.string.ui_save),() -> {
                if (!chosen.isAfter(java.time.LocalDateTime.now())) {
                    error.setText(t(R.string.ui_reminder_past));
                    error.setVisibility(View.VISIBLE);
                    return;
                }
                dialog.dismiss();
                updateReminder(note,chosen.toString(),repeat);
            }),lp(-1,-2));
            if (!note.reminder.isEmpty()) panel.addView(sheetRow(danger("trash",t(R.string.ui_reminder_remove),null),() -> {
                dialog.dismiss();
                updateReminder(note,"",0);
            }),lp(-1,-2));
            showDialog(dialog,scrollPanel(panel),false);
        }

        private void pickDate() {
            Dialog dialog=new Dialog(d.context);
            LinearLayout panel=dialogPanel(t(R.string.ui_reminder_custom));
            addPanelClose(panel,dialog);
            DatePicker picker=(DatePicker)LayoutInflater.from(d.context).inflate(R.layout.reminder_date,panel,false);
            picker.init(chosen.getYear(),chosen.getMonthValue()-1,chosen.getDayOfMonth(),null);
            panel.addView(picker,lp(-1,-2));
            panel.addView(primaryAction(t(R.string.ui_continue),() -> {
                picker.clearFocus();
                java.time.LocalDate day=java.time.LocalDate.of(picker.getYear(),picker.getMonth()+1,picker.getDayOfMonth());
                afterSheet(dialog,() -> pickTime(day));
            }),lp(-1,-2));
            showDialog(dialog,scrollPanel(panel),false);
        }

        private void pickTime(java.time.LocalDate day) {
            Dialog dialog=new Dialog(d.context);
            LinearLayout panel=dialogPanel(t(R.string.ui_reminder_custom));
            addPanelClose(panel,dialog);
            TimePicker clock=(TimePicker)LayoutInflater.from(d.context).inflate(R.layout.reminder_time,panel,false);
            clock.setIs24HourView(android.text.format.DateFormat.is24HourFormat(MainActivity.this));
            clock.setHour(chosen.getHour());
            clock.setMinute(chosen.getMinute());
            panel.addView(clock,lp(-1,-2));
            panel.addView(primaryAction(t(R.string.ui_continue),() -> {
                clock.clearFocus();
                chosen=day.atTime(clock.getHour(),clock.getMinute());
                preset=-1;
                afterSheet(dialog,this::show);
            }),lp(-1,-2));
            showDialog(dialog,scrollPanel(panel),false);
        }

        private void pickRepeat() {
            Item[] choices=new Item[repeatLabels.length];
            for (int i=0;i<choices.length;i++) {
                int option=i;
                choices[i]=choice(t(repeatLabels[i]),repeat==i,() -> {
                    repeat=option;
                    handler.post(this::show);
                });
            }
            sheet(t(R.string.ui_reminder_repeat),choices);
        }
    }

    private long reminderMillis(java.time.LocalDateTime date) {
        return date.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private void presetStyle(View tile,boolean selected) {
        tile.setSelected(selected);
        tile.setBackground(d.touch(selected ? d.selection : d.inset,13));
        tile.setAlpha(selected ? 1f : .84f);
    }

    private void updateReminder(NotesStore.Note note,String at,int repeat) {
        if (!mutate(Collections.singletonList(note),n -> { n.reminder=at; n.repeat=repeat; })) return;
        ReminderReceiver.cancel(this,note.id);
        if (at.isEmpty()) return;
        ReminderReceiver.schedule(this,note);
        if (Build.VERSION.SDK_INT>=33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                !=android.content.pm.PackageManager.PERMISSION_GRANTED &&
                !getPreferences(MODE_PRIVATE).getBoolean("askedReminders",false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("askedReminders",true).apply();
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},REMINDER_NOTIFICATIONS);
        } else if (!ReminderReceiver.permitted(this)) message(t(R.string.ui_reminder_permission));
        else offerExactReminders();
    }

    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] grants) {
        super.onRequestPermissionsResult(request,permissions,grants);
        if (request!=REMINDER_NOTIFICATIONS) return;
        if (ReminderReceiver.permitted(this)) handler.post(this::offerExactReminders);
        else message(t(R.string.ui_reminder_permission));
    }

    private void offerExactReminders() {
        if (Build.VERSION.SDK_INT<31 || ReminderReceiver.exactAvailable(this) || isFinishing() || isDestroyed()) return;
        confirm(t(R.string.ui_reminder_exact_title),t(R.string.ui_reminder_exact_detail),t(R.string.ui_reminder_exact_open),() -> {
            Intent request=new Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,Uri.parse("package:"+getPackageName()));
            try { startActivity(request); }
            catch (ActivityNotFoundException | SecurityException unavailable) { message(t(R.string.ui_reminder_approximate)); }
        });
    }

    private void listActions() {
        sheet(t(R.string.ui_note_list),item("list",t(R.string.ui_sort),this::sorting),
            item("box",t(R.string.ui_select_notes),this::startSelection));
    }
    private void batchActions() {
        ArrayList<NotesStore.Note> targets=new ArrayList<>();
        for (NotesStore.Note n : notes) if (selected.contains(n.id)) targets.add(n);
        if (targets.isEmpty()) return;
        boolean allArchived=targets.stream().allMatch(n -> n.state==NotesStore.ARCHIVE);
        if (section.equals("trash")) {
            sheet(t(R.string.ui_selected_notes),item("undo",t(R.string.ui_restore),() -> restore(targets)),
                danger("trash",t(R.string.ui_delete_permanently),() -> deleteForever(targets)));
        } else {
            sheet(t(R.string.ui_selected_notes),item("folder",t(R.string.ui_move_to_folder),() -> move(targets)),
                item("pin",t(R.string.ui_pin),() -> mutate(targets,n -> n.pinned=true)),
                item("star",t(R.string.ui_add_to_favorites),() -> mutate(targets,n -> n.favorite=true)),
                item("archive",allArchived ? t(R.string.ui_unarchive) : t(R.string.ui_archive_2),() -> archive(targets,!allArchived)),
                danger("trash",t(R.string.ui_move_to_trash_2),() -> trash(targets)));
        }
    }
    private void move(List<NotesStore.Note> targets) {
        ArrayList<Item> items=new ArrayList<>();
        items.add(item("note",t(R.string.ui_no_folder),() -> mutate(targets,n -> n.folder="")));
        for (String folder : folders) items.add(item("folder",folder,() -> mutate(targets,n -> n.folder=folder)));
        items.add(item("plus",t(R.string.ui_new_folder),() -> nameEdit("folders",null,folder -> mutate(targets,n -> n.folder=folder))));
        sheet(t(R.string.ui_move_to_folder),items.toArray(new Item[0]));
    }
    void noteTags(NotesStore.Note n) {
        String prefix=editor != null ? editor.tagPrefix() : null;
        ArrayList<Item> items=new ArrayList<>();
        if (prefix != null && !prefix.isEmpty() && !tags.contains(prefix)) items.add(item("plus",t(R.string.ui_create)+prefix,() -> {
            if (prefix.matches("[\\p{L}\\p{N}_-]+(/[\\p{L}\\p{N}_-]+)*") && renameCollection("tags",null,prefix)) attachTag(n,prefix);
        }));
        items.add(item("plus",t(R.string.ui_new_tag),() -> nameEdit("tags",null,tag -> attachTag(n,tag))));
        for (String tag : tags) {
            if (prefix != null && !contains(tag,prefix.toLowerCase(Locale.ROOT))) continue;
            boolean attached=n.tags.contains(tag);
            items.add(item(attached ? "check" : "tag","#"+tag,() -> {
                if (attached && prefix == null) mutate(Collections.singletonList(n),a -> a.tags.remove(tag));
                else attachTag(n,tag);
            }));
        }
        sheet(t(R.string.ui_note_tags),items.toArray(new Item[0]));
    }
    List<String> tagSuggestions(String prefix) {
        ArrayList<String> matches=new ArrayList<>();
        for (String tag : tags) if (tag.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT))) {
            matches.add(tag); if (matches.size() == 3) break;
        }
        return matches;
    }
    void attachTag(NotesStore.Note n,String tag) {
        if (editor != null && editor.note == n) { editor.applyTag(tag); editor.flush(); }
        if (mutate(Collections.singletonList(n),a -> a.tags.add(tag))) message(t(R.string.ui_tag_added)+tag);
    }

    private void archive(List<NotesStore.Note> targets,boolean archived) {
        if (mutate(targets,n -> n.state=archived ? NotesStore.ARCHIVE : NotesStore.ACTIVE)) {
            if (editor != null) closeEditor();
            message(archived ? t(R.string.ui_moved_to_archive) : t(R.string.ui_returned_to_notes));
        }
    }
    private void trash(List<NotesStore.Note> targets) {
        if (editor!=null) {
            editor.flush();
            if (pendingWrites.contains(editor.note.id)) return;
        }
        ArrayList<String> ids=new ArrayList<>();
        boolean protectedTarget=false;
        for (NotesStore.Note target:targets) {
            ids.add(target.id);
            protectedTarget|=target.protectedNote();
        }
        if (protectedTarget) {
            authorize(t(R.string.ui_move_to_trash),t(R.string.ui_confirm_to_move_protected_notes_to),t(R.string.ui_move_to_trash_2),
                key -> moveToTrash(ids,key));
        } else try {
            moveToTrash(ids,null);
        } catch (Exception error) { failure(t(R.string.ui_couldn_t_move_notes_to_trash),error); }
    }

    private void moveToTrash(List<String> ids,byte[] key) throws Exception {
        retryProtectedWrites();
        for (String id:ids) if (pendingWrites.contains(id)) return;
        List<NotesStore.Note> moved=store.moveToTrash(ids,key);
        if (moved.isEmpty()) return;
        moved.forEach(row -> { replaceRow(row); ReminderReceiver.cancel(this,row.id); });
        if (!selecting) saveListPosition(); else resetList();
        selecting=false;
        selected.clear();
        if (editorKey!=null) resetProtectedEditor(true);
        else {
            hideKeyboard(); editor=null;
            showHome(true);
        }
        message(t(R.string.ui_moved_to_trash),() -> restore(moved));
    }
    void restore(List<NotesStore.Note> targets) {
        try {
            ArrayList<String> ids=new ArrayList<>();
            for (NotesStore.Note note:targets) ids.add(note.id);
            List<NotesStore.Note> restored=store.restoreTrash(ids,System.currentTimeMillis());
            if (restored.isEmpty()) return;
            restored.forEach(this::replaceRow);
            selecting=false;
            selected.clear();
            if (editor==null) showHome(true);
            else {
                String id=editor.note.id;
                NotesStore.Note current=restored.stream().filter(note -> note.id.equals(id)).findFirst().orElse(null);
                closeEditor();
                if (current!=null && !current.locked()) open(current,false);
            }
            message(t(R.string.ui_restored));
        } catch (RuntimeException error) { failure(t(R.string.ui_couldn_t_restore_the_notes),error); }
    }

    void expiredTrash(Set<String> expired) {
        if (expired.isEmpty() || isDestroyed()) return;
        boolean repaint=section.equals("trash") || tab.equals("organize");
        notes.removeIf(note -> expired.contains(note.id));
        persisted.removeAll(expired);
        selected.removeAll(expired);
        if (editor!=null && expired.contains(editor.note.id)) {
            if (editorKey!=null) resetProtectedEditor(true);
            else { editor=null; hideKeyboard(); showHome(false); }
        } else if (repaint && editor==null && screen.isEmpty()) showHome(false);
    }
    private void deleteForever(List<NotesStore.Note> targets) { deleteForever(targets,false); }

    private void deleteForever(List<NotesStore.Note> targets,boolean allTrash) {
        confirm(allTrash ? t(R.string.ui_empty_trash_2) : targets.size()==1 ? t(R.string.ui_delete_this_note_permanently) : t(R.string.ui_delete_selected_notes_permanently),
            (allTrash ? noteCount(targets.size())+t(R.string.ui_in_trash) : "")+t(R.string.ui_deleted_notes_and_attachments_can_t),t(R.string.ui_delete),() -> {
                if (targets.stream().anyMatch(NotesStore.Note::protectedNote))
                    authorize(t(R.string.ui_delete_permanently),t(R.string.ui_confirm_your_shared_notes_password),
                        t(R.string.ui_delete),key -> removeNotes(targets,key.clone()));
                else removeNotes(targets,null);
            });
    }

    private void removeNotes(List<NotesStore.Note> targets,byte[] key) {
        if (busy) { Vault.forget(key); return; }
        background(t(R.string.ui_delete),() -> {
            try { store.remove(targets,key); return null; }
            finally { Vault.forget(key); }
        },ignored -> {
            ArrayList<NotesStore.Attachment> unused=new ArrayList<>();
            ArrayList<String> protectedUnused=new ArrayList<>();
            for (NotesStore.Note note : targets) {
                ReminderReceiver.cancel(this,note.id);
                notes.removeIf(row -> row.id.equals(note.id));
                persisted.remove(note.id);
                selected.remove(note.id);
                if (note.protectedNote()) {
                    protectedUnused.addAll(note.encryptedFiles);
                    for (NotesStore.Attachment a:note.attachments) protectedUnused.add(a.id);
                    pendingProtected.remove(note.id);
                } else unused.addAll(note.attachments);
            }
            if (selecting && selected.isEmpty()) selecting=false;
            if (editorKey!=null) resetProtectedEditor(true);
            else if (editor!=null) { hideKeyboard(); editor=null; showHome(true); }
            else showHome(true);
            cleanAttachments(unused);
            if (!protectedUnused.isEmpty()) IO.execute(() -> store.cleanEncrypted(protectedUnused));
            message(t(R.string.ui_deleted));
        },error -> failure(t(R.string.ui_couldn_t_delete_the_notes),error));
    }

    private void settings(boolean animate) {
        LinearLayout page=d.column();
        page.setBackgroundColor(d.background);
        root.addView(page,lp(-1,-1));
        LinearLayout head=d.row();
        head.setPadding(Math.max(dp(8),contentMargin()-dp(16)),dp(9),contentMargin(),dp(7));
        head.addView(d.button("back",t(R.string.ui_back),d.text,this::leaveSettingsPage),lp(dp(48),dp(48)));
        TextView title=d.heading(t(R.string.ui_settings),32,d.text); head.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        page.addView(head,lp(-1,-2));
        ScrollView scroll=new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content=d.column();
        content.setPadding(contentMargin(),0,contentMargin(),dp(20));
        scroll.addView(content,new ScrollView.LayoutParams(-1,-2));
        page.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout appearance=settingGroup(content,t(R.string.ui_appearance));
        setting(appearance,"theme",0xff7397d0,t(R.string.ui_theme),themeLabel(),() -> sheet(t(R.string.ui_theme),choice(t(R.string.ui_system_default),theme.equals("system"),() -> change("theme","system")),
            choice(t(R.string.ui_light),theme.equals("light"),() -> change("theme","light")),
            choice(t(R.string.ui_dark),theme.equals("dark"),() -> change("theme","dark"))));
        setting(appearance,"grid",0xffaa87cf,t(R.string.ui_note_view),previewGallery ? t(R.string.ui_preview_gallery) : gallery ? t(R.string.ui_gallery) : t(R.string.ui_list),this::chooseViewMode);
        setting(appearance,"ordered",0xff6eaaa6,t(R.string.ui_sort),sortLabel(sort),this::sorting);
        String chosen=AppLanguage.selected(this);
        setting(appearance,"text",0xff9099ae,t(R.string.ui_language),
            chosen.equals("en") ? "English" : chosen.equals("ru") ? t(R.string.ui_russian_endonym) : t(R.string.ui_language_system),
            this::chooseLanguage);
        setting(appearance,"pulse",0xffb78bc5,t(R.string.ui_interface_motion),t(motion ? R.string.ui_on : R.string.ui_off),() ->
            sheet(t(R.string.ui_interface_motion),choice(t(R.string.ui_on),motion,() -> change("interfaceMotion","true")),
                choice(t(R.string.ui_off),!motion,() -> change("interfaceMotion","false"))));
        LinearLayout editing=settingGroup(content,t(R.string.ui_editor));
        setting(editing,"text",0xff7b9ed4,t(R.string.ui_text_size),size+" sp",() -> sheet(t(R.string.ui_text_size),choice(t(R.string.ui_compact_16_sp),size==16,() -> change("size","16")),
            choice(t(R.string.ui_default_18_sp),size==18,() -> change("size","18")),choice(t(R.string.ui_large_21_sp),size==21,() -> change("size","21")),
            choice(t(R.string.ui_extra_large_24_sp),size==24,() -> change("size","24"))));
        addSettingDivider(editing);
        Switch feedback=new Switch(d.context);
        feedback.setText(t(R.string.ui_haptic_feedback));
        feedback.setTextColor(d.text); feedback.setTextSize(16); feedback.setTypeface(Design.SANS);
        feedback.setPadding(dp(9),dp(6),dp(15),dp(6));
        feedback.setMinimumHeight(dp(56)); feedback.setSwitchPadding(dp(10));
        feedback.setShowText(false); feedback.setChecked(vibrate);
        feedback.setHapticFeedbackEnabled(false);
        int[][] switchStates={{android.R.attr.state_checked},{}};
        feedback.setThumbTintList(new android.content.res.ColorStateList(switchStates,new int[]{0xfff5f5f7,d.dark ? 0xffa3a3ac : Color.WHITE}));
        feedback.setTrackTintList(new android.content.res.ColorStateList(switchStates,new int[]{d.accent,d.dark ? 0xff62626a : 0xffc1c1c9}));
        feedback.setBackground(d.touch(Color.TRANSPARENT,15));
        feedback.setOnCheckedChangeListener((button,checked) -> {
            change("haptic",Boolean.toString(checked));
            if (checked && vibrate) haptic(host);
            if (checked!=vibrate) {
                button.setOnCheckedChangeListener(null);
                button.setChecked(vibrate);
                showHome(false);
            }
        });
        LinearLayout feedbackRow=d.row();
        feedbackRow.setPadding(dp(15),0,0,0);
        feedbackRow.addView(d.settingIcon("pulse",0xffb78bc5),lp(dp(27),dp(27)));
        feedbackRow.addView(feedback,new LinearLayout.LayoutParams(0,-2,1));
        feedbackRow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        feedbackRow.setOnClickListener(view -> feedback.performClick());
        editing.addView(feedbackRow,lp(-1,-2));
        LinearLayout security=settingGroup(content,t(R.string.ui_security));
        setting(security,"lock",0xff9099ae,store.hasPassword() ? t(R.string.ui_change_password) : t(R.string.ui_set_password),
            store.hasPassword() ? t(R.string.ui_note_protection_2) : "",this::settingsPassword);
        int available=store.hasPassword() ? BiometricVault.availability(this) : BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE;
        if (biometricEnabled() || available==BiometricManager.BIOMETRIC_SUCCESS
            || available==BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED) {
            int status=available==BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ? R.string.ui_biometric_not_enrolled
                : available!=BiometricManager.BIOMETRIC_SUCCESS ? R.string.ui_biometric_unavailable
                : biometricEnabled() ? R.string.ui_on : R.string.ui_off;
            setting(security,"fingerprint",0xff9099ae,t(R.string.ui_biometrics),t(status),this::settingsBiometric);
        }
        LinearLayout data=settingGroup(content,t(R.string.ui_data));
        setting(data,"share",0xff7397d0,t(R.string.ui_export_all_notes),"",this::massExport);
        setting(data,"archive",0xff78b690,t(R.string.ui_create_backup),"",() -> document(SAVE_BACKUP,backupEncrypted() ? "application/octet-stream" : "application/zip",
            backupEncrypted() ? "Graphite-backup.gfb" : getString(R.string.backup_filename)));
        setting(data,"archive",0xff78b690,t(R.string.ui_automatic_backup),"",() -> openScreen("backup"));
        boolean encrypted=backupEncrypted();
        setting(data,"lock",0xff9099ae,t(R.string.ui_encrypt_backups),t(encrypted ? R.string.ui_encryption_on : R.string.ui_encryption_off),() -> {
            if (encrypted) configureBackupEncryption(false);
            else confirm(t(R.string.ui_encrypt_backups),t(R.string.ui_encrypt_description),t(R.string.ui_continue),
                () -> configureBackupEncryption(true));
        });
        setting(data,"download",0xff78b690,t(R.string.ui_import_notes),"",() -> sheet(t(R.string.ui_import_notes),
            choice(t(R.string.ui_import_file),false,() -> document(IMPORT_NOTES,"*/*",null)),
            choice(t(R.string.ui_import_folder),false,this::pickImportTree)));
        setting(data,"undo",0xffca9d72,t(R.string.ui_restore_from_backup),"",() -> sheet(t(R.string.ui_restore_from_backup),
            item("archive",t(R.string.ui_from_zip_file),() -> document(RESTORE_BACKUP,"*/*",null)),
            item("folder",t(R.string.ui_from_automatic_backup_folder),() -> pickBackupTree(RESTORE_TREE))));
        LinearLayout info=settingGroup(content,t(R.string.ui_about));
        setting(info,"note",0xffa0a0b0,getString(R.string.launcher_name),t(R.string.ui_version)+versionName(),this::about);
        if (animate && d.animate()) {
            page.setAlpha(.78f);
            page.setTranslationY(dp(18));
            page.animate().alpha(1f).translationY(0).setDuration(235).setInterpolator(PANEL_ENTER).start();
        }
    }
    private void chooseLanguage() {
        String chosen=AppLanguage.selected(this);
        sheet(t(R.string.ui_language),choice(t(R.string.ui_language_system),chosen.isEmpty(),() -> selectLanguage("")),
            choice("English",chosen.equals("en"),() -> selectLanguage("en")),
            choice(t(R.string.ui_russian_endonym),chosen.equals("ru"),() -> selectLanguage("ru")));
    }

    private void selectLanguage(String language) {
        if (AppLanguage.selected(this).equals(language)) return;
        if (editor!=null) editor.flush();
        AppLanguage.select(this,language);
        if (Build.VERSION.SDK_INT<33) recreate();
        else if (language.isEmpty() || locale().getLanguage().equals(language)) showHome(false);
    }

    private void chooseViewMode() {
        sheet(t(R.string.ui_note_view),choice(t(R.string.ui_list),!gallery,() -> change("gallery","false")),
            choice(t(R.string.ui_gallery),gallery && !previewGallery,() -> change("gallery","true")),
            choice(t(R.string.ui_preview_gallery),previewGallery,() -> change("gallery","preview")));
    }
    private String versionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(),0).versionName; }
        catch (android.content.pm.PackageManager.NameNotFoundException error) { return ""; }
    }
    private void openScreen(String destination) {
        screen=destination;
        showHome(true);
    }

    private void leaveSettingsPage() {
        switch (screen) {
            case "privacy": case "license": case "components": openScreen("about"); return;
            case "about": case "backup": openScreen("settings"); return;
            case "settings": dismissPanel(root.getChildAt(0),false,() -> {
                screen="";
                showHome(false);
            }); return;
            default: openScreen("");
        }
    }

    private LinearLayout informationPage(String title,boolean animate) {
        LinearLayout header=d.row();
        header.setPadding(contentMargin()-dp(12),dp(8),contentMargin(),dp(7));
        header.addView(d.button("back",t(R.string.ui_back),d.text,this::leaveSettingsPage),lp(dp(48),dp(48)));
        TextView name=d.heading(title,23,d.text);
        name.setAccessibilityHeading(true);
        header.addView(name,new LinearLayout.LayoutParams(0,-2,1));
        root.addView(header,lp(-1,-2));
        ScrollView scroll=new ScrollView(d.context);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content=d.column();
        content.setPadding(contentMargin(),dp(10),contentMargin(),dp(30));
        scroll.addView(content,new ScrollView.LayoutParams(-1,-2));
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        if (animate) { d.enter(header,dp(3)); d.enter(scroll,dp(7)); }
        return content;
    }

    private void about() { openScreen("about"); }

    private void aboutPage(boolean animate) {
        LinearLayout content=informationPage(t(R.string.ui_about),animate);
        ImageView icon=new ImageView(this);
        icon.setImageResource(R.mipmap.launcher);
        LinearLayout.LayoutParams iconParams=lp(dp(76),dp(76));
        iconParams.gravity=Gravity.CENTER_HORIZONTAL;
        content.addView(icon,iconParams);
        gap(content,12);
        centered(content,getString(R.string.app_name_in_app),30,d.text,Design.DISPLAY);
        centered(content,t(R.string.ui_developed_by_webforgelabs),14,d.muted,Design.MEDIUM);
        gap(content,4);
        centered(content,t(R.string.ui_version)+versionName(),13,d.muted,Design.SANS);
        gap(content,20);
        centered(content,t(R.string.ui_your_thoughts_your_data_your_space),17,d.text,Design.DISPLAY);
        gap(content,9);
        centered(content,t(R.string.ui_a_free_open_source_app_for),14,d.muted,Design.SANS);
        gap(content,18);
        LinearLayout destinations=settingSurface(content);
        external(destinations,"link",t(R.string.ui_official_website),ExternalLinks.WEBSITE);
        external(destinations,"code",t(R.string.ui_source_code),ExternalLinks.SOURCE);
        external(destinations,"heart",t(R.string.ui_support_the_developer),ExternalLinks.SUPPORT);
        gap(content,12);
        LinearLayout legal=settingSurface(content);
        setting(legal,"lock",0xff9099ae,t(R.string.ui_privacy_policy),"",() -> openScreen("privacy"));
        setting(legal,"note",0xffa0a0b0,t(R.string.ui_open_source_license),"",() -> openScreen("license"));
        setting(legal,"box",0xffa0a0b0,t(R.string.ui_third_party_licenses),"",() -> openScreen("components"));
        gap(content,20);
        centered(content,t(R.string.ui_free_open_source_offline_first),12,d.muted,Design.MEDIUM);
        gap(content,5);
        centered(content,"© 2026 Webforgelabs",12,d.muted,Design.SANS);
    }

    private void centered(LinearLayout parent,String value,int size,int color,Typeface face) {
        TextView text=d.label(value,size,color,face);
        text.setGravity(Gravity.CENTER);
        text.setLineSpacing(dp(3),1);
        text.setPadding(dp(5),dp(2),dp(5),dp(2));
        parent.addView(text,lp(-1,-2));
    }

    private void external(LinearLayout group,String glyph,String label,String address) {
        addSettingDivider(group);
        String safe=webUrl(address);
        LinearLayout row=menuRow(glyph,label,"",d.text,() -> {
            if (safe!=null) {
                Intent browser=new Intent(Intent.ACTION_VIEW,Uri.parse(safe));
                browser.addCategory(Intent.CATEGORY_BROWSABLE);
                browser.setSelector(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_BROWSER));
                try { startActivity(browser); }
                catch (ActivityNotFoundException unavailable) { message(t(R.string.ui_no_app_can_open_this_link)); }
            }
        });
        Design.Glyph indicator=new Design.Glyph(this,"external",d.muted);
        indicator.scale=15;
        row.addView(indicator,lp(dp(25),dp(36)));
        if (safe==null) {
            row.setEnabled(false);
            row.setClickable(false);
            row.setAlpha(.50f);
        }
        group.addView(row,lp(-1,-2));
    }

    private void privacyPage(boolean animate) {
        LinearLayout page=informationPage(t(R.string.ui_privacy_policy),animate);
        policySection(page,t(R.string.ui_webforgelabs_updated_november_27_2026),
            t(R.string.ui_this_policy_explains_how_notes_stores));
        policySection(page,t(R.string.ui_data_and_storage),
            t(R.string.ui_notes_folders_tags_attachments_dates_and));
        policySection(page,t(R.string.ui_password_and_biometrics),
            t(R.string.ui_for_protected_notes_notes_encrypts_titles));
        policySection(page,t(R.string.ui_android_permissions),
            t(R.string.ui_notes_uses_android_s_biometric_permission));
        policySection(page,t(R.string.ui_backups),
            t(R.string.ui_manual_backup_creates_a_zip_in));
        policySection(page,t(R.string.ui_export_and_restore),
            t(R.string.ui_anyone_with_access_to_the_location));
        policySection(page,t(R.string.ui_deletion_and_external_access),
            t(R.string.ui_trash_keeps_notes_for_30_days));
    }

    private void licensePage(boolean animate,boolean components) {
        LinearLayout page=informationPage(components ? t(R.string.ui_third_party_licenses) : t(R.string.ui_open_source_license),animate);
        policySection(page,components ? "AndroidX" : "GNU Affero General Public License",
            components ? t(R.string.ui_androidx_components_use_the_apache_license)
                : t(R.string.ui_version_3_agpl_3_0_only));
        String[] files=components ? new String[]{"licenses/NOTICE.txt","licenses/Apache-2.0.txt"} : new String[]{"licenses/AGPL-3.0.txt"};
        for (String path:files) {
            try (InputStream in=getAssets().open(path)) {
                ByteArrayOutputStream data=new ByteArrayOutputStream();
                NotesStore.transfer(in,data,100_000);
                TextView text=d.label(data.toString("UTF-8"),13,d.text,Design.SANS);
                text.setLineSpacing(dp(3),1);
                text.setTextIsSelectable(true);
                page.addView(text,lp(-1,-2));
                gap(page,12);
            } catch (IOException issue) { message(t(R.string.ui_couldn_t_open_the_license_text)); }
        }
    }

    private void policySection(LinearLayout panel,String heading,String detail) {
        TextView title=d.label(heading,16,d.text,Design.DISPLAY);
        title.setAccessibilityHeading(true);
        panel.addView(title,lp(-1,-2));
        gap(panel,6);
        TextView text=d.label(detail,15,d.muted,Design.SANS);
        text.setLineSpacing(dp(4),1);
        panel.addView(text,lp(-1,-2));
        gap(panel,21);
    }

    private View scrollDialog(View panel) {
        ScrollView scroll=new ScrollView(d.context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(panel);
        return scroll;
    }

    private void backupPage(boolean animate) {
        LinearLayout page=informationPage(t(R.string.ui_automatic_backup),animate);
        boolean enabled=BackupJob.enabled(this);
        policySection(page,t(R.string.ui_back_up_to_a_folder_you),
            t(R.string.ui_new_and_changed_data_is_saved));
        LinearLayout controls=settingSurface(page);
        Switch toggle=new Switch(d.context);
        toggle.setText(t(R.string.ui_automatic_backup));
        toggle.setTextColor(d.text);
        toggle.setTextSize(16);
        toggle.setMinHeight(dp(56));
        toggle.setPadding(dp(15),dp(6),dp(15),dp(6));
        toggle.setChecked(enabled);
        toggle.setHapticFeedbackEnabled(vibrate);
        controls.addView(toggle,lp(-1,-2));
        toggle.setOnCheckedChangeListener((button,on) -> {
            if (!on) {
                BackupJob.disable(this);
                showHome(false);
            } else {
                button.setOnCheckedChangeListener(null);
                button.setChecked(false);
                chooseBackupInterval(true);
            }
        });
        if (!enabled) return;
        SharedPreferences preferences=BackupJob.prefs(this);
        setting(controls,"folder",0xffca9d72,t(R.string.ui_backup_location),preferences.getString("label",""),() -> {
            selectedBackupDays=BackupJob.days(this);
            pickBackupTree(BACKUP_TREE);
        });
        setting(controls,"clock",0xff9099ae,t(R.string.ui_frequency),backupInterval(BackupJob.days(this)),() -> chooseBackupInterval(false));
        long last=preferences.getLong("last",0);
        String status=preferences.getString("status","");
        long checked=preferences.getLong("checkedAt",0);
        gap(page,18);
        if (last>0 && preferences.getString("commit","").startsWith("secure-")) {
            LinearLayout row=d.row();
            Design.Glyph lock=new Design.Glyph(d.context,"lock",d.muted);
            lock.scale=15;
            row.addView(lock,lp(dp(27),dp(28)));
            TextView entry=d.label(t(R.string.ui_last_successful_backup)+"\n"+fullDate(last),14,d.muted,Design.SANS);
            entry.setPadding(dp(5),dp(8),dp(8),dp(8));
            row.addView(entry,new LinearLayout.LayoutParams(0,-2,1));
            row.setPadding(dp(8),0,dp(8),0);
            settingSurface(page).addView(row,lp(-1,-2));
        } else policySection(page,t(R.string.ui_last_successful_backup),last==0 ? t(R.string.ui_no_backup_yet) : fullDate(last));
        if (status.equals("current") && checked>0)
            policySection(page,t(R.string.ui_backup_current),fullDate(checked));
        if (status.equals("permission")) policySection(page,t(R.string.ui_folder_access_lost),t(R.string.ui_choose_the_backup_folder_again));
        else if (status.equals("unavailable"))
            policySection(page,t(R.string.ui_backup_postponed),t(R.string.ui_check_that_the_folder_is_available));
        else if (status.equals("conflict")) policySection(page,t(R.string.ui_choose_another_folder),t(R.string.ui_a_backup_from_another_device_was));
        if (BackupJob.active()) {
            TextView working=d.label(t(R.string.ui_backing_up),14,d.muted,Design.MEDIUM);
            working.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            page.addView(working,lp(-1,-2));
        } else page.addView(d.action(t(R.string.ui_back_up_now),() -> BackupJob.manual(this)),lp(-1,-2));
    }

    private String backupInterval(int days) {
        switch (days) {
            case 3: return t(R.string.ui_every_3_days);
            case BackupJob.EVERY_LAUNCH: return t(R.string.ui_backup_every_launch);
            case BackupJob.TWELVE_HOURS: return t(R.string.ui_backup_twice_daily);
            case 7: return t(R.string.ui_weekly);
            default: return t(R.string.ui_daily);
        }
    }

    private void chooseBackupInterval(boolean chooseFolder) {
        ArrayList<Item> options=new ArrayList<>();
        for (int days:new int[]{BackupJob.EVERY_LAUNCH,BackupJob.TWELVE_HOURS,1,3,7}) options.add(choice(backupInterval(days),BackupJob.days(this)==days,() -> {
            if (chooseFolder) { selectedBackupDays=days; pickBackupTree(BACKUP_TREE); }
            else { BackupJob.interval(this,days); showHome(false); }
        }));
        sheet(t(R.string.ui_frequency),options.toArray(new Item[0]));
    }

    private void pickBackupTree(int request) {
        Intent picker=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        picker.addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        if (request==BACKUP_TREE) picker.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try { startActivityForResult(picker,request); }
        catch (ActivityNotFoundException error) { message(t(R.string.ui_android_s_file_picker_is_unavailable)); }
    }

    private void setBackupDestination(Uri uri,int flags) {
        final int access=Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        String prior=BackupJob.destination(this);
        if (busy) return;
        if ((flags&access)!=access) { message(t(R.string.ui_notes_can_t_write_to_the)); return; }
        try { getContentResolver().takePersistableUriPermission(uri,access); }
        catch (SecurityException error) { message(t(R.string.ui_couldn_t_keep_access_to_the)); return; }
        background(t(R.string.ui_checking_folder),() -> {
            Uri document=android.provider.DocumentsContract.buildDocumentUriUsingTree(uri,android.provider.DocumentsContract.getTreeDocumentId(uri));
            try (Cursor info=getContentResolver().query(document,
                new String[]{android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_FLAGS},null,null,null)) {
                if (info!=null && info.moveToFirst()) {
                    if ((info.getInt(1)&android.provider.DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE)==0)
                        throw new IOException("Folder does not allow creating files");
                    if (!info.isNull(0)) return info.getString(0);
                }
            } catch (RuntimeException temporarilyUnavailable) {
                // The system grant is durable. The scheduled job can retry the provider.
            }
            return uri.getAuthority();
        },name -> {
            try {
                BackupJob.setDestination(this,uri,(String)name,selectedBackupDays);
                if (!prior.isEmpty() && !prior.equals(uri.toString())) releaseBackupAccess(Uri.parse(prior),access);
                showHome(false);
            } catch (IOException error) {
                if (!prior.equals(uri.toString())) releaseBackupAccess(uri,access);
                failure(t(R.string.ui_couldn_t_keep_access_to_the),error);
            }
        },error -> {
            if (!prior.equals(uri.toString())) releaseBackupAccess(uri,access);
            failure(t(R.string.ui_notes_can_t_write_to_the),error);
        });
    }

    private void releaseBackupAccess(Uri uri,int access) {
        try { getContentResolver().releasePersistableUriPermission(uri,access); }
        catch (SecurityException ignored) { /* The provider already revoked the grant. */ }
    }

    private LinearLayout settingGroup(LinearLayout content,String name) {
        TextView heading=d.label(name,13,d.muted,Design.MEDIUM);
        heading.setAccessibilityHeading(true);
        heading.setLetterSpacing(.02f);
        heading.setPadding(dp(14),dp(18),dp(14),dp(8));
        content.addView(heading,lp(-1,-2));
        return settingSurface(content);
    }
    private LinearLayout settingSurface(LinearLayout content) {
        LinearLayout group=d.column();
        group.setBackground(d.surface(18,false));
        group.setElevation(dp(d.dark ? 2 : 1));
        group.setClipToOutline(true);
        if (!d.dark) {
            content.setClipChildren(false);
            content.setClipToPadding(false);
            if (content.getParent() instanceof ViewGroup) ((ViewGroup)content.getParent()).setClipChildren(false);
        }
        content.addView(group,lp(-1,-2));
        return group;
    }
    private void addSettingDivider(LinearLayout content) {
        if (content.getChildCount()==0) return;
        LinearLayout.LayoutParams inset=lp(-1,1);
        inset.setMargins(dp(15),0,dp(15),0);
        content.addView(d.rule(),inset);
    }
    private void setting(LinearLayout content,String icon,int tint,String label,String value,Runnable action) {
        addSettingDivider(content);
        LinearLayout row=menuRow("",label,value,d.text,action);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(15),dp(6),dp(9),dp(6));
        LinearLayout.LayoutParams badge=lp(dp(27),dp(27));
        badge.rightMargin=dp(3);
        row.addView(d.settingIcon(icon,tint),0,badge);
        Design.Glyph next=new Design.Glyph(this,"next",d.muted);
        next.scale=15;
        row.addView(next,lp(dp(22),dp(33)));
        content.addView(row,lp(-1,-2));
    }
    private String themeLabel() { return theme.equals("dark") ? t(R.string.ui_dark) : theme.equals("light") ? t(R.string.ui_light) : t(R.string.ui_system_default); }
    private String sortLabel(String value) {
        if (value.equals("created")) return t(R.string.ui_date_created);
        if (value.equals("title")) return t(R.string.ui_title_2);
        return t(R.string.ui_last_modified);
    }
    private void sorting() {
        sheet(t(R.string.ui_sort),choice(sortLabel("modified"),sort.equals("modified"),() -> change("sort","modified")),
            choice(sortLabel("created"),sort.equals("created"),() -> change("sort","created")),
            choice(sortLabel("title"),sort.equals("title"),() -> change("sort","title")));
    }
    private void change(String key,String value) {
        try { store.optionSave(key,value); }
        catch (RuntimeException e) { failure(t(R.string.ui_couldn_t_save_the_setting),e); return; }
        switch (key) {
            case "theme": theme=value; applyDesign(); shell(); break;
            case "interfaceMotion": motion=Boolean.parseBoolean(value); applyDesign(); break;
            case "sort": sort=value; resetList(); break;
            case "gallery": gallery=!"false".equals(value); previewGallery="preview".equals(value); resetList(); break;
            case "haptic": vibrate=Boolean.parseBoolean(value); return;
            case "size": size=Integer.parseInt(value); break;
            default: break;
        }
        showHome(key.equals("theme") || key.equals("sort"));
        if (key.equals("gallery") && resultArea!=null) d.enter(resultArea,dp(4));
    }

    static final class Item {
        final String icon,label;
        final boolean danger, checked;
        boolean groupStart;
        String heading;
        final Runnable action;
        Item(String icon,String label,boolean danger,Runnable action) {
            this(icon,label,danger,false,action);
        }
        Item(String icon,String label,boolean danger,boolean checked,Runnable action) {
            this.icon=icon; this.label=label; this.danger=danger;
            this.checked=checked; this.action=action;
        }
    }
    Item item(String icon,String label,Runnable action) { return new Item(icon,label,false,action); }
    private Item groupStart(Item item) { item.groupStart=true; return item; }
    Item editorChoice(String icon,String label,boolean checked,Runnable action) {
        return new Item(icon,label,false,checked,action);
    }
    Item under(String label,Item item) { item.heading=label; return item; }
    private Item danger(String icon,String label,Runnable action) { return new Item(icon,label,true,action); }
    private Item choice(String label,boolean selected,Runnable action) { return new Item("",label,false,selected,action); }
    private LinearLayout menuRow(String glyph,String title,String trailing,int ink,Runnable action) {
        LinearLayout row=d.row();
        row.setMinimumHeight(dp(50));
        row.setPadding(dp(5),dp(4),dp(5),dp(4));
        row.setBackground(d.touch(Color.TRANSPARENT,11));
        if (!glyph.isEmpty()) row.addView(new Design.Glyph(this,glyph,ink==d.text ? d.muted : ink),lp(dp(38),dp(41)));
        TextView text=d.label(title,16,ink,Design.SANS);
        text.setPadding(glyph.isEmpty() ? dp(6) : 0,0,dp(6),0);
        text.setLineSpacing(dp(2),1f);
        row.addView(text,new LinearLayout.LayoutParams(0,-2,1));
        if (!trailing.isEmpty()) {
            TextView tail=d.label(trailing,13,d.muted,Design.SANS);
            tail.setMaxLines(2); tail.setMaxWidth(dp(Math.min(112,getResources().getConfiguration().screenWidthDp/4))); tail.setGravity(Gravity.END);
            row.addView(tail,lp(-2,-2));
        }
        row.setFocusable(true);
        d.press(row,.982f);
        row.setOnClickListener(v -> action.run());
        return row;
    }
    Dialog sheet(String title,Item... items) {
        Dialog dialog=new Dialog(d.context);
        LinearLayout panel=d.column();
        panel.setBackground(new GlassSurface(d.dark,false,false,dp(23),dp(1),true));
        panel.setPadding(dp(9),dp(4),dp(9),dp(8));
        LinearLayout head=d.row();
        head.setPadding(dp(7),0,0,0);
        TextView name=d.heading(title,19,d.text);
        name.setMaxLines(2); name.setEllipsize(TextUtils.TruncateAt.END);
        name.setAccessibilityHeading(true);
        head.addView(name,new LinearLayout.LayoutParams(0,-2,1));
        Design.Glyph close=d.button("close",t(R.string.ui_close_menu),d.muted,dialog::dismiss);
        close.scale=17;
        head.addView(close,lp(dp(48),dp(48)));
        panel.addView(head,lp(-1,-2));
        addSettingDivider(panel);
        int maxHeight=(int)(getResources().getDisplayMetrics().heightPixels*.61);
        ScrollView scroll=new ScrollView(this) {
            @Override protected void onMeasure(int widthSpec,int heightSpec) {
                int available=View.MeasureSpec.getSize(heightSpec);
                super.onMeasure(widthSpec,View.MeasureSpec.makeMeasureSpec(
                    available>0 ? Math.min(available,maxHeight) : maxHeight,View.MeasureSpec.AT_MOST));
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout rows=d.column();
        rows.setPadding(0,dp(3),0,0);
        scroll.addView(rows,new ScrollView.LayoutParams(-1,-2));
        for (Item item : items) {
            if (item.heading!=null) {
                if (rows.getChildCount()>0) addSettingDivider(rows);
                TextView heading=d.label(item.heading,12,d.muted,Design.MEDIUM);
                heading.setAccessibilityHeading(true);
                heading.setPadding(dp(12),dp(9),dp(12),dp(3));
                rows.addView(heading,lp(-1,-2));
            } else if ((item.groupStart || item.danger) && rows.getChildCount()>0) addSettingDivider(rows);
            LinearLayout row=sheetRow(item,() -> { dialog.dismiss(); item.action.run(); });
            rows.addView(row,lp(-1,-2));
        }
        panel.addView(scroll,lp(-1,-2));
        dialog.setCanceledOnTouchOutside(true);
        presentBottom(dialog,panel);
        return dialog;
    }

    private void presentBottom(Dialog dialog,View panel) { presentBottom(dialog,panel,false); }

    private void presentBottom(Dialog dialog,View panel,boolean ime) {
        if (editorKey!=null) keepPrivate(dialog);
        FrameLayout padding=new FrameLayout(d.context);
        padding.addView(panel,new FrameLayout.LayoutParams(-1,-2));
        padding.setPadding(0,0,0,dp(12));
        dialog.setContentView(padding);
        Window win=dialog.getWindow();
        if (win!=null) {
            win.setBackgroundDrawableResource(android.R.color.transparent);
            win.setGravity(Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
            win.setDimAmount(d.dark ? .41f : .27f);
            win.setWindowAnimations(d.animate() ? R.style.NotesSlide : 0);
            win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE |
                (ime ? WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE : 0));
        }
        dialog.show();
        if (win!=null) win.setLayout(Math.min(getResources().getDisplayMetrics().widthPixels-dp(26),dp(418)),-2);
    }

    private void afterSheet(Dialog dialog,Runnable next) {
        dialog.dismiss();
        handler.post(next);
    }

    private ScrollView scrollPanel(View panel) {
        ScrollView scroll=new ScrollView(d.context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(panel,new ScrollView.LayoutParams(-1,-2));
        return scroll;
    }

    private TextView primaryAction(String title,Runnable action) {
        TextView button=d.action(title,action);
        button.setTextColor(d.onAccent);
        button.setBackground(d.touch(d.accent,13));
        return button;
    }

    private void addPanelClose(LinearLayout panel,Dialog dialog) {
        View heading=panel.getChildAt(0);
        panel.removeView(heading);
        LinearLayout header=d.row();
        header.addView(heading,new LinearLayout.LayoutParams(0,-2,1));
        header.addView(d.button("close",t(R.string.ui_close_menu),d.muted,dialog::dismiss),lp(dp(46),dp(46)));
        panel.addView(header,0,lp(-1,-2));
    }

    private LinearLayout sheetRow(Item item,Runnable action) {
        int ink=item.danger ? d.danger : d.text;
        LinearLayout row=d.row();
        row.setMinimumHeight(dp(48));
        row.setPadding(dp(5),dp(4),dp(5),dp(4));
        if (!item.icon.isEmpty()) {
            Design.Glyph icon=new Design.Glyph(this,item.icon,item.danger ? d.danger : d.muted);
            icon.scale=19;
            row.addView(icon,lp(dp(33),dp(38)));
        }
        TextView label=d.label(item.label,15,ink,Design.SANS);
        label.setLineSpacing(dp(2),1);
        label.setPadding(dp(item.icon.isEmpty() ? 7 : 2),0,dp(7),0);
        row.addView(label,new LinearLayout.LayoutParams(0,-2,1));
        if (item.checked) {
            Design.Glyph marker=new Design.Glyph(this,"check",d.accent);
            marker.scale=18;
            row.addView(marker,lp(dp(32),dp(36)));
        }
        row.setSelected(item.checked);
        row.setBackground(d.touch(item.checked ? (d.dark ? 0xff414147 : 0xffd8d8e0) : Color.TRANSPARENT,11));
        row.setFocusable(true);
        d.press(row,.982f);
        row.setOnClickListener(v -> { haptic(v); action.run(); });
        return row;
    }

    void input(String title,String hint,String value,Consumer<String> result) {
        Dialog dialog=new Dialog(d.context);
        LinearLayout panel=dialogPanel(title);
        EditText input=new EditText(d.context);
        d.tuneInput(input);
        input.setTextColor(d.text); input.setHintTextColor(d.muted); input.setTextSize(17);
        input.setContentDescription(hint); input.setHint(hint); input.setSingleLine(true);
        input.setTypeface(Design.SANS); input.setText(value);
        input.setSelection(value.length()); input.setBackground(d.shape(d.inset,13,0));
        input.setPadding(dp(13),dp(11),dp(13),dp(11));
        panel.addView(input,lp(-1,-2));
        LinearLayout actions=d.row(); actions.setGravity(Gravity.END);
        Runnable apply=() -> { String answer=input.getText().toString(); dialog.dismiss(); result.accept(answer); };
        actions.addView(d.action(t(R.string.ui_cancel),dialog::dismiss)); actions.addView(d.action(t(R.string.ui_done),apply));
        panel.addView(actions,lp(-1,-2));
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        input.setOnEditorActionListener((view,id,event) -> { apply.run(); return true; });
        showDialog(dialog,panel,true);
        input.requestFocus();
        input.post(() -> { if (dialog.isShowing()) showKeyboard(input); });
    }
    private LinearLayout dialogPanel(String title) {
        LinearLayout panel=d.column(); panel.setPadding(dp(20),dp(20),dp(20),dp(9));
        panel.setBackground(new GlassSurface(d.dark,false,false,dp(23),dp(1),true));
        TextView heading=d.heading(title,22,d.text);
        heading.setAccessibilityHeading(true);
        heading.setMaxLines(3); heading.setEllipsize(TextUtils.TruncateAt.END);
        panel.addView(heading,lp(-1,-2)); gap(panel,14);
        return panel;
    }
    private void showDialog(Dialog dialog,View panel,boolean ime) { presentBottom(dialog,panel,ime); }

    private void confirm(String title,String detail,String label,Runnable action) {
        Dialog dialog=new Dialog(d.context); LinearLayout panel=dialogPanel(title);
        TextView text=d.label(detail,15,d.muted,Design.SANS); text.setLineSpacing(dp(3),1);
        panel.addView(text,lp(-1,-2)); gap(panel,7);
        LinearLayout actions=d.row(); actions.setGravity(Gravity.END);
        TextView cancel=d.action(t(R.string.ui_cancel),dialog::dismiss);
        cancel.setBackground(d.touch(d.inset,13));
        actions.addView(cancel,new LinearLayout.LayoutParams(0,-2,1));
        TextView approval=d.action(label,() -> afterSheet(dialog,action));
        boolean destructive=label.equals(t(R.string.ui_delete)) || label.equals(t(R.string.ui_remove));
        approval.setTextColor(destructive ? d.danger : d.onAccent);
        approval.setBackground(d.touch(destructive ? (d.dark ? 0xff39282b : 0xfff7e8e9) : d.accent,13));
        LinearLayout.LayoutParams primary=new LinearLayout.LayoutParams(0,-2,1);
        primary.leftMargin=dp(8);
        actions.addView(approval,primary);
        panel.addView(actions,lp(-1,-2));
        presentBottom(dialog,panel);
    }
    void message(String value) { message(value,null); }
    private void message(String value,Runnable undo) {
        if (host == null) return;
        if (snackbar != null) host.removeView(snackbar);
        LinearLayout notice=d.row();
        snackbar=notice;
        notice.setPadding(dp(15),dp(6),dp(9),dp(6));
        notice.setMinimumHeight(dp(48));
        notice.setBackground(d.shape(d.panel,18,d.line));
        notice.setElevation(dp(9));
        TextView label=d.label(value,14,d.text,Design.MEDIUM);
        label.setPadding(0,dp(5),dp(6),dp(5));
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        notice.addView(label,new LinearLayout.LayoutParams(0,-2,1));
        if (undo != null) {
            TextView action=d.action(t(R.string.ui_undo),() -> { host.removeView(notice); undo.run(); });
            action.setPadding(dp(9),0,dp(9),0);
            notice.addView(action,lp(-2,-2));
        }
        int width=Math.min(getResources().getDisplayMetrics().widthPixels-dp(36),dp(404));
        FrameLayout.LayoutParams position=new FrameLayout.LayoutParams(width,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        position.bottomMargin=dockHeight()+dp(19);
        host.addView(notice,position); d.enter(notice,dp(8));
        handler.postDelayed(() -> {
            if (!(notice.getParent() instanceof FrameLayout)) return;
            FrameLayout parent=(FrameLayout)notice.getParent();
            if (d.animate()) {
                notice.animate().alpha(0).translationY(dp(6)).setDuration(140)
                    .withEndAction(() -> parent.removeView(notice)).start();
            } else parent.removeView(notice);
        },undo==null ? 2800 : 5100);
    }
    private void failure(String title,Exception e) {
        android.util.Log.e("Polya",title+" ("+e.getClass().getSimpleName()+")");
        message(title);
    }

    @Override public void onBackPressed() {
        if (biometricPrompt!=null) { cancelBiometric(); return; }
        if (busy) return;
        if (editor != null) { if (!editor.dismissFind()) closeEditor(); return; }
        if (selecting) { exitSelection(); return; }
        if (!screen.isEmpty()) { leaveSettingsPage(); return; }
        if (!section.isEmpty()) { leaveSection(); return; }
        if (!tab.equals("notes")) { navigate("notes"); return; }
        super.onBackPressed();
    }

    void attachmentActions() {
        if (editor == null) return;
        editor.flush();
        sheet(t(R.string.ui_add_attachment),
            item("image",t(R.string.ui_image),() -> { pendingAttachmentId=editor.note.id; document(PICK_IMAGE,"image/*",null); }),
            item("clip",t(R.string.ui_file),() -> { pendingAttachmentId=editor.note.id; document(PICK_FILE,"*/*",null); }));
    }
    private Uri attachmentUri(NotesStore.Attachment a) {
        return new Uri.Builder().scheme("content").authority("app.polya.notes.files").appendPath(a.id)
            .appendPath(a.name).appendQueryParameter("mime",a.mime).build();
    }
    private boolean privateAsset(NotesStore.Attachment asset) {
        return editorKey!=null && editor!=null && editor.note.attachments.contains(asset);
    }

    void loadImage(NotesStore.Attachment attachment,ImageView target,int extent) {
        loadImage(attachment,target,extent,privateAsset(attachment));
    }

    void loadImage(NotesStore.Attachment attachment,ImageView target,int extent,boolean encrypted) {
        if (encrypted && editorKey!=null) {
            byte[] key=editorKey.clone();
            int session=privacyEpoch;
            IMAGES.execute(() -> {
                byte[] clear=null;
                Bitmap image=null;
                try {
                    clear=Vault.openFile(new File(store.protectedFiles,attachment.id),key,attachment.id);
                    image=decodeThumbnail(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(clear)),extent);
                } catch (Exception ignored) {
                    // The protected file remains encrypted if it cannot be decoded.
                } finally { Vault.forget(clear); Vault.forget(key); }
                Bitmap ready=image;
                runOnUiThread(() -> {
                    if (editorKey==null || session!=privacyEpoch) {
                        if (ready!=null) ready.recycle();
                        return;
                    }
                    if (ready!=null) target.setImageBitmap(ready);
                    else target.setVisibility(View.GONE);
                    if (editor!=null) editor.refreshGlass();
                });
            });
            return;
        }
        String token=attachment.id+"@"+extent;
        target.setTag(token);
        Bitmap cached=thumbnails.get(token);
        if (cached != null) { target.setImageBitmap(cached); return; }
        IMAGES.execute(() -> {
            try {
                File file=new File(store.files,attachment.id);
                Bitmap bitmap=decodeThumbnail(ImageDecoder.createSource(file),extent);
                thumbnails.put(token,bitmap);
                runOnUiThread(() -> {
                    if (token.equals(target.getTag())) {
                        target.setImageBitmap(bitmap);
                        if (dockBackdrop!=null) dockBackdrop.refresh();
                        if (createBackdrop!=null) createBackdrop.refresh();
                        if (editor!=null) editor.refreshGlass();
                    }
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> { if (token.equals(target.getTag())) target.setVisibility(View.GONE); });
            }
        });
    }
    private Bitmap decodeThumbnail(ImageDecoder.Source source,int extent) throws IOException {
        return ImageDecoder.decodeBitmap(source,(decoder,info,ignored) -> {
            android.util.Size dimensions=info.getSize();
            int max=Math.max(dimensions.getWidth(),dimensions.getHeight());
            if (max>extent) decoder.setTargetSize(Math.max(1,dimensions.getWidth()*extent/max),Math.max(1,dimensions.getHeight()*extent/max));
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });
    }

    void attachmentMenu(NotesStore.Note note,NotesStore.Attachment attachment,boolean readOnly) {
        Item open=item("next",t(R.string.ui_open_2),() -> showAttachment(attachment));
        Item share=item("share",t(R.string.ui_share_file),() -> shareAttachment(attachment));
        if (note.protectedNote()) {
            if (readOnly) sheet(attachment.name,open);
            else sheet(attachment.name,open,danger("trash",t(R.string.ui_remove_attachment),() -> removeAttachment(note,attachment)));
        } else if (readOnly) sheet(attachment.name,open,share);
        else sheet(attachment.name,open,share,
            danger("trash",t(R.string.ui_remove_attachment),() -> removeAttachment(note,attachment)));
    }
    void showAttachment(NotesStore.Attachment a) {
        boolean encrypted=privateAsset(a);
        if (!new File(encrypted ? store.protectedFiles : store.files,a.id).isFile()) { message(t(R.string.ui_attachment_unavailable)); return; }
        if (a.mime.startsWith("image/")) {
            Dialog dialog=new Dialog(d.context);
            LinearLayout panel=dialogPanel(a.name);
            ImageView view=new ImageView(this);
            view.setScaleType(ImageView.ScaleType.FIT_CENTER);
            view.setContentDescription(a.name);
            view.setBackground(d.shape(d.inset,14,0)); view.setClipToOutline(true);
            panel.addView(view,lp(-1,Math.min(dp(390),getResources().getDisplayMetrics().heightPixels/2)));
            loadImage(a,view,1500);
            LinearLayout row=d.row(); row.setGravity(Gravity.END);
            if (!encrypted) row.addView(d.action(t(R.string.ui_share),() -> shareAttachment(a)));
            row.addView(d.action(t(R.string.ui_close),dialog::dismiss));
            panel.addView(row,lp(-1,-2)); showDialog(dialog,panel,false); return;
        }
        if (encrypted) {
            showPrivateFile(a);
            return;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(attachmentUri(a),a.mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (ActivityNotFoundException e) {
            sheet(a.name,item("share",t(R.string.ui_share_file),() -> shareAttachment(a)));
        }
    }
    private void shareAttachment(NotesStore.Attachment a) {
        if (privateAsset(a)) return;
        Uri uri=attachmentUri(a);
        Intent share=new Intent(Intent.ACTION_SEND).setType(a.mime).putExtra(Intent.EXTRA_STREAM,uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        share.setClipData(ClipData.newRawUri(a.name,uri));
        startActivity(Intent.createChooser(share,t(R.string.ui_share_file)));
    }
    void removeAttachment(NotesStore.Note n,NotesStore.Attachment a) {
        confirm(t(R.string.ui_remove_attachment_2),a.name,t(R.string.ui_remove),() -> {
            if (mutate(Collections.singletonList(n),row -> row.attachments.remove(a))) {
                if (editor!=null && editor.note==n) editor.refreshAssets();
                if (n.protectedNote()) IO.execute(() -> store.cleanEncrypted(Collections.singletonList(a.id)));
                else cleanAttachments(Collections.singletonList(a));
            }
        });
    }
    private void cleanAttachments(Collection<NotesStore.Attachment> candidates) {
        if (candidates.isEmpty()) return;
        IO.execute(() -> {
            try { store.cleanFiles(candidates); }
            catch (RuntimeException e) { android.util.Log.w("Polya","Attachment cleanup failed",e); }
        });
    }

    private void showPrivateFile(NotesStore.Attachment attachment) {
        if (!attachment.mime.startsWith("text/") || new File(store.protectedFiles,attachment.id).length()>1024*1024) {
            message(t(R.string.ui_remove_protection_from_the_note_before));
            return;
        }
        int session=privacyEpoch;
        byte[] key=editorKey.clone();
        background(t(R.string.ui_opening_attachment),() -> {
            byte[] clear=null;
            try {
                clear=Vault.openFile(new File(store.protectedFiles,attachment.id),key,attachment.id);
                return new String(clear,java.nio.charset.StandardCharsets.UTF_8);
            } finally { Vault.forget(clear); Vault.forget(key); }
        },value -> {
            if (editorKey==null || session!=privacyEpoch) return;
            Dialog dialog=new Dialog(d.context);
            LinearLayout panel=dialogPanel(attachment.name);
            ScrollView scroll=new ScrollView(this);
            TextView text=d.label((String)value,15,d.text,Design.SANS);
            scroll.addView(text);
            panel.addView(scroll,lp(-1,Math.min(dp(370),getResources().getDisplayMetrics().heightPixels/2)));
            panel.addView(d.action(t(R.string.ui_close),dialog::dismiss),lp(-1,-2));
            showDialog(dialog,panel,false);
        });
    }

    static String webUrl(String value) {
        Uri url=Uri.parse(value.trim());
        return ("https".equalsIgnoreCase(url.getScheme()) || "http".equalsIgnoreCase(url.getScheme())) &&
            url.getHost()!=null && !url.getHost().isEmpty() && !value.trim().matches(".*\\s.*") ? url.toString() : null;
    }
    void openLink(String link) {
        if (editorKey!=null) { message(t(R.string.ui_remove_protection_from_the_note_before_2)); return; }
        String valid=webUrl(link); if (valid == null) return;
        try { startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(valid))); }
        catch (ActivityNotFoundException e) { message(t(R.string.ui_no_app_can_open_this_link)); }
    }
    private boolean document(int request,String mime,String filename) {
        Intent picker=new Intent(filename==null ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_CREATE_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType(mime);
        if (filename != null) picker.putExtra(Intent.EXTRA_TITLE,filename);
        if (request==IMPORT_NOTES) {
            picker.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);
            picker.putExtra(Intent.EXTRA_MIME_TYPES,new String[]{"text/*","application/zip","application/octet-stream"});
        }
        try { startActivityForResult(picker,request); return true; }
        catch (ActivityNotFoundException e) { message(t(R.string.ui_android_s_file_picker_is_unavailable)); return false; }
    }

    private void background(String label,Work work,Consumer<Object> result) {
        background(label,work,result,issue -> failure(t(R.string.ui_couldn_t_complete_the_operation_check),issue));
    }

    private void background(String label,Work work,Consumer<Object> result,Consumer<Exception> error) {
        if (busy) return;
        busy=true;
        FrameLayout frame=host;
        FrameLayout cover=new FrameLayout(this);
        cover.setBackgroundColor(d.dark ? 0x57000000 : 0x26000000);
        cover.setClickable(true);
        LinearLayout status=d.row();
        status.setPadding(dp(15),dp(11),dp(16),dp(11));
        status.setBackground(d.surface(17,false));
        status.setElevation(dp(8));
        ProgressBar progress=new ProgressBar(d.context);
        progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(d.accent));
        status.addView(progress,lp(dp(22),dp(22)));
        TextView text=d.label(label,14,d.text,Design.MEDIUM);
        text.setPadding(dp(11),0,0,0);
        text.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.addView(text,lp(-2,-2));
        cover.addView(status,new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
        frame.addView(cover,new FrameLayout.LayoutParams(-1,-1));
        d.enter(status,dp(5));
        executeWork(work,(value,issue) -> {
            busy=false;
            frame.removeView(cover);
            if (issue==null) result.accept(value);
            else error.accept(issue);
        });
    }

    private void executeWork(Work work,BiConsumer<Object,Exception> finished) {
        IO.execute(() -> {
            Object value=null; Exception problem=null;
            try { value=work.run(); }
            catch (Exception error) { problem=error; }
            Object result=value; Exception issue=problem;
            runOnUiThread(() -> finished.accept(result,issue));
        });
    }
    interface Work { Object run() throws Exception; }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (request==SAVE_NOTE) {
            PendingExport pending=pendingExport;
            pendingExport=null;
            if (result==RESULT_OK && data!=null && data.getData()!=null) saveNoteDocument(data.getData(),pending);
            else if (pending!=null) pending.clear();
            return;
        }
        if (request==IMPORT_TREE) {
            if (result==RESULT_OK && data!=null && data.getData()!=null)
                importNotes(Collections.singletonList(data.getData()),true);
            return;
        }
        if (request==IMPORT_NOTES) {
            if (result==RESULT_OK && data!=null) {
                ArrayList<Uri> paths=new ArrayList<>();
                if (data.getClipData()!=null)
                    for (int i=0;i<data.getClipData().getItemCount();i++) paths.add(data.getClipData().getItemAt(i).getUri());
                else if (data.getData()!=null) paths.add(data.getData());
                if (!paths.isEmpty()) importNotes(paths,false);
            }
            return;
        }
        if (request==EXPORT) {
            byte[] key=exportKey;
            boolean approved=exportApproved;
            exportKey=null;
            exportApproved=false;
            if (result==RESULT_OK && approved && data!=null && data.getData()!=null) saveArchive(data.getData(),false,key);
            else Vault.forget(key);
            return;
        }
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri=data.getData();
        if (request==BACKUP_TREE) {
            setBackupDestination(uri,data.getFlags());
        } else if (request==RESTORE_TREE) {
            confirm(t(R.string.ui_restore_from_an_automatic_backup),t(R.string.ui_notes_from_this_backup_will_be),
                t(R.string.ui_restore),() -> restoreLibrary(uri,null,null,true));
        } else if (request==PICK_FILE || request==PICK_IMAGE) {
            NotesStore.Note note=find(pendingAttachmentId);
            pendingAttachmentId=null;
            if (note==null) return;
            if (note.protectedNote()) {
                if (editorKey!=null) closeEditor();
                NotesStore.Note locked=find(note.id);
                if (locked!=null && locked.locked()) handler.post(() -> addPrivateAttachment(locked,uri));
                return;
            }
            background(t(R.string.ui_adding_attachment),() -> {
                String name=t(R.string.ui_attachment);
                try (Cursor cursor=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE},null,null,null)) {
                    if (cursor!=null && cursor.moveToFirst()) {
                        if (!cursor.isNull(0)) name=cursor.getString(0);
                        if (!cursor.isNull(1) && cursor.getLong(1)>NotesStore.FILE_LIMIT) throw new IOException("File too large");
                    }
                }
                String mime=getContentResolver().getType(uri);
                NotesStore.Attachment attachment=store.add(getContentResolver().openInputStream(uri),name,mime==null ? "application/octet-stream" : mime);
                if (attachment.mime.startsWith("image/")) {
                    BitmapFactory.Options bounds=new BitmapFactory.Options();
                    bounds.inJustDecodeBounds=true;
                    BitmapFactory.decodeFile(new File(store.files,attachment.id).getAbsolutePath(),bounds);
                    if (bounds.outWidth < 1 || bounds.outHeight < 1) {
                        new File(store.files,attachment.id).delete(); throw new IOException("Unreadable image");
                    }
                }
                return attachment;
            },value -> {
                NotesStore.Attachment attachment=(NotesStore.Attachment)value;
                boolean saved=mutate(Collections.singletonList(note),n -> n.attachments.add(attachment));
                if (editor!=null && editor.note==note) editor.refreshAssets();
                if (saved) message(t(R.string.ui_attachment_added));
            });
        } else if (request==SAVE_BACKUP) {
            saveArchive(uri,true,null);
        } else if (request==RESTORE_BACKUP) {
            confirm(t(R.string.ui_restore_from_backup_2),t(R.string.ui_notes_from_this_backup_will_be),t(R.string.ui_restore),
                () -> restoreLibrary(uri,null,null));
        }
    }

    private void pickImportTree() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE),IMPORT_TREE);
        } catch (ActivityNotFoundException error) {
            message(t(R.string.ui_android_s_file_picker_is_unavailable));
        }
    }

    private void importNotes(List<Uri> sources,boolean tree) {
        archiveOperation(t(R.string.ui_import_notes),
            progress -> NotesImport.read(getContentResolver(),sources,tree,getCacheDir(),store,progress),result -> {
                load();
                showHome(false);
                message(t(R.string.ui_import_done,result));
            },error -> {
                if (error instanceof java.util.concurrent.CancellationException) message(t(R.string.ui_restore_canceled));
                else failure(t(R.string.ui_import_failed),error);
            });
    }

    private void saveArchive(Uri uri,boolean backup,byte[] key) {
        if (busy) { Vault.forget(key); return; }
        archiveOperation(backup ? t(R.string.ui_creating_backup) : t(R.string.ui_export_notes),progress -> {
            try (OutputStream out=progress.output(output(uri))) {
                if (backup) { BackupCipher.write(store,out,store.option(BackupCipher.OPTION,""),progress); return 0; }
                return store.writeExport(out,key,progress);
            } catch (Exception error) {
                discardDocument(uri);
                throw error;
            } finally { Vault.forget(key); }
        },value -> {
            if (backup) message(t(R.string.ui_backup_saved));
            else message((Integer)value==0 ? t(R.string.ui_notes_exported) : t(R.string.ui_export_complete_protected_notes_were_skipped));
        },error -> {
            if (error instanceof java.util.concurrent.CancellationException) message(t(R.string.ui_save_canceled));
            else failure(t(R.string.ui_couldn_t_save_the_archive_check),error);
        });
    }

    private void addPrivateAttachment(NotesStore.Note note,Uri uri) {
        authorize(t(R.string.ui_protected_attachment),t(R.string.ui_confirm_to_add_this_file),t(R.string.ui_add),key -> {
            byte[] master=key.clone();
            background(t(R.string.ui_encrypting_attachment),() -> {
                try {
                    String name=t(R.string.ui_attachment);
                    try (Cursor cursor=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)) {
                        if (cursor!=null && cursor.moveToFirst() && !cursor.isNull(0)) name=cursor.getString(0);
                    }
                    String mime=getContentResolver().getType(uri);
                    return store.addProtectedAttachment(note,getContentResolver().openInputStream(uri),name,
                        mime==null ? "application/octet-stream" : mime,master);
                } finally { Vault.forget(master); }
            },value -> {
                replaceRow((NotesStore.Note)value);
                showHome(false);
                message(t(R.string.ui_protected_attachment_added));
            });
        });
    }

    private interface ArchiveWork { Object run(ArchiveStatus progress) throws Exception; }

    private final class ArchiveStatus implements NotesArchive.Progress {
        private final TextView detail;
        private final ProgressBar bar;
        private volatile boolean canceled;
        private List<NotesStore.Note> additions;
        private long lastRefresh;
        ArchiveStatus(TextView detail,ProgressBar bar) { this.detail=detail; this.bar=bar; }

        @Override public void check() {
            if (canceled) throw new java.util.concurrent.CancellationException();
        }

        @Override public void restored(NotesStore.Note note) {
            if (additions!=null) additions.add(note);
        }

        @Override public void update(long done,long total) {
            check();
            long now=SystemClock.elapsedRealtime();
            if (now-lastRefresh<150 && done!=total) return;
            lastRefresh=now;
            handler.post(() -> {
                if (canceled) return;
                boolean measured=total>0;
                bar.setIndeterminate(!measured);
                if (measured) bar.setProgress((int)Math.min(100,100*done/total));
                detail.setText(measured ? done+" / "+total : t(R.string.ui_processed)+done);
            });
        }

        InputStream input(InputStream in) {
            return new FilterInputStream(in) {
                @Override public int read() throws IOException { check(); return in.read(); }
                @Override public int read(byte[] data,int offset,int length) throws IOException {
                    check(); return in.read(data,offset,length);
                }
            };
        }

        OutputStream output(OutputStream target) {
            return new FilterOutputStream(target) {
                @Override public void write(int value) throws IOException { check(); out.write(value); }
                @Override public void write(byte[] data,int offset,int length) throws IOException {
                    check(); out.write(data,offset,length);
                }
            };
        }
    }

    private void archiveOperation(String title,ArchiveWork work,Consumer<Object> result,Consumer<Exception> error) {
        if (busy) return;
        busy=true;
        Dialog dialog=new Dialog(d.context);
        dialog.setCancelable(false);
        LinearLayout panel=dialogPanel(title);
        ProgressBar bar=new ProgressBar(d.context,null,android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(d.accent));
        bar.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(d.accent));
        panel.addView(bar,lp(-1,dp(12)));
        gap(panel,8);
        TextView detail=d.label(t(R.string.ui_preparing),13,d.muted,Design.SANS);
        detail.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(detail,lp(-1,-2));
        ArchiveStatus progress=new ArchiveStatus(detail,bar);
        TextView cancel=d.action(t(R.string.ui_cancel),() -> {
            progress.canceled=true;
            bar.setIndeterminate(true);
            detail.setText(t(R.string.ui_canceling));
        });
        panel.addView(cancel,lp(-1,-2));
        showDialog(dialog,panel,false);
        executeWork(() -> work.run(progress),(value,issue) -> {
            busy=false;
            dialog.dismiss();
            if (isDestroyed()) return;
            if (issue==null) result.accept(value);
            else error.accept(issue);
        });
    }

    private OutputStream output(Uri uri) throws IOException {
        OutputStream out=getContentResolver().openOutputStream(uri,"wt");
        if (out==null) throw new IOException("Unavailable destination");
        return out;
    }
}
