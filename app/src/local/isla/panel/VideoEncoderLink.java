// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecInfo.CodecProfileLevel;
import android.media.MediaCodecInfo.EncoderCapabilities;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.system.StructStat;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;

/**
 * The guest's H.264 encoder (kernel/avcenc.cpp) on Android's hardware encoder.
 * The guest sends tight NV12 frames and gets back AVCC samples: four-byte
 * lengths, no parameter sets inside (they go apart, for the format description).
 */
final class VideoEncoderLink implements Closeable {
    private static final String TAG = "iDroidEncoder";
    private static final String ENABLED = "avcenc.enabled";
    private static final int MAGIC = 0x49414531; // IAE1
    private static final int FRAME = 1, COMPLETE = 2;
    private static final int END = 0, SETS = 1, OUTPUT = 2, LOST = 3;
    private static final int MAX_SESSIONS = 3;
    private static final int PAUSE_MS = 10 * 60 * 1000;
    /** Isla: streams recording now; while there is one the camera's preview holds 30 frames a second. */
    private static final java.util.concurrent.atomic.AtomicInteger recording = new java.util.concurrent.atomic.AtomicInteger();
    private final File path;
    private LocalSocket bound; // guarded by this
    private final HashSet<LocalSocket> sessions = new HashSet<>(); // guarded by this
    private volatile boolean closed;

    private VideoEncoderLink(File path) { this.path = path; }

    // The boot may outlive Android's app process: the marker says what the
    // running kernel was given, as for VideoDecoderLink.
    static VideoEncoderLink forBoot(File home, boolean requested) {
        File marker = new File(home, ENABLED);
        marker.delete();
        if (!requested) return null;
        VideoEncoderLink link = listen(home);
        if (link != null) {
            try {
                if (!marker.createNewFile()) throw new IOException("Stale video encoder marker");
            } catch (IOException e) {
                link.close();
                Log.w(TAG, "Cannot record video encoder boot, keeping the guest encoder");
                return null;
            }
        }
        return link;
    }

    static VideoEncoderLink reattach(File home) {
        return new File(home, ENABLED).isFile() ? listen(home) : null;
    }

    private static VideoEncoderLink listen(File home) {
        try {
            VideoEncoderLink link = new VideoEncoderLink(new File(home, "avcenc.sock"));
            link.start();
            return link;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Video encoder link unavailable, keeping the guest encoder");
            return null;
        }
    }

    private synchronized void start() throws IOException {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("Hardware codec identification requires API 29");
        if (closed || bound != null) throw new IllegalStateException("Link already used");
        try {
            StructStat old = Os.lstat(path.getPath());
            if (!OsConstants.S_ISSOCK(old.st_mode) || old.st_uid != android.os.Process.myUid() || !path.delete())
                throw new IOException("Video encoder socket path in use");
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) throw new IOException(e);
        }
        LocalSocket socket = new LocalSocket(LocalSocket.SOCKET_STREAM);
        try {
            socket.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            bound = socket;
            LocalServerSocket listener = new LocalServerSocket(socket.getFileDescriptor());
            new Thread(() -> serve(listener), "video-encoder-link").start();
        } catch (IOException | RuntimeException e) {
            if (bound != null) path.delete();
            bound = null;
            socket.close();
            throw e;
        }
    }

    private static void shutdown(LocalSocket socket) {
        FileDescriptor fd = socket.getFileDescriptor();
        if (fd != null) {
            try { Os.shutdown(fd, OsConstants.SHUT_RDWR); } catch (ErrnoException ignored) {}
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        for (LocalSocket s : sessions) shutdown(s);
        if (bound != null) {
            shutdown(bound);
            path.delete();
        }
    }

    private void serve(LocalServerSocket listener) {
        try {
            while (!closed) {
                LocalSocket peer = listener.accept();
                synchronized (this) {
                    if (closed) {
                        peer.close();
                        continue;
                    }
                    sessions.add(peer);
                }
                new Thread(() -> servePeer(peer), "video-encoder").start();
            }
        } catch (IOException e) {
            if (!closed) Log.w(TAG, "Video encoder listener stopped");
        } finally {
            close();
            try { listener.close(); } catch (IOException ignored) {}
            try { bound.close(); } catch (IOException ignored) {}
        }
    }

    private void servePeer(LocalSocket socket) {
        try {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            socket.setSoTimeout(5000);
            try {
                socket.setReceiveBufferSize(4 * 1024 * 1024);
                socket.setSendBufferSize(1024 * 1024);
            } catch (IOException ignored) {}
            int count;
            synchronized (this) { count = sessions.size(); }
            MediaCodecInfo codec = count <= MAX_SESSIONS ? hardwareEncoder() : null;
            // The guest keeps its software encoder unless it reads 0x81.
            socket.getOutputStream().write(codec != null ? 0x81 : 0x80);
            if (codec == null) return;
            new Session(codec).run(socket);
        } catch (EOFException ignored) {
            // The guest ends a session by closing it.
        } catch (IOException | ErrnoException | RuntimeException e) {
            if (!closed) Log.w(TAG, "Video encoder session ended: " + e);
        } finally {
            synchronized (this) { sessions.remove(socket); }
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private static MediaCodecInfo hardwareEncoder() {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || info.isAlias() || !info.isHardwareAccelerated() || info.isSoftwareOnly())
                continue;
            for (String type : info.getSupportedTypes())
                if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) return info;
        }
        return null;
    }

    private final class Session {
        private final MediaCodecInfo info;
        private final MediaCodec.BufferInfo out = new MediaCodec.BufferInfo();
        private final ArrayDeque<long[]> pending = new ArrayDeque<>(); // {pts, tag}
        private MediaCodec codec;
        private DataInputStream in;
        private DataOutputStream reply;
        private int width, height;
        private byte[] luma, chroma, bytes = new byte[1 << 20];
        private byte[] sps, pps, sentSps, sentPps;
        private long lastPts = Long.MIN_VALUE, frames, encodedBytes;
        /** Isla: where a frame's time goes, logged when the stream ends (nanoseconds, guest's in its units). */
        private long idleNs, readNs, fillNs, inputNs, outputNs, guestLock, guestSend, guestWait, guestTimed;
        private boolean semiPlanar;

        Session(MediaCodecInfo info) { this.info = info; }

        void run(LocalSocket socket) throws IOException, ErrnoException {
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 1 << 16));
            reply = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 1 << 16));
            if (in.readInt() != MAGIC) throw new IOException("Bad video encoder request");
            width = in.readInt();
            height = in.readInt();
            int bitrate = in.readInt();
            float fps = in.readInt() / 1000f;
            int keyMs = in.readInt();
            int profile = in.readInt();
            boolean fullRange = in.readInt() != 0;
            String error = null;
            if (width < 64 || height < 64 || width > 4096 || height > 4096 || ((width | height) & 1) != 0
                    || !(fps >= 1 && fps <= 240)) {
                error = "Bad video size " + width + "x" + height + " at " + fps;
            } else {
                try {
                    codec = configure(bitrate, fps, keyMs, profile, fullRange);
                } catch (IOException | RuntimeException e) {
                    error = e.toString();
                }
            }
            if (error != null || closed) {
                if (codec != null) codec.release();
                Log.w(TAG, "No hardware encoder for this stream: " + error);
                reply.writeInt(1);
                reply.flush();
                return;
            }
            luma = new byte[width * height];
            chroma = new byte[width * height / 2];
            long started = SystemClock.elapsedRealtime();
            // A video's 16:9, not a Live Photo's 4:3 movie: that one runs all the while Camera shows photos.
            boolean video = Math.abs(width * 9 - height * 16) <= 32;
            if (video && recording.getAndIncrement() == 0) CameraLink.recording(true);
            try {
                reply.writeInt(0);
                reply.flush();
                StructPollfd input = new StructPollfd();
                input.fd = socket.getFileDescriptor();
                input.events = (short) OsConstants.POLLIN;
                StructPollfd[] poll = {input};
                while (!closed) {
                    long idle = System.nanoTime();
                    // Only the wait between two requests may be long.
                    if (in.available() == 0 && (Os.poll(poll, PAUSE_MS) == 0 || closed)) return;
                    int kind = in.readInt();
                    if (frames > 0) idleNs += System.nanoTime() - idle;
                    if (kind == FRAME) frame();
                    else if (kind == COMPLETE) complete();
                    else throw new IOException("Bad video encoder message " + kind);
                    reply.writeInt(END);
                    reply.flush();
                }
            } finally {
                if (video && recording.decrementAndGet() == 0) CameraLink.recording(false);
                try { codec.stop(); } catch (RuntimeException ignored) {}
                codec.release();
                long ms = SystemClock.elapsedRealtime() - started;
                Log.i(TAG, "AVC " + width + "x" + height + " frames=" + frames + " bytes=" + encodedBytes
                        + " in " + ms + " ms");
                if (frames > 0) {
                    double n = frames, g = Math.max(guestTimed, 1);
                    Log.i(TAG, String.format(java.util.Locale.ROOT,
                            "AVC per frame: iOS lock %.1f ms, copy and send %.1f ms, reply wait %.1f ms;"
                            + " Android idle %.1f ms, read %.1f ms, fill %.1f ms, input wait %.1f ms, output wait %.1f ms",
                            guestLock / 10.0 / g, guestSend / 10.0 / g, guestWait / 2.0 / g,
                            idleNs / 1e6 / n, readNs / 1e6 / n, fillNs / 1e6 / n, inputNs / 1e6 / n, outputNs / 1e6 / n));
                }
            }
        }

        private MediaCodec configure(int bitrate, float fps, int keyMs, int profile, boolean fullRange)
                throws IOException {
            CodecCapabilities caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
            // Isla: an encoder that lists a 16x16 alignment (MediaTek's) takes 1080 lines all the
            // same: it codes 1088 and crops, as a phone's own 1080p recording does.
            int wa = Math.max(video.getWidthAlignment(), 1), ha = Math.max(video.getHeightAlignment(), 1);
            int alignedW = (width + wa - 1) / wa * wa, alignedH = (height + ha - 1) / ha * ha;
            if (!video.isSizeSupported(width, height) && !video.isSizeSupported(alignedW, alignedH))
                throw new IOException("Size " + width + "x" + height + " not supported");
            if (!video.areSizeAndRateSupported(width, height, fps) && !video.areSizeAndRateSupported(alignedW, alignedH, fps))
                Log.w(TAG, "Encoder does not list " + width + "x" + height + " at " + fps + " fps, trying");
            for (int color : caps.colorFormats)
                if (color == CodecCapabilities.COLOR_FormatYUV420SemiPlanar) semiPlanar = true;
            int avcProfile = profile == 66 ? CodecProfileLevel.AVCProfileBaseline
                    : profile == 77 ? CodecProfileLevel.AVCProfileMain : CodecProfileLevel.AVCProfileHigh;
            boolean hasProfile = false;
            for (CodecProfileLevel level : caps.profileLevels)
                if (level.profile == avcProfile) hasProfile = true;
            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, semiPlanar
                    ? CodecCapabilities.COLOR_FormatYUV420SemiPlanar : CodecCapabilities.COLOR_FormatYUV420Flexible);
            format.setInteger(MediaFormat.KEY_BIT_RATE, video.getBitrateRange().clamp(bitrate));
            format.setFloat(MediaFormat.KEY_FRAME_RATE, fps);
            format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, Math.max(keyMs, 1) / 1000f);
            EncoderCapabilities encoder = caps.getEncoderCapabilities();
            if (encoder.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_VBR))
                format.setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_VBR);
            format.setInteger(MediaFormat.KEY_COLOR_RANGE,
                    fullRange ? MediaFormat.COLOR_RANGE_FULL : MediaFormat.COLOR_RANGE_LIMITED);
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            format.setInteger(MediaFormat.KEY_PRIORITY, 0); // real time
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0); // the guest emits in decode order
            if (hasProfile) format.setInteger(MediaFormat.KEY_PROFILE, avcProfile);
            MediaCodec c = MediaCodec.createByCodecName(info.getName());
            try {
                try {
                    c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (IllegalArgumentException | IllegalStateException e) {
                    if (!hasProfile) throw e;
                    Log.w(TAG, "Profile " + profile + " refused, trying the encoder's own", e);
                    c.reset();
                    format.removeKey(MediaFormat.KEY_PROFILE);
                    c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
                c.start();
            } catch (RuntimeException e) {
                c.release();
                throw e;
            }
            Log.i(TAG, "AVC encoder=" + info.getName() + " " + width + "x" + height + " " + bitrate + " bps "
                    + fps + " fps key " + keyMs + " ms profile " + profile + (fullRange ? " full" : " video")
                    + (semiPlanar ? " nv12" : " flexible"));
            return c;
        }

        private void frame() throws IOException {
            int tag = in.readInt();
            int flags = in.readInt();
            long pts = ((long) in.readInt() << 32) | (in.readInt() & 0xffffffffL);
            long t0 = System.nanoTime();
            in.readFully(luma);
            in.readFully(chroma);
            long t1 = System.nanoTime();
            readNs += t1 - t0;
            if (frames > 0 && (flags >>> 4) != 0) {  // the guest's timings of the frame before
                guestLock += (flags >>> 4) & 0x3ff;
                guestSend += (flags >>> 14) & 0x3ff;
                guestWait += flags >>> 24;
                guestTimed++;
            }
            if (pts <= lastPts) pts = lastPts + 1; // the encoder wants rising times
            lastPts = pts;
            if ((flags & 1) != 0) {
                Bundle sync = new Bundle();
                sync.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(sync);
            }
            long deadline = SystemClock.elapsedRealtime() + 2000;
            int index;
            while ((index = codec.dequeueInputBuffer(5000)) < 0) {
                while (receive(0)) {}
                if (closed || SystemClock.elapsedRealtime() >= deadline)
                    throw new IOException("No encoder input buffer");
            }
            long t2 = System.nanoTime();
            inputNs += t2 - t1;
            int size = fill(index);
            codec.queueInputBuffer(index, 0, size, pts, 0);
            long t3 = System.nanoTime();
            fillNs += t3 - t2;
            pending.addLast(new long[]{pts, tag});
            // Keep a few frames in flight; hand back whatever is ready.
            long wait = pending.size() > 3 ? 30000 : 0;
            while (receive(wait)) wait = 0;
            outputNs += System.nanoTime() - t3;
        }

        private void complete() throws IOException {
            long deadline = SystemClock.elapsedRealtime() + 2500;
            while (!pending.isEmpty() && !closed && SystemClock.elapsedRealtime() < deadline) receive(10000);
            while (!pending.isEmpty()) lost(pending.removeFirst()[1]);
        }

        private void lost(long tag) throws IOException {
            reply.writeInt(LOST);
            reply.writeInt((int) tag);
        }

        private int fill(int index) throws IOException {
            ByteBuffer buffer = codec.getInputBuffer(index);
            int capacity = buffer != null ? buffer.capacity() : 0;
            Image image = null;
            try {
                image = codec.getInputImage(index); // the buffer above is no longer used
            } catch (IllegalStateException e) {
                Log.w(TAG, "No input image, writing the buffer", e);
            }
            if (image != null) {
                fillImage(image);
                return capacity > 0 ? capacity : width * height * 3 / 2;
            }
            buffer = codec.getInputBuffer(index);
            if (buffer == null) throw new IOException("No encoder input");
            MediaFormat format = codec.getInputFormat();
            int stride = format.containsKey(MediaFormat.KEY_STRIDE) ? format.getInteger(MediaFormat.KEY_STRIDE) : width;
            int slice = format.containsKey(MediaFormat.KEY_SLICE_HEIGHT)
                    ? format.getInteger(MediaFormat.KEY_SLICE_HEIGHT) : height;
            if (stride < width) stride = width;
            if (slice < height) slice = height;
            int size = stride * slice + stride * height / 2;
            if (buffer.capacity() < size) throw new IOException("Encoder input too small");
            buffer.clear();
            for (int row = 0; row < height; row++) {
                buffer.position(row * stride);
                buffer.put(luma, row * width, width);
            }
            for (int row = 0; row < height / 2; row++) {
                buffer.position(stride * slice + row * stride);
                buffer.put(chroma, row * width, width);
            }
            return size;
        }

        private void fillImage(Image image) throws IOException {
            Rect crop = image.getCropRect();
            Image.Plane[] p = image.getPlanes();
            if (p.length != 3 || p[0].getPixelStride() != 1 || crop.left != 0 || crop.top != 0
                    || image.getWidth() < width || image.getHeight() < height)
                throw new IOException("Unexpected encoder input image");
            ByteBuffer y = p[0].getBuffer(), u = p[1].getBuffer(), v = p[2].getBuffer();
            int ys = p[0].getRowStride(), us = p[1].getRowStride(), vs = p[2].getRowStride();
            for (int row = 0; row < height; row++) {
                y.position(row * ys);
                y.put(luma, row * width, width);
            }
            int ups = p[1].getPixelStride(), vps = p[2].getPixelStride();
            if (ups == 2 && vps == 2 && us == vs && sharesNv12(u, v)) {
                // Cb first, Cr one byte after: the guest's rows go in as they are.
                // The last Cr of the plane is past the end of the Cb view.
                for (int row = 0; row < height / 2; row++) {
                    int at = row * us, n = Math.min(width, u.limit() - at);
                    u.position(at);
                    u.put(chroma, row * width, n);
                    if (n < width) v.put(row * vs + width - 2, chroma[row * width + width - 1]);
                }
                return;
            }
            for (int row = 0; row < height / 2; row++) {
                int src = row * width;
                for (int col = 0; col < width / 2; col++) {
                    u.put(row * us + col * ups, chroma[src + 2 * col]);
                    v.put(row * vs + col * vps, chroma[src + 2 * col + 1]);
                }
            }
        }

        // The two chroma views of NV12 share their bytes, Cr one after Cb. The
        // buffer's contents say nothing yet, so write a mark and look for it.
        private boolean sharesNv12(ByteBuffer u, ByteBuffer v) {
            if (u.limit() < 2 || v.limit() < 1) return false;
            for (byte mark : new byte[]{0x5A, (byte) 0xA5}) {
                u.put(1, mark);
                if (v.get(0) != mark) return false;
            }
            return true;
        }

        private boolean receive(long waitUs) throws IOException {
            int index = codec.dequeueOutputBuffer(out, waitUs);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat format = codec.getOutputFormat();
                ByteBuffer a = format.getByteBuffer("csd-0"), b = format.getByteBuffer("csd-1");
                if (a != null) units(copy(a), true);
                if (b != null) units(copy(b), true);
                return true;
            }
            if (index < 0) return index != MediaCodec.INFO_TRY_AGAIN_LATER;
            try {
                ByteBuffer data = codec.getOutputBuffer(index);
                if (out.size > 0 && data != null) {
                    if (bytes.length < out.size) bytes = new byte[Math.max(out.size, bytes.length * 2)];
                    data.position(out.offset);
                    data.get(bytes, 0, out.size);
                    if ((out.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        units(Arrays.copyOf(bytes, out.size), true);
                    } else {
                        sample(out.size, out.presentationTimeUs, (out.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
                    }
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
            return true;
        }

        private byte[] copy(ByteBuffer b) {
            ByteBuffer d = b.duplicate();
            byte[] a = new byte[d.remaining()];
            d.get(a);
            return a;
        }

        // Annex B start codes: the parameter sets are kept, the rest returned as {start, end} pairs.
        private int[] units(byte[] data, boolean setsOnly) {
            return units(data, data.length, setsOnly);
        }

        private int[] units(byte[] data, int length, boolean setsOnly) {
            int[] found = new int[16];
            int count = 0;
            int i = 0, start = -1;
            while (i + 2 < length) {
                if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                    if (start >= 0) found = add(found, count++, start, trim(data, start, i));
                    i += 3;
                    start = i;
                } else {
                    i++;
                }
            }
            if (start >= 0 && start < length) found = add(found, count++, start, length);
            int kept = 0;
            for (int k = 0; k < count; k++) {
                int s = found[2 * k], e = found[2 * k + 1];
                if (e <= s) continue;
                int type = data[s] & 31;
                // The first sets stay: a new format description would end the guest's movie.
                if (type == 7) {
                    if (sps == null) sps = Arrays.copyOfRange(data, s, e);
                } else if (type == 8) {
                    if (pps == null) pps = Arrays.copyOfRange(data, s, e);
                }
                else if (type != 9 && !setsOnly) {
                    found[2 * kept] = s;
                    found[2 * kept + 1] = e;
                    kept++;
                }
            }
            return Arrays.copyOf(found, 2 * kept);
        }

        private int trim(byte[] data, int start, int end) {
            // The zero before 00 00 01 belongs to a four-byte start code.
            while (end > start && data[end - 1] == 0) end--;
            return end;
        }

        private int[] add(int[] found, int at, int start, int end) {
            if (2 * at + 2 > found.length) found = Arrays.copyOf(found, found.length * 2);
            found[2 * at] = start;
            found[2 * at + 1] = end;
            return found;
        }

        private void sendSets() throws IOException {
            if (sps == null || pps == null || (Arrays.equals(sps, sentSps) && Arrays.equals(pps, sentPps))) return;
            reply.writeInt(SETS);
            reply.writeInt(sps.length);
            reply.write(sps);
            reply.writeInt(pps.length);
            reply.write(pps);
            sentSps = sps;
            sentPps = pps;
        }

        private void sample(int length, long pts, boolean key) throws IOException {
            int[] nal = units(bytes, length, false);
            sendSets();
            long tag = -1;
            while (!pending.isEmpty()) {
                long[] first = pending.peekFirst();
                if (first[0] == pts) {
                    tag = pending.removeFirst()[1];
                    break;
                }
                if (first[0] > pts) break;
                lost(pending.removeFirst()[1]); // the encoder skipped it
            }
            if (tag < 0) return;
            if (nal.length == 0 || sentSps == null) {
                lost(tag);
                return;
            }
            int total = 0;
            for (int k = 0; k < nal.length; k += 2) {
                total += 4 + nal[k + 1] - nal[k];
                if ((bytes[nal[k]] & 31) == 5) key = true;
            }
            reply.writeInt(OUTPUT);
            reply.writeInt((int) tag);
            reply.writeInt(key ? 1 : 0);
            reply.writeInt(total);
            for (int k = 0; k < nal.length; k += 2) {
                reply.writeInt(nal[k + 1] - nal[k]);
                reply.write(bytes, nal[k], nal[k + 1] - nal[k]);
            }
            frames++;
            encodedBytes += total;
        }
    }
}
