// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashSet;

/** One admission byte followed by IAV1 (AVC) or IHV1 (HEVC) framing with big-endian u32s. */
final class AvcProtocol {
    // 首字节与旧版的固定回复 1 区分。工厂此时没有 SPS，不能先接管再判断位深。
    static int admission(boolean avc, boolean hevcMain, boolean hevcMain10P010) {
        return 0x80 | (avc ? 1 : 0) | (hevcMain && hevcMain10P010 ? 2 : 0);
    }

    private static final int MAX_SAMPLE = 4 * 1024 * 1024;
    private static final int MAX_PENDING = 64;
    private static final byte[] VIDEO_Y = videoLevels(235);
    private static final byte[] VIDEO_UV = videoLevels(240);
    final int width, height;
    final boolean hevc, tenBit;
    final ByteBuffer sps, pps, csd0;
    private final DataInputStream in;
    private final HashSet<Long> pending = new HashSet<>();
    private byte[] data = new byte[0];
    private int size = -1; // -1 between samples, 0 after the drain request
    private long submitted;

    private static byte[] videoLevels(int peak) {
        byte[] table = new byte[256];
        for (int i = 0; i < table.length; i++) table[i] = (byte) (16 + (i * (peak - 16) + 127) / 255);
        return table;
    }

    // P010's Cb plane is interleaved Cb/Cr, but its view can end at the last Cb.
    // Read the last pair's Cr from its own view. No row padding crosses the wire.
    void packP010(byte[] dst, ByteBuffer y, int yRow, ByteBuffer u, int uRow,
                  ByteBuffer v, int vRow) throws IOException {
        int row = 2 * width;
        if (yRow < row || uRow < row || vRow < row ||
                y.remaining() < (long) (height - 1) * yRow + row ||
                u.remaining() < (long) (height / 2 - 1) * uRow + row - 2 ||
                v.remaining() < (long) (height / 2 - 1) * vRow + row - 2)
            throw new IOException("Short P010 plane");
        int y0 = y.position(), u0 = u.position(), v0 = v.position();
        for (int i = 0; i < height; i++) {
            y.position(y0 + i * yRow);
            y.get(dst, i * row, row);
        }
        for (int i = 0; i < height / 2; i++) {
            int dstRow = (height + i) * row;
            u.position(u0 + i * uRow);
            u.get(dst, dstRow, row - 2);
            v.position(v0 + i * vRow + row - 4);
            v.get(dst, dstRow + row - 2, 2);
        }
    }

    // Only a full-range Main 10 stream needs the two 1024-entry tables.
    private static final class P010 {
        static final short[] Y = levels(876), UV = levels(896);

        private static short[] levels(int span) {
            short[] table = new short[1024];
            for (int i = 0; i < table.length; i++)
                table[i] = (short) ((64 + (i * span + 511) / 1023) << 6);
            return table;
        }

        // P010 and x420 use the high ten bits of each little-endian word.
        static void convert(byte[] data, int start, int end, short[] table) {
            for (int i = start; i < end; i += 2) {
                int sample = ((data[i] & 255) >> 6) | ((data[i + 1] & 255) << 2);
                short word = table[sample];
                data[i] = (byte) word;
                data[i + 1] = (byte) (word >> 8);
            }
        }
    }

    // The guest publishes 420v or x420. Only rescale explicitly full-range decoder output.
    void toVideoRange(byte[] nv12, boolean fullRange) {
        if (!fullRange) return;
        int chroma = width * height;
        if (tenBit) {
            P010.convert(nv12, 0, 2 * chroma, P010.Y);
            P010.convert(nv12, 2 * chroma, nv12.length, P010.UV);
            return;
        }
        for (int i = 0; i < chroma; i++) nv12[i] = VIDEO_Y[nv12[i] & 255];
        for (int i = chroma; i < nv12.length; i++) nv12[i] = VIDEO_UV[nv12[i] & 255];
    }

    AvcProtocol(DataInputStream in) throws IOException {
        this.in = in;
        int magic = in.readInt();
        hevc = magic == 0x49485631;
        if (!hevc && magic != 0x49415631) throw new IOException("Bad video header");
        width = in.readInt();
        height = in.readInt();
        if (width <= 0 || height <= 0 || ((width | height) & 1) != 0 ||
                width > 4096 || height > 4096 || width * height > 4096 * 2304)
            throw new IOException("Bad dimensions");
        if (hevc) {
            ByteBuffer vps = parameter(32);
            sps = parameter(33);
            pps = parameter(34);
            tenBit = new HevcSps(sps.array()).tenBit(width, height);
            csd0 = ByteBuffer.allocate(vps.remaining() + sps.remaining() + pps.remaining());
            csd0.put(vps).put(sps.duplicate()).put(pps.duplicate());
            csd0.flip();
        } else {
            sps = parameter(7);
            pps = parameter(8);
            csd0 = sps;
            tenBit = false;
        }
    }

    // Only the parameter sets arrive without Annex B start codes.
    private ByteBuffer parameter(int type) throws IOException {
        int length = in.readInt();
        if (length < 2 || length > 65535) throw new IOException("Bad parameter size");
        byte[] bytes = new byte[4 + length];
        bytes[3] = 1;
        in.readFully(bytes, 4, length);
        if (hevc) {
            if (length < 3 || (bytes[4] & 255) != type * 2 || bytes[5] != 1)
                throw new IOException("Bad HEVC parameter header");
        } else if ((bytes[4] & 0x9f) != type) throw new IOException("Bad parameter type");
        return ByteBuffer.wrap(bytes);
    }

    // H.265 sections 7.3.2.2 and 7.3.3. A Main 10 profile may still carry 8-bit pictures;
    // read the actual sample depths before committing to a frame size in the handshake.
    private static final class HevcSps {
        private final byte[] rbsp;
        private int pos, bits;

        HevcSps(byte[] nal) throws IOException {
            rbsp = new byte[nal.length];
            // Skip the Annex B prefix, two-byte NAL header and emulation prevention bytes.
            int count = 0, zeros = 0;
            for (int i = 6; i < nal.length; i++) {
                if (zeros == 2 && nal[i] == 3) {
                    if (i + 1 == nal.length || (nal[i + 1] & 255) > 3) throw new IOException("Bad SPS escape");
                    zeros = 0;
                    continue;
                }
                rbsp[count++] = nal[i];
                zeros = nal[i] == 0 ? zeros + 1 : 0;
            }
            bits = count * 8;
        }

        private int read(int n) throws IOException {
            if (pos + n > bits) throw new IOException("Short HEVC SPS");
            int value = 0;
            for (int i = 0; i < n; i++, pos++)
                value = (value << 1) | ((rbsp[pos >> 3] >> (7 - (pos & 7))) & 1);
            return value;
        }

        private int ue() throws IOException {
            int n = 0;
            while (read(1) == 0) if (++n > 16) throw new IOException("Oversized SPS field");
            return (1 << n) - 1 + read(n);
        }

        boolean tenBit(int width, int height) throws IOException {
            int layers = (read(8) >> 1) & 7;
            if (layers > 6) throw new IOException("Bad HEVC sub-layer count");
            pos += 96; // general profile, compatibility, constraints and level
            int subBits = 0;
            for (int i = 0; i < layers; i++) subBits += read(1) * 88 + read(1) * 8;
            if (layers != 0) pos += 2 * (8 - layers) + subBits;
            if (ue() > 15 || ue() != 1) throw new IOException("Expected HEVC 4:2:0");
            int w = ue(), h = ue();
            if (read(1) != 0) {
                w -= 2 * (ue() + ue());
                h -= 2 * (ue() + ue());
            }
            int depth = ue();
            if (w != width || h != height || depth != ue() || (depth != 0 && depth != 2))
                throw new IOException("Unsupported HEVC geometry or bit depth");
            return depth == 2;
        }
    }

    int readSample() throws IOException {
        if (size != -1) throw new IOException("Unexpected video request");
        size = in.readInt();
        if (size == 0) return 0; // no tag or payload
        if (size < 4 || size > MAX_SAMPLE) throw new IOException("Bad access unit size");
        if (Integer.toUnsignedLong(in.readInt()) != submitted + 1) throw new IOException("Bad input tag");
        if (size > data.length) data = new byte[Math.min(MAX_SAMPLE, size * 2)];
        in.readFully(data, 0, size);
        if (data[0] != 0 || data[1] != 0 ||
                !(data[2] == 1 || (size >= 5 && data[2] == 0 && data[3] == 1)))
            throw new IOException("Expected Annex B access unit");
        if (hevc) {
            int start = data[2] == 1 ? 3 : 4;
            if (size < start + 3 || (data[start] & 0x81) != 0 ||
                    (data[start + 1] & 0xf8) != 0 || (data[start + 1] & 7) == 0)
                throw new IOException("Bad HEVC NAL header");
        }
        return size;
    }

    // The decoder can return older frames while we wait for an input buffer. Register
    // the new tag only once the buffer is available.
    long putSample(ByteBuffer buffer) throws IOException {
        if (size <= 0 || buffer == null || size > buffer.remaining() || pending.size() >= MAX_PENDING)
            throw new IOException("Decoder capacity exceeded");
        buffer.put(data, 0, size);
        size = -1;
        long pts = ++submitted * 1000;
        pending.add(pts);
        return pts;
    }

    long submitted() { return submitted; }

    // 旧帧迟到时仍要等当前请求的帧，播放器可能在回调前不再送包。
    boolean awaitingLatest() { return pending.contains(submitted * 1000); }

    int takeTag(long pts) throws IOException {
        // B 帧可能改变输出顺序，按原时间戳找回 tag，禁止重复回传。
        if (!pending.remove(pts)) throw new IOException("Unmatched output timestamp");
        return (int) (pts / 1000);
    }

    void checkReply(boolean outputEos, boolean decodeOrder) throws IOException {
        // 按解码顺序出帧时，空回复会让等待回调的播放器和等下一包的线程相互等待。
        if (decodeOrder && size != 0 && awaitingLatest())
            throw new IOException("Timed out waiting for the current AVC picture");
        if (outputEos != (size == 0) || (outputEos && !pending.isEmpty()))
            throw new IOException("Incomplete video drain");
    }
}
