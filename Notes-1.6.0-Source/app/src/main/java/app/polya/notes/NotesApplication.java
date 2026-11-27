package app.polya.notes;

import android.app.Application;

public final class NotesApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        AppLanguage.localize(this);
    }
}
