// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Supplier;

/**
 * Minimal desktop input overlay for macOS (Device.MAC): a floating keyboard toggle that opens
 * Android's soft keyboard (IME) and a compact Mac key bar, translating IME text and physical
 * USB/Bluetooth KeyEvents into USB HID keyboard usage page (0x07) packets over PanelLink.
 */
final class MacControls extends FrameLayout {
    // USB HID Keyboard/Keypad usage codes (page 0x07).
    private static final int HID_ESCAPE = 0x29;
    private static final int HID_BACKSPACE = 0x2A;
    private static final int HID_TAB = 0x2B;
    private static final int HID_SPACE = 0x2C;
    private static final int HID_DELETE = 0x4C;
    private static final int HID_RIGHT = 0x4F;
    private static final int HID_LEFT = 0x50;
    private static final int HID_DOWN = 0x51;
    private static final int HID_UP = 0x52;
    private static final int HID_HOME = 0x4A;
    private static final int HID_PGUP = 0x4B;
    private static final int HID_END = 0x4D;
    private static final int HID_PGDN = 0x4E;
    private static final int HID_LCTRL = 0xE0;
    private static final int HID_LSHIFT = 0xE1;
    private static final int HID_LALT = 0xE2;
    private static final int HID_LGUI = MacKeyMap.HID_LGUI;
    private static final int HID_RALT = MacKeyMap.HID_RALT;
    private static final int HID_RGUI = MacKeyMap.HID_RGUI;
    static final String PREFS = "mac-controls", PREF_SWAP_ALT_CMD = "swap-alt-cmd";
    static final String PREF_KEYBOARD_BUTTON = "mac_keyboard_button";
    static final String PREF_TOP_HANDLE = "mac_top_handle";
    private static final long AUTO_CLOSE_MS = 180;

    private final Supplier<PanelLink> linkSupplier;
    private final SharedPreferences panelPrefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener panelPrefChanged =
            (prefs, key) -> {
                if (key == null || PanelView.MAC_TRACKPAD.equals(key)) {
                    trackpadMode = prefs.getBoolean(PanelView.MAC_TRACKPAD, false);
                    updateTrackpadChip();
                }
                if (key == null || PREF_KEYBOARD_BUTTON.equals(key)) {
                    showKeyboardButton = prefs.getBoolean(PREF_KEYBOARD_BUTTON, true);
                    updateOverlayVisibility();
                }
                if (key == null || PREF_TOP_HANDLE.equals(key)) {
                    showTopHandle = prefs.getBoolean(PREF_TOP_HANDLE, true);
                    updateOverlayVisibility();
                }
            };
    private final InputSink inputSink;
    private final View topHandle;
    private final View keyBar;
    private final TextView toggleBtn;
    private final TextView externalBtn;
    private ImageButton trackpadBtn;
    private TextView barKeyboardBtn, ctrlBtn, altBtn, cmdBtn, swapAltCmdBtn;
    private boolean ctrlLatched, altLatched, cmdLatched, swapAltCmd;
    private boolean trackpadMode, showKeyboardButton, showTopHandle, externalDisplayActive;
    private boolean barOpen, keyboardOpen;
    private int topInset;
    private final java.util.BitSet pressedKeys = new java.util.BitSet();
    private boolean hideOverlay, hardwareKeyboard;
    private Runnable onExternalToggle;
    private Runnable onBarChange;
    private final Runnable autoCloseBar = () -> {
        if (barOpen && !keyboardOpen) setBarOpen(false);
    };

    MacControls(Context context, Supplier<PanelLink> linkSupplier) {
        super(context);
        this.linkSupplier = linkSupplier;
        this.panelPrefs = context.getSharedPreferences("panel", Context.MODE_PRIVATE);
        this.trackpadMode = panelPrefs.getBoolean(PanelView.MAC_TRACKPAD, false);
        this.showKeyboardButton = panelPrefs.getBoolean(PREF_KEYBOARD_BUTTON, true);
        this.showTopHandle = panelPrefs.getBoolean(PREF_TOP_HANDLE, true);
        this.swapAltCmd = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(PREF_SWAP_ALT_CMD, false);
        this.hideOverlay = MacDesktop.effectiveHideOverlay(MacDesktopPrefs.load(context));

        inputSink = new InputSink(context);
        addView(inputSink, new LayoutParams(1, 1, Gravity.TOP | Gravity.START));

        // Minimal notch-style pull-down tab at top-center (empty center of macOS menu bar).
        FrameLayout handleZone = new FrameLayout(context);
        handleZone.setContentDescription(context.getString(R.string.mac_bar_handle_desc));
        handleZone.setTooltipText(context.getString(R.string.mac_bar_handle_desc));
        FrameLayout notch = new FrameLayout(context);
        GradientDrawable notchBg = new GradientDrawable();
        notchBg.setColor(0xFF000000);
        float r = dp(6);
        notchBg.setCornerRadii(new float[]{0, 0, 0, 0, r, r, r, r});
        notch.setBackground(notchBg);
        View grabber = new View(context);
        grabber.setBackground(pill(0x66FFFFFF, dp(2)));
        LayoutParams grabLp = new LayoutParams(dp(22), dp(2), Gravity.CENTER);
        notch.addView(grabber, grabLp);
        handleZone.addView(notch, new LayoutParams(dp(56), dp(8), Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        handleZone.setClickable(true);
        handleZone.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            setBarOpen(true);
        });
        handleZone.setOnTouchListener(new OnTouchListener() {
            private float downY;
            private boolean opened;
            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downY = ev.getRawY();
                        opened = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!opened && ev.getRawY() - downY >= dp(14)) {
                            opened = true;
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                            setBarOpen(true);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!opened) {
                            v.performClick();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        opened = false;
                        return true;
                    default:
                        return true;
                }
            }
        });
        topHandle = handleZone;
        addView(topHandle, new LayoutParams(dp(96), dp(22), Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        // The Mac control & key bar is visible at top-center when pulled down or typing.
        HorizontalScrollView barScroll = new HorizontalScrollView(context) {
            private float downX, downY;
            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = ev.getRawX();
                        downY = ev.getRawY();
                        break;
                    case MotionEvent.ACTION_MOVE:
                        float dx = Math.abs(ev.getRawX() - downX);
                        float dy = ev.getRawY() - downY;
                        if (dy <= -dp(20) && Math.abs(dy) > dx) {
                            closeBar();
                            return true;
                        }
                        break;
                    default:
                        break;
                }
                return super.onInterceptTouchEvent(ev);
            }
        };
        barScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(4), dp(6), dp(4));
        bar.setBackground(pill(0xEB0A0A0C, dp(16)));

        trackpadBtn = new ImageButton(context);
        trackpadBtn.setImageResource(R.drawable.ic_mac_trackpad);
        trackpadBtn.setScaleType(ImageView.ScaleType.CENTER);
        trackpadBtn.setPadding(dp(10), dp(6), dp(10), dp(6));
        LinearLayout.LayoutParams tpLp = new LinearLayout.LayoutParams(
                dp(36), LinearLayout.LayoutParams.MATCH_PARENT);
        tpLp.leftMargin = dp(3);
        tpLp.rightMargin = dp(3);
        trackpadBtn.setLayoutParams(tpLp);
        trackpadBtn.setOnClickListener(v -> toggleTrackpadMode());
        bar.addView(trackpadBtn);
        updateTrackpadChip();

        barKeyboardBtn = keyChip("⌨", v -> setKeyboardOpen(!keyboardOpen));
        bar.addView(barKeyboardBtn);

        bar.addView(keyChip("Esc", v -> tapHid(HID_ESCAPE, false)));
        bar.addView(keyChip("Tab", v -> tapHid(HID_TAB, false)));
        bar.addView(keyChip("Caps Lock", v -> tapHid(MacKeyMap.HID_CAPS_LOCK, false)));
        ctrlBtn = keyChip("⌃", v -> toggleModifier(HID_LCTRL));
        altBtn = keyChip("⌥", v -> toggleModifier(HID_LALT));
        cmdBtn = keyChip("⌘", v -> toggleModifier(HID_LGUI));
        bar.addView(ctrlBtn);
        bar.addView(altBtn);
        bar.addView(cmdBtn);
        bar.addView(keyChip("←", v -> tapHid(HID_LEFT, false)));
        bar.addView(keyChip("↑", v -> tapHid(HID_UP, false)));
        bar.addView(keyChip("↓", v -> tapHid(HID_DOWN, false)));
        bar.addView(keyChip("→", v -> tapHid(HID_RIGHT, false)));
        bar.addView(keyChip("⌘Space", v -> {
            sendHid(HID_LGUI, true);
            tapHid(HID_SPACE, false);
            sendHid(HID_LGUI, false);
        }));
        swapAltCmdBtn = keyChip("⌥↔⌘", v -> toggleSwapAltCmd());
        styleChip(swapAltCmdBtn, swapAltCmd);
        bar.addView(swapAltCmdBtn);
        bar.addView(keyChip("✕", v -> closeBar()));
        barScroll.addView(bar);

        LayoutParams barLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        barLp.topMargin = dp(8);
        keyBar = barScroll;
        keyBar.setVisibility(GONE);
        addView(keyBar, barLp);

        // Unobtrusive floating keyboard button at bottom-right corner (optional in Settings).
        toggleBtn = new TextView(context);
        toggleBtn.setText("⌨");
        toggleBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        toggleBtn.setTextColor(0xFFF5F5F7);
        toggleBtn.setGravity(Gravity.CENTER);
        toggleBtn.setBackground(pill(0x991C1C1E, dp(20)));
        toggleBtn.setOnClickListener(v -> setKeyboardOpen(!keyboardOpen));
        LayoutParams btnLp = new LayoutParams(dp(44), dp(40), Gravity.BOTTOM | Gravity.END);
        btnLp.rightMargin = dp(14);
        btnLp.bottomMargin = dp(14);
        addView(toggleBtn, btnLp);
        updateOverlayVisibility();

        externalBtn = new TextView(context);
        externalBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        externalBtn.setSingleLine(true);
        externalBtn.setEllipsize(TextUtils.TruncateAt.END);
        externalBtn.setMaxWidth(dp(240));
        externalBtn.setPadding(dp(12), dp(8), dp(12), dp(8));
        externalBtn.setVisibility(GONE);
        externalBtn.setOnClickListener(v -> {
            if (onExternalToggle != null) onExternalToggle.run();
        });
        LayoutParams extLp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        extLp.leftMargin = dp(14);
        extLp.bottomMargin = dp(14);
        addView(externalBtn, extLp);
    }

    void setOnExternalToggle(Runnable r) {
        onExternalToggle = r;
    }

    void setExternalDisplay(boolean available, boolean active, String label) {
        externalDisplayActive = available && active;
        updateTrackpadChip();
        if (!available) {
            externalBtn.setVisibility(GONE);
            return;
        }
        externalBtn.setVisibility(VISIBLE);
        if (active) {
            externalBtn.setText(label != null && !label.isEmpty() ? label : "External");
            externalBtn.setTextColor(0xFFF5F5F7);
            externalBtn.setBackground(pill(0x991C1C1E, dp(18)));
        } else {
            externalBtn.setText("Use external");
            externalBtn.setTextColor(0xFFAEAEB2);
            externalBtn.setBackground(pill(0x992C2C2E, dp(18)));
        }
    }

    boolean isBarOpen() {
        return barOpen || keyboardOpen;
    }

    boolean isKeyboardOpen() {
        return keyboardOpen;
    }

    void setOnBarChange(Runnable listener) {
        onBarChange = listener;
    }

    void setBarOpen(boolean open) {
        removeCallbacks(autoCloseBar);
        if (!open) {
            closeBar();
            return;
        }
        boolean wasOpen = isBarOpen();
        barOpen = true;
        keyBar.setVisibility(VISIBLE);
        updateOverlayVisibility();
        if (!wasOpen && onBarChange != null) onBarChange.run();
    }

    void closeBar() {
        removeCallbacks(autoCloseBar);
        if (keyboardOpen) {
            setKeyboardOpen(false);
            return;
        }
        boolean wasOpen = isBarOpen();
        barOpen = false;
        keyBar.setVisibility(GONE);
        releaseLatchedModifiers();
        updateOverlayVisibility();
        if (wasOpen && onBarChange != null) onBarChange.run();
    }

    void setKeyboardOpen(boolean open) {
        removeCallbacks(autoCloseBar);
        keyboardOpen = open;
        barOpen = open;
        keyBar.setVisibility(open ? VISIBLE : GONE);
        styleChip(barKeyboardBtn, open);
        updateOverlayVisibility();
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        if (open) {
            inputSink.requestFocus();
            if (imm != null) imm.showSoftInput(inputSink, InputMethodManager.SHOW_IMPLICIT);
        } else {
            releaseLatchedModifiers();
            if (imm != null) imm.hideSoftInputFromWindow(inputSink.getWindowToken(), 0);
            inputSink.clearFocus();
        }
        if (onBarChange != null) onBarChange.run();
    }

    /** Android may deliver the matching key-up to a different window after focus moves. */
    void releaseAllKeys() {
        for (int key = pressedKeys.nextSetBit(0); key >= 0; key = pressedKeys.nextSetBit(key + 1))
            sendHid(key, false);
        pressedKeys.clear();
        releaseLatchedModifiers();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        panelPrefs.registerOnSharedPreferenceChangeListener(panelPrefChanged);
        trackpadMode = panelPrefs.getBoolean(PanelView.MAC_TRACKPAD, false);
        showKeyboardButton = panelPrefs.getBoolean(PREF_KEYBOARD_BUTTON, true);
        showTopHandle = panelPrefs.getBoolean(PREF_TOP_HANDLE, true);
        updateTrackpadChip();
        updateOverlayVisibility();
        requestApplyInsets();
    }

    @Override
    public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (visible) requestApplyInsets();
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        int top;
        if (Build.VERSION.SDK_INT >= 30) {
            top = insets.getInsets(WindowInsets.Type.statusBars()).top;
        } else {
            @SuppressWarnings("deprecation")
            int sysTop = insets.getSystemWindowInsetTop();
            top = sysTop;
        }
        if (Build.VERSION.SDK_INT >= 28) {
            DisplayCutout cut = insets.getDisplayCutout();
            if (cut != null) top = Math.max(top, cut.getSafeInsetTop());
        }
        if (top != topInset) {
            topInset = top;
            LayoutParams handleLp = (LayoutParams) topHandle.getLayoutParams();
            if (handleLp != null) {
                handleLp.topMargin = topInset;
                topHandle.setLayoutParams(handleLp);
            }
            LayoutParams barLp = (LayoutParams) keyBar.getLayoutParams();
            if (barLp != null) {
                barLp.topMargin = topInset + dp(8);
                keyBar.setLayoutParams(barLp);
            }
        }
        return super.onApplyWindowInsets(insets);
    }

    @Override
    protected void onDetachedFromWindow() {
        panelPrefs.unregisterOnSharedPreferenceChangeListener(panelPrefChanged);
        removeCallbacks(autoCloseBar);
        super.onDetachedFromWindow();
    }

    void reloadPrefs() {
        swapAltCmd = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(PREF_SWAP_ALT_CMD, false);
        trackpadMode = panelPrefs.getBoolean(PanelView.MAC_TRACKPAD, false);
        showKeyboardButton = panelPrefs.getBoolean(PREF_KEYBOARD_BUTTON, true);
        showTopHandle = panelPrefs.getBoolean(PREF_TOP_HANDLE, true);
        hideOverlay = MacDesktop.effectiveHideOverlay(MacDesktopPrefs.load(getContext()));
        styleChip(swapAltCmdBtn, swapAltCmd);
        updateTrackpadChip();
        updateOverlayVisibility();
    }

    void updateHardwareKeyboard(Configuration cfg) {
        hardwareKeyboard = cfg != null
                && cfg.keyboard == Configuration.KEYBOARD_QWERTY
                && cfg.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO;
        updateOverlayVisibility();
    }

    private void updateOverlayVisibility() {
        boolean desktopHidden = hideOverlay && hardwareKeyboard;
        boolean open = barOpen || keyboardOpen;
        topHandle.setVisibility(open || desktopHidden || !showTopHandle ? GONE : VISIBLE);
        toggleBtn.setVisibility(open || desktopHidden || !showKeyboardButton ? GONE : VISIBLE);
    }

    private void toggleTrackpadMode() {
        trackpadMode = !trackpadMode;
        panelPrefs.edit().putBoolean(PanelView.MAC_TRACKPAD, trackpadMode).apply();
        trackpadBtn.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        updateTrackpadChip();
        if (barOpen && !keyboardOpen) {
            removeCallbacks(autoCloseBar);
            postDelayed(autoCloseBar, AUTO_CLOSE_MS);
        }
    }

    private void updateTrackpadChip() {
        if (externalDisplayActive) {
            trackpadBtn.setVisibility(GONE);
            return;
        }
        trackpadBtn.setVisibility(VISIBLE);
        trackpadBtn.setColorFilter(trackpadMode ? Color.BLACK : 0xFFF5F5F7);
        trackpadBtn.setBackground(pill(trackpadMode ? 0xFF3DDC84 : 0xFF232326, dp(10)));
        String desc = getContext().getString(
                trackpadMode ? R.string.settings_mac_trackpad : R.string.settings_mac_touchscreen);
        trackpadBtn.setContentDescription(desc);
        trackpadBtn.setTooltipText(desc);
    }

    /** Handles physical USB/Bluetooth keyboard KeyEvents. Returns true if consumed. */
    boolean handleKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_HOME) {
            return false;
        }
        int action = e.getAction();
        if (action == KeyEvent.ACTION_MULTIPLE) {
            String chars = e.getCharacters();
            if (chars != null) {
                typeText(chars);
                return true;
            }
            return false;
        }
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false;
        boolean down = action == KeyEvent.ACTION_DOWN;
        int usage = MacKeyMap.androidKeyCodeToHid(code);
        if (usage == 0) usage = MacKeyMap.scanCodeToHid(e.getScanCode());
        if (usage != 0) {
            if (swapAltCmd) usage = MacKeyMap.swapAltCmdUsage(usage);
            boolean mod = MacKeyMap.isModifier(usage);
            if (down && e.getRepeatCount() > 0 && mod) return true;
            pressedKeys.set(usage, down);
            sendHid(usage, down);
            if (!down && !mod) releaseLatchedModifiers();
            return true;
        }
        if (down) {
            int ch = e.getUnicodeChar();
            if (ch >= 0x20 && ch <= 0x7E) {
                typeChar((char) ch);
                return true;
            }
        }
        return false;
    }

    private void toggleModifier(int usage) {
        if (usage == HID_LCTRL) {
            ctrlLatched = !ctrlLatched;
            sendHid(HID_LCTRL, ctrlLatched);
            styleChip(ctrlBtn, ctrlLatched);
        } else if (usage == HID_LALT) {
            altLatched = !altLatched;
            sendHid(HID_LALT, altLatched);
            styleChip(altBtn, altLatched);
        } else if (usage == HID_LGUI) {
            cmdLatched = !cmdLatched;
            sendHid(HID_LGUI, cmdLatched);
            styleChip(cmdBtn, cmdLatched);
        }
    }

    private void toggleSwapAltCmd() {
        releaseLatchedModifiers();
        for (int key : new int[]{HID_LALT, HID_LGUI, HID_RALT, HID_RGUI}) {
            pressedKeys.clear(key);
            sendHid(key, false);
        }
        swapAltCmd = !swapAltCmd;
        getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(PREF_SWAP_ALT_CMD, swapAltCmd).apply();
        styleChip(swapAltCmdBtn, swapAltCmd);
    }

    private void releaseLatchedModifiers() {
        if (ctrlLatched) { ctrlLatched = false; sendHid(HID_LCTRL, false); styleChip(ctrlBtn, false); }
        if (altLatched) { altLatched = false; sendHid(HID_LALT, false); styleChip(altBtn, false); }
        if (cmdLatched) { cmdLatched = false; sendHid(HID_LGUI, false); styleChip(cmdBtn, false); }
    }

    private void sendHid(int usage, boolean down) {
        PanelLink link = linkSupplier.get();
        if (link != null && usage != 0) link.hidKey(PanelLink.PAGE_KEYBOARD, usage, down);
    }

    private void tapHid(int usage, boolean shift) {
        if (shift) sendHid(HID_LSHIFT, true);
        sendHid(usage, true);
        sendHid(usage, false);
        if (shift) sendHid(HID_LSHIFT, false);
        if (!MacKeyMap.isModifier(usage)) releaseLatchedModifiers();
    }

    private void typeText(CharSequence text) {
        for (int i = 0; i < text.length(); i++) typeChar(text.charAt(i));
    }

    private void typeChar(char c) {
        int key = MacKeyMap.charKey(c);
        if (key != 0) tapHid(MacKeyMap.charUsage(key), MacKeyMap.charShifted(key));
    }

    private TextView keyChip(String label, OnClickListener click) {
        TextView tv = new TextView(getContext());
        tv.setText(label);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(6), dp(10), dp(6));
        styleChip(tv, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(3);
        lp.rightMargin = dp(3);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(click);
        return tv;
    }

    private void styleChip(TextView tv, boolean active) {
        tv.setTextColor(active ? Color.BLACK : 0xFFF5F5F7);
        tv.setBackground(pill(active ? 0xFF3DDC84 : 0xFF232326, dp(10)));
    }

    private GradientDrawable pill(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    /** Hidden focusable view receiving Android IME text commits and forwarding them to macOS. */
    private final class InputSink extends View {
        InputSink(Context context) {
            super(context);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        @Override
        public boolean onCheckIsTextEditor() {
            return true;
        }

        @Override
        public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
            outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    | EditorInfo.IME_ACTION_NONE;
            return new BaseInputConnection(this, false) {
                @Override
                public boolean commitText(CharSequence text, int newCursorPosition) {
                    if (text != null && text.length() > 0) typeText(text);
                    return true;
                }

                @Override
                public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                    for (int i = 0; i < beforeLength; i++) tapHid(HID_BACKSPACE, false);
                    for (int i = 0; i < afterLength; i++) tapHid(HID_DELETE, false);
                    return true;
                }

                @Override
                public boolean sendKeyEvent(KeyEvent event) {
                    return handleKeyEvent(event) || super.sendKeyEvent(event);
                }
            };
        }
    }
}
