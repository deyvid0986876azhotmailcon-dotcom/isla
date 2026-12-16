// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.content.Context;
import android.content.res.Configuration;
import android.os.LocaleList;
import android.text.format.DateFormat;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * This device's languages, region, clock format, appearance and text size, motion
 * and bold text settings for iOS, before
 * each boot: `fwprep locale` (tools/fwprep/locale.go) writes the ones Android has changed
 * since it last wrote them, so a choice made in iOS's own Settings stays until Android's
 * changes. Without it iOS runs on UTC, in US English.
 */
final class Locales {
    private static final String TAG = "iDroid";

    private Locales() { }

    static void apply(Context c, File root) {
        File fwprep = new File(c.getApplicationInfo().nativeLibraryDir, "libfwprep.so");
        if (!fwprep.exists()) return;
        Context host = host(c);
        List<String> cmd = new ArrayList<>();
        cmd.add(fwprep.getPath());
        cmd.add("locale");
        cmd.add("-root");
        cmd.add(root.getPath());
        // The guest language when one is set in Settings, else Android's languages (the app's
        // own interface language does not change the guest). The region and format locale is
        // the first of them: Locale.getDefault() can be a later one, the first this app has
        // resources for.
        LocaleList all = AppLanguage.guestLocales(c);
        Locale l = all.isEmpty() ? Locale.getDefault() : all.get(0);
        cmd.add("-locale");
        cmd.add(iosLocale(l));
        StringBuilder langs = new StringBuilder();
        for (int i = 0; i < all.size(); i++) {
            if (i > 0) langs.append(',');
            langs.append(all.get(i).toLanguageTag());
        }
        if (langs.length() > 0) {
            cmd.add("-languages");
            cmd.add(langs.toString());
        }
        {  // a keyboard for each of Android's languages
            StringBuilder kbs = new StringBuilder();
            for (int i = 0; i < all.size(); i++) {
                Locale k = all.get(i);
                String lang = k.getLanguage(), region = k.getCountry();
                if (!lang.matches("[a-z]{2,3}") || !region.matches("[A-Z]{2}") || !SIMPLE_KEYBOARDS.contains(lang)) continue;
                if (kbs.length() > 0) kbs.append(',');
                kbs.append(lang).append('_').append(region);
            }
            if (kbs.length() > 0) {
                cmd.add("-keyboards");
                cmd.add(kbs.toString());
            }
        }
        cmd.add("-hour24");
        cmd.add(DateFormat.is24HourFormat(host) ? "yes" : "no");
        int night = host.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (night != Configuration.UI_MODE_NIGHT_UNDEFINED) {
            cmd.add("-dark");
            cmd.add(night == Configuration.UI_MODE_NIGHT_YES ? "yes" : "no");
        }
        accessibility(host, cmd);
        try {
            Process p = new ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .redirectOutput(new File(root.getParentFile(), "fwprep-locale.log"))
                    .start();
            if (!p.waitFor(15, TimeUnit.SECONDS)) p.destroy();
            else if (p.exitValue() != 0) Log.w(TAG, "fwprep locale failed (files/fwprep-locale.log)");
        } catch (IOException e) {
            Log.w(TAG, "cannot hand Android's locale to iOS", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The unwrapped application context: host preferences must not follow the app language. */
    private static Context host(Context c) {
        Context app = c.getApplicationContext();
        if (app instanceof android.content.ContextWrapper)
            return ((android.content.ContextWrapper) app).getBaseContext();
        return app != null ? app : c;
    }

    /**
     * Android's font size, "Remove animations" (or animations scaled to off) and bold text, as
     * iOS's Text Size, Reduce Motion and Bold Text.
     */
    private static void accessibility(Context c, List<String> cmd) {
        cmd.add("-textsize");
        cmd.add(textSize(c.getResources().getConfiguration().fontScale));
        android.content.ContentResolver cr = c.getContentResolver();
        float animations = android.provider.Settings.Global.getFloat(cr, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        cmd.add("-reducemotion");
        cmd.add(animations == 0f ? "yes" : "no");
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            int weight = c.getResources().getConfiguration().fontWeightAdjustment;
            if (weight != Configuration.FONT_WEIGHT_ADJUSTMENT_UNDEFINED) {
                cmd.add("-boldtext");
                cmd.add(weight > 0 ? "yes" : "no");
            }
        }
    }

    /** Android's font scale (0.85 to 2.0) as the nearest of iOS's content size categories. */
    static String textSize(float scale) {
        String size;
        if (scale < 0.9f) size = "S";
        else if (scale < 1.07f) size = "L";  // iOS's default
        else if (scale < 1.22f) size = "XL";
        else if (scale < 1.4f) size = "XXL";
        else if (scale < 1.65f) size = "XXXL";
        else if (scale < 1.9f) size = "AccessibilityM";
        else size = "AccessibilityL";
        return "UICTContentSizeCategory" + size;
    }

    /**
     * Languages whose iOS keyboard is named by language and region alone (de_DE); others (such
     * as Chinese and Japanese, whose input modes name a method too) are left to iOS's Settings.
     */
    private static final java.util.Set<String> SIMPLE_KEYBOARDS = new java.util.HashSet<>(java.util.Arrays.asList(
            "en", "de", "fr", "es", "it", "pt", "nl", "sv", "da", "nb", "fi", "pl", "cs", "sk", "hu", "ro",
            "tr", "ru", "uk", "el", "hr", "ca", "id", "ms", "vi"));

    /** iOS's AppleLocale: language, script, region as en_US or zh-Hans_CN. */
    static String iosLocale(Locale l) {
        String s = l.getLanguage().isEmpty() ? "en" : l.getLanguage();
        if (!l.getScript().isEmpty()) s += "-" + l.getScript();
        if (!l.getCountry().isEmpty()) s += "_" + l.getCountry();
        return s;
    }
}
