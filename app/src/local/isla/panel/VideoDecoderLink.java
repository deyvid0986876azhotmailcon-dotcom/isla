// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.system.StructStat;
import android.util.Log;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;

/** One hardware AVC or HEVC session at a time on an app-private socket. */
final class VideoDecoderLink implements Closeable {
    private static final String TAG = "iDroidVideo";
    private static final int EOS = MediaCodec.BUFFER_FLAG_END_OF_STREAM;
    private static final int PAUSE_MS = 5 * 60 * 1000;
    private final File path;
    private LocalSocket bound, current; // guarded by this
    private volatile boolean closed;

    VideoDecoderLink(File path) { this.path = path; }

    // The boot may outlive Android's app process. Remember what the running
    // kernel was given, independently of edits to ikernel.args for the next boot.
    // Keep the AVC marker and socket names when reattaching to an existing boot.
    private static final String ENABLED = "avc.enabled";

    static VideoDecoderLink forBoot(File home, boolean requested) {
        File marker = new File(home, ENABLED);
        marker.delete();
        if (!requested) return null;
        VideoDecoderLink link = listen(home);
        if (link != null) {
            try {
                if (!marker.createNewFile()) throw new IOException("Stale video decoder marker");
            } catch (IOException e) {
                link.close();
                Log.w(TAG, "Cannot record video decoder boot, keeping the guest decoder");
                return null;
            }
        }
        return link;
    }

    static VideoDecoderLink reattach(File home) {
        return new File(home, ENABLED).isFile() ? listen(home) : null;
    }

    private static VideoDecoderLink listen(File home) {
        try {
            VideoDecoderLink link = new VideoDecoderLink(new File(home, "avc.sock"));
            link.start();
            return link;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Video link unavailable, keeping the guest decoder");
            return null;
        }
    }

    synchronized void start() throws IOException {
        if (Build.VERSION.SDK_INT < 29) throw new IOException("Hardware codec identification requires API 29");
        if (closed || bound != null) throw new IllegalStateException("Link already used");
        // An app process killed without close() can leave its socket name behind.
        try {
            StructStat old = Os.lstat(path.getPath());
            if (!OsConstants.S_ISSOCK(old.st_mode) || old.st_uid != android.os.Process.myUid() || !path.delete())
                throw new IOException("Video socket path in use");
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) throw new IOException(e);
        }
        LocalSocket socket = new LocalSocket(LocalSocket.SOCKET_STREAM);
        try {
            socket.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            bound = socket;
            LocalServerSocket listener = new LocalServerSocket(socket.getFileDescriptor());
            new Thread(() -> serve(listener), "video-link").start();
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
        if (current != null) shutdown(current);
        if (bound != null) {
            shutdown(bound); // wake accept(); the listener thread owns the descriptors
            path.delete();
        }
    }

    private void serve(LocalServerSocket listener) {
        try {
            while (!closed) {
                LocalSocket peer = listener.accept();
                synchronized (this) {
                    if (closed || current != null) { // reject a second session without queuing behind a paused one
                        peer.close();
                        continue;
                    }
                    current = peer;
                    new Thread(() -> servePeer(peer), "video-decoder").start();
                }
            }
        } catch (IOException e) {
            if (!closed) Log.w(TAG, "Video listener stopped");
        } finally {
            close();
            try { listener.close(); } catch (IOException ignored) {}
            try { bound.close(); } catch (IOException ignored) {}
        }
    }

    private synchronized void finished(LocalSocket peer) {
        if (current == peer) current = null;
    }

    private void servePeer(LocalSocket socket) {
        try {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            socket.setSoTimeout(5000); // LocalSocket sets both SO_RCVTIMEO and SO_SNDTIMEO
            try {
                socket.setSendBufferSize(4 * 1024 * 1024);
                socket.setReceiveBufferSize(512 * 1024);
            } catch (IOException ignored) {}
            // connect() alone cannot distinguish a busy listener. Only an admitted
            // client should take over from the guest's existing decoder factory.
            int mask = capabilities();
            socket.getOutputStream().write(mask);
            if (mask == 0x80) return;
            new Session().run(socket);
        } catch (EOFException ignored) {
            // The guest can abandon a session without draining it, e.g. on a seek.
        } catch (IOException | ErrnoException | RuntimeException e) {
            if (!closed) Log.w(TAG, "Video session ended: " + e.getClass().getSimpleName());
        } finally {
            finished(socket);
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    // The factory runs before the stream headers are available. Only offer HEVC
    // when both Main and Main 10 can be served. A missing capability keeps the
    // guest factory in charge. The actual stream is checked again in decoder().
    private static int capabilities() {
        boolean avc = supports(MediaFormat.MIMETYPE_VIDEO_AVC, false);
        boolean main = Build.VERSION.SDK_INT >= 33 && supports(MediaFormat.MIMETYPE_VIDEO_HEVC, false);
        return AvcProtocol.admission(avc, main, main && supports(MediaFormat.MIMETYPE_VIDEO_HEVC, true));
    }

    private static void outputFormat(MediaFormat format, String mime, boolean tenBit) {
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, tenBit ?
                CodecCapabilities.COLOR_FormatYUVP010 : CodecCapabilities.COLOR_FormatYUV420Flexible);
        if (MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mime))
            format.setInteger(MediaFormat.KEY_PROFILE, tenBit ?
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 :
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain);
    }

    private static boolean supports(String mime, boolean tenBit) {
        try {
            MediaFormat format = new MediaFormat();
            format.setString(MediaFormat.KEY_MIME, mime);
            outputFormat(format, mime, tenBit);
            return select(format, mime, tenBit) != null;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private static String select(MediaFormat format, String mime, boolean tenBit) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() || info.isAlias() || !info.isHardwareAccelerated() || info.isSoftwareOnly())
                continue;
            for (String type : info.getSupportedTypes()) {
                if (!mime.equalsIgnoreCase(type)) continue;
                CodecCapabilities caps = info.getCapabilitiesForType(type);
                if (!caps.isFormatSupported(format)) continue;
                int required = tenBit ? CodecCapabilities.COLOR_FormatYUVP010 :
                        CodecCapabilities.COLOR_FormatYUV420Flexible;
                boolean readable = false;
                for (int color : caps.colorFormats)
                    if (color == required) readable = true;
                if (!readable) continue;
                if (Build.VERSION.SDK_INT >= 30 && caps.isFeatureSupported(CodecCapabilities.FEATURE_LowLatency))
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                if (!tenBit) {
                    for (int color : caps.colorFormats) {
                        if (color == CodecCapabilities.COLOR_FormatYUV420SemiPlanar) {
                            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, color);
                            break;
                        }
                    }
                }
                return info.getName();
            }
        }
        return null;
    }

    static MediaCodec decoder(MediaFormat format, String mime, boolean tenBit) throws IOException {
        String name = select(format, mime, tenBit);
        if (name != null) return MediaCodec.createByCodecName(name);
        if (tenBit) Log.w(TAG, "No hardware HEVC decoder with advertised P010 output");
        throw new IOException("No compatible hardware decoder");
    }

    // The guest knows the presentation times. A player can wait for each
    // picture before it submits the next sample, even with B frames.
    static boolean startDecoder(MediaCodec codec, MediaFormat format) {
        if (Build.VERSION.SDK_INT >= 31
                && MediaFormat.MIMETYPE_VIDEO_AVC.equals(format.getString(MediaFormat.KEY_MIME))) {
            String param = null;
            int value = 0;
            try {
                java.util.List<String> params = codec.getSupportedVendorParameters();
                if (params.contains("vendor.qti-ext-dec-picture-order.enable")) {
                    param = "vendor.qti-ext-dec-picture-order.enable";
                    value = 1;
                } else if (params.contains("vendor.sec-dec-output.display-delay.value")) {
                    param = "vendor.sec-dec-output.display-delay.value";
                    value = 0;
                }
            } catch (IllegalArgumentException | IllegalStateException e) {
                Log.w(TAG, "Could not query AVC decode order", e);
            }
            if (param != null) {
                // 仅在解码器明确支持时请求按解码顺序返回，时间戳标签仍交给客体配对。
                MediaFormat ordered = new MediaFormat(format);
                ordered.setInteger(param, value);
                try {
                    codec.configure(ordered, null, null, 0);
                    codec.start();
                    return true;
                } catch (IllegalArgumentException | IllegalStateException e) {
                    if (e instanceof MediaCodec.CodecException && ((MediaCodec.CodecException) e)
                            .getErrorCode() == MediaCodec.CodecException.ERROR_RECLAIMED) throw e;
                    Log.w(TAG, "AVC decode order unavailable, retrying the default configuration", e);
                    codec.reset();
                }
            }
        }
        codec.configure(format, null, null, 0);
        codec.start();
        return false;
    }

    private final class Session {
        private boolean decodeOrder;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private AvcProtocol stream;
        private MediaCodec codec;
        private CameraYuv packer;
        private byte[] pixels;
        private long delivered;
        private boolean outputEos, fullRange, semiPlanar;

        void run(LocalSocket socket) throws IOException, ErrnoException {
            stream = new AvcProtocol(new DataInputStream(socket.getInputStream()));
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            StructPollfd input = new StructPollfd();
            input.fd = socket.getFileDescriptor();
            input.events = (short) OsConstants.POLLIN;
            StructPollfd[] poll = {input};
            String mime = stream.hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
            String name = stream.hevc ? (stream.tenBit ? "HEVC Main10" : "HEVC") : "AVC";
            if (stream.tenBit && Build.VERSION.SDK_INT < 33) {
                Log.w(TAG, "10-bit HEVC requires P010 support on API 33+");
                return;
            }
            MediaFormat format = MediaFormat.createVideoFormat(mime, stream.width, stream.height);
            outputFormat(format, mime, stream.tenBit);
            format.setByteBuffer("csd-0", stream.csd0);
            if (!stream.hevc) format.setByteBuffer("csd-1", stream.pps);
            // Only this worker accesses or releases the codec. close() just wakes the socket.
            if (closed) return;
            codec = decoder(format, mime, stream.tenBit);
            try {
                decodeOrder = startDecoder(codec, format);
                semiPlanar = !stream.tenBit && format.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                        == CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
                if (!stream.tenBit) packer = new CameraYuv(stream.width, stream.height, 0);
                pixels = new byte[stream.width * stream.height * 3 / (stream.tenBit ? 1 : 2)];
                Log.i(TAG, name + " decoder=" + codec.getName());
                out.writeInt(stream.tenBit ? 10 : 0);
                while (!closed) {
                    // 暂停时只延长两次请求间的等待，读半包或写回受阻仍按 5 秒超时。
                    if (Os.poll(poll, PAUSE_MS) == 0 || closed) return;
                    int size = stream.readSample();
                    if (closed) return;
                    submit(out, size);
                    if (size == 0) break;
                    out.writeInt(0); // no more frames in this reply
                }
            } finally {
                codec.release();
                Log.i(TAG, name + " frames=" + delivered + " submitted=" + stream.submitted());
            }
            // The guest can open the next session as soon as it reads the EOS reply.
            // Make the slot available first. The old peer's finally cannot clear a new one.
            finished(socket);
            if (!closed) out.writeInt(0);
        }

        private void submit(DataOutputStream out, int size) throws IOException {
            long deadline = SystemClock.elapsedRealtime() + 2000;
            int index;
            while ((index = codec.dequeueInputBuffer(2000)) < 0) {
                // The decoder may need an output buffer back before accepting input.
                receive(out, 0);
                if (closed || outputEos || SystemClock.elapsedRealtime() >= deadline)
                    throw new IOException("No codec input buffer");
            }
            boolean eos = size == 0;
            if (eos) {
                codec.queueInputBuffer(index, 0, 0, 0, EOS);
            } else {
                long pts = stream.putSample(codec.getInputBuffer(index));
                codec.queueInputBuffer(index, 0, size, pts, 0);
            }
            // 普通请求只短等第一帧，后续取已就绪的输出。EOS 必须排空延迟帧。
            // MediaCodec may allocate its output buffers at the first IDR.
            // In decode order there is no later input to wake a slow first-picture reader.
            // 息屏调度曾让按解码顺序输出的 AVC 超过 250 ms。上限留在客体 4 秒超时之内。
            long waitMs = decodeOrder ? 1000 : stream.submitted() == 1 ? 250 : 18;
            deadline = SystemClock.elapsedRealtime() + (eos ? 3000 : waitMs);
            long before = delivered;
            while (!closed && !outputEos) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) break;
                boolean waiting = decodeOrder ? stream.awaitingLatest() : delivered == before;
                long waitUs = eos ? 10000 : waiting ? left * 1000 : 0;
                if (!receive(out, waitUs) && !eos && !(decodeOrder && waiting)) break;
            }
            if (closed) throw new IOException("Video link closed");
            stream.checkReply(outputEos, decodeOrder);
        }

        private boolean receive(DataOutputStream out, long waitUs) throws IOException {
            int index = codec.dequeueOutputBuffer(info, waitUs);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat format = codec.getOutputFormat();
                fullRange = format.containsKey(MediaFormat.KEY_COLOR_RANGE)
                        && format.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL;
                if (!stream.tenBit && format.containsKey(MediaFormat.KEY_COLOR_FORMAT)) {
                    semiPlanar = format.getInteger(MediaFormat.KEY_COLOR_FORMAT)
                            == CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
                }
                return true;
            }
            if (index < 0) return index != MediaCodec.INFO_TRY_AGAIN_LATER;
            outputEos = (info.flags & EOS) != 0;
            int tag;
            try {
                if (info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return true;
                tag = stream.takeTag(info.presentationTimeUs);
                try (Image image = codec.getOutputImage(index)) {
                    copy(image);
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
            stream.toVideoRange(pixels, fullRange);
            out.writeInt(tag);
            out.write(pixels);
            delivered++;
            return true;
        }

        private void copy(Image image) throws IOException {
            int expected = stream.tenBit ? ImageFormat.YCBCR_P010 : ImageFormat.YUV_420_888;
            if (image == null || image.getFormat() != expected) {
                if (stream.tenBit) Log.w(TAG, "HEVC decoder did not return readable P010");
                throw new IOException("Unexpected decoder image format");
            }
            Rect crop = image.getCropRect();
            if (crop.width() != stream.width || crop.height() != stream.height || ((crop.left | crop.top) & 1) != 0)
                throw new IOException("Unsupported crop");
            Image.Plane[] p = image.getPlanes();
            if (p.length != 3) throw new IOException("Expected three YUV plane views");
            ByteBuffer y = origin(p[0], crop.left, crop.top);
            ByteBuffer u = origin(p[1], crop.left / 2, crop.top / 2);
            ByteBuffer v = origin(p[2], crop.left / 2, crop.top / 2);
            if (stream.tenBit) {
                if (p[0].getPixelStride() != 2 || p[1].getPixelStride() != 4 || p[2].getPixelStride() != 4)
                    throw new IOException("Bad P010 pixel strides");
                stream.packP010(pixels, y, p[0].getRowStride(), u, p[1].getRowStride(), v, p[2].getRowStride());
                return;
            }
            if (semiPlanar && p[0].getPixelStride() == 1
                    && CameraYuv.isInterleavedNv12(u, p[1].getRowStride(), p[1].getPixelStride(),
                            v, p[2].getRowStride(), p[2].getPixelStride(), stream.width, stream.height)) {
                packer.copyNv12Direct(pixels, 0, y, p[0].getRowStride(),
                        u, p[1].getRowStride(), v, p[2].getRowStride());
                return;
            }
            packer.copy(pixels, 0, y, p[0].getRowStride(), p[0].getPixelStride(),
                    u, p[1].getRowStride(), p[1].getPixelStride(),
                    v, p[2].getRowStride(), p[2].getPixelStride());
        }

        private ByteBuffer origin(Image.Plane plane, int x, int y) {
            ByteBuffer data = plane.getBuffer();
            data.position(data.position() + y * plane.getRowStride() + x * plane.getPixelStride());
            return data;
        }
    }
}
