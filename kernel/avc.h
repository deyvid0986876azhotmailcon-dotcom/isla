// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <atomic>
#include <cstdint>
#include <cstring>

namespace idroid::avc {
inline constexpr unsigned kAvc = 1, kHevc = 2;
// Reject the old unqualified acknowledgement (1) on a mixed-version reattach.
constexpr bool admitted(uint8_t reply, unsigned codec) {
  return (reply & ~(kAvc | kHevc)) == 0x80 && (reply & codec);
}
inline unsigned requested = 0;
inline std::atomic<unsigned> registered{0};
inline std::atomic<int> mac_reg_state{0};  // 0 = uninit, 1 = registering, 2 = done
inline std::atomic<bool> ios_hevc_hooked{false};
inline constexpr char kService[] = "/usr/libexec/videocodecd";
inline constexpr char kMacWebKitGpuSuffix[] =
    "/WebKit.framework/Versions/A/XPCServices/com.apple.WebKit.GPU.xpc/Contents/MacOS/com.apple.WebKit.GPU";
inline constexpr char kDevice[] = "/dev/idroid-avc";
inline constexpr char kHevcDevice[] = "/dev/idroid-hevc";
// The H.264 encoder (avcenc.cpp) replaces the guest's software one in the camera
// daemon and in the remote compression server.
inline bool enc_requested = false;
inline std::atomic<bool> enc_registered{false};
inline constexpr char kCameraService[] = "/usr/libexec/cameracaptured";
inline constexpr char kEncoderDevice[] = "/dev/idroid-avcenc";
inline bool is_encoder_service(const char* exe) {
  return exe && (!strcmp(exe, kService) || !strcmp(exe, kCameraService));
}

inline bool is_mac_service(const char* exe) {
  if (!exe) return false;
  const size_t n = strlen(exe), s = sizeof(kMacWebKitGpuSuffix) - 1;
  return n >= s && !strcmp(exe + n - s, kMacWebKitGpuSuffix);
}

inline bool is_service(const char* exe) {
  return exe && (!strcmp(exe, kService) || is_mac_service(exe));
}

struct Target {
  bool mac;
  uint64_t cache_fingerprint;  // FNV-1a of the release cache UUID
  uintptr_t registration;      // VTRegisterVideoDecoderWithInfo
  uintptr_t resolve;           // dlsym
  uintptr_t factory;           // iOS built-in avc1 factory (0 on macOS: bundle fallback)
  uintptr_t hevc_factory;      // iOS built-in hvc1 factory (0 on macOS: bundle fallback)
  uintptr_t create_session;    // macOS VTDecompressionSessionCreateWithOptions (0 on iOS)
  uintptr_t enc_registration;  // VTRegisterVideoEncoderWithInfo (0: no encoder)
  uintptr_t enc_factory;       // H264SW's avc1 encoder factory
};

// iPhone14,7 24B156 and MacBookAir10,1 26B131. VTRegisterVideoDecoderWithInfo,
// VTDecompressionSessionCreateWithOptions and dlsym are guest exports.
// Never assume the same entry points or decoder ABI on another release or device.
inline constexpr Target kTargets[] = {
    {false, 0x8f9fb4f80a791a26ull, 0x18e93db08, 0x18046058c, 0x245fc5234, 0x246181c98, 0, 0x18eba31ec,
     0x245fc826c},
    {true, 0x26908b8edcb12448ull, 0x196e24f9c, 0x180461bcc, 0, 0, 0x196c23444, 0, 0},
};

// Active target selected by signals.cpp once the release cache UUID and code ranges match.
inline Target active{};

// Called in guest context, with the VideoToolbox decoder factory ABI.
int create(unsigned codec, void* allocator, void** decoder);
int create_hevc(unsigned codec, void* allocator, void** decoder);
// Called in guest context, with the VideoToolbox encoder factory ABI (avcenc.cpp).
int create_encoder(unsigned codec, void* allocator, void** encoder);
// Called in guest context once when iOS videocodecd registers its built-in hvc1 factory:
// keeps the built-in decoder registered for HEIC/alpha/still-image fallback and adds
// create_hevc alongside it at a higher VTRating for hardware video playback.
int register_ios_hevc(unsigned codec, void* info, void* original_factory);
// Called in guest context once on the first VTDecompressionSessionCreateWithOptions in macOS.
int mac_create_session(void* a0, void* a1, void* a2, void* a3, void* a4, void* a5, void* a6);
}  // namespace idroid::avc
