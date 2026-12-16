// SPDX-License-Identifier: GPL-3.0-or-later
package local.isla.panel;

import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Guest actions shared by the settings entry and the optional panel button. */
final class GuestQuickActions {
    static final String ACTION = "local.isla.panel.GUEST_QUICK_ACTIONS";
    private final MainActivity activity;
    private final PanelView panel;
    private final Ui ui;
    private final SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener changed = (p, key) -> {
        if (QuickButton.ENABLED.equals(key)) updateButton();
    };
    private QuickButton floating;
    private boolean active;
    private Dialog dialog;
    private boolean restarting;

    GuestQuickActions(MainActivity activity, PanelView panel) {
        this.panel = panel;
        this.activity = activity;
        ui = new Ui(activity);
        prefs = activity.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    void setActive(boolean active) {
        this.active = active;
        if (active) prefs.registerOnSharedPreferenceChangeListener(changed);
        else {
            prefs.unregisterOnSharedPreferenceChangeListener(changed);
            close();
        }
        updateButton();
    }

    private void updateButton() {
        boolean show = active && !restarting && dialog == null && prefs.getBoolean(QuickButton.ENABLED, false);
        if (show && floating == null) {
            floating = new QuickButton(activity, prefs, background(24, 0xbc586273, 0xcc19212d), this::show, panel::home);
            floating.attach(activity.findViewById(android.R.id.content));
        }
        if (floating != null) floating.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void close() {
        if (dialog != null) dialog.dismiss();
        dialog = null;
    }

    private int dp(int size) {
        return ui.dp(size);
    }

    private GradientDrawable background(int radius, int top, int bottom) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{top, bottom});
        g.setCornerRadius(dp(radius));
        g.setStroke(dp(1), 0x88ffffff);
        return g;
    }

    private LinearLayout.LayoutParams cell() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(76), dp(52));
        lp.setMargins(dp(4), dp(4), dp(4), dp(4));
        return lp;
    }

    private LinearLayout row(LinearLayout parent) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER);
        parent.addView(row);
        return row;
    }

    private ImageButton button(LinearLayout row, int icon, int label, Runnable action) {
        ImageButton b = new ImageButton(activity);
        b.setContentDescription(activity.getString(label));
        b.setTooltipText(activity.getString(label));
        b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x66ffffff),
                background(17, 0x558f99a8, 0x50293442), null));
        b.setOnClickListener(v -> { close(); action.run(); });
        row.addView(b, cell());
        return b;
    }

    private void unavailable() {
        Toast.makeText(activity, R.string.nav_unavailable, Toast.LENGTH_SHORT).show();
    }

    private void guest(char command) {
        if (!Installer.quickAction(activity, (byte)command)) unavailable();
    }

    private void mediaOutput() {
        try {
            if (android.media.MediaRouter2.getInstance(activity).showSystemOutputSwitcher()) return;
        } catch (SecurityException denied) {
            // The system may restrict the picker.
        }
        unavailable();
    }

    private String network() {
        ConnectivityManager cm = activity.getSystemService(ConnectivityManager.class);
        NetworkCapabilities n = cm.getNetworkCapabilities(cm.getActiveNetwork());
        if (n == null) return activity.getString(R.string.nav_offline);
        String transport = n.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi"
                : n.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? activity.getString(R.string.nav_mobile)
                : n.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? activity.getString(R.string.nav_ethernet) : activity.getString(R.string.nav_network);
        if (n.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transport += " · VPN";
        return transport + " · " + activity.getString(n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                ? R.string.nav_online : R.string.nav_limited);
    }

    void show() {
        if (restarting || (dialog != null && dialog.isShowing())) return;
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(12), dp(12), dp(12));
        TextView net = new TextView(activity);
        net.setGravity(Gravity.CENTER);
        net.setTextSize(13);
        net.setTextColor(ui.textPrimary);
        net.setPadding(0, dp(2), 0, dp(8));
        box.addView(net);
        Runnable refresh = new Runnable() {
            public void run() {
                net.setText("Android · " + network());
                net.postDelayed(this, 2000);
            }
        };
        refresh.run();
        dialog.setOnDismissListener(d -> {
            net.removeCallbacks(refresh);
            if (d == dialog) dialog = null;
            updateButton();
        });
        LinearLayout navigation = row(box);
        button(navigation, R.drawable.ic_tray_back, R.string.nav_back, () -> {
            if (panel.backStart(0, panel.getHeight() / 2f)) panel.backEnd(true);
        });
        button(navigation, R.drawable.ic_tray_switcher, R.string.nav_switcher, panel::appSwitcher);
        LinearLayout top = row(box);
        button(top, R.drawable.nav_assist, R.string.nav_enable_assist, () -> guest('E'));
        ImageButton control = button(top, R.drawable.nav_control, R.string.nav_control, () -> guest('C'));
        control.setContentDescription(activity.getString(R.string.nav_control_hint));
        control.setOnLongClickListener(v -> { close(); guest('N'); return true; });
        LinearLayout middle = row(box);
        button(middle, R.drawable.nav_wifi, R.string.nav_wifi, () -> guest('W'));
        button(middle, R.drawable.nav_location, R.string.nav_location, () -> guest('L'));
        if (Build.VERSION.SDK_INT >= 34)
            button(row(box), R.drawable.nav_output, R.string.nav_output, this::mediaOutput);
        LinearLayout bottom = row(box);
        button(bottom, R.drawable.nav_switch, R.string.nav_switch,
                () -> activity.startActivity(new Intent(activity, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        bottom.addView(new HoldPower(), cell());
        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.addView(box);
        dialog.setContentView(scroll);
        Window w = dialog.getWindow();
        w.setBackgroundDrawable(ui.sheet(dp(28)));
        if (Build.VERSION.SDK_INT >= 31) w.setBackgroundBlurRadius(dp(20));
        w.setLayout(dp(206), android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        dialog.show();
        updateButton();
    }

    private void restart() {
        if (restarting) return;
        restarting = true;
        close();
        Context app = activity.getApplicationContext();
        new Thread(() -> {
            Kernel.restartPhone(app);
            activity.runOnUiThread(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) activity.recreate();
            });
        }, "restart guest").start();
    }

    /** Release, leaving the tile, a second pointer or closing the dialog cancels the hold. */
    private final class HoldPower extends ImageButton {
        private static final long HOLD_MS = 1500;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private long since;
        private final Runnable fire = () -> {
            if (since == 0 || !isShown()) return;
            cancel();
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            restart();
        };

        HoldPower() {
            super(activity);
            setContentDescription(activity.getString(R.string.nav_restart));
            setScaleType(ScaleType.CENTER);
            setBackground(background(17, 0x666f4248, 0x60382026));
            setImageResource(R.drawable.nav_restart);
            setColorFilter(0xffff827c);
            // Keyboard and accessibility users confirm in a dialog instead of holding the screen.
            setOnClickListener(v -> Dialogs.danger(Dialogs.builder(activity)
                    .setMessage(R.string.nav_confirm_restart)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, (d, which) -> restart()).show()));
        }

        private void cancel() {
            since = 0;
            removeCallbacks(fire);
            invalidate();
        }

        @Override protected void onDetachedFromWindow() { cancel(); super.onDetachedFromWindow(); }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    since = SystemClock.uptimeMillis();
                    postDelayed(fire, HOLD_MS);
                    invalidate();
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (e.getX() < 0 || e.getY() < 0 || e.getX() >= getWidth() || e.getY() >= getHeight()) cancel();
                    break;
                default: cancel();
            }
            return true;
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float r = dp(19), x = getWidth() / 2f, y = getHeight() / 2f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            paint.setColor(0x75ffa9a4);
            c.drawCircle(x, y, r, paint);
            if (since != 0) {
                paint.setColor(0xffff766e);
                c.drawArc(x-r, y-r, x+r, y+r, -90, Math.min(360f,
                        (SystemClock.uptimeMillis()-since) * 360f / HOLD_MS), false, paint);
                postInvalidateOnAnimation();
            }
        }
    }
}
