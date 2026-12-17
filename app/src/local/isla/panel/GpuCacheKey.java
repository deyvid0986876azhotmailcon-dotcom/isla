// SPDX-License-Identifier: GPL-3.0-or-later
package local.isla.panel;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/** Content identity across APK replacements. Ordinary boots use the cheap install stamp. */
final class GpuCacheKey {
    private static final java.util.List<String> NOT_GPU = Arrays.asList(
            "libikernel.so", "libfwprep.so", "libidroidpanel.so", "libidroidrelay.so");

    private GpuCacheKey() {}

    static String content(File host, File bundle, String system) throws IOException {
        // Include optional drivers, their helpers and the compiler, even if their names
        // change. The APK extracts its native libraries into this private directory.
        // Isla: but not the app's own pieces that draw nothing. With them in, an update of the
        // kernel alone threw away every pipeline this phone had made, and the next boot stuttered.
        File[] libs = host.getParentFile().listFiles((dir, name) -> name.endsWith(".so") && !NOT_GPU.contains(name));
        if (libs == null || !host.isFile()) throw new IOException("Cannot enumerate GPU libraries");
        Arrays.sort(libs);
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        byte[] buffer = new byte[65536];
        hash.update(system.getBytes(StandardCharsets.UTF_8));
        hash.update((byte) 0);
        for (File lib : libs) add(hash, lib, buffer);
        add(hash, bundle, buffer);
        return java.util.Base64.getEncoder().encodeToString(hash.digest());
    }

    private static void add(MessageDigest hash, File file, byte[] buffer) throws IOException {
        long length = file.length();
        if (length == 0) throw new IOException("Empty GPU input: " + file);
        hash.update((file.getName() + "\0" + length + "\0").getBytes(StandardCharsets.UTF_8));
        try (FileInputStream in = new FileInputStream(file)) {
            for (int n; (n = in.read(buffer)) != -1; ) {
                hash.update(buffer, 0, n);
                length -= n;
            }
        }
        if (length != 0) throw new IOException("GPU input changed: " + file);
    }
}
