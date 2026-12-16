// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;

/** PosterBoard on 24B156 reuses even an entirely transparent snapshot across boots. */
final class PosterCache {
    private PosterCache() {}

    private static final String[] GENERATED = {"descriptors", "staticdescriptors", "configurations"};
    private static final byte[] TEXTURE = {'A', 'A', 'P', 'L', '\r', '\n', 0x1a, '\n'};
    private static final int BLOCKS = 16384; // where a texture's ASTC blocks start
    // A block of one colour, transparent black (ASTC's void extent).
    private static final byte[] CLEAR = {(byte) 0xfc, (byte) 0xfd, -1, -1, -1, -1, -1, -1, 0, 0, 0, 0, 0, 0, 0, 0};

    private interface Check {
        boolean of(File image) throws IOException;
    }

    // Run before launchd. Only visit the two built-in providers' generated scratch
    // caches, never their settings, user images, or links out of the guest root.
    static void refresh(File root) throws IOException {
        for (String provider : new String[]{"com.apple.MercuryPoster", "com.apple.WallpaperKit.CollectionsPoster"})
            setAside(new File(extensions(root), provider), "SnapshotCache.before-png", true, PosterCache::isTexture);
    }

    // With a GPU for everything: v0.8 took each snapshot in the P3 gamut, which came out
    // empty. Set aside the caches of every provider that hold such a picture, once each:
    // PosterBoard takes new ones as it needs them.
    static void refreshEmpty(File root) throws IOException {
        for (File provider : children(extensions(root)))
            setAside(provider, "SnapshotCache.empty", false, PosterCache::isEmpty);
    }

    private static File extensions(File root) throws IOException {
        return new File(root.getCanonicalFile(), "private/var/mobile/Library/Application Support/"
                + "PRBPosterExtensionDataStore/61/Extensions");
    }

    // As `as` and, where `again`, -2, -3 and so on: an older build can regenerate ATX after an
    // upgrade. Preserve any earlier backup.
    private static void setAside(File provider, String as, boolean again, Check check) throws IOException {
        for (String kind : GENERATED) {
            for (File item : children(new File(provider, kind))) {
                for (File version : children(new File(item, "versions"))) {
                    File scratch = new File(version, "scratch");
                    File cache = new File(scratch, "SnapshotCache.cachedb");
                    Path saved = new File(scratch, as).toPath();
                    if (!again && Files.exists(saved, LinkOption.NOFOLLOW_LINKS) || !has(cache, check)) continue;
                    for (int n = 2; Files.exists(saved, LinkOption.NOFOLLOW_LINKS); n++)
                        saved = new File(scratch, as + "-" + n).toPath();
                    Files.move(cache.toPath(), saved);
                }
            }
        }
    }

    private static File[] children(File dir) throws IOException {
        File[] files = dir.equals(dir.getCanonicalFile()) ? dir.listFiles() : null;
        return files != null ? files : new File[0];
    }

    private static boolean has(File cache, Check check) throws IOException {
        // The resource name stays Composite.atx even when the encoder wrote PNG.
        for (File bundle : children(new File(cache, "PosterSnapshotCache.bundle/SnapshotBundles"))) {
            File image = new File(bundle, "Snapshot.pks/Resources/Composite.atx");
            if (!image.equals(image.getCanonicalFile()) || !image.isFile()) continue;
            if (check.of(image)) return true;
        }
        return false;
    }

    private static boolean isTexture(File image) throws IOException {
        try (InputStream in = Files.newInputStream(image.toPath())) {
            return in.read() == 'A' && in.read() == 'A' && in.read() == 'P' && in.read() == 'L';
        }
    }

    // Whether every block of the texture is transparent black. One that shows something ends
    // the look at its first other block; zeros are the padding after the last row.
    private static boolean isEmpty(File image) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(image.toPath())))) {
            long blocks = (image.length() - BLOCKS) / CLEAR.length;
            if (blocks <= 0) return false;
            byte[] head = new byte[BLOCKS];
            in.readFully(head);
            if (!Arrays.equals(Arrays.copyOf(head, TEXTURE.length), TEXTURE)) return false;
            byte[] block = new byte[CLEAR.length];
            byte[] zeros = new byte[CLEAR.length];
            for (long i = 0; i < blocks; i++) {
                in.readFully(block);
                if (!Arrays.equals(block, CLEAR) && (i == 0 || !Arrays.equals(block, zeros))) return false;
            }
            return true;
        }
    }
}
