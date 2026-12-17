// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the shared shm fsgetpath/openbyid inode cache (kernel/bsd_fs.cpp):
// cross-process fork visibility, >256-byte container paths, fsid isolation,
// object/listed slot separation, fallback walk priority, and renamed sibling recovery.
//   scripts/test-host.sh
#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cerrno>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include "../../kernel/path.h"
#include "../../kernel/shm.h"
#include "../../kernel/trap.h"

namespace idroid {
uint32_t g_log_mask = 0;
char g_exe_path[1024];
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
  abort();
}
}  // namespace idroid

using namespace idroid;

static int failures;

static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL %s\n", what);
    ++failures;
  } else {
    printf("ok %s\n", what);
  }
}

static bool mkdir_p(const std::string& p) {
  for (size_t i = 1; i <= p.size(); ++i) {
    if (i == p.size() || p[i] == '/') {
      std::string sub = p.substr(0, i);
      if (!sub.empty() && mkdir(sub.c_str(), 0755) != 0 && errno != EEXIST) return false;
    }
  }
  return true;
}

static void rm_rf(const std::string& p) {
  struct stat st;
  if (lstat(p.c_str(), &st) != 0) return;
  if (S_ISDIR(st.st_mode)) {
    if (DIR* d = opendir(p.c_str())) {
      while (dirent* de = readdir(d)) {
        if (!strcmp(de->d_name, ".") || !strcmp(de->d_name, "..")) continue;
        rm_rf(p + "/" + de->d_name);
      }
      closedir(d);
    }
    rmdir(p.c_str());
  } else {
    unlink(p.c_str());
  }
}

int main() {
  constexpr int32_t kVarFsid = 0x1000002;
  constexpr int32_t kDevFsid = 0x2000002;
  char out[path::kMax];

  // 1. Safe no-op before trap::init_ino_cache().
  trap::record_inode_path(kVarFsid, 100, "/private/var/mobile/before-init");
  check(!trap::lookup_inode_path(kVarFsid, 100, out, sizeof out),
        "lookup before init_ino_cache returns false");

  shm::init();
  trap::init_ino_cache();

  // 2. Cross-process visibility across fork().
  const char* child_obj = "/private/var/mobile/Containers/Shared/AppGroup/UUID-1/Downloads/book.epub";
  const char* child_listed = "/private/var/mobile/Containers/Data/Application/UUID-2/Documents/listed.txt";
  const char* child_renamed = "/private/var/mobile/Containers/Shared/AppGroup/UUID-1/Downloads/book-renamed.epub";
  constexpr uint64_t kChildObjIno = 123456;
  constexpr uint64_t kChildListedIno = 234567;

  pid_t pid = fork();
  if (pid < 0) {
    perror("fork");
    return 2;
  }
  if (pid == 0) {
    trap::record_inode_path(kVarFsid, kChildObjIno, child_obj);
    trap::note_inode_path(kVarFsid, kChildListedIno, child_listed);
    _exit(0);
  }
  int status = 0;
  waitpid(pid, &status, 0);
  check(WIFEXITED(status) && WEXITSTATUS(status) == 0, "child process exited cleanly");
  check(trap::lookup_inode_path(kVarFsid, kChildObjIno, out, sizeof out) && strcmp(out, child_obj) == 0,
        "parent resolves object path recorded by child");
  check(trap::lookup_inode_path(kVarFsid, kChildListedIno, out, sizeof out) && strcmp(out, child_listed) == 0,
        "parent resolves listed path recorded by child");

  // Cross-process update (rename refresh).
  pid = fork();
  if (pid < 0) {
    perror("fork");
    return 2;
  }
  if (pid == 0) {
    trap::record_inode_path(kVarFsid, kChildObjIno, child_renamed);
    _exit(0);
  }
  waitpid(pid, &status, 0);
  check(trap::lookup_inode_path(kVarFsid, kChildObjIno, out, sizeof out) && strcmp(out, child_renamed) == 0,
        "parent sees updated path after child refresh");

  // 3. Paths longer than 256 bytes (up to 511 bytes) are cached; >=512 bytes safely ignored.
  std::string long_path = "/private/var/mobile/Containers/Shared/AppGroup/11111111-2222-3333-4444-555555555555/"
                          "File Provider Storage/Downloads/";
  long_path.append(220, 'a');
  long_path += ".epub";
  check(long_path.size() > 256 && long_path.size() < 512, "long_path length in (256, 512)");
  trap::record_inode_path(kVarFsid, 345678, long_path.c_str());
  check(trap::lookup_inode_path(kVarFsid, 345678, out, sizeof out) && long_path == out,
        "caches container paths longer than 256 bytes");

  std::string too_long = "/";
  too_long.append(520, 'b');
  trap::record_inode_path(kVarFsid, 345679, too_long.c_str());
  check(!trap::lookup_inode_path(kVarFsid, 345679, out, sizeof out),
        "ignores oversized paths without truncation");

  // 4. Full fsid isolation (distinct fsids sharing low 16 bits must never match each other).
  constexpr uint64_t kSharedIno = 456789;
  trap::record_inode_path(kVarFsid, kSharedIno, "/private/var/mobile/var-file");
  check(!trap::lookup_inode_path(kDevFsid, kSharedIno, out, sizeof out),
        "distinct fsid sharing low 16 bits does not false-match");
  trap::record_inode_path(kDevFsid, kSharedIno, "/dev/dev-file");
  check(trap::lookup_inode_path(kDevFsid, kSharedIno, out, sizeof out) && strcmp(out, "/dev/dev-file") == 0,
        "resolves second fsid accurately");

  // 5. Object entries survive directory listing floods, and rename updates listed hints too.
  constexpr uint64_t kKeepIno = 500001;
  trap::record_inode_path(kVarFsid, kKeepIno, "/private/var/mobile/keep-object");
  for (uint64_t i = 0; i < 4096; ++i) {
    trap::note_inode_path(kVarFsid, 600000 + i, "/private/var/mobile/listed-flood");
  }
  check(trap::lookup_inode_path(kVarFsid, kKeepIno, out, sizeof out) &&
            strcmp(out, "/private/var/mobile/keep-object") == 0,
        "directory listing flood does not evict object entry");

  constexpr uint64_t kRenameIno = 700001;
  constexpr uint64_t kCollideIno = kRenameIno + 2048;  // guaranteed same slot mod 2048
  trap::note_inode_path(kVarFsid, kRenameIno, "/private/tmp/old-name");
  trap::record_inode_path(kVarFsid, kRenameIno, "/private/tmp/new-name");
  trap::record_inode_path(kVarFsid, kCollideIno, "/private/tmp/evictor");
  check(trap::lookup_inode_path(kVarFsid, kRenameIno, out, sizeof out) &&
            strcmp(out, "/private/tmp/new-name") == 0,
        "renamed object updates listed slot so evicting object does not expose stale hint");

  // 5b. Cross-process colliding objects must not evict parent's process-local bookmark fallback,
  //     and a stale shared listed hint still leaves parent's local entry available.
  constexpr uint64_t kDeepIno = 750001;
  constexpr uint64_t kDeepCollideIno = kDeepIno + 2048;  // guaranteed same shm slot mod 2048
  const char* deep_bookmark = "/private/var/mobile/a/b/c/d/e/f/g/h/i/j/deep-bookmark.epub";
  trap::record_inode_path(kVarFsid, kDeepIno, deep_bookmark);
  pid = fork();
  if (pid < 0) {
    perror("fork");
    return 2;
  }
  if (pid == 0) {
    trap::record_inode_path(kVarFsid, kDeepCollideIno, "/private/tmp/child-colliding-object");
    _exit(0);
  }
  waitpid(pid, &status, 0);
  check(WIFEXITED(status) && WEXITSTATUS(status) == 0, "colliding child exited cleanly");
  check(trap::lookup_inode_path(kVarFsid, kDeepIno, out, sizeof out) &&
            strcmp(out, deep_bookmark) == 0,
        "parent resolves deep bookmark via local fallback after child evicts shared slot");

  pid = fork();
  if (pid < 0) {
    perror("fork");
    return 2;
  }
  if (pid == 0) {
    trap::note_inode_path(kVarFsid, kDeepIno, "/private/tmp/stale-shared-listed");
    _exit(0);
  }
  waitpid(pid, &status, 0);
  check(WIFEXITED(status) && WEXITSTATUS(status) == 0, "stale-hint child exited cleanly");
  check(trap::lookup_local_inode_path(kVarFsid, kDeepIno, out, sizeof out) &&
            strcmp(out, deep_bookmark) == 0,
        "parent local fallback preserves deep bookmark alongside stale shared hint");

  // 5c. Directory-only (listed) hints also keep process-local protection when another
  //     process overwrites the shared listed slot with a colliding inode.
  constexpr uint64_t kDeepListedIno = 760001;
  constexpr uint64_t kDeepListedCollideIno = kDeepListedIno + 2048;  // guaranteed same shm slot mod 2048
  const char* deep_listed = "/private/var/mobile/a/b/c/d/e/f/g/h/i/j/deep-listed.txt";
  const char* child_colliding_listed = "/private/tmp/child-colliding-listed";
  trap::note_inode_path(kVarFsid, kDeepListedIno, deep_listed);
  pid = fork();
  if (pid < 0) {
    perror("fork");
    return 2;
  }
  if (pid == 0) {
    trap::note_inode_path(kVarFsid, kDeepListedCollideIno, child_colliding_listed);
    _exit(0);
  }
  waitpid(pid, &status, 0);
  check(WIFEXITED(status) && WEXITSTATUS(status) == 0, "colliding-listed child exited cleanly");
  check(trap::lookup_inode_path(kVarFsid, kDeepListedCollideIno, out, sizeof out) &&
            strcmp(out, child_colliding_listed) == 0,
        "child colliding listing overwrote shared listed slot");
  check(trap::lookup_inode_path(kVarFsid, kDeepListedIno, out, sizeof out) &&
            strcmp(out, deep_listed) == 0,
        "parent resolves directory-only deep hint via local fallback after shared listed eviction");

  // 6. Fallback walk prioritizes AppGroup and Data/Application ahead of /private/var/mobile/Library,
  //    and a miss does not evict existing object entries.
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char root[path::kMax];
  snprintf(root, sizeof root, "%s/inocachetest.XXXXXX", tmp);
  if (!mkdtemp(root)) {
    perror("mkdtemp");
    return 2;
  }
  std::string root_s(root);
  std::string lib_junk = root_s + "/private/var/mobile/Library/Caches/junk";
  std::string appgroup_dir = root_s + "/private/var/mobile/Containers/Shared/AppGroup/TEST-UUID/File Provider Storage/Downloads";
  std::string appdata_dir = root_s + "/private/var/mobile/Containers/Data/Application/APP-UUID/Documents";
  bool tree_ok = mkdir_p(lib_junk) && mkdir_p(appgroup_dir) && mkdir_p(appdata_dir);
  for (int i = 0; tree_ok && i < 8500; ++i) {
    char fn[64];
    snprintf(fn, sizeof fn, "/f%05d", i);
    int fd = open((lib_junk + fn).c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    if (fd < 0) {
      tree_ok = false;
      break;
    }
    close(fd);
  }
  std::string epub_host = appgroup_dir + "/sample.epub";
  std::string doc_host = appdata_dir + "/note.txt";
  if (tree_ok) {
    int fd1 = open(epub_host.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    int fd2 = open(doc_host.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    tree_ok = fd1 >= 0 && fd2 >= 0;
    if (fd1 >= 0) close(fd1);
    if (fd2 >= 0) close(fd2);
  }
  check(tree_ok, "created temporary container tree");

  if (tree_ok) {
    path::set_root(root);
    struct stat st_epub{}, st_doc{};
    check(lstat(epub_host.c_str(), &st_epub) == 0 && lstat(doc_host.c_str(), &st_doc) == 0,
          "lstat container test files");

    const char* want_epub = "/private/var/mobile/Containers/Shared/AppGroup/TEST-UUID/File Provider Storage/Downloads/sample.epub";
    const char* want_doc = "/private/var/mobile/Containers/Data/Application/APP-UUID/Documents/note.txt";
    check(trap::find_inode_path(kVarFsid, static_cast<uint64_t>(st_epub.st_ino), out, sizeof out) &&
              strcmp(out, want_epub) == 0,
          "find_inode_path locates AppGroup file despite Library entry flood");
    check(trap::lookup_inode_path(kVarFsid, static_cast<uint64_t>(st_epub.st_ino), out, sizeof out) &&
              strcmp(out, want_epub) == 0,
          "find_inode_path hit populates shared cache for AppGroup file");
    check(trap::find_inode_path(kVarFsid, static_cast<uint64_t>(st_doc.st_ino), out, sizeof out) &&
              strcmp(out, want_doc) == 0,
          "find_inode_path locates Data/Application file despite Library entry flood");
    check(trap::lookup_inode_path(kVarFsid, static_cast<uint64_t>(st_doc.st_ino), out, sizeof out) &&
              strcmp(out, want_doc) == 0,
          "find_inode_path hit populates shared cache for Data/Application file");

    // A miss must not evict cached object entries.
    constexpr uint64_t kPreserveIno = 800001;
    trap::record_inode_path(kVarFsid, kPreserveIno, "/private/var/mobile/preserve-across-miss");
    check(!trap::find_inode_path(kVarFsid, UINT64_MAX, out, sizeof out),
          "find_inode_path returns false on missing inode");
    check(trap::lookup_inode_path(kVarFsid, kPreserveIno, out, sizeof out) &&
              strcmp(out, "/private/var/mobile/preserve-across-miss") == 0,
          "failed fallback walk preserves existing cached object entries");
  }

  rm_rf(root_s);

  // 7. A large or overly deep AppGroup tree cannot starve Data/Application or the
  //    base /private/var/mobile traversal (e.g. Containers/Shared and /private/var/tmp).
  char root2[path::kMax];
  snprintf(root2, sizeof root2, "%s/inocachetest2.XXXXXX", tmp);
  if (!mkdtemp(root2)) {
    perror("mkdtemp");
    return 2;
  }
  std::string root2_s(root2);
  std::string ag_flood = root2_s + "/private/var/mobile/Containers/Shared/AppGroup/FLOOD-UUID";
  std::string ag_deep = root2_s + "/private/var/mobile/Containers/Shared/AppGroup/DEEP-UUID/d5/d6/d7/d8/d9";
  std::string app2_dir = root2_s + "/private/var/mobile/Containers/Data/Application/APP-UUID/Documents";
  std::string var_tmp = root2_s + "/private/var/tmp";
  bool tree2_ok = mkdir_p(ag_flood) && mkdir_p(ag_deep) && mkdir_p(app2_dir) && mkdir_p(var_tmp);
  for (int i = 0; tree2_ok && i < 2500; ++i) {
    char fn[64];
    snprintf(fn, sizeof fn, "/g%05d", i);
    int fd = open((ag_flood + fn).c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    if (fd < 0) {
      tree2_ok = false;
      break;
    }
    close(fd);
  }
  for (int i = 0; tree2_ok && i < 2500; ++i) {
    char fn[64];
    snprintf(fn, sizeof fn, "/z%05d", i);
    int fd = open((ag_deep + fn).c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    if (fd < 0) {
      tree2_ok = false;
      break;
    }
    close(fd);
  }
  std::string app2_file = app2_dir + "/doc.txt";
  std::string tmp_file = var_tmp + "/outside.txt";
  if (tree2_ok) {
    int fd1 = open(app2_file.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    int fd2 = open(tmp_file.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    tree2_ok = fd1 >= 0 && fd2 >= 0;
    if (fd1 >= 0) close(fd1);
    if (fd2 >= 0) close(fd2);
  }
  check(tree2_ok, "created large AppGroup budget-isolation tree");
  if (tree2_ok) {
    path::set_root(root2);
    struct stat st_shared{}, st_app2{}, st_tmp{};
    std::string shared_host = root2_s + "/private/var/mobile/Containers/Shared";
    check(lstat(shared_host.c_str(), &st_shared) == 0 && lstat(app2_file.c_str(), &st_app2) == 0 &&
              lstat(tmp_file.c_str(), &st_tmp) == 0,
          "lstat budget-isolation targets");
    check(trap::find_inode_path(kVarFsid, static_cast<uint64_t>(st_app2.st_ino), out, sizeof out) &&
              strcmp(out, "/private/var/mobile/Containers/Data/Application/APP-UUID/Documents/doc.txt") == 0,
          "large AppGroup does not starve Data/Application");
    check(trap::find_inode_path(kVarFsid, static_cast<uint64_t>(st_shared.st_ino), out, sizeof out) &&
              strcmp(out, "/private/var/mobile/Containers/Shared") == 0,
          "large AppGroup does not starve Containers/Shared ancestor");
    check(trap::find_inode_path(kVarFsid, static_cast<uint64_t>(st_tmp.st_ino), out, sizeof out) &&
              strcmp(out, "/private/var/tmp/outside.txt") == 0,
          "large AppGroup does not starve /private/var/tmp outside container");
  }
  rm_rf(root2_s);

  // 8. A stale name may belong to a parent none of the fixed roots reaches. Recover
  // only an immediate sibling on the same volume, even if another file took the name.
  char root3[path::kMax];
  snprintf(root3, sizeof root3, "%s/inocachetest-hint.XXXXXX", tmp);
  if (!mkdtemp(root3)) {
    perror("mkdtemp");
    return 2;
  }
  std::string root3_s(root3);
  const char* old_guest = "/private/var/bookmarks/a/b/c/d/e/f/g/h/i/j/old.txt";
  const char* new_guest = "/private/var/bookmarks/a/b/c/d/e/f/g/h/i/j/renamed.txt";
  const std::string parent = root3_s + "/private/var/bookmarks/a/b/c/d/e/f/g/h/i/j";
  bool hint_ok = mkdir_p(parent + "/nested") && mkdir_p(root3_s + "/private/var/tmp");
  auto touch = [&](const std::string& p) {
    int fd = open(p.c_str(), O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
    if (fd < 0) return false;
    close(fd);
    return true;
  };
  hint_ok = hint_ok && touch(root3_s + old_guest);
  struct stat original{}, nested{}, fallback{};
  hint_ok = hint_ok && lstat((root3_s + old_guest).c_str(), &original) == 0 &&
            rename((root3_s + old_guest).c_str(), (root3_s + new_guest).c_str()) == 0 &&
            touch(root3_s + old_guest) && touch(parent + "/nested/deeper.txt") &&
            lstat((parent + "/nested/deeper.txt").c_str(), &nested) == 0 &&
            touch(root3_s + "/private/var/tmp/fallback.txt") &&
            lstat((root3_s + "/private/var/tmp/fallback.txt").c_str(), &fallback) == 0;
  check(hint_ok, "created renamed sibling and replacement under an unsearched parent");
  if (hint_ok) {
    path::set_root(root3);
    uint64_t ino = static_cast<uint64_t>(original.st_ino);
    check(!trap::find_inode_path(kVarFsid, ino, out, sizeof out),
          "ordinary fallback does not reach renamed file outside fixed roots");
    trap::record_inode_path(kVarFsid, ino, old_guest);
    check(trap::lookup_inode_path(kVarFsid, ino, out, sizeof out) && !strcmp(out, old_guest),
          "cached hint still names the replaced path");
    check(trap::find_inode_path(kVarFsid, ino, out, sizeof out, out) && !strcmp(out, new_guest),
          "stale hint recovers the renamed inode with aliased input and output");
    check(trap::lookup_inode_path(kVarFsid, ino, out, sizeof out) && !strcmp(out, new_guest),
          "renamed sibling refreshes the inode cache");
    check(!trap::find_inode_path(kDevFsid, ino, out, sizeof out, old_guest),
          "stale parent does not resolve an inode on another guest volume");
    check(!trap::find_inode_path(kVarFsid, static_cast<uint64_t>(nested.st_ino), out,
                                 sizeof out, old_guest),
          "stale parent lookup does not recurse into its subdirectories");
    check(!trap::find_inode_path(kVarFsid, ino, out, 2, old_guest),
          "renamed sibling lookup rejects an undersized output buffer");
    check(trap::find_inode_path(kVarFsid, static_cast<uint64_t>(fallback.st_ino), out,
                                sizeof out, "/private/var/missing/old.txt") &&
              !strcmp(out, "/private/var/tmp/fallback.txt"),
          "missing hinted parent preserves the ordinary fallback");
  }
  rm_rf(root3_s);
  if (failures) {
    fprintf(stderr, "%d failure(s)\n", failures);
    return 1;
  }
  printf("inocachetest: ok\n");
  return 0;
}
