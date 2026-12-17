// SPDX-License-Identifier: GPL-3.0-or-later

// H.264 encoder for the simulated iPhone. VideoToolbox gives this object the
// camera's frames, Android's hardware MediaCodec compresses them
// (app/.../VideoEncoderLink.java). Same rules as avc.cpp: the callbacks run on
// guest threads with guest TLS, so this translation unit stays freestanding: no
// host system calls, C++ runtime initialization or host allocator.
//
// ABI of the 24B156 cache (read from VideoToolbox, H264SW.videocodec and
// AppleVideoEncoder): VTRegisterVideoEncoderWithInfo(codec, info, factory),
// factory(codec, allocator, out), and after the CMBaseClass an encoder class of
// version, startSession(encoder, session, CMVideoDimensions), encodeFrame(encoder,
// token, image, &pts, &duration, options, &infoFlags), completeFrames(encoder,
// &until) and copySupportedPropertyDictionary(encoder, &out).
//
// The guest's software encoder (H264SW) lives inside this one. It keeps the
// properties the session sets, and takes the whole session over when Android
// cannot encode the first frame. Frames are emitted only after the lock is
// released: an output callback may call back into the session.
#include "avc.h"

namespace idroid::avc {
namespace {
using Ref = void*;
using Size = unsigned long;
struct Dimensions {
  int width, height;
};
struct Time {
  long long value;
  int timescale;
  unsigned flags;
  long long epoch;
};
struct Timing {
  Time duration, pts, dts;
};

constexpr int kPropertyNotSupported = -12900, kParam = -12902, kMalfunction = -12912;
constexpr unsigned k420v = 0x34323076, k420f = 0x34323066;
constexpr unsigned kAsynchronous = 1, kDropped = 2;
constexpr unsigned kCapacity = 64, kMaxSample = 16u << 20, kMaxSet = 4096;
constexpr Size kChunk = 256 * 1024;
constexpr uint32_t kMagic = 0x49414531;  // IAE1
enum : uint32_t { kFrame = 1, kComplete = 2 };
enum : uint32_t { kEnd = 0, kSets = 1, kOutput = 2, kLost = 3 };

using Factory = int (*)(unsigned, Ref, Ref*);

template <class F>
F symbol(const char* name) {
  auto resolve = reinterpret_cast<Ref (*)(Ref, const char*)>(active.resolve);
  return reinterpret_cast<F>(resolve(reinterpret_cast<Ref>(-2), name));  // RTLD_DEFAULT
}

struct Base {
  Size version, size;
  Ref equal;
  int (*invalidate)(Ref);
  void (*finalize)(Ref);
  Ref description;
  int (*copyProperty)(Ref, Ref, Ref, Ref*);
  int (*setProperty)(Ref, Ref, Ref);
  Ref barrier, protocols;
};
struct Class {
  Size version;
  int (*startSession)(Ref, Ref, Dimensions);
  int (*encodeFrame)(Ref, Ref, Ref, const Time*, const Time*, Ref, unsigned*);
  int (*completeFrames)(Ref, const Time*);
  int (*copySupported)(Ref, Ref*);
  Ref setProperties, copySerializable, prepare, reserved[6];
};
struct Table {
  Ref reserved;
  const Base* base;
  const Class* encoder;
};
struct Encoder;

struct Api {
  int (*open)(const char*, int);
  long (*send)(int, const void*, Size, int);
  long (*read)(int, void*, Size);
  int (*close)(int);
  int (*shutdown)(int, int);
  Ref (*malloc)(Size);
  void (*free)(Ref);
  Ref (*CFRetain)(Ref);
  void (*CFRelease)(Ref);
  Size (*CFGetTypeID)(Ref);
  Size (*CFNumberGetTypeID)();
  Size (*CFStringGetTypeID)();
  Size (*CFBooleanGetTypeID)();
  uint8_t (*CFNumberGetValue)(Ref, long, void*);
  Ref (*CFNumberCreate)(Ref, long, const void*);
  uint8_t (*CFStringGetCString)(Ref, char*, long, uint32_t);
  uint8_t (*CFBooleanGetValue)(Ref);
  Ref (*CFDictionaryCreate)(Ref, Ref*, Ref*, long, Ref, Ref);
  Ref (*CFDictionaryGetValue)(Ref, Ref);
  void (*CFDictionarySetValue)(Ref, Ref, Ref);
  Ref (*CFArrayCreate)(Ref, Ref*, long, Ref);
  Ref (*CFArrayGetValueAtIndex)(Ref, long);
  Ref kCFTypeDictionaryKeyCallBacks, kCFTypeDictionaryValueCallBacks, kCFTypeArrayCallBacks;
  Ref *kCFBooleanTrue, *kCFBooleanFalse;
  Ref* kCVPixelBufferPixelFormatTypeKey;
  unsigned (*CVPixelBufferGetPixelFormatType)(Ref);
  Size (*CVPixelBufferGetPlaneCount)(Ref);
  Size (*CVPixelBufferGetWidth)(Ref);
  Size (*CVPixelBufferGetHeight)(Ref);
  int (*CVPixelBufferLockBaseAddress)(Ref, Size);
  int (*CVPixelBufferUnlockBaseAddress)(Ref, Size);
  uint8_t* (*CVPixelBufferGetBaseAddressOfPlane)(Ref, Size);
  Size (*CVPixelBufferGetBytesPerRowOfPlane)(Ref, Size);
  int (*CMDerivedObjectCreate)(Ref, const Table*, Ref, Ref*);
  Encoder* (*CMBaseObjectGetDerivedStorage)(Ref);
  const Table* (*CMBaseObjectGetVTable)(Ref);
  int (*CMBlockBufferCreateWithMemoryBlock)(Ref, Ref, Size, Ref, Ref, Size, Size, uint32_t, Ref*);
  int (*CMBlockBufferGetDataPointer)(Ref, Size, Size*, Size*, char**);
  int (*CMSampleBufferCreateReady)(Ref, Ref, Ref, long, long, const Timing*, long, const Size*, Ref*);
  Ref (*CMSampleBufferGetSampleAttachmentsArray)(Ref, uint8_t);
  int (*CMVideoFormatDescriptionCreateFromH264ParameterSets)(Ref, Size, const uint8_t* const*, const Size*, int,
                                                            Ref*);
  Ref *kCMSampleAttachmentKey_NotSync, *kCMSampleAttachmentKey_DependsOnOthers;
  Ref (*VTVideoEncoderGetClassID)();
  int (*VTEncoderSessionSetPixelBufferAttributes)(Ref, Ref);
  int (*VTEncoderSessionEmitEncodedFrame)(Ref, Ref, int, unsigned, Ref);
  // Optional: a missing key only means its default.
  Ref *kAverageBitRate, *kExpectedFrameRate, *kMaxKeyFrameInterval, *kMaxKeyFrameIntervalDuration;
  Ref *kProfileLevel, *kForceKeyFrame;
  // Optional: the encoder's timings for Android's log (zero without it).
  uint64_t (*clock_gettime_nsec_np)(int);

  bool load() {
#define RESOLVE(fn) \
  if (!(fn = symbol<decltype(fn)>(#fn))) return false
    RESOLVE(open);
    RESOLVE(send);
    RESOLVE(read);
    RESOLVE(close);
    RESOLVE(shutdown);
    RESOLVE(malloc);
    RESOLVE(free);
    RESOLVE(CFRetain);
    RESOLVE(CFRelease);
    RESOLVE(CFGetTypeID);
    RESOLVE(CFNumberGetTypeID);
    RESOLVE(CFStringGetTypeID);
    RESOLVE(CFBooleanGetTypeID);
    RESOLVE(CFNumberGetValue);
    RESOLVE(CFNumberCreate);
    RESOLVE(CFStringGetCString);
    RESOLVE(CFBooleanGetValue);
    RESOLVE(CFDictionaryCreate);
    RESOLVE(CFDictionaryGetValue);
    RESOLVE(CFDictionarySetValue);
    RESOLVE(CFArrayCreate);
    RESOLVE(CFArrayGetValueAtIndex);
    RESOLVE(kCFTypeDictionaryKeyCallBacks);
    RESOLVE(kCFTypeDictionaryValueCallBacks);
    RESOLVE(kCFTypeArrayCallBacks);
    RESOLVE(kCFBooleanTrue);
    RESOLVE(kCFBooleanFalse);
    RESOLVE(kCVPixelBufferPixelFormatTypeKey);
    RESOLVE(CVPixelBufferGetPixelFormatType);
    RESOLVE(CVPixelBufferGetPlaneCount);
    RESOLVE(CVPixelBufferGetWidth);
    RESOLVE(CVPixelBufferGetHeight);
    RESOLVE(CVPixelBufferLockBaseAddress);
    RESOLVE(CVPixelBufferUnlockBaseAddress);
    RESOLVE(CVPixelBufferGetBaseAddressOfPlane);
    RESOLVE(CVPixelBufferGetBytesPerRowOfPlane);
    RESOLVE(CMDerivedObjectCreate);
    RESOLVE(CMBaseObjectGetDerivedStorage);
    RESOLVE(CMBaseObjectGetVTable);
    RESOLVE(CMBlockBufferCreateWithMemoryBlock);
    RESOLVE(CMBlockBufferGetDataPointer);
    RESOLVE(CMSampleBufferCreateReady);
    RESOLVE(CMSampleBufferGetSampleAttachmentsArray);
    RESOLVE(CMVideoFormatDescriptionCreateFromH264ParameterSets);
    RESOLVE(kCMSampleAttachmentKey_NotSync);
    RESOLVE(kCMSampleAttachmentKey_DependsOnOthers);
    RESOLVE(VTVideoEncoderGetClassID);
    RESOLVE(VTEncoderSessionSetPixelBufferAttributes);
    RESOLVE(VTEncoderSessionEmitEncodedFrame);
#undef RESOLVE
    kAverageBitRate = symbol<Ref*>("kVTCompressionPropertyKey_AverageBitRate");
    kExpectedFrameRate = symbol<Ref*>("kVTCompressionPropertyKey_ExpectedFrameRate");
    kMaxKeyFrameInterval = symbol<Ref*>("kVTCompressionPropertyKey_MaxKeyFrameInterval");
    kMaxKeyFrameIntervalDuration = symbol<Ref*>("kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration");
    kProfileLevel = symbol<Ref*>("kVTCompressionPropertyKey_ProfileLevel");
    kForceKeyFrame = symbol<Ref*>("kVTEncodeFrameOptionKey_ForceKeyFrame");
    clock_gettime_nsec_np = symbol<decltype(clock_gettime_nsec_np)>("clock_gettime_nsec_np");
    return *kCFBooleanTrue && *kCFBooleanFalse && *kCVPixelBufferPixelFormatTypeKey &&
           *kCMSampleAttachmentKey_NotSync && *kCMSampleAttachmentKey_DependsOnOthers;
  }
};

struct Pending {
  Ref token;
  Time pts, duration;
  unsigned tag;
};

// What one call hands to the session once the lock is released.
struct Ready {
  Ref token, sample;
  int status;
  unsigned flags;
};
struct Batch {
  Ready item[kCapacity + 1];
  unsigned count;
  void add(Ref token, Ref sample, int status, unsigned flags) {
    if (count < kCapacity + 1) item[count++] = {token, sample, status, flags};
  }
};

Encoder* (*g_storage)(Ref);

struct Encoder {
  Api api;
  Ref inner, session, format;
  const Table* innerTable;
  Dimensions dims;
  int fd;
  bool stopped, changingFd, busy, configured, fallback, broken;
  unsigned width, height, submitted, inFlight;
  long long lastMicros;
  // The last frame's timings, told with the next (frame header flags): lock, copy and send, reply.
  uint64_t lockNs, sendNs, waitNs;
  uint8_t *chunk, *sps, *pps;
  Size spsSize, ppsSize;
  Pending pending[kCapacity];

  void lock() {
    while (__atomic_test_and_set(&busy, __ATOMIC_ACQUIRE)) asm volatile("yield");
  }
  void unlock() { __atomic_clear(&busy, __ATOMIC_RELEASE); }
  void lockFd() {
    while (__atomic_test_and_set(&changingFd, __ATOMIC_ACQUIRE)) asm volatile("yield");
  }
  void unlockFd() { __atomic_clear(&changingFd, __ATOMIC_RELEASE); }
  bool cancelled() const { return __atomic_load_n(&stopped, __ATOMIC_ACQUIRE); }
  void stop() {
    __atomic_store_n(&stopped, true, __ATOMIC_RELEASE);
    lockFd();
    if (fd >= 0) api.shutdown(fd, 2);  // SHUT_RDWR wakes a blocked transfer
    unlockFd();
  }
  void closeFd() {
    lockFd();
    int old = fd;
    fd = -1;
    unlockFd();
    if (old >= 0) api.close(old);
  }

  bool writeAll(const void* data, Size left) {
    auto p = static_cast<const uint8_t*>(data);
    while (left) {
      long n = api.send(fd, p, left, 0);
      if (n <= 0) return false;
      left -= n;
      p += n;
    }
    return true;
  }
  bool readAll(void* data, Size left) {
    auto p = static_cast<uint8_t*>(data);
    while (left) {
      long n = api.read(fd, p, left);
      if (n <= 0) return false;
      left -= n;
      p += n;
    }
    return true;
  }
  bool put(uint32_t v) {
    v = __builtin_bswap32(v);
    return writeAll(&v, 4);
  }
  bool get(uint32_t& v) {
    if (!readAll(&v, 4)) return false;
    v = __builtin_bswap32(v);
    return true;
  }

  // The session's properties live in the software encoder.
  bool number(Ref* key, double& out) {
    if (!key || !*key || !innerTable->base->copyProperty) return false;
    Ref v = nullptr;
    if (innerTable->base->copyProperty(inner, *key, nullptr, &v) || !v) return false;
    bool ok = api.CFGetTypeID(v) == api.CFNumberGetTypeID() && api.CFNumberGetValue(v, 13, &out);  // double
    api.CFRelease(v);
    return ok;
  }
  unsigned profile() {
    Ref v = nullptr;
    if (!api.kProfileLevel || !*api.kProfileLevel || !innerTable->base->copyProperty ||
        innerTable->base->copyProperty(inner, *api.kProfileLevel, nullptr, &v) || !v)
      return 100;
    char name[64] = {};
    bool text = api.CFGetTypeID(v) == api.CFStringGetTypeID() &&
                api.CFStringGetCString(v, name, sizeof name, 0x08000100u);  // UTF-8
    api.CFRelease(v);
    if (!text) return 100;
    auto starts = [&](const char* prefix) {
      for (Size i = 0; prefix[i]; i++)
        if (name[i] != prefix[i]) return false;
      return true;
    };
    if (starts("H264_Baseline") || starts("H264_ConstrainedBaseline")) return 66;
    if (starts("H264_Main")) return 77;
    return 100;
  }

  bool setup(Ref image) {
    unsigned format = api.CVPixelBufferGetPixelFormatType(image);
    if (format != k420v && format != k420f) return false;
    if (dims.width < 64 || dims.height < 64 || dims.width > 4096 || dims.height > 4096 ||
        ((dims.width | dims.height) & 1))
      return false;
    width = dims.width;
    height = dims.height;
    double bitrate = 0, fps = 0, frames = 0, seconds = 0;
    number(api.kAverageBitRate, bitrate);
    number(api.kExpectedFrameRate, fps);
    number(api.kMaxKeyFrameInterval, frames);
    number(api.kMaxKeyFrameIntervalDuration, seconds);
    if (!(fps >= 1 && fps <= 240)) fps = 30;
    if (!(bitrate >= 100000)) bitrate = double(width) * height * fps * 0.2;  // ~12 Mbit/s at 1080p30
    if (bitrate > 400e6) bitrate = 400e6;
    double keyMs = seconds > 0 ? seconds * 1000 : frames > 0 ? frames * 1000 / fps : 1000;
    if (keyMs < 1) keyMs = 1;
    if (keyMs > 60000) keyMs = 60000;
    if (!chunk && !(chunk = static_cast<uint8_t*>(api.malloc(kChunk)))) return false;
    fd = api.open(kEncoderDevice, 2);  // O_RDWR
    if (fd < 0) return false;
    uint32_t status = 1;
    if (!put(kMagic) || !put(width) || !put(height) || !put(uint32_t(bitrate)) || !put(uint32_t(fps * 1000)) ||
        !put(uint32_t(keyMs)) || !put(profile()) || !put(format == k420f) || !get(status) || status) {
      closeFd();
      return false;
    }
    return true;
  }

  // Tight NV12 rows: plane 0 is the luma, plane 1 the interleaved chroma.
  bool sendImage(Ref image) {
    if (api.CVPixelBufferGetPlaneCount(image) != 2 || api.CVPixelBufferGetWidth(image) != width ||
        api.CVPixelBufferGetHeight(image) != height)
      return false;
    uint64_t start = now();
    if (api.CVPixelBufferLockBaseAddress(image, 1)) return false;  // read-only
    lockNs = now() - start;
    bool ok = true;
    for (Size plane = 0; plane < 2 && ok; plane++) {
      const uint8_t* src = api.CVPixelBufferGetBaseAddressOfPlane(image, plane);
      Size stride = api.CVPixelBufferGetBytesPerRowOfPlane(image, plane);
      Size rows = plane ? height / 2 : height;
      if (!src || stride < width) {
        ok = false;
      } else if (stride == width) {
        ok = writeAll(src, width * rows);
      } else {
        const Size batch = kChunk / width;
        for (Size row = 0; row < rows && ok;) {
          Size n = rows - row < batch ? rows - row : batch;
          for (Size i = 0; i < n; i++) __builtin_memcpy(chunk + i * width, src + (row + i) * stride, width);
          ok = writeAll(chunk, n * width);
          row += n;
        }
      }
    }
    api.CVPixelBufferUnlockBaseAddress(image, 1);
    return ok;
  }

  bool take(uint32_t tag, Pending& out) {
    Pending& slot = pending[tag % kCapacity];
    if (!tag || slot.tag != tag || !slot.token) return false;
    out = slot;
    slot = {};
    --inFlight;
    return true;
  }

  bool readSets() {
    uint32_t n[2];
    uint8_t* data[2] = {};
    bool ok = true;
    for (int i = 0; i < 2 && ok; i++) {
      ok = get(n[i]) && n[i] >= 2 && n[i] <= kMaxSet && (data[i] = static_cast<uint8_t*>(api.malloc(n[i]))) &&
           readAll(data[i], n[i]);
    }
    Ref next = nullptr;
    if (ok) {
      const uint8_t* sets[2] = {data[0], data[1]};
      Size sizes[2] = {n[0], n[1]};
      ok = !api.CMVideoFormatDescriptionCreateFromH264ParameterSets(nullptr, 2, sets, sizes, 4, &next) && next;
    }
    if (!ok) {
      api.free(data[0]);
      api.free(data[1]);
      return false;
    }
    if (format) api.CFRelease(format);
    format = next;
    api.free(sps);
    api.free(pps);
    sps = data[0];
    pps = data[1];
    spsSize = n[0];
    ppsSize = n[1];
    return true;
  }

  bool readOutput(Batch& out) {
    uint32_t tag, flags, size;
    Pending p;
    if (!get(tag) || !get(flags) || !get(size) || !size || size > kMaxSample || !format || !take(tag, p))
      return false;
    Ref block = nullptr, sample = nullptr;
    char* data = nullptr;
    Size total = 0;
    // kCMBlockBufferAssureMemoryNowFlag: the bytes go straight into the sample's memory.
    bool ok = !api.CMBlockBufferCreateWithMemoryBlock(nullptr, nullptr, size, nullptr, nullptr, 0, size, 1, &block) &&
              block && !api.CMBlockBufferGetDataPointer(block, 0, nullptr, &total, &data) && data &&
              total >= size && readAll(data, size);
    Timing timing{p.duration, p.pts, {}};
    Size sampleSize = size;
    if (ok) ok = !api.CMSampleBufferCreateReady(nullptr, block, format, 1, 1, &timing, 1, &sampleSize, &sample) &&
                 sample;
    if (block) api.CFRelease(block);
    if (!ok) {
      if (sample) api.CFRelease(sample);
      out.add(p.token, nullptr, kMalfunction, kDropped);
      return false;
    }
    bool key = flags & 1;
    Ref attachments = api.CMSampleBufferGetSampleAttachmentsArray(sample, 1);
    Ref entry = attachments ? api.CFArrayGetValueAtIndex(attachments, 0) : nullptr;
    if (entry) {
      Ref value = key ? *api.kCFBooleanFalse : *api.kCFBooleanTrue;
      api.CFDictionarySetValue(entry, *api.kCMSampleAttachmentKey_NotSync, value);
      api.CFDictionarySetValue(entry, *api.kCMSampleAttachmentKey_DependsOnOthers, value);
    }
    out.add(p.token, sample, 0, 0);
    return true;
  }

  // Replies end with kEnd. Android lists frames it lost, in their order.
  bool receive(Batch& out) {
    for (;;) {
      uint32_t type, tag;
      Pending p;
      if (!get(type)) return false;
      if (type == kEnd) return true;
      if (type == kSets) {
        if (!readSets()) return false;
      } else if (type == kLost) {
        if (!get(tag) || !take(tag, p)) return false;
        out.add(p.token, nullptr, 0, kDropped);
      } else if (type != kOutput || !readOutput(out)) {
        return false;
      }
    }
  }

  // The stream has no resynchronization marker: never reuse it after a partial transfer.
  void fail(Batch& out) {
    broken = true;
    stop();
    dropAll(out, kMalfunction);
  }
  void dropAll(Batch& out, int status) {
    for (auto& slot : pending) {
      if (slot.token) out.add(slot.token, nullptr, status, kDropped);
      slot = {};
    }
    inFlight = 0;
  }

  void deliver(Batch& out) {
    for (unsigned i = 0; i < out.count; i++) {
      Ready& r = out.item[i];
      api.VTEncoderSessionEmitEncodedFrame(session, r.token, r.status, r.flags, r.sample);
      if (r.sample) api.CFRelease(r.sample);
    }
    out.count = 0;
  }

  uint64_t now() { return api.clock_gettime_nsec_np ? api.clock_gettime_nsec_np(8) : 0; }  // CLOCK_UPTIME_RAW

  // Bits 4-13: lock, 14-23: copy and send, in 0.1 ms; 24-31: Android's reply, in 0.5 ms.
  static unsigned field(uint64_t ns, uint64_t unit, unsigned bits) {
    uint64_t v = ns / unit, most = (1u << bits) - 1;
    return unsigned(v < most ? v : most);
  }

  static long long micros(const Time* t) {
    if (!t || !(t->flags & 1) || t->timescale <= 0) return -1;
    long long whole = t->value / t->timescale, part = t->value % t->timescale;
    return whole * 1000000 + part * 1000000 / t->timescale;
  }

  int encodeLocked(Ref token, Ref image, const Time* pts, const Time* duration, Ref options, Batch& out,
                   bool& async) {
    unsigned tag = ++submitted;
    if (!tag) tag = ++submitted;
    Pending& slot = pending[tag % kCapacity];
    if (slot.token || inFlight >= kCapacity - 1) return kMalfunction;
    long long at = micros(pts);
    if (at < 0) at = lastMicros + 33333;
    lastMicros = at;
    unsigned flags = 0;
    if (options && api.kForceKeyFrame && *api.kForceKeyFrame) {
      Ref force = api.CFDictionaryGetValue(options, *api.kForceKeyFrame);
      if (force && api.CFGetTypeID(force) == api.CFBooleanGetTypeID() && api.CFBooleanGetValue(force)) flags |= 1;
    }
    Time none{};
    slot = {token, pts ? *pts : none, duration ? *duration : none, tag};
    ++inFlight;
    flags |= field(lockNs, 100000, 10) << 4 | field(sendNs > lockNs ? sendNs - lockNs : 0, 100000, 10) << 14 |
             field(waitNs, 500000, 8) << 24;
    uint32_t header[5] = {kFrame, tag, flags, uint32_t(uint64_t(at) >> 32), uint32_t(at)};
    for (auto& word : header) word = __builtin_bswap32(word);
    uint64_t start = now();
    lockNs = 0;
    bool sent = writeAll(header, sizeof header) && sendImage(image);
    uint64_t done = now();
    if (!sent || !receive(out)) {
      fail(out);
      return kMalfunction;
    }
    sendNs = done - start;
    waitNs = now() - done;
    async = pending[tag % kCapacity].tag == tag;
    return 0;
  }
};

Encoder& encoder(Ref obj) { return *g_storage(obj); }

int invalidate(Ref obj) {
  Encoder& e = encoder(obj);
  e.stop();
  if (e.fallback && e.innerTable->base->invalidate) e.innerTable->base->invalidate(e.inner);
  return 0;
}

void finalize(Ref obj) {
  Encoder& e = encoder(obj);
  e.closeFd();
  e.api.free(e.chunk);
  e.api.free(e.sps);
  e.api.free(e.pps);
  if (e.format) e.api.CFRelease(e.format);
  if (e.inner) e.api.CFRelease(e.inner);
}

int copyProperty(Ref obj, Ref key, Ref allocator, Ref* out) {
  Encoder& e = encoder(obj);
  auto f = e.innerTable->base->copyProperty;
  return f ? f(e.inner, key, allocator, out) : kPropertyNotSupported;
}

int setProperty(Ref obj, Ref key, Ref value) {
  Encoder& e = encoder(obj);
  auto f = e.innerTable->base->setProperty;
  return f ? f(e.inner, key, value) : kPropertyNotSupported;
}

int copySupported(Ref obj, Ref* out) {
  Encoder& e = encoder(obj);
  auto f = e.innerTable->encoder->copySupported;
  return f ? f(e.inner, out) : kPropertyNotSupported;
}

int start(Ref obj, Ref session, Dimensions dims) {
  Encoder& e = encoder(obj);
  if (e.session || e.cancelled() || !session) return kParam;
  e.session = session;
  e.dims = dims;
  // NV12 in either range. VideoToolbox converts other images before encodeFrame.
  Api& a = e.api;
  unsigned codes[2] = {k420v, k420f};
  Ref formats[2] = {a.CFNumberCreate(nullptr, 3, &codes[0]), a.CFNumberCreate(nullptr, 3, &codes[1])};
  Ref list = formats[0] && formats[1] ? a.CFArrayCreate(nullptr, formats, 2, a.kCFTypeArrayCallBacks) : nullptr;
  Ref key = *a.kCVPixelBufferPixelFormatTypeKey;
  Ref attrs = list ? a.CFDictionaryCreate(nullptr, &key, &list, 1, a.kCFTypeDictionaryKeyCallBacks,
                                          a.kCFTypeDictionaryValueCallBacks)
                   : nullptr;
  for (Ref r : formats)
    if (r) a.CFRelease(r);
  if (list) a.CFRelease(list);
  if (!attrs) return kMalfunction;
  int rc = a.VTEncoderSessionSetPixelBufferAttributes(session, attrs);
  a.CFRelease(attrs);
  return rc;
}

int encode(Ref obj, Ref token, Ref image, const Time* pts, const Time* duration, Ref options, unsigned* info) {
  Encoder& e = encoder(obj);
  if (info) *info = 0;
  if (__atomic_load_n(&e.fallback, __ATOMIC_ACQUIRE))
    return e.innerTable->encoder->encodeFrame(e.inner, token, image, pts, duration, options, info);
  if (!image || !e.session) return kParam;
  e.lock();
  if (!e.configured && !e.fallback && !e.broken && !e.cancelled()) {
    if (e.setup(image)) {
      e.configured = true;
    } else {
      // Android cannot take this stream: the software encoder does it all.
      int rc = e.innerTable->encoder->startSession(e.inner, e.session, e.dims);
      if (!rc) __atomic_store_n(&e.fallback, true, __ATOMIC_RELEASE);
      e.unlock();
      return rc ? rc : e.innerTable->encoder->encodeFrame(e.inner, token, image, pts, duration, options, info);
    }
  }
  if (e.broken || e.cancelled() || !e.configured) {
    e.unlock();
    return kMalfunction;
  }
  Batch out;
  out.count = 0;
  bool async = false;
  int rc = e.encodeLocked(token, image, pts, duration, options, out, async);
  e.unlock();
  e.deliver(out);
  if (info && !rc && async) *info = kAsynchronous;
  return rc;
}

int complete(Ref obj, const Time* until) {
  Encoder& e = encoder(obj);
  if (__atomic_load_n(&e.fallback, __ATOMIC_ACQUIRE))
    return e.innerTable->encoder->completeFrames(e.inner, until);
  Batch out;
  out.count = 0;
  int rc = 0;
  e.lock();
  if (e.configured && !e.broken && e.inFlight) {
    if (e.cancelled() || !e.put(kComplete) || !e.receive(out)) {
      e.fail(out);
      rc = kMalfunction;
    }
  }
  e.dropAll(out, rc);
  e.unlock();
  e.deliver(out);
  return rc;
}

constexpr Base kBase = {1,       sizeof(Encoder), nullptr, invalidate, finalize,
                        nullptr, copyProperty,    setProperty, nullptr, nullptr};
constexpr Class kClass = {2, start, encode, complete, copySupported, nullptr, nullptr, nullptr, {}};
constexpr Table kTable = {nullptr, &kBase, &kClass};
}  // namespace

int create_encoder(unsigned codec, void* allocator, void** out) {
  auto original = reinterpret_cast<Factory>(active.enc_factory);
  if (!original) return kMalfunction;
  Api api;
  if (!api.load()) return original(codec, allocator, out);
  Ref inner = nullptr;
  int rc = original(codec, allocator, &inner);
  if (rc || !inner) return rc ? rc : kMalfunction;
  const Table* table = api.CMBaseObjectGetVTable(inner);
  if (!table || !table->base || !table->encoder || !table->encoder->startSession || !table->encoder->encodeFrame ||
      !table->encoder->completeFrames) {
    *out = inner;  // an unknown layout: the software encoder alone
    return 0;
  }
  rc = api.CMDerivedObjectCreate(allocator, &kTable, api.VTVideoEncoderGetClassID(), out);
  if (rc) {
    api.CFRelease(inner);
    return rc;
  }
  g_storage = api.CMBaseObjectGetDerivedStorage;
  Encoder* e = api.CMBaseObjectGetDerivedStorage(*out);
  *e = {};
  e->api = api;
  e->inner = inner;
  e->innerTable = table;
  e->fd = -1;
  return 0;
}
}  // namespace idroid::avc
