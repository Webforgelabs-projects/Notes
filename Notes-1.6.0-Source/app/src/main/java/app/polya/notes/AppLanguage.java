package app.polya.notes;

import android.app.LocaleManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Build;
import android.os.LocaleList;

import java.util.Locale;

final class AppLanguage {
    private static final String FILE="language", KEY="choice";
    private static volatile Resources strings;

    private AppLanguage() {}

    static Context localize(Context base) {
        String language=selected(base);
        // Honor a choice made on an earlier Android version until the user changes it.
        if (language.isEmpty()) {
            strings=base.getResources();
            return base;
        }
        Locale match=Locale.forLanguageTag(language);
        if (base.getResources().getConfiguration().getLocales().size()==1 &&
            base.getResources().getConfiguration().getLocales().get(0).equals(match)) {
            strings=base.getResources();
            return base;
        }
        Configuration config=new Configuration(base.getResources().getConfiguration());
        config.setLocales(new LocaleList(match));
        Context localized=base.createConfigurationContext(config);
        strings=localized.getResources();
        return localized;
    }

    static String selected(Context context) {
        SharedPreferences prefs=context.getSharedPreferences(FILE,Context.MODE_PRIVATE);
        if (Build.VERSION.SDK_INT>=33) {
            LocaleList locales=context.getSystemService(LocaleManager.class).getApplicationLocales();
            if (!locales.isEmpty()) return locales.get(0).getLanguage();
            if (prefs.getBoolean("managedByAndroid",false)) return "";
        }
        return prefs.getString(KEY,"");
    }

    static void select(Context context,String language) {
        SharedPreferences.Editor prefs=context.getSharedPreferences(FILE,Context.MODE_PRIVATE).edit();
        if (Build.VERSION.SDK_INT>=33) {
            prefs.putBoolean("managedByAndroid",true).remove(KEY).apply();
            LocaleList locales=language.isEmpty() ? LocaleList.getEmptyLocaleList() : LocaleList.forLanguageTags(language);
            context.getSystemService(LocaleManager.class).setApplicationLocales(locales);
        } else prefs.putString(KEY,language).apply();
    }

    static String t(int id,Object... args) {
        return args.length==0 ? strings.getString(id) : strings.getString(id,args);
    }
}
