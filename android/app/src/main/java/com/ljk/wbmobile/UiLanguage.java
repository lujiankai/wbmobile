package com.ljk.wbmobile;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.LocaleList;

import java.util.Locale;

/** Mirrors AppLanguages without changing the locale used by engine code or user data. */
final class UiLanguage {
    static final String KEY = "ui.language";
    private UiLanguage() {}

    private static boolean supported(String language) {
        return "zh".equals(language) || "en".equals(language)
                || "ja".equals(language) || "ko".equals(language);
    }

    static String resolve(String choice, Locale... locales) {
        if (supported(choice)) return choice;
        for (Locale locale : locales) {
            if (supported(locale.getLanguage())) return locale.getLanguage();
        }
        return "en";
    }

    static Resources resources(Context context) {
        Configuration config = new Configuration(context.getResources().getConfiguration());
        LocaleList system = config.getLocales();
        Locale[] locales = new Locale[system.size()];
        for (int i = 0; i < system.size(); i++) locales[i] = system.get(i);
        String choice = context.getSharedPreferences("wb_ui", Context.MODE_PRIVATE).getString(KEY, null);
        String language = resolve(choice, locales);
        config.setLocale("zh".equals(language) ? Locale.SIMPLIFIED_CHINESE : new Locale(language));
        return context.createConfigurationContext(config).getResources();
    }
}
