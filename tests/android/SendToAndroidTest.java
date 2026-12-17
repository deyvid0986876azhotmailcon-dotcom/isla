// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.system.ErrnoException;
import android.system.Os;
import android.system.StructStat;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

/**
 * Verifies IosFiles.localStorage caching/invalidation/symlink confinement and
 * SendToAndroid.copyDownloads zero-write idle behavior.
 * Run with app_process and the panel classes.
 */
public final class SendToAndroidTest {
    private static final String LOCAL_STORAGE = "group.com.apple.FileProvider.LocalStorage";
    private static final String OTHER_SAME_LEN_STORAGE = "group.com.apple.FileProvider.OtherStorage";
    private static final String METADATA = ".com.apple.mobile_container_manager.metadata.plist";

    private static final class RecordingPrefs implements SharedPreferences {
        private final Map<String, Object> values = new HashMap<>();
        int editCount;
        int applyCount;

        @Override public Map<String, ?> getAll() { return new HashMap<>(values); }
        @Override public String getString(String key, String def) {
            Object v = values.get(key);
            return v instanceof String ? (String) v : def;
        }
        @SuppressWarnings("unchecked")
        @Override public Set<String> getStringSet(String key, Set<String> def) {
            Object v = values.get(key);
            return v instanceof Set ? Collections.unmodifiableSet(new HashSet<>((Set<String>) v)) : def;
        }
        @Override public int getInt(String key, int def) {
            Object v = values.get(key);
            return v instanceof Integer ? (Integer) v : def;
        }
        @Override public long getLong(String key, long def) {
            Object v = values.get(key);
            return v instanceof Long ? (Long) v : def;
        }
        @Override public float getFloat(String key, float def) {
            Object v = values.get(key);
            return v instanceof Float ? (Float) v : def;
        }
        @Override public boolean getBoolean(String key, boolean def) {
            Object v = values.get(key);
            return v instanceof Boolean ? (Boolean) v : def;
        }
        @Override public boolean contains(String key) { return values.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }

        @Override
        public Editor edit() {
            editCount++;
            return new Editor() {
                private final Map<String, Object> staged = new HashMap<>();
                private final Set<String> removed = new HashSet<>();
                private boolean cleared;

                @Override public Editor putString(String k, String v) { staged.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) {
                    staged.put(k, v == null ? null : new HashSet<>(v));
                    return this;
                }
                @Override public Editor putInt(String k, int v) { staged.put(k, v); return this; }
                @Override public Editor putLong(String k, long v) { staged.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { staged.put(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { staged.put(k, v); return this; }
                @Override public Editor remove(String k) { removed.add(k); staged.remove(k); return this; }
                @Override public Editor clear() { cleared = true; staged.clear(); removed.clear(); return this; }

                @Override
                public boolean commit() {
                    apply();
                    return true;
                }

                @Override
                public void apply() {
                    applyCount++;
                    if (cleared) values.clear();
                    for (String k : removed) values.remove(k);
                    for (Map.Entry<String, Object> e : staged.entrySet()) {
                        if (e.getValue() == null) values.remove(e.getKey());
                        else values.put(e.getKey(), e.getValue());
                    }
                }
            };
        }
    }

    private static Context testContext(File filesDir, SharedPreferences prefs) {
        return new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }
            @Override public File getFilesDir() { return filesDir; }
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                if (!"send-to-android".equals(name)) throw new AssertionError("unexpected prefs: " + name);
                return prefs;
            }
            @Override public Object getSystemService(String name) { return null; }
            @Override public String getSystemServiceName(Class<?> serviceClass) { return null; }
        };
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static Path makeGroup(Path mobileDir, String uuid, String groupId) throws IOException {
        Path group = mobileDir.resolve("Containers/Shared/AppGroup").resolve(uuid);
        Path storage = group.resolve("File Provider Storage");
        Files.createDirectories(storage);
        if (groupId != null) {
            Files.write(group.resolve(METADATA), ("bplist00" + groupId).getBytes(StandardCharsets.ISO_8859_1));
        }
        return storage;
    }

    private static void writeFile(File f, String content, long mtime) throws IOException {
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
        check(f.setLastModified(mtime), "setLastModified failed for " + f);
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static boolean trySymlink(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (IOException | UnsupportedOperationException e) {
            return false;
        }
    }

    private static StructStat statOrNull(Path p) {
        try {
            return Os.stat(p.toString());
        } catch (ErrnoException e) {
            return null;
        }
    }

    private static boolean mtimeMatches(StructStat a, StructStat b) {
        if (Build.VERSION.SDK_INT >= 27 && a.st_mtim != null && b.st_mtim != null) {
            return a.st_mtim.tv_sec == b.st_mtim.tv_sec && a.st_mtim.tv_nsec == b.st_mtim.tv_nsec;
        }
        return a.st_mtime == b.st_mtime;
    }

    private static boolean ctimeChanged(StructStat a, StructStat b) {
        if (Build.VERSION.SDK_INT >= 27 && a.st_ctim != null && b.st_ctim != null) {
            return a.st_ctim.tv_sec != b.st_ctim.tv_sec || a.st_ctim.tv_nsec != b.st_ctim.tv_nsec;
        }
        return a.st_ctime != b.st_ctime;
    }

    // Wait until the filesystem's ctime clock ticks past target's ctime so an in-place
    // overwrite does not land in the same coarse timer jiffy or whole-second bucket.
    private static void waitForCtimeTick(Path dir, Path target) throws IOException, InterruptedException {
        StructStat before = statOrNull(target);
        if (before == null) return;
        Path probe = dir.resolve(".ctime-probe");
        long deadline = System.nanoTime() + 1_500_000_000L;
        try {
            while (System.nanoTime() < deadline) {
                Files.write(probe, new byte[] {1});
                StructStat now = statOrNull(probe);
                if (now != null && ctimeChanged(before, now)) return;
                Thread.sleep(5);
            }
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    private static void testLocalStorageMetadataReplacement(Path tmp, RecordingPrefs prefs) throws Exception {
        check(LOCAL_STORAGE.length() == OTHER_SAME_LEN_STORAGE.length(),
                "replacement group identifier must match byte length");
        Path replaceHome = tmp.resolve("homeReplace");
        Files.createDirectories(replaceHome);
        Context replaceCtx = testContext(replaceHome.toFile(), prefs);
        Path replaceMobile = replaceHome.resolve("root/private/var/mobile");
        byte[] otherPlist = ("bplist00" + OTHER_SAME_LEN_STORAGE).getBytes(StandardCharsets.ISO_8859_1);
        // Align to a whole second in the past so setLastModified restores exact st_mtim.
        long fixedMtime = ((System.currentTimeMillis() / 1000L) - 60L) * 1000L;

        // Atomic replacement with a different same-length group identifier and preserved mtime.
        Path storageA = makeGroup(replaceMobile, "REPL-A", LOCAL_STORAGE);
        Path metaA = storageA.getParent().resolve(METADATA);
        check(metaA.toFile().setLastModified(fixedMtime), "set initial mtime on REPL-A");
        StructStat metaABefore = Os.stat(metaA.toString());

        int scans = IosFiles.localStorageScans.get();
        check(storageA.toFile().equals(IosFiles.localStorage(replaceCtx, Device.PHONE)), "should find REPL-A");
        check(IosFiles.localStorageScans.get() == scans + 1, "REPL-A discovery should scan once");
        check(storageA.toFile().equals(IosFiles.localStorage(replaceCtx, Device.PHONE)), "REPL-A cache hit");
        check(IosFiles.localStorageScans.get() == scans + 1, "REPL-A cache hit must not rescan");

        Path storageB = makeGroup(replaceMobile, "REPL-B", LOCAL_STORAGE);
        Path metaB = storageB.getParent().resolve(METADATA);
        check(metaB.toFile().setLastModified(fixedMtime), "set initial mtime on REPL-B");

        Path tmpMeta = storageA.getParent().resolve(METADATA + ".tmp");
        Files.write(tmpMeta, otherPlist);
        check(tmpMeta.toFile().setLastModified(fixedMtime), "preserve mtime on replacement plist");
        Files.move(tmpMeta, metaA, StandardCopyOption.REPLACE_EXISTING);

        StructStat metaAAfter = Os.stat(metaA.toString());
        check(metaAAfter.st_size == metaABefore.st_size, "atomic replacement must keep byte length");
        check(mtimeMatches(metaABefore, metaAAfter) && metaA.toFile().lastModified() == fixedMtime,
                "atomic replacement must preserve mtime");
        check(metaAAfter.st_dev != metaABefore.st_dev || metaAAfter.st_ino != metaABefore.st_ino,
                "atomic replacement must change metadata file identity");

        check(storageB.toFile().equals(IosFiles.localStorage(replaceCtx, Device.PHONE)),
                "atomic same-length preserved-mtime replacement must invalidate cache and switch to REPL-B");
        check(IosFiles.localStorageScans.get() == scans + 2, "atomic replacement must rescan once");
        check(storageB.toFile().equals(IosFiles.localStorage(replaceCtx, Device.PHONE)), "REPL-B cache hit");
        check(IosFiles.localStorageScans.get() == scans + 2, "REPL-B cache hit must not rescan");

        // In-place overwrite keeping inode, byte length and mtime when no other matching container exists.
        StructStat metaBBefore = Os.stat(metaB.toString());
        waitForCtimeTick(storageB.getParent(), metaB);
        Files.write(metaB, otherPlist, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        check(metaB.toFile().setLastModified(fixedMtime), "preserve mtime after in-place overwrite");

        StructStat metaBAfter = Os.stat(metaB.toString());
        check(metaBAfter.st_size == metaBBefore.st_size, "in-place overwrite must keep byte length");
        check(mtimeMatches(metaBBefore, metaBAfter) && metaB.toFile().lastModified() == fixedMtime,
                "in-place overwrite must preserve mtime");
        check(metaBAfter.st_dev == metaBBefore.st_dev && metaBAfter.st_ino == metaBBefore.st_ino,
                "in-place overwrite should preserve dev/ino");
        check(ctimeChanged(metaBBefore, metaBAfter), "in-place overwrite must advance ctime");

        check(IosFiles.localStorage(replaceCtx, Device.PHONE) == null,
                "in-place same-length preserved-mtime overwrite must invalidate cache and return null");
        check(IosFiles.localStorageScans.get() == scans + 3, "in-place overwrite must rescan once");

        // Replacing metadata with a directory invalidates cache cleanly.
        Path storageC = makeGroup(replaceMobile, "REPL-C", LOCAL_STORAGE);
        check(storageC.toFile().equals(IosFiles.localStorage(replaceCtx, Device.PHONE)), "should find REPL-C");
        check(IosFiles.localStorageScans.get() == scans + 4, "REPL-C discovery should scan once");
        Path metaC = storageC.getParent().resolve(METADATA);
        Files.delete(metaC);
        Files.createDirectory(metaC);
        check(IosFiles.localStorage(replaceCtx, Device.PHONE) == null,
                "metadata replaced by directory must invalidate cache");
        check(IosFiles.localStorageScans.get() == scans + 5, "directory metadata replacement must rescan once");
    }

    private static void testLocalStorageCache() throws Exception {
        Path tmp = Files.createTempDirectory("ios-local-storage-test");
        try {
            Path homeA = tmp.resolve("homeA");
            Path homeB = tmp.resolve("homeB");
            Path outside = tmp.resolve("outside");
            Files.createDirectories(homeA);
            Files.createDirectories(homeB);
            Files.createDirectories(outside);

            RecordingPrefs prefs = new RecordingPrefs();
            Context ctxA = testContext(homeA.toFile(), prefs);
            Context ctxB = testContext(homeB.toFile(), prefs);

            Path phoneMobileA = homeA.resolve("root/private/var/mobile");
            Path padMobileA = homeA.resolve("pad/root/private/var/mobile");
            Path phoneMobileB = homeB.resolve("root/private/var/mobile");

            // 1. Missing AppGroup returns null and does not cache the miss.
            check(IosFiles.localStorage(ctxA, Device.PHONE) == null, "absent storage should be null");

            // Non-matching group is ignored.
            makeGroup(phoneMobileA, "OTHER-1", "group.com.apple.other");
            check(IosFiles.localStorage(ctxA, Device.PHONE) == null, "unrelated group should be ignored");

            // 2. First discovery caches the resolved File Provider Storage directory.
            Path storage1 = makeGroup(phoneMobileA, "UUID-1", LOCAL_STORAGE);
            int scansBefore = IosFiles.localStorageScans.get();
            File resolved1 = IosFiles.localStorage(ctxA, Device.PHONE);
            check(storage1.toFile().equals(resolved1), "should find UUID-1 storage");
            check(IosFiles.localStorageScans.get() == scansBefore + 1, "initial discovery should scan once");

            // 3. Cache hit must NOT re-scan AppGroup while storage dir and metadata stay intact.
            File resolvedCached = IosFiles.localStorage(ctxA, Device.PHONE);
            check(storage1.toFile().equals(resolvedCached), "cached storage should be returned");
            check(IosFiles.localStorageScans.get() == scansBefore + 1, "cache hit must not re-scan AppGroup");

            // 3b. Deleting or modifying container metadata invalidates the cache (prevents zombie pin).
            Path storage2 = makeGroup(phoneMobileA, "UUID-2", LOCAL_STORAGE);
            Path meta1 = storage1.getParent().resolve(METADATA);
            Files.delete(meta1);
            File resolvedAfterMetaDelete = IosFiles.localStorage(ctxA, Device.PHONE);
            check(storage2.toFile().equals(resolvedAfterMetaDelete),
                    "deleting metadata must invalidate cache and rediscover UUID-2");
            check(IosFiles.localStorageScans.get() == scansBefore + 2, "invalidated cache should re-scan once");

            // 3c. Replacing or overwriting metadata with a different same-length group id and
            // preserved mtime still invalidates the cache via file identity and ctime.
            testLocalStorageMetadataReplacement(tmp, prefs);

            // 4. Deleting the cached directory invalidates the cache and triggers a re-scan.
            Path storage2b = makeGroup(phoneMobileA, "UUID-2B", LOCAL_STORAGE);
            deleteTree(storage2);
            File resolved2 = IosFiles.localStorage(ctxA, Device.PHONE);
            check(storage2b.toFile().equals(resolved2), "deleted cached dir should trigger re-scan to UUID-2B");

            // 5. Removing all matching directories returns null and leaves cache empty for future discovery.
            deleteTree(storage2b);
            check(IosFiles.localStorage(ctxA, Device.PHONE) == null, "removed storage should return null");
            Path storage3 = makeGroup(phoneMobileA, "UUID-3", LOCAL_STORAGE);
            check(storage3.toFile().equals(IosFiles.localStorage(ctxA, Device.PHONE)), "new storage UUID-3 should be found");

            // 6. Cache isolation across (rootPath, device): PAD under homeA and PHONE under homeB are independent.
            Path padStorageA = makeGroup(padMobileA, "PAD-1", LOCAL_STORAGE);
            Path phoneStorageB = makeGroup(phoneMobileB, "PHONE-B-1", LOCAL_STORAGE);
            check(padStorageA.toFile().equals(IosFiles.localStorage(ctxA, Device.PAD)), "PAD under homeA");
            check(phoneStorageB.toFile().equals(IosFiles.localStorage(ctxB, Device.PHONE)), "PHONE under homeB");
            check(storage3.toFile().equals(IosFiles.localStorage(ctxA, Device.PHONE)), "PHONE under homeA untouched");

            // 7. rootsState(c, device, storage) matches rootsState(c).
            Files.createDirectories(homeA.resolve("root/sbin"));
            Files.createFile(homeA.resolve("root/sbin/launchd"));
            Files.createDirectories(homeA.resolve("pad/root/sbin"));
            Files.createFile(homeA.resolve("pad/root/sbin/launchd"));
            String expectedRoots = IosFiles.rootsState(ctxA);
            check("PHONE+PAD+".equals(expectedRoots), "expected PHONE+PAD+, got " + expectedRoots);
            check(expectedRoots.equals(IosFiles.rootsState(ctxA, Device.PHONE, storage3.toFile())),
                    "reused-storage rootsState must match");

            // 8. Symlink confinement: escaping storage, metadata, or AppGroup symlinks are rejected.
            Path symlinkHome = tmp.resolve("homeSym");
            Path symlinkMobile = symlinkHome.resolve("root/private/var/mobile");
            Path escapeGroup = symlinkMobile.resolve("Containers/Shared/AppGroup/ESCAPE-1");
            Files.createDirectories(escapeGroup);
            Files.write(escapeGroup.resolve(METADATA), ("bplist00" + LOCAL_STORAGE).getBytes(StandardCharsets.ISO_8859_1));
            Path outsideStorage = outside.resolve("escaped-storage");
            Files.createDirectories(outsideStorage);
            if (trySymlink(escapeGroup.resolve("File Provider Storage"), outsideStorage)) {
                Context symCtx = testContext(symlinkHome.toFile(), prefs);
                check(IosFiles.localStorage(symCtx, Device.PHONE) == null, "escaping storage symlink must be rejected");

                // Also verify escaping metadata plist symlink is rejected.
                Path outsideMeta = outside.resolve("outside-meta.plist");
                Files.write(outsideMeta, ("bplist00" + LOCAL_STORAGE).getBytes(StandardCharsets.ISO_8859_1));
                Path metaGroup = symlinkMobile.resolve("Containers/Shared/AppGroup/ESCAPE-META");
                Files.createDirectories(metaGroup.resolve("File Provider Storage"));
                Files.createSymbolicLink(metaGroup.resolve(METADATA), outsideMeta);
                check(IosFiles.localStorage(symCtx, Device.PHONE) == null, "escaping metadata symlink must be rejected");

                // Swapping a previously cached real directory for an escaping symlink invalidates the cache.
                Path goodStorage = makeGroup(symlinkMobile, "GOOD-1", LOCAL_STORAGE);
                check(goodStorage.toFile().equals(IosFiles.localStorage(symCtx, Device.PHONE)), "good storage cached");
                deleteTree(goodStorage);
                Files.createSymbolicLink(goodStorage, outsideStorage);
                check(IosFiles.localStorage(symCtx, Device.PHONE) == null,
                        "cached dir replaced by escaping symlink must be rejected");

                // An escaping AppGroup symlink itself must be rejected.
                Path outsideAppGroup = outside.resolve("outside-appgroup");
                Path outsideUuid = outsideAppGroup.resolve("OUT-1");
                Files.createDirectories(outsideUuid.resolve("File Provider Storage"));
                Files.write(outsideUuid.resolve(METADATA),
                        ("bplist00" + LOCAL_STORAGE).getBytes(StandardCharsets.ISO_8859_1));
                Path symlinkHome2 = tmp.resolve("homeSym2");
                Path sharedDir = symlinkHome2.resolve("root/private/var/mobile/Containers/Shared");
                Files.createDirectories(sharedDir);
                Files.createSymbolicLink(sharedDir.resolve("AppGroup"), outsideAppGroup);
                Context symCtx2 = testContext(symlinkHome2.toFile(), prefs);
                check(IosFiles.localStorage(symCtx2, Device.PHONE) == null,
                        "escaping AppGroup symlink must be rejected");
            }

            // 9. Concurrent lookups do not throw or return wrong entries.
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                List<Callable<File>> tasks = new ArrayList<>();
                for (int i = 0; i < 32; i++) {
                    final int idx = i;
                    tasks.add(() -> IosFiles.localStorage(ctxA, (idx & 1) == 0 ? Device.PHONE : Device.PAD));
                }
                List<Future<File>> futures = pool.invokeAll(tasks);
                for (int i = 0; i < futures.size(); i++) {
                    File expected = (i & 1) == 0 ? storage3.toFile() : padStorageA.toFile();
                    check(expected.equals(futures.get(i).get()), "concurrent lookup mismatch at " + i);
                }
            } finally {
                pool.shutdownNow();
            }
        } finally {
            deleteTree(tmp);
        }
    }

    private static void testCopyDownloadsZeroChurn() throws Exception {
        Path tmp = Files.createTempDirectory("send-to-android-test");
        try {
            Path downloads = tmp.resolve("Downloads");
            Files.createDirectories(downloads);
            RecordingPrefs prefs = new RecordingPrefs();
            Context ctx = testContext(tmp.toFile(), prefs);
            List<String> exported = new ArrayList<>();
            SendToAndroid sender = new SendToAndroid(ctx, f -> {
                exported.add(f.getName());
                return Uri.parse("content://test/" + f.getName());
            });

            // 1. First look initializes downloads-since with a single SharedPreferences write.
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(prefs.applyCount == 1 && prefs.editCount == 1, "first look should write since once");
            long since = prefs.getLong("downloads-since:PHONE", 0);
            check(since > 0, "since should be initialized");

            // 2. Idle ticks with null dir, empty dir, old files, and dotfiles perform zero SharedPreferences writes.
            sender.copyDownloads(Device.PHONE, null);
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            writeFile(downloads.resolve("old.txt").toFile(), "old", since - 1000);
            writeFile(downloads.resolve(".hidden").toFile(), "dot", since + 5000);
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(prefs.editCount == 1 && prefs.applyCount == 1,
                    "idle ticks must not write prefs, got edits=" + prefs.editCount + " applies=" + prefs.applyCount);
            check(exported.isEmpty(), "nothing should be exported on idle ticks");

            // 3. New file takes two ticks to settle: first tick writes nothing, second exports and advances mark once.
            // Align to whole seconds so filesystems with 1-second mtime resolution preserve timestamps.
            long t1 = ((since / 1000L) + 10L) * 1000L;
            File file1 = downloads.resolve("file1.txt").toFile();
            writeFile(file1, "hello", t1);
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(exported.isEmpty(), "unsettled file must wait one tick");
            check(prefs.applyCount == 1, "waiting for settle must not write prefs");

            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(exported.size() == 1 && "file1.txt".equals(exported.get(0)), "file1 should be exported");
            check(prefs.applyCount == 2, "advancing mark should write prefs once");
            check(prefs.getLong("downloads-since:PHONE", 0) == t1, "mark should advance to t1");
            check(prefs.getStringSet("downloads-done:PHONE", Collections.emptySet()).isEmpty(), "done set should be empty");

            // Subsequent idle ticks write nothing.
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(prefs.applyCount == 2 && exported.size() == 1, "post-export idle ticks must not write prefs");

            // 4. Out-of-order completion: slow.bin (empty) holds mark while fast1 & fast2 finish.
            long tSlow = t1 + 10_000;
            long tFast1 = t1 + 20_000;
            long tFast2 = t1 + 30_000;
            File slow = downloads.resolve("slow.bin").toFile();
            File fast1 = downloads.resolve("fast1.txt").toFile();
            writeFile(slow, "", tSlow);
            writeFile(fast1, "fast1", tFast1);

            // First tick: fast1 unsettled, slow empty -> 0 writes.
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(prefs.applyCount == 2 && exported.size() == 1, "unsettled out-of-order must not write");

            // Second tick: fast1 exports; mark moves to tSlow - 1 and done records fast1 -> 1 write.
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(exported.size() == 2 && "fast1.txt".equals(exported.get(1)), "fast1 should export");
            check(prefs.applyCount == 3, "fast1 export should write prefs");
            check(prefs.getLong("downloads-since:PHONE", 0) == tSlow - 1, "mark must stop before slow.bin");
            check(prefs.getStringSet("downloads-done:PHONE", Collections.emptySet()).size() == 1,
                    "done must record fast1");

            // Idle tick while slow.bin is still empty -> 0 writes.
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(prefs.applyCount == 3 && exported.size() == 2, "idle tick with waiting file must not write");

            // Another file (fast2) finishes while mark stays equal to since (tSlow - 1):
            // kept differs from storedDone, so prefs MUST still be written so fast2 is not re-exported!
            File fast2 = downloads.resolve("fast2.txt").toFile();
            writeFile(fast2, "fast2", tFast2);
            sender.copyDownloads(Device.PHONE, downloads.toFile());  // fast2 unsettled -> 0 writes
            check(prefs.applyCount == 3 && exported.size() == 2, "unsettled fast2 must not write");

            sender.copyDownloads(Device.PHONE, downloads.toFile());  // fast2 exports -> 1 write
            check(exported.size() == 3 && "fast2.txt".equals(exported.get(2)), "fast2 should export");
            check(prefs.applyCount == 4, "fast2 export must persist done even when mark == since");
            check(prefs.getLong("downloads-since:PHONE", 0) == tSlow - 1, "mark still held at tSlow - 1");
            check(prefs.getStringSet("downloads-done:PHONE", Collections.emptySet()).size() == 2,
                    "done must contain fast1 and fast2");

            // Idle tick while slow.bin still empty -> neither fast1 nor fast2 re-exports, 0 writes.
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(prefs.applyCount == 4 && exported.size() == 3, "no re-export or prefs write while waiting");

            // Finish slow.bin: settles over 2 ticks, then mark advances to tFast2 and done clears.
            writeFile(slow, "complete", tSlow);
            sender.copyDownloads(Device.PHONE, downloads.toFile());  // slow unsettled -> 0 writes
            check(prefs.applyCount == 4 && exported.size() == 3, "unsettled slow.bin must not write");

            sender.copyDownloads(Device.PHONE, downloads.toFile());  // slow exports -> 1 write
            check(exported.size() == 4 && "slow.bin".equals(exported.get(3)), "slow.bin should export");
            check(prefs.applyCount == 5, "slow.bin export should advance mark and clear done");
            check(prefs.getLong("downloads-since:PHONE", 0) == tFast2, "mark should advance to tFast2");
            check(prefs.getStringSet("downloads-done:PHONE", Collections.emptySet()).isEmpty(),
                    "done should be cleared once mark covers all exports");

            // Final idle ticks -> 0 writes.
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            sender.copyDownloads(Device.PHONE, downloads.toFile());
            check(prefs.applyCount == 5 && exported.size() == 4, "final idle ticks must not write prefs");
        } finally {
            deleteTree(tmp);
        }
    }

    public static void main(String[] args) throws Exception {
        testLocalStorageCache();
        testCopyDownloadsZeroChurn();
        System.out.println("SendToAndroidTest passed");
    }
}
