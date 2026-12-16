// SPDX-License-Identifier: GPL-3.0-or-later
package local.isla.panel;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.widget.Button;

/**
 * The single entry point for the app's alert dialogs. Every builder carries
 * {@code R.style.Idroid_Dialog}, so a dialog opened from the full-screen {@code Panel}
 * theme reads the same as one opened from {@code SettingsActivity}.
 *
 * <p>Button colour is only available after {@code show()}; destructive confirmations call
 * {@link #danger(AlertDialog)} (or {@link #tint} for another button) on the shown dialog.
 */
final class Dialogs {
    private Dialogs() {
    }

    static AlertDialog.Builder builder(Context context) {
        return new AlertDialog.Builder(context, R.style.Idroid_Dialog);
    }

    /** Colour the positive button for an action that deletes data or stops a running system. */
    static AlertDialog danger(AlertDialog dialog) {
        return tint(dialog, DialogInterface.BUTTON_POSITIVE, R.color.error);
    }

    /** Recolour one of the dialog's buttons, e.g. a neutral "clear" action. */
    static AlertDialog tint(AlertDialog dialog, int whichButton, int colorRes) {
        if (dialog == null) return null;
        Button button = dialog.getButton(whichButton);
        if (button != null) button.setTextColor(dialog.getContext().getColor(colorRes));
        return dialog;
    }
}
