// SPDX-License-Identifier: GPL-3.0-or-later

// The scaler (AppleM2ScalerCSCDriver's user client), which IOSurfaceAccelerator drives and
// VideoToolbox's pixel transfer, CoreMedia and the camera find in the registry: it copies a
// rectangle of one surface into a rectangle of another, scaling, turning and mirroring it and
// converting between YCbCr and RGB. Here the CPU does the copy, as the scaler does it, before
// the call returns.
#pragma once
#include <cstdint>
#include <string>

#include "iosurface.h"

namespace idroid::scaler {

// A user-client method: `in` is the structure input. Returns an IOReturn.
int32_t method(uint32_t selector, const std::string& in);

// The source rectangle, in pixels (a fraction where the caller gives one).
struct Rect {
  float x, y, w, h;
};
// The destination rectangle, in whole pixels.
struct Box {
  uint32_t x, y, w, h;
};
// The Transform option's bits: 1 mirrors left to right, 2 top to bottom, 4 turns the picture a
// quarter turn clockwise, after the mirroring (as Android's buffer transforms, the same bits; an
// iPad's back camera asks for 6 for its preview).
inline constexpr uint32_t kMirrorX = 1, kMirrorY = 2, kTurn = 4;

// Whether the scaler reads and writes a surface laid out as `p`: 32-bit BGRA, RGBA and ARGB,
// and two-plane 4:2:0 YCbCr of 8 bits ('420v', '420f') and of 10 ('x420', 'xf20'), linear
// (elements of one pixel), each plane's rows within the surface's allocation.
bool knows(const iosurface::Props& p);
// Copies `from` of the surface laid out as `s`, whose pixels are at `sp`, into `to` of the one
// laid out as `d`, at `dp`, as the scaler does (`transform`: the bits above). Both surfaces
// are ones it knows, and the rectangles lie in their surfaces. `over` (an RGB destination): the
// copy is laid over what the destination holds, by its premultiplied alpha, as a display
// blends a layer over the ones below it.
void copy(const iosurface::Props& s, const uint8_t* sp, Rect from, const iosurface::Props& d, uint8_t* dp, Box to,
          uint32_t transform, bool over = false);

// For tests: every copy by the general per-pixel path, not the byte one that 8-bit Y'CbCr
// sources take into 8-bit Y'CbCr or RGB (scalertest compares the two).
extern bool g_general_only;

}  // namespace idroid::scaler
