// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import java.nio.ByteBuffer;

/** Packs Camera2 YUV_420_888 into the guest's NV12 frame. One scratch buffer per reader. */
final class CameraYuv {
    private static final int ROWS = 16;
    private final int width, height, rotation;
    private final byte[] scratch;

    CameraYuv(int width, int height, int rotation) {
        this.width = width;
        this.height = height;
        this.rotation = rotation;
        scratch = new byte[width * (rotation == 90 || rotation == 270 ? ROWS : 2)];
    }

    void copy(byte[] dst, int start, ByteBuffer y, int yRow, int yPixel,
              ByteBuffer u, int uRow, int uPixel, ByteBuffer v, int vRow, int vPixel) {
        int uv = start + width * height;
        plane(y, yRow, yPixel, dst, start, width, height, 1);
        if ((rotation == 0 || rotation == 180) && uPixel == vPixel && (uPixel == 1 || uPixel == 2)) {
            chroma(u, uRow, v, vRow, uPixel, dst, uv);
        } else {
            plane(u, uRow, uPixel, dst, uv, width / 2, height / 2, 2);
            plane(v, vRow, vPixel, dst, uv + 1, width / 2, height / 2, 2);
        }
    }

    /**
     * Fast bulk copy when rotation == 0 and U/V share interleaved NV12 storage (U0 V0 U1 V1 ...),
     * guaranteed by COLOR_FormatYUV420SemiPlanar with pixelStride == 2 and matching rowStride.
     */
    void copyNv12Direct(byte[] dst, int start, ByteBuffer y, int yRow,
                        ByteBuffer u, int uRow, ByteBuffer v, int vRow) {
        plane(y, yRow, 1, dst, start, width, height, 1);
        int uv = start + width * height;
        int pu = u.position(), pv = v.position();
        int halfH = height / 2;
        if (uRow == width && vRow == width) {
            int total = width * halfH;
            u.get(dst, uv, total - 1);
            dst[uv + total - 1] = v.get(pv + total - 2);
            return;
        }
        int rowBulk = width - 1;
        for (int row = 0; row < halfH; row++) {
            u.position(pu + row * uRow);
            u.get(dst, uv + row * width, rowBulk);
            dst[uv + row * width + rowBulk] = v.get(pv + row * vRow + width - 2);
        }
    }

    /**
     * Isla: bilinear NV12 scaling, for a still taken larger than the guest's
     * (CameraLink.guestStill): sample centers meet, in 1/256ths of a pixel.
     */
    static void scaleNv12(byte[] src, int sw, int sh, byte[] dst, int at, int dw, int dh) {
        scalePlane(src, 0, sw, sh, 1, dst, at, dw, dh);
        scalePlane(src, sw * sh, sw / 2, sh / 2, 2, dst, at + dw * dh, dw / 2, dh / 2);
    }

    /** One plane of w by h samples, each of `channels` interleaved bytes (2 for NV12's UV). */
    private static void scalePlane(byte[] src, int from, int sw, int sh, int channels,
                                   byte[] dst, int at, int dw, int dh) {
        int[] x0 = new int[dw], fx = new int[dw];
        for (int x = 0; x < dw; x++) {
            long p = Math.max(0, ((2L * x + 1) * sw * 256) / (2L * dw) - 128);
            int i = (int) (p >> 8);
            if (i >= sw - 1) { x0[x] = (sw - 2) * channels; fx[x] = 256; }
            else { x0[x] = i * channels; fx[x] = (int) (p & 255); }
        }
        int srow = sw * channels, drow = dw * channels;
        for (int y = 0; y < dh; y++) {
            long p = Math.max(0, ((2L * y + 1) * sh * 256) / (2L * dh) - 128);
            int j = (int) (p >> 8), fy = (int) (p & 255);
            if (j >= sh - 1) { j = sh - 2; fy = 256; }
            int r0 = from + j * srow, r1 = r0 + srow, out = at + y * drow;
            for (int x = 0; x < dw; x++) {
                int i = x0[x], f = fx[x];
                for (int c = 0; c < channels; c++, out++) {
                    int a = src[r0 + i + c] & 255, b = src[r0 + i + channels + c] & 255;
                    int d = src[r1 + i + c] & 255, e = src[r1 + i + channels + c] & 255;
                    int top = (a << 8) + (b - a) * f, bottom = (d << 8) + (e - d) * f;
                    dst[out] = (byte) (((top << 8) + (bottom - top) * fy + 32768) >> 16);
                }
            }
        }
    }

    /** Verifies U/V buffers alias the same interleaved NV12 memory (v[i] == u[i + 1]). */
    static boolean isInterleavedNv12(ByteBuffer u, int uRow, int uPixel,
                                     ByteBuffer v, int vRow, int vPixel, int width, int height) {
        if (uPixel != 2 || vPixel != 2 || uRow != vRow || width < 4 || height < 4) return false;
        int pu = u.position(), pv = v.position();
        int halfH = height / 2;
        int lastOff = (halfH - 1) * uRow + width - 2;
        if (u.limit() < pu + lastOff + 1 || v.limit() < pv + lastOff + 1) return false;
        int[] rows = {0, halfH / 3, (halfH * 2) / 3, halfH - 1};
        int[] cols = {0, Math.min((width / 2) & ~1, width - 4), width - 4};
        for (int r : rows) {
            int rowOff = r * uRow;
            for (int c : cols) {
                if (u.get(pu + rowOff + c + 1) != v.get(pv + rowOff + c)
                        || v.get(pv + rowOff + c + 1) != u.get(pu + rowOff + c + 2))
                    return false;
            }
        }
        return true;
    }

    private void chroma(ByteBuffer u, int uRow, ByteBuffer v, int vRow, int pixel, byte[] dst, int at) {
        // A pixel stride of two doesn't guarantee shared storage or the order of U and V.
        // 最后一行可能没有尾部填充，只读到该平面的最后一个采样点。
        int count = (width / 2 - 1) * pixel + 1;
        int pu = u.position(), pv = v.position();
        if (rotation == 180) at += width * (height / 2 - 1);
        for (int row = 0; row < height / 2; row++) {
            u.position(pu + row * uRow);
            v.position(pv + row * vRow);
            u.get(scratch, 0, count);
            v.get(scratch, width, count);
            if (rotation == 180) {
                for (int x = 0, i = count - 1; x < width; x += 2, i -= pixel) {
                    dst[at + x] = scratch[i];
                    dst[at + x + 1] = scratch[width + i];
                }
            } else if (pixel == 2) {
                for (int x = 0; x < width; x += 2) {
                    dst[at + x] = scratch[x];
                    dst[at + x + 1] = scratch[width + x];
                }
            } else {
                for (int x = 0; x < width / 2; x++) {
                    dst[at + 2 * x] = scratch[x];
                    dst[at + 2 * x + 1] = scratch[width + x];
                }
            }
            at += rotation == 180 ? -width : width;
        }
    }

    private void plane(ByteBuffer src, int row, int pixel, byte[] dst, int at, int w, int h, int step) {
        int first = src.position(), count = (w - 1) * pixel + 1;
        int dx = step, dy = w * step;
        switch (rotation) {
            case 90:  at += (h - 1) * step; dx = h * step; dy = -step; break;
            case 180: at += (w * h - 1) * step; dx = -step; dy = -w * step; break;
            case 270: at += (w - 1) * h * step; dx = -h * step; dy = step; break;
        }
        if (rotation == 0 && step == 1 && pixel == 1) {
            if (row == w) {
                src.get(dst, at, w * h);
                return;
            }
            for (int y = 0; y < h; y++) {
                src.position(first + row * y);
                src.get(dst, at + w * y, w);
            }
            return;
        }
        if (rotation == 180 && step == 1 && pixel == 1) {
            for (int y = 0; y < h; y++) {
                src.position(first + row * y);
                src.get(scratch, 0, w);
                // Reverse eight luma samples per iteration. A camera row can end mid-group.
                int x = 0;
                for (; x <= w - 8; x += 8) {
                    dst[at - x] = scratch[x];
                    dst[at - x - 1] = scratch[x + 1];
                    dst[at - x - 2] = scratch[x + 2];
                    dst[at - x - 3] = scratch[x + 3];
                    dst[at - x - 4] = scratch[x + 4];
                    dst[at - x - 5] = scratch[x + 5];
                    dst[at - x - 6] = scratch[x + 6];
                    dst[at - x - 7] = scratch[x + 7];
                }
                for (; x < w; x++) dst[at - x] = scratch[x];
                at -= w;
            }
            return;
        }
        int rows = rotation == 90 || rotation == 270 ? ROWS : 1;
        if (count > width) {
            for (int y = 0; y < h; y++, at += dy) {
                int base = first + y * row;
                for (int x = 0; x < w; x++) dst[at + dx * x] = src.get(base + x * pixel);
            }
            return;
        }
        // For a quarter turn, consecutive source rows become adjacent output columns.
        for (int top = 0; top < h; top += rows) {
            int n = Math.min(h - top, rows);
            if (row == width && count == width) {
                src.position(first + top * row);
                src.get(scratch, 0, n * width);
            } else {
                for (int y = 0; y < n; y++) {
                    src.position(first + (top + y) * row);
                    src.get(scratch, y * width, count);
                }
            }
            for (int x = 0; x < w; x++) {
                int out = at + dx * x, in = x * pixel;
                for (int y = 0; y < n; y++, out += dy, in += width) dst[out] = scratch[in];
            }
            at += dy * n;
        }
    }
}
