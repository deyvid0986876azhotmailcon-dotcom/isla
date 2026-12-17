// SPDX-License-Identifier: GPL-3.0-or-later

// Code signatures of guest executables: the identifier, team ID and entitlements from the
// Mach-O's embedded signature (LC_CODE_SIGNATURE superblob), for csops. Nothing is
// verified; the firmware's binaries are all platform binaries.
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstddef>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>

#include "codesign_parse.h"
#include "darwin.h"
#include "lock.h"
#include "log.h"
#include "path.h"
#include "pidfd.h"
#include "proc.h"
#include "trap.h"

#ifndef MADV_WIPEONFORK
#define MADV_WIPEONFORK 18
#endif

namespace idroid::trap {
namespace {

namespace d = idroid::darwin;

// Which file a signature was read from. A binary replaced at its path (an app reinstalled
// into its container) is another file, with a signature of its own; as on XNU, a process
// still running the old one keeps the old one's (proc::ExecImage).
struct FileId {
  uint64_t dev, ino, size;
  int64_t mtime_ns;
  bool operator==(const FileId& o) const {
    return dev == o.dev && ino == o.ino && size == o.size && mtime_ns == o.mtime_ns;
  }
};

FileId file_id(const struct stat& st) {
  return {static_cast<uint64_t>(st.st_dev), static_cast<uint64_t>(st.st_ino),
          static_cast<uint64_t>(st.st_size),
          static_cast<int64_t>(st.st_mtim.tv_sec) * 1000000000 + st.st_mtim.tv_nsec};
}

// Cached signature entry. All variable-sized payloads (guest path, XML entitlements, DER
// entitlements) live in CacheState::pool on the same MADV_WIPEONFORK mapping so fork()
// drops slots and payloads atomically with zero leaked scudo heap allocations.
struct Sig {
  codesign_parse::ParsedSig parsed;  // superblob/ents/der pointers are always null inside CacheState
  uint32_t hash;
  uint32_t path_off;  // 0 = absent; else offset into CacheState::pool
  uint32_t ents_off;  // 0 = absent; else offset into CacheState::pool
  uint32_t der_off;   // 0 = absent; else offset into CacheState::pool
  FileId file;        // zero: nothing at the path
};

constexpr int kCache = 512;
constexpr size_t kCacheMapBytes = 4u << 20;

struct CacheState {
  int next;
  int count;
  uint32_t pool_used;  // 0 when freshly zeroed; bumped to >= 8 before first allocation
  Sig slots[kCache];
  uint8_t pool[1];     // extends through end of kCacheMapBytes
};

constexpr size_t kPoolCap = kCacheMapBytes - offsetof(CacheState, pool);
static_assert(kPoolCap >= (3u << 20), "codesign pool too small");

Lock g_sig_mu;
CacheState* g_state;
bool g_cache_mmap;
bool g_cache_wipe_on_fork;

CacheState* ensure_cache() {
  if (g_state) return g_state;
  void* p = mmap(nullptr, kCacheMapBytes, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
  if (p != MAP_FAILED) {
    g_cache_mmap = true;
    g_cache_wipe_on_fork = (madvise(p, kCacheMapBytes, MADV_WIPEONFORK) == 0);
    g_state = static_cast<CacheState*>(p);
    return g_state;
  }
  g_cache_mmap = false;
  g_cache_wipe_on_fork = false;
  g_state = static_cast<CacheState*>(calloc(1, kCacheMapBytes));
  return g_state;
}

void reset_cache_locked(CacheState* st) {
  if (!st) return;
  if (g_cache_mmap && madvise(st, kCacheMapBytes, MADV_DONTNEED) == 0) return;
  st->next = 0;
  st->count = 0;
  st->pool_used = 0;
}

size_t align8(size_t n) { return (n + 7u) & ~size_t{7}; }

uint32_t alloc_in_pool(CacheState* st, const void* src, size_t len) {
  if (!src || len == 0) return 0;
  const size_t base = st->pool_used ? align8(st->pool_used) : 8u;
  if (len > kPoolCap || base > kPoolCap - len) return 0;
  memcpy(st->pool + base, src, len);
  st->pool_used = static_cast<uint32_t>(base + len);
  return static_cast<uint32_t>(base);
}

const char* sig_path(const CacheState* st, const Sig& s) {
  return s.path_off ? reinterpret_cast<const char*>(st->pool + s.path_off) : nullptr;
}

const uint8_t* sig_ents(const CacheState* st, const Sig& s) {
  return s.ents_off ? (st->pool + s.ents_off) : nullptr;
}

const uint8_t* sig_der(const CacheState* st, const Sig& s) {
  return s.der_off ? (st->pool + s.der_off) : nullptr;
}

uint32_t path_hash(const char* s) {
  uint32_t h = 2166136261u;
  for (const auto* p = reinterpret_cast<const unsigned char*>(s); *p; ++p)
    h = (h ^ *p) * 16777619u;
  return h;
}

// Descriptor handle for reading a binary's signature: either a borrowed self executable
// descriptor (consumes zero fd slots even under EMFILE) or an owned fd closed on scope exit.
struct SigFd {
  int fd = -1;
  bool owned = false;
  int err = 0;
  ~SigFd() {
    if (owned && fd >= 0) close(fd);
  }
  SigFd(int f, bool own, int e) : fd(f), owned(own), err(e) {}
  SigFd(SigFd&& o) noexcept : fd(o.fd), owned(o.owned), err(o.err) {
    o.fd = -1;
    o.owned = false;
  }
  SigFd& operator=(SigFd&& o) noexcept {
    if (this != &o) {
      if (owned && fd >= 0) close(fd);
      fd = o.fd;
      owned = o.owned;
      err = o.err;
      o.fd = -1;
      o.owned = false;
    }
    return *this;
  }
  SigFd(const SigFd&) = delete;
  SigFd& operator=(const SigFd&) = delete;
};

// A descriptor on the file a process runs (img), now that its path names another: for self
// queries borrows img.fd directly (no F_DUPFD, immune to EMFILE); for remote processes uses
// pidfd_getfd or /proc/<pid>/fd/<n>.
SigFd open_image(const proc::ExecImage& img, const FileId& want) {
  if (img.fd < 0 || img.host_pid <= 0) return {-1, false, EBADF};
  if (img.host_pid == getpid()) {
    struct stat st;
    if (fstat(img.fd, &st) != 0) return {-1, false, errno ? errno : EIO};
    if (want.ino != 0 && !(file_id(st) == want)) return {-1, false, ENOENT};
    return {img.fd, false, 0};
  }
  int fd = pidfd::duplicate(img.host_pid, img.fd);
  int open_err = errno;
  if (fd < 0) {
    char p[64];
    path::format_proc_pid_fd(p, sizeof p, img.host_pid, img.fd);
    fd = open(p, O_RDONLY | O_CLOEXEC);
    open_err = errno;
  }
  if (fd < 0) return {-1, false, open_err ? open_err : EIO};
  struct stat st;
  if (fstat(fd, &st) != 0) {
    const int e = errno ? errno : EIO;
    close(fd);
    return {-1, false, e};
  }
  if (want.ino != 0 && !(file_id(st) == want)) {
    close(fd);
    return {-1, false, ENOENT};
  }
  return {fd, true, 0};
}

Sig* find(CacheState* st, uint32_t h, const char* guest_path, const FileId& file) {
  for (int i = 0; i < st->count; ++i) {
    Sig& c = st->slots[i];
    const char* p = sig_path(st, c);
    if (c.hash == h && c.file == file && p && strcmp(p, guest_path) == 0) return &c;
  }
  return nullptr;
}

// Acquires a validated fd for reading `want`. For self queries, borrows img->fd directly
// first so deferred CDHash/BLOB reads still succeed even when the guest fd table is full.
SigFd acquire_sig_fd(const char* guest_path, const proc::ExecImage* img, const FileId& want) {
  if (img && img->fd >= 0 && img->host_pid == getpid()) {
    SigFd self_fd = open_image(*img, want);
    if (self_fd.fd >= 0) return self_fd;
  }
  int open_err = 0;
  char hp[path::kMax];
  if (path::resolve(guest_path, true, hp) == 0) {
    int fd = open(hp, O_RDONLY | O_CLOEXEC);
    if (fd >= 0) {
      struct stat st;
      if (want.ino == 0 || (fstat(fd, &st) == 0 && file_id(st) == want)) return {fd, true, 0};
      close(fd);
    } else {
      open_err = errno;
    }
  }
  if (img && want.ino) {
    SigFd img_fd = open_image(*img, want);
    if (img_fd.fd >= 0) return img_fd;
    if (!open_err) open_err = img_fd.err;
  }
  return {-1, false, open_err ? open_err : EIO};
}

// The signature of the executable at guest_path, or, given img, of the file a process
// started from it runs (which may since have been replaced at that path).
Sig* sig_of(const char* guest_path, const proc::ExecImage* img = nullptr) {
  CacheState* cache = ensure_cache();
  const uint32_t h = path_hash(guest_path);
  const FileId ran = img ? FileId{img->dev, img->ino, img->size, img->mtime_ns} : FileId{};
  if (ran.ino)
    if (Sig* c = find(cache, h, guest_path, ran)) return c;
  char hp[path::kMax];
  const bool resolved = path::resolve(guest_path, true, hp) == 0;
  struct stat st;
  FileId now = {};
  if (resolved && stat(hp, &st) == 0) now = file_id(st);
  SigFd sfd(-1, false, 0);
  if (ran.ino && !(ran == now)) {
    sfd = open_image(*img, ran);
    if (sfd.fd >= 0) now = ran;
    else  // answered from the file now at the path, as before images were tracked
      ILOG(kMissing, "csops: %s was replaced, and the old file host pid %d runs cannot be read",
           guest_path, img->host_pid);
  }
  if (sfd.fd < 0) {
    if (Sig* c = find(cache, h, guest_path, now)) return c;
    if (img && img->fd >= 0 && img->host_pid == getpid() && now.ino) {
      sfd = open_image(*img, now);
    }
    if (sfd.fd < 0 && resolved) {
      int fd = open(hp, O_RDONLY | O_CLOEXEC);
      if (fd >= 0) {
        sfd = SigFd(fd, true, 0);
        if (fstat(fd, &st) == 0) now = file_id(st);
      }
    }
  }
  codesign_parse::ParsedSig tmp{};
  if (sfd.fd >= 0) {
    codesign_parse::parse_macho_signature(sfd.fd, &tmp, /*eager_cdhash=*/false,
                                          /*keep_superblob=*/false);
  }
  const size_t path_len = strlen(guest_path) + 1;
  const size_t need = align8(path_len) + align8(tmp.ents_len) + align8(tmp.der_len);
  const size_t used = cache->pool_used ? align8(cache->pool_used) : 8u;
  if (need <= kPoolCap && used > kPoolCap - need) {
    reset_cache_locked(cache);
  }
  const int idx = cache->next++ % kCache;
  if (cache->count < kCache) ++cache->count;
  Sig& s = cache->slots[idx];
  s = {};
  s.parsed = tmp;
  s.parsed.superblob = nullptr;
  s.parsed.ents = nullptr;
  s.parsed.der = nullptr;
  s.hash = h;
  s.file = now;
  s.path_off = alloc_in_pool(cache, guest_path, path_len);
  if (tmp.ents && tmp.ents_len) {
    s.ents_off = alloc_in_pool(cache, tmp.ents, tmp.ents_len);
    if (!s.ents_off) s.parsed.ents_len = 0;
  }
  if (tmp.der && tmp.der_len) {
    s.der_off = alloc_in_pool(cache, tmp.der, tmp.der_len);
    if (!s.der_off) s.parsed.der_len = 0;
  }
  codesign_parse::free_parsed_sig(&tmp);
  return &s;
}

int copy_token(const void* start, uint32_t length, uint64_t usize, uint64_t uaddr) {
  uint8_t fake[8] = {};
  if (usize < 8) return d::ERANGE_;
  if (!start) {
    memcpy(reinterpret_cast<void*>(uaddr), fake, 8);
    return 0;
  }
  if (usize < length) {
    uint32_t l = __builtin_bswap32(length);
    memcpy(fake + 4, &l, 4);
    memcpy(reinterpret_cast<void*>(uaddr), fake, 8);
    return d::ERANGE_;
  }
  memcpy(reinterpret_cast<void*>(uaddr), start, length);
  return 0;
}

}  // namespace

void codesign_before_fork() { g_sig_mu.lock(); }

void codesign_after_fork(bool child) {
  if (!child) {
    g_sig_mu.unlock();
    return;
  }
  new (&g_sig_mu) Lock();
  if (g_state && !g_cache_wipe_on_fork) reset_cache_locked(g_state);
}

// The value of an entitlement in a program's signature, read from the XML form
// (<key>NAME</key> followed by the value): "" when the entitlement is absent or false, the
// text of its first string when it is a string or a list of strings, "true" otherwise.
bool entitlement(const char* guest_path, const char* key, char* out, size_t cap) {
  out[0] = 0;
  // Asked of this process's own executable (its exec, its MIG calls): the file it runs.
  proc::ExecImage img;
  char own[path::kMax];
  const bool self = proc::image_of(proc::self_pid(), own, sizeof own, &img) && strcmp(own, guest_path) == 0;
  Hold lock(g_sig_mu);
  const Sig* s = sig_of(guest_path, self ? &img : nullptr);
  const uint8_t* ents = sig_ents(g_state, *s);
  if (!ents || s->parsed.ents_len <= 8) return false;
  char want[200];
  int n = snprintf(want, sizeof want, "<key>%s</key>", key);
  const char* p = static_cast<const char*>(memmem(ents + 8, s->parsed.ents_len - 8, want, static_cast<size_t>(n)));
  if (!p) return false;
  const char* end = reinterpret_cast<const char*>(ents) + s->parsed.ents_len;
  p += n;
  auto skip = [&](const char* tag) {
    while (p < end && (*p == ' ' || *p == '\n' || *p == '\t' || *p == '\r')) ++p;
    size_t len = strlen(tag);
    if (static_cast<size_t>(end - p) < len || memcmp(p, tag, len)) return false;
    p += len;
    return true;
  };
  if (skip("<false/>")) return false;
  skip("<array>");
  if (skip("<string>")) {
    const char* e = static_cast<const char*>(memmem(p, static_cast<size_t>(end - p), "</string>", 9));
    size_t len = e ? static_cast<size_t>(e - p) : 0;
    if (len >= cap) len = cap - 1;
    memcpy(out, p, len);
    out[len] = 0;
  } else {
    snprintf(out, cap, "true");
  }
  return true;
}

// csops(pid, ops, useraddr, usersize) / csops_audittoken(..., token)
Sys csops(Ctx&, const uint64_t* a) {
  int32_t pid = static_cast<int32_t>(a[0]);
  uint32_t ops = static_cast<uint32_t>(a[1]);
  uint64_t uaddr = a[2], usize = a[3];
  char gpath[path::kMax];
  proc::ExecImage img;
  if (!proc::image_of(pid ? pid : proc::self_pid(), gpath, sizeof gpath, &img)) return Sys::fail(d::ESRCH_);
  switch (ops) {
    case 0: {  // STATUS: as a hardened, validated platform binary: CS_VALID, HARD, KILL,
               // RESTRICT, ENFORCEMENT, REQUIRE_LV, ENTITLEMENTS_VALIDATED, DYLD_PLATFORM,
               // PLATFORM_BINARY, SIGNED (daemons trust entitlements only when validated)
      uint32_t flags = 0x1 | 0x100 | 0x200 | 0x800 | 0x1000 | 0x2000 | 0x4000 | 0x2000000 | 0x4000000 | 0x20000000;
      if (usize >= 4) memcpy(reinterpret_cast<void*>(uaddr), &flags, 4);
      return Sys::ok();
    }
    case 5: {  // CDHASH
      if (usize < 20) return Sys::fail(d::ERANGE_);
      Hold lock(g_sig_mu);
      Sig* s = sig_of(gpath, &img);
      if (!s->parsed.has_cdhash && s->parsed.cd_pending) {
        SigFd sfd = acquire_sig_fd(gpath, &img, s->file);
        auto res = codesign_parse::ensure_cdhash_status(&s->parsed, sfd.fd);
        if (res == codesign_parse::CdhashResult::kIoError) {
          int e = sfd.fd < 0 ? sfd.err : (errno ? errno : EIO);
          return Sys::fail(d::err(e));
        }
      }
      if (s->parsed.has_cdhash) memcpy(reinterpret_cast<void*>(uaddr), s->parsed.cdhash, 20);
      else memset(reinterpret_cast<void*>(uaddr), 0, 20);
      return Sys::ok();
    }
    case 6: {  // PIDOFFSET: Mach-O slice offset inside a fat binary (off_t)
      if (usize < 8) return Sys::fail(d::ERANGE_);
      Hold lock(g_sig_mu);
      const Sig* s = sig_of(gpath, &img);
      uint64_t off = s->parsed.slice_offset;
      memcpy(reinterpret_cast<void*>(uaddr), &off, 8);
      return Sys::ok();
    }
    case 10: {  // BLOB: embedded CS_SuperBlob (0xfade0cc0)
      Hold lock(g_sig_mu);
      const Sig* s = sig_of(gpath, &img);
      if (s->parsed.superblob_len == 0) return Sys::fail(d::ENOENT_);
      if (usize < 8) return Sys::fail(d::ERANGE_);
      if (usize < s->parsed.superblob_len) {
        uint8_t fake[8] = {};
        uint32_t l = __builtin_bswap32(s->parsed.superblob_len);
        memcpy(fake + 4, &l, 4);
        memcpy(reinterpret_cast<void*>(uaddr), fake, 8);
        return Sys::fail(d::ERANGE_);
      }
      SigFd sfd = acquire_sig_fd(gpath, &img, s->file);
      uint8_t* blob = nullptr;
      int io_err = 0;
      bool ok = codesign_parse::read_superblob(sfd.fd, s->parsed, &blob, &io_err);
      if (!ok) {
        int e = sfd.fd < 0 ? sfd.err : (io_err ? io_err : EIO);
        return Sys::fail(d::err(e));
      }
      int e = copy_token(blob, s->parsed.superblob_len, usize, uaddr);
      free(blob);
      return e ? Sys::fail(e) : Sys::ok();
    }
    case 7: case 16: {  // ENTITLEMENTS_BLOB, DER_ENTITLEMENTS_BLOB
      Hold lock(g_sig_mu);
      const Sig* s = sig_of(gpath, &img);
      int e = ops == 7 ? copy_token(sig_ents(g_state, *s), s->parsed.ents_len, usize, uaddr)
                       : copy_token(sig_der(g_state, *s), s->parsed.der_len, usize, uaddr);
      return e ? Sys::fail(e) : Sys::ok();
    }
    case 11: case 14: {  // IDENTITY, TEAMID
      Hold lock(g_sig_mu);
      const Sig* s = sig_of(gpath, &img);
      const char* id = ops == 11 ? s->parsed.ident : s->parsed.team;
      if (!id[0]) return Sys::fail(d::ENOENT_);
      if (usize < 8) return Sys::fail(d::ERANGE_);
      uint32_t idlen = static_cast<uint32_t>(strlen(id)) + 1, len = idlen + 8;
      uint8_t fake[8] = {};
      uint32_t l = __builtin_bswap32(len);
      memcpy(fake + 4, &l, 4);
      memcpy(reinterpret_cast<void*>(uaddr), fake, 8);
      if (usize < len) return Sys::fail(d::ERANGE_);
      memcpy(reinterpret_cast<uint8_t*>(uaddr) + 8, id, idlen);
      return Sys::ok();
    }
    case 17: {  // VALIDATION_CATEGORY: platform
      uint32_t cat = 1;
      if (usize >= 4) memcpy(reinterpret_cast<void*>(uaddr), &cat, 4);
      return Sys::ok();
    }
    case 1: case 2: case 3: case 8: case 9: case 12: case 13: case 15:
      return Sys::ok();  // mark/clear operations
    default:
      ILOG(kMissing, "csops op %u", ops);
      return Sys::fail(d::EINVAL_);
  }
}

}  // namespace idroid::trap
