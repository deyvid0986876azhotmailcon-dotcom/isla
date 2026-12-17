// SPDX-License-Identifier: GPL-3.0-or-later
package local.isla.panel;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.widget.Toast;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.function.Consumer;

/** User-initiated text transfers only. Never reads a URI, listens or runs in the background. */
final class GuestClipboard {
    // 只在主线程处理用户主动发起的请求。外部 Intent 不能发起读取。
    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static boolean busy;
    private static long expiresAt;
    private static Consumer<MainActivity> pending;
    private static final Runnable expire = () -> {
        pending = null;
        busy = false;
    };
    // One direction/status byte and an eight-byte request identifier.
    private static final int HEADER = 9, LIMIT = 4096;
    private static final byte WAKE_OPEN = 'C', WAKE_RESTORE = 'c';

    static void menu(Activity a) {
        String[] items = {a.getString(R.string.clip_send), a.getString(R.string.clip_get),
                a.getString(R.string.share_install)};
        Dialogs.builder(a).setTitle(R.string.clip_title)
                .setItems(items, (dialog, i) -> {
                    if (i == 2) Installer.manageHelper(a, Device.PHONE);
                    else copy(a, i == 0);
                }).show();
    }

    private static void whenFocused(Consumer<MainActivity> action) {
        expiresAt = SystemClock.elapsedRealtime() + 15000;
        pending = action;
        ui.postDelayed(expire, 15000);
    }

    static void onPanelFocus(MainActivity panel) {
        if (pending == null || panel.isFinishing() || panel.isDestroyed()) return;
        Consumer<MainActivity> action = pending;
        pending = null;
        ui.removeCallbacks(expire);
        // Handler delays exclude deep sleep, so recheck before touching the clipboard.
        if (SystemClock.elapsedRealtime() >= expiresAt) {
            busy = false;
            return;
        }
        action.accept(panel);
    }

    static void copy(Activity a, boolean toGuest) {
        if (busy) return;
        busy = true;
        if (toGuest) {
            transfer(a, true);
            return;
        }
        // 设置快捷方式使用独立任务。先展示客体，让用户确认 iOS 粘贴提示。
        whenFocused(panel -> transfer(panel, false));
        if (a instanceof MainActivity) {
            if (a.hasWindowFocus()) onPanelFocus((MainActivity) a);
        } else {
            a.startActivity(new Intent(a, MainActivity.class).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP |
                    Intent.FLAG_ACTIVITY_SINGLE_TOP));
        }
    }

    private static void transfer(Activity a, boolean toGuest) {
        ClipboardManager manager = a.getSystemService(ClipboardManager.class);
        CharSequence content = null;
        if (toGuest) {
            ClipData clip = manager.getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0) content = clip.getItemAt(0).getText();
            if (content == null || content.length() == 0) {
                busy = false;
                Toast.makeText(a, R.string.clip_failed, Toast.LENGTH_SHORT).show();
                return;
            }
        }
        String text = content == null ? "" : content.toString();
        new Thread(() -> {
            byte[] reply = new byte[LIMIT];
            int result;
            try { result = launch(a, text, reply); }
            catch (IOException | ErrnoException ex) { result = 0; }
            final int count = result;
            ui.post(() -> {
                if (!toGuest && count > HEADER) {
                    whenFocused(panel -> {
                        panel.getSystemService(ClipboardManager.class).setPrimaryClip(
                                ClipData.newPlainText("iOS", new String(reply, HEADER,
                                        count - HEADER, StandardCharsets.UTF_8)));
                        busy = false;
                        Toast.makeText(panel, R.string.clip_ok, Toast.LENGTH_SHORT).show();
                    });
                    if (a.hasWindowFocus()) onPanelFocus((MainActivity) a);
                    return;
                }
                busy = false;
                if (a.isDestroyed() || a.isFinishing() || !a.hasWindowFocus()) return;
                Toast.makeText(a, count < 0 ? R.string.clip_long : count == 0 ? R.string.clip_failed :
                        R.string.clip_ok, Toast.LENGTH_SHORT).show();
            });
        }, "Clipboard transfer").start();
    }

    private static int launch(Activity a, String text, byte[] reply) throws IOException, ErrnoException {
        if (text.getBytes(StandardCharsets.UTF_8).length > LIMIT - HEADER) return -1;
        File home = Device.PHONE.home(a);
        File inbox = new InstallJobs(home).inbox;
        File selected = new File(inbox, ".clipboard-client");
        java.nio.file.Files.deleteIfExists(selected.toPath());
        wake(inbox, WAKE_OPEN);
        try {
            File apps = new File(home, "root/private/var/mobile/Containers/Data/Application").getCanonicalFile();
            long end = SystemClock.elapsedRealtime() + 12000;
            while (SystemClock.elapsedRealtime() < end) {
                SystemClock.sleep(240);
                if (a.isDestroyed() || a.isFinishing()) return 0;
                File dir = InstallJobs.clipboardCache(apps, selected);
                if (dir == null || !new File(dir, "idroid-clip-in").exists()) continue;
                try {
                    int n = exchange(dir, text, reply);
                    if (n != -2) return n;
                } catch (ErrnoException e) {
                    if (e.errno != OsConstants.ENXIO && e.errno != OsConstants.ENOENT) throw e;
                }
            }
            return 0;
        } finally {
            // Return iOS to whichever app or Home Screen was active before the clipboard
            // helper came forward, instead of leaving iDroid Assistant's installer view open.
            try { wake(inbox, WAKE_RESTORE); }
            catch (IOException | ErrnoException ignored) { }
        }
    }

    private static void wake(File inbox, byte command) throws ErrnoException, IOException {
        FileDescriptor fd = pipe(inbox, ".wake", OsConstants.O_WRONLY);
        try { Os.write(fd, new byte[]{command}, 0, 1); }
        finally { Os.close(fd); }
    }

    private static FileDescriptor pipe(File dir, String name, int mode) throws ErrnoException, IOException {
        FileDescriptor fd = Os.open(new File(dir, name).getPath(),
                mode | OsConstants.O_NONBLOCK | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
        if (OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) return fd;
        Os.close(fd);
        throw new IOException();
    }

    private static int exchange(File dir, String text, byte[] reply) throws IOException, ErrnoException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > LIMIT - HEADER) return -1;
        long token = new SecureRandom().nextLong();
        byte[] packet = ByteBuffer.allocate(HEADER + bytes.length)
                .put((byte)(bytes.length == 0 ? 'R' : 'W')).putLong(token).put(bytes).array();
        FileDescriptor input = pipe(dir, "idroid-clip-out", OsConstants.O_RDONLY);
        try {
            FileDescriptor output = pipe(dir, "idroid-clip-in", OsConstants.O_WRONLY);
            try {
                if (Os.write(output, packet, 0, packet.length) != packet.length) return 0;
            } finally { Os.close(output); }
            long deadline = SystemClock.elapsedRealtime() + 15000;
            while (SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(40);
                try {
                    int n = Os.read(input, reply, 0, reply.length);
                    if (n >= HEADER && ByteBuffer.wrap(reply).getLong(1) == token)
                        return reply[0] == 1 ? n : reply[0] == 2 ? -1 : reply[0] == 3 ? -2 : 0;
                } catch (ErrnoException e) { if (e.errno != OsConstants.EAGAIN) throw e; }
            }
            return 0;
        } finally { Os.close(input); }
    }
}
