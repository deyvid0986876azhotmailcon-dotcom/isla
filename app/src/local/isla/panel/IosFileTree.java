// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Path confinement, child enumeration and symlink-safe deletion for {@link IosFiles}.
 *
 * Kept free of Android framework imports so host JVM tests can verify root confinement and
 * cross-provider directory moves directly.
 */
final class IosFileTree {
    // Only iOS root-level bookkeeping entries are hidden (a root cannot be moved or deleted).
    // Every entry inside a user directory, including dotfiles such as .git or .obsidian, is
    // enumerated so a cross-provider move (copy listed children, then deleteDocument) never
    // silently discards hidden user data.
    private static final Set<String> ROOT_BOOKKEEPING = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            ".Trash",
            ".Trashes",
            ".TemporaryItems",
            ".fseventsd",
            ".Spotlight-V100",
            ".DocumentRevisions-V100"
    )));

    private IosFileTree() { }

    static boolean isHiddenBookkeeping(String name, boolean atRoot) {
        return atRoot && ROOT_BOOKKEEPING.contains(name);
    }

    /** base/rel, if it stays inside base through links; throws otherwise. */
    static File inside(File base, String rel, String id) throws FileNotFoundException {
        File f = rel.isEmpty() ? base : new File(base, rel);
        try {
            String b = base.getCanonicalPath();
            String p = f.getCanonicalPath();
            String prefix = b.endsWith(File.separator) ? b : b + File.separator;
            if (!p.equals(b) && !p.startsWith(prefix))
                throw new FileNotFoundException(id + " leaves its root");
        } catch (IOException e) {
            throw new FileNotFoundException(id + ": " + e.getMessage());
        }
        return f;
    }

    /**
     * Lists children of base/parentRel that stay inside base through links, hiding only
     * specifically identified iOS root-level bookkeeping entries at the root itself.
     */
    static List<File> listChildren(File base, String parentRel, String parentId) throws FileNotFoundException {
        File dir = inside(base, parentRel, parentId);
        String baseCanon;
        String dirCanon;
        try {
            baseCanon = base.getCanonicalPath();
            dirCanon = dir.getCanonicalPath();
        } catch (IOException e) {
            throw new FileNotFoundException(parentId + ": " + e.getMessage());
        }
        File[] children = dir.listFiles();
        if (children == null) return Collections.emptyList();
        boolean atRoot = dirCanon.equals(baseCanon);
        String basePrefix = baseCanon.endsWith(File.separator) ? baseCanon : baseCanon + File.separator;
        List<File> visible = new ArrayList<>(children.length);
        for (File f : children) {
            if (isHiddenBookkeeping(f.getName(), atRoot)) continue;
            try {
                String p = f.getCanonicalPath();
                if (!p.equals(baseCanon) && !p.startsWith(basePrefix)) continue;
            } catch (IOException e) {
                continue;
            }
            visible.add(f);
        }
        return visible;
    }

    /** f and, for a folder, everything in it; a link is removed, never followed. */
    static boolean delete(File f) {
        if (f.isDirectory() && !isLink(f)) {
            File[] all = f.listFiles();
            if (all != null) for (File c : all) delete(c);
        }
        return f.delete();
    }

    static boolean isLink(File f) {
        try {
            File p = f.getParentFile();
            File here = p == null ? f : new File(p.getCanonicalFile(), f.getName());
            return !here.getCanonicalPath().equals(here.getAbsolutePath());
        } catch (IOException e) {
            return true;
        }
    }
}
