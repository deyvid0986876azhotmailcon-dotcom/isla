// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.app.Application;
import android.content.Context;
import android.content.res.Resources;

/**
 * Gives the application context the language chosen in Settings (AppLanguage). The resources
 * are looked up on each call so a new choice applies without restarting the process.
 */
public final class IdroidApp extends Application {
    private volatile String localizedTag = "";
    private volatile Context localized;

    @Override
    public Resources getResources() {
        String tag = AppLanguage.saved(this);
        if (tag.isEmpty()) return super.getResources();
        Context c = localized;
        if (c == null || !tag.equals(localizedTag)) {
            synchronized (this) {
                if (localized == null || !tag.equals(localizedTag)) {
                    localized = AppLanguage.wrap(getBaseContext(), tag);
                    localizedTag = tag;
                }
                c = localized;
            }
        }
        return c.getResources();
    }
}
