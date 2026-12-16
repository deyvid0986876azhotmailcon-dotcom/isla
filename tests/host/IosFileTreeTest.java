// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class IosFileTreeTest {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static void writeText(Path path, String text) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String readText(Path path) throws IOException {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static Set<String> names(List<File> files) {
        Set<String> out = new HashSet<>();
        for (File f : files) out.add(f.getName());
        return out;
    }

    private static void copyViaListing(File srcBase, String rel, String docId, File dstDir) throws IOException {
        check(dstDir.isDirectory() || dstDir.mkdirs(), "create dst " + dstDir);
        for (File child : IosFileTree.listChildren(srcBase, rel, docId)) {
            String childRel = rel.isEmpty() ? child.getName() : rel + "/" + child.getName();
            String childId = docId.endsWith(":") ? docId + child.getName() : docId + "/" + child.getName();
            File dstChild = new File(dstDir, child.getName());
            if (child.isDirectory()) {
                copyViaListing(srcBase, childRel, childId, dstChild);
            } else {
                Files.copy(child.toPath(), dstChild.toPath());
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        Files.walk(root).sorted(Comparator.reverseOrder()).forEach(p -> {
            try {
                Files.deleteIfExists(p);
            } catch (IOException ignored) {
            }
        });
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("ios-file-tree-test");
        try {
            Path root = tmp.resolve("storage");
            Path outside = tmp.resolve("outside");
            Files.createDirectories(root);
            Files.createDirectories(outside);

            Path outsideSecret = outside.resolve("secret.txt");
            writeText(outsideSecret, "do-not-delete");

            // 1. Root-level iOS bookkeeping entries are hidden, while user dotfiles at root are exposed.
            Files.createDirectories(root.resolve(".Trash"));
            Files.createDirectories(root.resolve(".Trashes"));
            Files.createDirectories(root.resolve(".TemporaryItems"));
            Files.createDirectories(root.resolve(".fseventsd"));
            Files.createDirectories(root.resolve(".Spotlight-V100"));
            Files.createDirectories(root.resolve(".DocumentRevisions-V100"));
            writeText(root.resolve(".env"), "ROOT_ENV=1");
            writeText(root.resolve("notes.txt"), "hello");
            Files.createSymbolicLink(root.resolve("escape-root"), outsideSecret);
            Files.createSymbolicLink(root.resolve("inside-link"), root.resolve("notes.txt"));

            Set<String> rootNames = names(IosFileTree.listChildren(root.toFile(), "", "phone.files:"));
            check(!rootNames.contains(".Trash"), ".Trash hidden at root");
            check(!rootNames.contains(".Trashes"), ".Trashes hidden at root");
            check(!rootNames.contains(".TemporaryItems"), ".TemporaryItems hidden at root");
            check(!rootNames.contains(".fseventsd"), ".fseventsd hidden at root");
            check(!rootNames.contains(".Spotlight-V100"), ".Spotlight-V100 hidden at root");
            check(!rootNames.contains(".DocumentRevisions-V100"), ".DocumentRevisions-V100 hidden at root");
            check(!rootNames.contains("escape-root"), "escaping symlink hidden at root");
            check(rootNames.contains(".env"), "root user dotfile exposed");
            check(rootNames.contains("notes.txt"), "regular root file exposed");
            check(rootNames.contains("inside-link"), "in-root symlink exposed");

            // 2. Root confinement rejects traversal and escaping links.
            boolean rejectedTraversal = false;
            try {
                IosFileTree.inside(root.toFile(), "../outside/secret.txt", "phone.files:../outside/secret.txt");
            } catch (FileNotFoundException expected) {
                rejectedTraversal = true;
            }
            check(rejectedTraversal, "path traversal must be rejected");

            boolean rejectedLink = false;
            try {
                IosFileTree.inside(root.toFile(), "escape-root", "phone.files:escape-root");
            } catch (FileNotFoundException expected) {
                rejectedLink = true;
            }
            check(rejectedLink, "escaping symlink must be rejected");

            // 3. Cross-provider folder move (recursive listChildren copy + delete) preserves all nested dotfiles.
            Path project = root.resolve("vault");
            writeText(project.resolve("README.md"), "# Vault");
            writeText(project.resolve(".env"), "TOKEN=abc");
            writeText(project.resolve(".git/HEAD"), "ref: refs/heads/main\n");
            writeText(project.resolve(".git/config"), "[core]\n\tbare = false\n");
            writeText(project.resolve(".obsidian/app.json"), "{\"theme\":\"moonstone\"}");
            writeText(project.resolve(".obsidian/plugins/demo/.hidden"), "plugin-state");
            writeText(project.resolve(".Trash/keep.txt"), "nested-user-folder");
            Files.createSymbolicLink(project.resolve("escape-sub"), outsideSecret);

            Set<String> projectNames = names(IosFileTree.listChildren(root.toFile(), "vault", "phone.files:vault"));
            check(projectNames.contains("README.md"), "README.md listed");
            check(projectNames.contains(".env"), "nested .env listed");
            check(projectNames.contains(".git"), "nested .git listed");
            check(projectNames.contains(".obsidian"), "nested .obsidian listed");
            check(projectNames.contains(".Trash"), "nested .Trash inside user dir listed");
            check(!projectNames.contains("escape-sub"), "escaping symlink inside subdir omitted");

            Path movedDst = tmp.resolve("moved-vault");
            copyViaListing(root.toFile(), "vault", "phone.files:vault", movedDst.toFile());
            check(IosFileTree.delete(project.toFile()), "source project deleted");
            check(!Files.exists(project), "source project gone");

            check("# Vault".equals(readText(movedDst.resolve("README.md"))), "README.md preserved");
            check("TOKEN=abc".equals(readText(movedDst.resolve(".env"))), ".env preserved");
            check("ref: refs/heads/main\n".equals(readText(movedDst.resolve(".git/HEAD"))), ".git/HEAD preserved");
            check("[core]\n\tbare = false\n".equals(readText(movedDst.resolve(".git/config"))), ".git/config preserved");
            check("{\"theme\":\"moonstone\"}".equals(readText(movedDst.resolve(".obsidian/app.json"))),
                    ".obsidian/app.json preserved");
            check("plugin-state".equals(readText(movedDst.resolve(".obsidian/plugins/demo/.hidden"))),
                    "deep nested dotfile preserved");
            check("nested-user-folder".equals(readText(movedDst.resolve(".Trash/keep.txt"))),
                    "nested .Trash preserved");
            check(!Files.exists(movedDst.resolve("escape-sub")), "escaping symlink not copied");
            check("do-not-delete".equals(readText(outsideSecret)), "outside symlink target untouched");

            System.out.println("IosFileTreeTest passed: root bookkeeping, user dotfiles, confinement, folder move");
        } finally {
            deleteTree(tmp);
        }
    }
}
