// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

/**
 * New versions of the app: the project's latest release on GitHub (drafts and pre-releases
 * are not "latest"), compared with this one's version name. At a start (onLaunch) a newer one
 * is offered in a dialog, unless the user put it off (a day) or skipped it; the settings'
 * check (SettingsActivity) offers it always. The download is the release's APK, in the
 * browser: Android installs it over this one (same signing key).
 *
 * With beta builds on (the settings' switch), the pre-release "beta" is asked as well: the
 * latest main, built at every change to it (.github/workflows/apk.yml), its version in
 * the release's name. A beta build and a release are then put in the order they were built
 * (compareBuild), and the newer of the two is offered.
 */
final class UpdateCheck {
    // Isla: el código de esta versión. Las actualizaciones de iDroid no se instalan sobre Isla
    // (otro paquete y otra firma), así que no se buscan.
    static final String REPO = "deyvid0986876azhotmailcon-dotcom/isla";
    static final boolean ISLA_NO_UPDATES = true;
    private static final String API = "https://api.github.com/repos/" + REPO + "/releases/";
    static final String BETA_TAG = "beta";  // the pre-release apk.yml keeps at the latest beta build
    private static final String PREFS = "update", SKIPPED = "skipped", LATER = "later-version", LATER_UNTIL = "later-until",
            BETA = "beta";
    private static final long LATER_FOR = 24 * 3600 * 1000L;
    private static boolean launched;  // one check a process (a start of the app)
    // A start's offer not answered yet, and the activity to show it on: an activity made anew
    // (a configuration change at the start) loses its dialog, and the new one shows it again.
    private static Release pending;
    private static java.lang.ref.WeakReference<Activity> showOn = new java.lang.ref.WeakReference<>(null);

    /**
     * A release: its version ("0.3", no "v"; a beta build's as scripts/build-apk.sh names it,
     * "0.3-2-gabc1234"), notes for this language, and where to get it.
     */
    static final class Release {
        final String version, name, notes, download, page;
        final boolean beta;

        Release(String version, String name, String notes, String download, String page, boolean beta) {
            this.version = version;
            this.name = name;
            this.notes = notes;
            this.download = download;
            this.page = page;
            this.beta = beta;
        }
    }

    interface Result {
        /** On the main thread: the newer release, null if this is the latest, or failed with the reason. */
        void done(Release newer, String error);
    }

    private UpdateCheck() {}

    /** At a start of the app (an activity's onCreate): a newer release the user has not put off is offered. */
    static void onLaunch(Activity a) {
        if (ISLA_NO_UPDATES) return;
        showOn = new java.lang.ref.WeakReference<>(a);
        if (launched) {
            showPending();
            return;
        }
        launched = true;
        final Context app = a.getApplicationContext();
        check(app, (newer, error) -> {
            if (newer == null) return;
            SharedPreferences p = prefs(app);
            if (newer.version.equals(p.getString(SKIPPED, null))) return;
            // "Later" puts off that version, and a beta build any beta build: there is a new one at every change.
            boolean putOff = newer.beta || newer.version.equals(p.getString(LATER, null));
            if (putOff && System.currentTimeMillis() < p.getLong(LATER_UNTIL, 0)) return;
            pending = newer;
            showPending();
        });
    }

    private static void showPending() {
        Activity a = showOn.get();
        if (pending == null || a == null || a.isFinishing() || a.isDestroyed()) return;
        offer(a, pending, true);
    }

    /** Whether beta builds are offered as well as releases (the settings' switch). */
    static boolean beta(Context c) {
        return prefs(c).getBoolean(BETA, false);
    }

    static void setBeta(Context c, boolean on) {
        prefs(c).edit().putBoolean(BETA, on).apply();
    }

    /** Asks GitHub on a thread of its own; the answer comes on the main thread. */
    static void check(Context c, Result result) {
        if (ISLA_NO_UPDATES) {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> result.done(null, null));
            return;
        }
        final String current = currentVersion(c);
        final boolean chinese = AppLanguage.locale(c).getLanguage().equals("zh");
        final boolean beta = beta(c);
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            Release newer = null;
            String error = null;
            if (!beta) {
                try {
                    Release latest = fetch("latest", false, current, chinese);
                    if (compare(latest.version, current) > 0) newer = latest;
                } catch (Exception e) {
                    error = reason(e);
                }
            } else {
                // Either one is enough to answer: the beta may not be there, or the release may
                // not be yet. Where both are newer, the beta build only if it is the later.
                int answered = 0;
                for (boolean b : new boolean[]{false, true}) {
                    try {
                        Release r = fetch(b ? "tags/" + BETA_TAG : "latest", b, current, chinese);
                        answered++;
                        if (compareBuild(r.version, current) > 0 && (newer == null || compareBuild(r.version, newer.version) > 0))
                            newer = r;
                    } catch (Exception e) {
                        if (error == null) error = reason(e);
                    }
                }
                if (answered > 0) error = null;
            }
            final Release n = newer;
            final String err = error;
            main.post(() -> result.done(n, err));
        }, "update-check").start();
    }

    private static String reason(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    /**
     * The dialog that offers a newer release; with "skip this version" at a start's (a beta
     * build's has the release page instead: skipped, the next change's would be offered).
     */
    static void offer(Activity a, Release r, boolean atLaunch) {
        TextView notes = new TextView(a);
        notes.setText(r.notes.isEmpty() ? a.getString(R.string.update_no_notes) : r.notes);
        notes.setTextSize(14);
        notes.setTextColor(a.getColor(R.color.dialog_message));
        notes.setLineSpacing(0f, 1.4f);
        notes.setTextIsSelectable(true);
        int pad = (int) (24 * a.getResources().getDisplayMetrics().density);
        notes.setPadding(pad, pad / 3, pad, 0);
        ScrollView scroll = new ScrollView(a);
        scroll.addView(notes);

        AlertDialog.Builder b = Dialogs.builder(a)
                .setTitle(a.getString(r.beta ? R.string.update_title_beta : R.string.update_title, r.version, currentVersion(a)))
                .setView(scroll);
        if (atLaunch) {
            // Answered (a button, or back): not shown again in this process.
            b.setPositiveButton(R.string.update_download, (d, w) -> {
                pending = null;
                open(a, r.download);
            });
            b.setOnCancelListener(d -> pending = null);
            b.setNegativeButton(R.string.update_later, (d, w) -> {
                pending = null;
                prefs(a).edit().putString(LATER, r.version).putLong(LATER_UNTIL, System.currentTimeMillis() + LATER_FOR).apply();
            });
            if (r.beta) {
                b.setNeutralButton(R.string.update_page, (d, w) -> {
                    pending = null;
                    open(a, r.page);
                });
            } else {
                b.setNeutralButton(R.string.update_skip, (d, w) -> {
                    pending = null;
                    prefs(a).edit().putString(SKIPPED, r.version).apply();
                });
            }
        } else {
            b.setPositiveButton(R.string.update_download, (d, w) -> open(a, r.download));
            b.setNegativeButton(R.string.update_later, null);
            b.setNeutralButton(R.string.update_page, (d, w) -> open(a, r.page));
        }
        b.show();
    }

    static String currentVersion(Context c) {
        try {
            String v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            return v != null ? v : "0";
        } catch (PackageManager.NameNotFoundException e) {
            return "0";
        }
    }

    static void open(Context c, String url) {
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            android.widget.Toast.makeText(c, url, android.widget.Toast.LENGTH_LONG).show();
        }
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /**
     * A release: "latest", or "tags/NAME". A beta build's version is the last word of the
     * release's name ("iDroid beta 0.3-2-gabc1234"), its tag being always the same.
     */
    private static Release fetch(String which, boolean beta, String current, boolean chinese) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(API + which).openConnection();
        h.setConnectTimeout(10_000);
        h.setReadTimeout(15_000);
        h.setRequestProperty("Accept", "application/vnd.github+json");
        h.setRequestProperty("User-Agent", "iDroid/" + current);
        try {
            int code = h.getResponseCode();
            if (code != 200) throw new java.io.IOException("HTTP " + code);
            JSONObject j = new JSONObject(read(h.getInputStream()));
            String tag = j.getString("tag_name");
            String page = j.optString("html_url", "https://github.com/" + REPO + "/releases/latest");
            String download = page;
            JSONArray assets = j.optJSONArray("assets");
            for (int i = 0; assets != null && i < assets.length(); i++) {
                JSONObject asset = assets.getJSONObject(i);
                if (asset.optString("name").toLowerCase(Locale.ROOT).endsWith(".apk")) {
                    download = asset.optString("browser_download_url", page);
                    break;
                }
            }
            String name = j.optString("name", tag);
            String version = beta ? lastWord(name) : tag;
            if (version.startsWith("v") || version.startsWith("V")) version = version.substring(1);
            if (beta && (version.isEmpty() || !Character.isDigit(version.charAt(0))))
                throw new java.io.IOException("beta without a version: " + name);
            return new Release(version, name, notes(j.optString("body", ""), chinese), download, page, beta);
        } finally {
            h.disconnect();
        }
    }

    private static String lastWord(String s) {
        String t = s.trim();
        return t.substring(t.lastIndexOf(' ') + 1);
    }

    private static String read(InputStream in) throws java.io.IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = i.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    /**
     * The release notes, in this language and as plain text. The project's notes are English,
     * then a line "---", then Chinese; the Markdown is taken out (headings, emphasis, links,
     * quotes, GitHub's [!NOTE] marks), lists become bullets.
     */
    static String notes(String body, boolean chinese) {
        body = body.replace("\r\n", "\n");
        String[] halves = body.split("\n---+\n");
        String part = halves[0];
        if (halves.length > 1) {
            for (String h : halves) {
                if (hasHan(h) == chinese) { part = h; break; }
            }
        }
        StringBuilder out = new StringBuilder();
        for (String line : part.split("\n")) {
            String l = line.trim();
            if (l.matches(">?\\s*\\[![A-Z]+\\]")) continue;
            l = l.replaceFirst("^>\\s?", "")
                    .replaceFirst("^#{1,6}\\s+", "")
                    .replaceFirst("^[-*]\\s+", "• ")
                    .replaceAll("\\[([^\\]]+)\\]\\([^)]+\\)", "$1")
                    .replace("**", "")
                    .replace("`", "");
            if (l.isEmpty() && (out.length() == 0 || out.toString().endsWith("\n\n"))) continue;
            out.append(l).append('\n');
        }
        return out.toString().trim();
    }

    private static boolean hasHan(String s) {
        for (int i = 0; i < s.length(); i++)
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) return true;
        return false;
    }

    /**
     * Versions compared by their numbers: "0.10" after "0.9", "1.0" the same as "1". What follows
     * a "-" is not compared: a build after a tag (scripts/build-apk.sh: "0.2-3-gabc1234") is
     * that tag's version, so the next release is offered to it and the same one is not.
     */
    static int compare(String a, String b) {
        String[] x = release(a).split("[^0-9]+"), y = release(b).split("[^0-9]+");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long p = i < x.length && !x[i].isEmpty() ? Long.parseLong(x[i]) : 0;
            long q = i < y.length && !y[i].isEmpty() ? Long.parseLong(y[i]) : 0;
            if (p != q) return p < q ? -1 : 1;
        }
        return 0;
    }

    private static String release(String version) {
        int dash = version.indexOf('-');
        return dash < 0 ? version : version.substring(0, dash);
    }

    /**
     * Builds in the order they were made: by the release they follow, then by the commits
     * since it ("0.3-2-gabc1234" after "0.3-1-gdef5678", which is after "0.3"). On main's
     * history, the order of their version codes (the number of commits), which Android
     * installs by.
     */
    static int compareBuild(String a, String b) {
        int c = compare(a, b);
        return c != 0 ? c : Long.compare(commitsAfter(a), commitsAfter(b));
    }

    private static long commitsAfter(String version) {
        String[] parts = version.split("-");
        return parts.length > 1 && parts[1].matches("[0-9]{1,18}") ? Long.parseLong(parts[1]) : 0;
    }
}
