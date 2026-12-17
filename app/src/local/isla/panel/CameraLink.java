// SPDX-License-Identifier: GPL-3.0-or-later

package local.isla.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.content.Context;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.view.Surface;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.json.JSONException;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    static final String ENABLED = "iphone_camera_enabled";
    static final String HAS_WIDE = "camera_has_ultra_wide";
    static final String PREFER_WIDE = "iphone_prefer_ultra_wide";
    /** Isla: the flash for photos. iOS's own flash button does not reach Android (the guest provider rejects FlashMode). */
    static final String FLASH = "isla_photo_flash";
    static final int FLASH_OFF = 0, FLASH_AUTO = 1, FLASH_ON = 2;
    static final int REQUEST = 71;
    private final Activity activity;
    private final HandlerThread thread = new HandlerThread("camera-frames");
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket");
    private final Handler sender;
    private static final class Client {
        final LocalSocket socket;
        final boolean front;
        /** The back camera at its widest zoom ratio, the guest's "Back Ultra Wide Camera". */
        final boolean wide;
        // Camera handler only. Each shutter byte needs its own frame on a preview-only stream.
        int pendingPreviewShots;
        boolean asked; // UI thread only, once per guest connection
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        Size sentPreview, sentStill;
        Client(LocalSocket socket, boolean front, boolean wide) {
            this.socket = socket;
            this.front = front;
            this.wide = wide;
        }
    }

    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile Client current;
    private volatile boolean closed;
    private volatile boolean paused;
    private boolean requestingPermission; // UI thread only
    /** Android's camera went from under an open stream: open it again on the next resume. */
    private volatile boolean lost;
    private Client activeClient;
    /** Camera handler only. Counts the opens and releases: a callback of an earlier one is stale. */
    private int generation;
    /** Timed retries, and hardware errors, since the last frame or resume. */
    private volatile int retries, errors;
    private static final int LIMIT = 5;
    private final Runnable retry = this::recover;
    private final CameraManager.AvailabilityCallback availability = new CameraManager.AvailabilityCallback() {
        // Any camera: with no concurrent cameras, letting another one go frees ours too.
        @Override public void onCameraAvailable(String id) { recover(); }
        @Override public void onCameraAccessPrioritiesChanged() { recover(); }
    };
    private CameraDevice camera;
    private ImageReader reader;
    private ImageReader stillReader;
    private CameraCaptureSession session;
    private Integer cameraRotation;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    private int copyRotation;
    /** Isla: the open camera's characteristics, for a still's focus and quality. */
    private CameraCharacteristics cameraInfo;
    /** Isla: the preview's repeating request, given back after a still's focus and exposure. */
    private CaptureRequest previewRequest;
    /** Isla: the still the guest is told of: the still stream's, or less where the stream is larger (guestStill). */
    private Size stillGuest;
    /** Isla: a still waiting for focus and exposure to settle (Shot), or null. Camera handler only. */
    private Shot shot;
    private static boolean extensionsLogged;
    /** Isla: the link of the activity in sight, for the video encoder's recording(). */
    private static volatile CameraLink live;
    /** Isla: Android's encoder records (VideoEncoderLink): the preview holds 30 frames a second. Camera handler only. */
    private boolean recording;
    /** Isla: preview frames the camera gave while the last one was still on its way (camera handler only). */
    private int busyFrames;
    private long copyNanos;
    private final AtomicInteger sentFrames = new AtomicInteger();
    private final AtomicLong sendNanos = new AtomicLong();
    private final PreviewStats stats = new PreviewStats();

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        path = new File(Kernel.home(activity), "camera.sock");  // beside the root: where ikernel looks
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        bound.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
        listener = new LocalServerSocket(bound.getFileDescriptor());
        thread.start();
        handler = new Handler(thread.getLooper());
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.registerAvailabilityCallback(availability, handler);
        socketThread.start();
        sender = new Handler(socketThread.getLooper());
        new Thread(this::serve, "camera-link").start();
        live = this;
    }

    private void serve() {
        while (!closed) {
            try {
                LocalSocket peer = listener.accept();
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                new Thread(() -> handleClient(peer), "camera-peer").start();
            } catch (IOException e) {
                if (!closed) Log.w("iDroidCamera", "Capture listener closed", e);
            }
        }
    }

    private void handleClient(LocalSocket peer) {
        Client client = null;
        try (LocalSocket socket = peer) {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            socket.setSoTimeout(5000);
            int mode = socket.getInputStream().read();
            // Isla: iOS's camera asks here first for an encoder of its own (guest/camera/encoder.m).
            // Refused, it takes the registered one, Isla's (VideoEncoderLink, kernel/avcenc.cpp).
            if (mode == 8) return;
            if (mode != 5 && mode != 6 && mode != 7) return;
            socket.setSoTimeout(0);
            client = new Client(socket, mode == 7, mode == 6);
            Client previous;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
            }
            if (previous != null) {
                // The replacement may leave before open() releases the old camera.
                handler.post(() -> releaseCameraIf(previous));
                disconnect(previous.socket);
            }
            Client active = client;
            activity.runOnUiThread(() -> startWhenAllowed(active));
            while (socket.getInputStream().read() == 1)
                handler.post(() -> captureStill(active));
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) current = null;
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (wasCurrent) handler.post(() -> releaseCameraIf(finishing));
            }
        }
    }

    private void startWhenAllowed(Client client) {
        if (closed || paused || current != client || requestingPermission) return;
        if (granted()) handler.post(() -> open(client));
        else if (!client.asked) {
            client.asked = requestingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
        }
    }

    private boolean granted() {
        return activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    void permissionResult(boolean allowed) {
        requestingPermission = false;
        Client client = current;
        if (closed || client == null) return;
        client.asked = true;
        if (allowed) handler.post(() -> open(client));
        // A denial must not cut the guest socket. The user can grant access in Android
        // settings and return to the same preview without relaunching Camera.
        else if (!paused) android.widget.Toast.makeText(activity, R.string.camera_permission_off,
                android.widget.Toast.LENGTH_LONG).show();
    }

    private void open(Client client) {
        if (closed || paused || current != client || !granted()) return;
        releaseCamera();
        lost = false;
        handler.removeCallbacks(retry);
        final int opened = generation;
        activeClient = client;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) { disconnect(client.socket); return; }
        try {
            int facing = client.front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(facing).equals(info.get(CameraCharacteristics.LENS_FACING))) continue;
                Size[] sizes = yuvSizes(info);
                if (sizes == null || stillSize(activity, info, sizes) == null) continue;
                // Some guests offer only 1x and 2x even when the profile has both lenses.
                // Use the same logical camera for preview and stills. A stale preference
                // must never prevent the ordinary back stream from opening.
                boolean preferWide = !client.front && Device.current(activity) == Device.PHONE
                        && activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
                Float zoom = client.wide || preferWide ? widestZoom(info) : null;
                if (client.wide && zoom == null) continue;
                Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int degrees = mount == null ? 0 : (mount + 270) % 360;
                Integer rotation = scalerRotation(info, degrees);
                int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                        ? 0 : degrees;
                manager.openCamera(id, new CameraDevice.StateCallback() {
                    @Override public void onOpened(CameraDevice device) {
                        if (opened != generation || current != client || closed || paused) {
                            device.close();
                            return;
                        }
                        camera = device;
                        cameraRotation = rotation;
                        zoomRatio = zoom;
                        copyRotation = softwareRotation;
                        cameraInfo = info;
                        logExtensions(device.getId());
                        startPreview(client, sizes, info);
                    }
                    @Override public void onDisconnected(CameraDevice device) {
                        if (opened != generation) { device.close(); return; }
                        if (camera == device) releaseCamera();
                        else device.close();
                        Log.w("iDroidCamera", "Android took the camera away");
                        lose();  // the guest stays: iOS does not reconnect a cut stream
                    }
                    @Override public void onError(CameraDevice device, int error) {
                        if (opened != generation) { device.close(); return; }
                        Log.w("iDroidCamera", "Camera error " + error);
                        if (camera == device) releaseCamera();
                        else device.close();
                        if (error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE) errors++;
                        lose();
                    }
                }, handler);
                return;
            }
        } catch (CameraAccessException | SecurityException e) {
            Log.w("iDroidCamera", "Cannot open requested camera", e);
            if (e instanceof CameraAccessException) {  // in use elsewhere, for now
                lose();
                return;
            }
        }
        disconnect(client.socket);
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    /**
     * Isla: the largest preview to try first: 1920x1440 gives 1080p video its 16:9 crop without
     * scaling up (tools/fwprep/camera.go). Each frame is copied, sent through the socket and
     * converted by the guest, so a smaller one follows where the camera does not take it beside
     * the still stream. files/camera.preview (WxH, as 960x720) caps it.
     */
    private static final int[][] PREVIEW_CAPS = {{1920, 1440}, {1440, 1080}, {1280, 720}};
    /** Camera2 guarantees PREVIEW beside maximum YUV up to the display's size and 1080p. */
    private static final long GUARANTEED_AREA = 1920L * 1080;

    /** The previews to try, the best first; the first is what a guest that has none is told. */
    private static List<Size> previewSizes(Context context, Size[] sizes) {
        List<int[]> caps = new ArrayList<>();
        int[] cap = previewCap(context);
        if (cap != null) caps.add(cap);
        for (int[] c : PREVIEW_CAPS)
            if (cap == null || (long) c[0] * c[1] < (long) cap[0] * cap[1]) caps.add(c);
        // 8 GB phones keep 720p: a larger preview is their still too (stillStream).
        if (cap == null && constrainedMemory(context)) caps = caps.subList(caps.size() - 1, caps.size());
        List<Size> found = new ArrayList<>();
        for (int[] c : caps) {
            Size size = selectSize(sizes, c[0], c[1]);
            if (size != null && !found.contains(size)) found.add(size);
        }
        return found;
    }

    private static Size previewSize(Context context, Size[] sizes) {
        List<Size> found = previewSizes(context, sizes);
        return found.isEmpty() ? null : found.get(0);
    }

    /** files/camera.preview: the largest preview, as WxH, or null. */
    private static int[] previewCap(Context context) {
        File file = new File(Kernel.home(context), "camera.preview");
        if (!file.isFile() || file.length() > 32) return null;
        try {
            String text = new String(java.nio.file.Files.readAllBytes(file.toPath()),
                    java.nio.charset.StandardCharsets.US_ASCII).trim();
            String[] wh = text.split("x");
            int w = Integer.parseInt(wh[0]), h = Integer.parseInt(wh[1]);
            if (wh.length == 2 && w >= 320 && h >= 240 && w <= 4096 && h <= 4096) return new int[]{Math.max(w, h), Math.min(w, h)};
        } catch (IOException | RuntimeException e) {
            Log.w("iDroidCamera", "files/camera.preview is not WxH", e);
        }
        return null;
    }

    private static boolean constrainedMemory(Context context) {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        if (am == null) return false;
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(info);
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return info.totalMem > 0 && info.totalMem <= 9L * 1024 * 1024 * 1024;
    }

    /** The largest still the guest's camera profile takes (tools/fwprep/camera.go). */
    static final int GUEST_STILL_SIDE = 4096, GUEST_STILL_AREA = 4096 * 3072;
    /** Isla: the largest still stream asked of the camera (a 64 MP sensor's 16 MP, binned). */
    private static final int STREAM_LONG = 4640, STREAM_SHORT = 3480;

    /** The still the guest is told of: the still stream's, scaled down to what the guest takes. */
    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        Size stream = stillStream(context, info, sizes);
        return stream == null ? null : guestStill(stream);
    }

    /**
     * Isla: the guest's still for a still stream: the stream's own where the guest takes it, else
     * an iPhone's 12 MP (4032x3024) for a 4:3 stream, or the most the guest takes of its shape.
     * A 16 MP stream scaled down is sharper than an 8 MP one taken as it is.
     */
    static Size guestStill(Size stream) {
        int w = stream.getWidth(), h = stream.getHeight();
        if (w <= GUEST_STILL_SIDE && h <= GUEST_STILL_SIDE && (long) w * h <= GUEST_STILL_AREA) return stream;
        if (Math.abs(3 * Math.max(w, h) - 4 * Math.min(w, h)) <= Math.max(w, h) / 50)
            return w >= h ? new Size(4032, 3024) : new Size(3024, 4032);
        double k = Math.min(Math.min((double) GUEST_STILL_SIDE / w, (double) GUEST_STILL_SIDE / h),
                Math.sqrt((double) GUEST_STILL_AREA / ((long) w * h)));
        return new Size((int) (w * k) & ~15, (int) (h * k) & ~15);
    }

    /** What the camera takes a still at: the guest's still, or larger (guestStill scales it). */
    private static Size stillStream(Context context, CameraCharacteristics info, Size[] sizes) {
        // On 8 GB devices, pairing a 12 MP YUV_420_888 burst stream with preview causes
        // Android's camera HAL (DMA-BUF/ISP rings), ImageReader, and guest pixel-buffer
        // pools to spike hundreds of megabytes and trigger Android LMK seconds after
        // opening Camera. Reuse the preview stream for stills on 8 GB phones, falling
        // back to the smallest valid YUV size if no preview size fits the display.
        if (constrainedMemory(context)) {
            Size preview = previewSize(context, sizes);
            if (preview != null) return preview;
            return selectSmallestSize(sizes, 4096, 3072);
        }
        int[] caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, STREAM_LONG, STREAM_SHORT);
        }
        return previewSize(context, sizes);
    }

    static Size selectSmallestSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            if (area < bestArea) {
                best = size;
                bestArea = area;
            }
        }
        return best;
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    /**
     * The lowest CONTROL_ZOOM_RATIO of a camera whose range goes below 1x (a logical camera that
     * switches to its ultrawide lens there, as the S24 Ultra's back camera does at 0.6x), or null.
     */
    static Float widestZoom(CameraCharacteristics info) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        android.util.Range<Float> range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null || range.getLower() == null || range.getLower() >= 0.95f) return null;
        return range.getLower();
    }

    static JSONObject capabilities(Context context) throws CameraAccessException, JSONException {
        return capabilities(context, false);
    }

    /**
     * The lenses the guest's D27 profile is prepared for: the first front and back cameras, and,
     * unless {@code noUltraWide}, the back camera again at its widest zoom ratio as "Back Ultra
     * Wide Camera" where that ratio is below 1x ({@link #widestZoom}).
     */
    static JSONObject capabilities(Context context, boolean noUltraWide) throws CameraAccessException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        JSONObject lenses = new JSONObject();
        if (manager == null) return lenses;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics info = manager.getCameraCharacteristics(id);
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                  facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
            String name = facing == CameraCharacteristics.LENS_FACING_FRONT ? "Front Camera" : "Back Camera";
            if (lenses.has(name)) continue;
            Size[] sizes = yuvSizes(info);
            if (sizes == null) continue;
            Size still = stillSize(context, info, sizes);
            if (still == null) continue;
            JSONObject lens = new JSONObject();
            lens.put("width", still.getWidth()).put("height", still.getHeight());
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
            SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
            Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
            if (physical != null && pixels != null && pixels.getWidth() > 0)
                lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
            if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
            if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
            Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
            if (focus != null) lens.put("hasAutoFocus", focus > 0);
            lenses.put(name, lens);
            Float zoom = facing == CameraCharacteristics.LENS_FACING_BACK && !noUltraWide ? widestZoom(info) : null;
            if (zoom != null && !lenses.has(ULTRA_WIDE)) {
                // The logical camera's stream at its widest zoom: its size, and a focal length
                // scaled by the ratio. Aperture, pixel size and focus are the ultra wide sensor's
                // own where Camera2 names it (the widest of the physical cameras), else left out
                // rather than taken from the wide lens.
                JSONObject wide = new JSONObject();
                wide.put("width", still.getWidth()).put("height", still.getHeight());
                if (focal != null && focal.length > 0) wide.put("FocalLength", focal[0] * zoom);
                CameraCharacteristics ultra = widestPhysical(manager, info);
                if (ultra != null) {
                    float[] uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                    SizeF uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                    Size uPixels = ultra.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                    Float uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                    if (uPhysical != null && uPixels != null && uPixels.getWidth() > 0)
                        wide.put("PixelSize", 1000.0 * uPhysical.getWidth() / uPixels.getWidth());
                    if (uApertures != null && uApertures.length > 0) wide.put("LensFNumber", uApertures[0]);
                    if (uFocus != null) wide.put("hasAutoFocus", uFocus > 0);
                }
                lenses.put(ULTRA_WIDE, wide);
            }
        }
        return lenses;
    }

    /**
     * The physical camera behind a logical one with the shortest focal length, shorter than the
     * logical camera's own: its ultra wide sensor. Null where Camera2 names none (API < 28, a
     * camera that is not logical, or no physical camera wider than the logical one).
     */
    private static CameraCharacteristics widestPhysical(CameraManager manager, CameraCharacteristics logical) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null;
        float[] own = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float best = own != null && own.length > 0 ? own[0] : Float.MAX_VALUE;
        CameraCharacteristics widest = null;
        for (String id : logical.getPhysicalCameraIds()) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (f != null && f.length > 0 && f[0] < best) {
                    best = f[0];
                    widest = c;
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // not readable: not this one
            }
        }
        return widest;
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (degrees == 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
        if (modes == null) return null;
        int wanted = degrees == 90 ? CaptureRequest.SCALER_ROTATE_AND_CROP_90
                : degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180 : CaptureRequest.SCALER_ROTATE_AND_CROP_270;
        for (int mode : modes) if (mode == wanted) return mode;
        return CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        return builder(template, target).build();
    }

    private CaptureRequest.Builder builder(int template, Surface target) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
        Range<Integer> steady = recording && template == CameraDevice.TEMPLATE_PREVIEW ? recordingRange() : null;
        if (steady != null) builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, steady);
        builder.addTarget(target);
        return builder;
    }

    private void startPreview(Client client, Size[] sizes, CameraCharacteristics info) {
        try {
            OutputStream out = client.socket.getOutputStream();
            // A display mode that changed meanwhile would choose other sizes than the guest has.
            Size still = client.sentStill != null ? client.sentStill : stillSize(activity, info, sizes);
            List<Size> previews = new ArrayList<>();
            if (client.sentPreview != null) previews.add(client.sentPreview);
            else previews.addAll(previewSizes(activity, sizes));
            if (previews.isEmpty()) previews.add(still);
            for (int i = 0; ; i++) {
                Size preview = previews.get(i);
                reader = makeReader(client, out, preview, preview, 0);
                stillGuest = preview;
                if (!still.equals(preview)) {
                    // Isla: the camera's largest still where the guest's is that scaled down.
                    if (stillReader == null) {
                        Size stream = stillStream(activity, info, sizes);
                        if (stream == null || !guestStill(stream).equals(still)) stream = still;
                        stillReader = makeReader(client, out, stream, still, 1);
                    }
                    stillGuest = still;
                } else if (stillReader != null) {
                    stillReader.close();
                    stillReader = null;
                }
                if (i + 1 >= previews.size()) break;
                // Isla: a preview larger than Camera2 guarantees only where the camera says it takes it.
                Boolean takes = takes();
                if (Boolean.TRUE.equals(takes) || (takes == null && (long) preview.getWidth() * preview.getHeight() <= GUARANTEED_AREA))
                    break;
                Log.i("iDroidCamera", "preview " + preview + (takes == null ? " not known to work" : " not taken")
                      + (stillReader != null ? " beside still " + stillReader.getWidth() + "x" + stillReader.getHeight() : ""));
                reader.close();
                reader = null;
            }
            try { configureSession(client); }
            catch (IllegalArgumentException e) { retryPreviewOnly(client); }
        } catch (IOException | CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Preview configuration failed", e);
            // The camera went while it was being set up, or the guest's end failed.
            if (e instanceof CameraAccessException || e instanceof IllegalStateException) lose();
            else disconnect(client.socket);
        }
    }

    /** Isla: whether the camera takes the preview and still streams together, or null where it cannot tell. */
    private Boolean takes() throws CameraAccessException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
        List<OutputConfiguration> outputs = new ArrayList<>();
        outputs.add(new OutputConfiguration(reader.getSurface()));
        if (stillReader != null) outputs.add(new OutputConfiguration(stillReader.getSurface()));
        SessionConfiguration config = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs,
                Runnable::run, new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession unused) {}
                    @Override public void onConfigureFailed(CameraCaptureSession unused) {}
                });
        try {
            return camera.isSessionConfigurationSupported(config);
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            return null;
        }
    }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        final int opened = generation;
        camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || current != client || closed || paused) {
                    configured.close();
                    return;
                }
                session = configured;
                try {
                    Size previewSent = new Size(reader.getWidth(), reader.getHeight());
                    Size stillSent = stillReader != null ? stillGuest : previewSent;
                    boolean swap = copyRotation == 90 || copyRotation == 270;
                    ByteBuffer dimensions = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
                    for (Size sent : new Size[]{previewSent, stillSent})
                        dimensions.putInt(swap ? sent.getHeight() : sent.getWidth()).putInt(swap ? sent.getWidth() : sent.getHeight());
                    if (client.sentPreview == null) {
                        client.socket.getOutputStream().write(dimensions.array());
                        client.sentPreview = previewSent;
                        client.sentStill = stillSent;
                    }
                    Log.i("iDroidCamera", "Camera2 " + camera.getId() + " preview " + previewSent + " still " + stillSent
                          + (stillReader != null && stillReader.getWidth() != stillSent.getWidth()
                             ? " from " + stillReader.getWidth() + "x" + stillReader.getHeight() : "")
                          + " copy rotation " + copyRotation + (zoomRatio == null ? "" : " zoom " + zoomRatio));
                    previewRequest = preview;
                    stats.reset();
                    configured.setRepeatingRequest(preview, stats, handler);
                } catch (CameraAccessException | IllegalStateException e) { lose(); }
                catch (IOException e) { disconnect(client.socket); }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened != generation || current != client || closed || paused) return;
                try { retryPreviewOnly(client); }
                catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { disconnect(client.socket); }
            }
        }, handler);
    }

    private void retryPreviewOnly(Client client) throws CameraAccessException {
        // A guest told of a larger still stream cannot take stills from the preview's.
        if (stillReader == null || (client.sentStill != null && !client.sentStill.equals(client.sentPreview))) {
            disconnect(client.socket);
            return;
        }
        stillReader.close();
        stillReader = null;
        configureSession(client);
    }

    private ImageReader makeReader(Client client, OutputStream out, Size size, Size guest, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        byte[] frame = new byte[payload + guest.getWidth() * guest.getHeight() * 3 / 2];
        CameraYuv yuv = new CameraYuv(width, height, rotation);
        // Isla: a still stream larger than the guest's is packed whole, then scaled on the sender.
        boolean turned = rotation == 90 || rotation == 270;
        byte[] whole = guest.equals(size) ? null : new byte[width * height * 3 / 2];
        int wholeW = turned ? height : width, wholeH = turned ? width : height;
        int guestW = turned ? guest.getHeight() : guest.getWidth(), guestH = turned ? guest.getWidth() : guest.getHeight();
        frame[0] = (byte) tag;
        ByteBuffer header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        // acquireLatestImage needs two free slots in addition to the waiting preview.
        int maxImages = tag == 1 ? 2 : 3;
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, maxImages);
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private boolean sending;
            private Image pending;
            private boolean shotAtAcquisition;

            @Override public void onImageAvailable(ImageReader source) {
                if (current != client || (source != reader && source != stillReader)) return;
                if (sending && tag == 1) return;
                Image next = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage();
                if (next == null) return;
                // A preview waiting on the socket cannot satisfy a later shutter request.
                shotAtAcquisition = client.pendingPreviewShots > 0;
                if (sending) {
                    // A short socket stall shouldn't cost the recorder a frame. On
                    // longer stalls keep draining Camera2 and replace stale previews.
                    if (pending != null) {
                        pending.close();
                        busyFrames++;
                    }
                    pending = next;
                    return;
                }
                send(source, next);
            }

            private void send(ImageReader source, Image next) {
                try (Image image = next) {
                    retries = errors = 0;
                    long copyStart = System.nanoTime();
                    header.putLong(1, image.getTimestamp());
                    Image.Plane[] planes = image.getPlanes();
                    Image.Plane y = planes[0], u = planes[1], v = planes[2];
                    yuv.copy(whole != null ? whole : frame, whole != null ? 0 : payload,
                            y.getBuffer(), y.getRowStride(), y.getPixelStride(),
                            u.getBuffer(), u.getRowStride(), u.getPixelStride(),
                            v.getBuffer(), v.getRowStride(), v.getPixelStride());
                    if (tag == 0) {
                        copyNanos += System.nanoTime() - copyStart;
                        frame[0] = 0;
                        if (shotAtAcquisition) {
                            frame[0] = 1;
                            client.pendingPreviewShots--;
                        }
                    }
                }
                sending = true;
                sender.post(() -> {
                    if (whole != null) {
                        long start = android.os.SystemClock.elapsedRealtime();
                        CameraYuv.scaleNv12(whole, wholeW, wholeH, frame, payload, guestW, guestH);
                        Log.i("iDroidCamera", "still " + wholeW + "x" + wholeH + " scaled to " + guestW + "x" + guestH
                              + " in " + (android.os.SystemClock.elapsedRealtime() - start) + " ms");
                    }
                    long sendStart = System.nanoTime();
                    try { out.write(frame); }
                    catch (IOException e) { disconnect(client.socket); }
                    if (tag == 0) {
                        sendNanos.addAndGet(System.nanoTime() - sendStart);
                        sentFrames.incrementAndGet();
                    }
                    handler.post(() -> {
                        sending = false;
                        if (tag == 1) onImageAvailable(source);
                        else if (pending != null) {
                            Image latest = pending;
                            pending = null;
                            if (current == client && source == reader) send(source, latest);
                            else latest.close();
                        }
                    });
                });
            }
        }, handler);
        return images;
    }

    /**
     * Isla: what the preview did, logged every 5 s: frames from the camera and sent to iOS, their
     * exposure and frame time (a dark room lengthens both), and the time to copy and send one.
     */
    private final class PreviewStats extends CameraCaptureSession.CaptureCallback {
        private long since, exposure, duration;
        private int frames;

        void reset() {  // camera handler
            since = frames = 0;
            exposure = duration = 0;
            busyFrames = 0;
            copyNanos = 0;
            sentFrames.set(0);
            sendNanos.set(0);
        }

        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult r) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (since == 0) since = now;
            frames++;
            Long e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME), d = r.get(CaptureResult.SENSOR_FRAME_DURATION);
            if (e != null) exposure += e;
            if (d != null) duration += d;
            if (now - since < 5000) return;
            float seconds = (now - since) / 1000f;
            int sent = sentFrames.getAndSet(0);
            ImageReader preview = reader;
            Log.i("iDroidCamera", String.format(Locale.ROOT,
                    "preview %s: %.1f fps from the camera, %.1f sent, %d while busy; exposure %.1f ms, frame %.1f ms,"
                    + " range %s%s; copy %.1f ms, send %.1f ms",
                    preview == null ? "-" : preview.getWidth() + "x" + preview.getHeight(),
                    frames / seconds, sent / seconds, busyFrames, exposure / 1e6 / frames, duration / 1e6 / frames,
                    r.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE), recording ? " recording" : "",
                    sent == 0 ? 0 : copyNanos / 1e6 / sent, sent == 0 ? 0 : sendNanos.getAndSet(0) / 1e6 / sent));
            since = now;
            frames = busyFrames = 0;
            exposure = duration = copyNanos = 0;
            sendNanos.set(0);
        }
    }

    /** Isla: Android's encoder started or stopped recording (VideoEncoderLink). */
    static void recording(boolean on) {
        CameraLink link = live;
        if (link != null && !link.closed) link.handler.post(() -> link.setRecording(on));
    }

    private void setRecording(boolean on) {
        if (recording == on) return;
        recording = on;
        if (session == null || previewRequest == null || reader == null) return;
        try {
            previewRequest = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
            // A still settling focus and exposure gives the preview back when it is taken (take).
            if (shot == null) session.setRepeatingRequest(previewRequest, stats, handler);
            Log.i("iDroidCamera", (on ? "recording: preview at " + recordingRange() : "recording ended: preview as the camera likes")
                  + " frames a second");
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { lose(); }
    }

    /** Isla: the steadiest range that reaches 30 frames a second, as a phone records video; null for none. */
    private Range<Integer> recordingRange() {
        CameraCharacteristics info = cameraInfo;
        Range<Integer>[] ranges = info == null ? null : info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> best = null;
        if (ranges != null)
            for (Range<Integer> r : ranges)
                if (r.getUpper() == 30 && (best == null || r.getLower() > best.getLower())) best = r;
        return best;
    }

    /**
     * Isla: a still as a phone's camera app takes one: focus and exposure settle first (an
     * autofocus trigger and an exposure precapture on the preview), then the still is taken with
     * the camera's best noise reduction and sharpening. At most SETTLE_MS of waiting.
     */
    private final class Shot {
        final Client client;
        final int opened = generation;
        long triggerFrame = Long.MAX_VALUE;
        int more;  // shutter presses while it settled: each one its own still
        /** The AE mode that fires the flash, from the setting when the shutter was pressed, or null. */
        final Integer flash = flashMode();

        Shot(Client client) { this.client = client; }
    }

    private static final long SETTLE_MS = 900;
    /** A flash shot meters with a pre-flash first: give it longer. */
    private static final long FLASH_SETTLE_MS = 2500;

    /** The AE mode for the flash setting, or null: off, no flash on this camera, or a mode it lacks. */
    private Integer flashMode() {
        CameraCharacteristics info = cameraInfo;
        if (info == null || !Boolean.TRUE.equals(info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) return null;
        int setting = activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getInt(FLASH, FLASH_OFF);
        int mode = setting == FLASH_AUTO ? CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                : setting == FLASH_ON ? CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH : -1;
        if (mode < 0 || !has(info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES), mode)) return null;
        return mode;
    }

    private void captureStill(Client client) {
        if (current != client || activeClient != client || session == null) return;
        if (stillReader == null) { client.pendingPreviewShots++; return; }
        if (shot != null) { shot.more++; return; }
        Shot s = shot = new Shot(client);
        if (previewRequest == null || cameraInfo == null) { take(s); return; }
        try {
            CaptureRequest.Builder trigger = builder(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
            if (focuses()) trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START);
            trigger.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            // A flash shot keeps the same AE mode from the pre-flash metering to the still.
            CaptureRequest waiting = previewRequest;
            if (s.flash != null) {
                trigger.set(CaptureRequest.CONTROL_AE_MODE, s.flash);
                CaptureRequest.Builder flashPreview = builder(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
                flashPreview.set(CaptureRequest.CONTROL_AE_MODE, s.flash);
                waiting = flashPreview.build();
            }
            session.capture(trigger.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession cs, CaptureRequest req, TotalCaptureResult r) {
                    if (shot == s) s.triggerFrame = r.getFrameNumber();
                }
            }, handler);
            session.setRepeatingRequest(waiting, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession cs, CaptureRequest req, TotalCaptureResult r) {
                    if (shot == s && r.getFrameNumber() > s.triggerFrame && settled(r)) take(s);
                }
            }, handler);
            handler.postDelayed(() -> take(s), s.flash != null ? FLASH_SETTLE_MS : SETTLE_MS);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            shot = null;
            lose();
        }
    }

    private boolean focuses() {
        Float nearest = cameraInfo == null ? null : cameraInfo.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        return nearest != null && nearest > 0f;
    }

    private boolean settled(CaptureResult r) {
        Integer af = r.get(CaptureResult.CONTROL_AF_STATE), ae = r.get(CaptureResult.CONTROL_AE_STATE);
        boolean focused = !focuses() || af == null || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                || af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED;
        boolean exposed = ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED
                || ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED;
        return focused && exposed;
    }

    private void take(Shot s) {
        if (shot != s) return;
        shot = null;
        Client client = s.client;
        if (s.opened != generation || current != client || activeClient != client || session == null || stillReader == null)
            return;
        try {
            // Without the flash, the preview goes back first. With it, the preview keeps the
            // flash's AE mode until the stills are taken, then goes back.
            if (previewRequest != null && s.flash == null) session.setRepeatingRequest(previewRequest, stats, handler);
            CaptureRequest.Builder still = builder(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface());
            highQuality(still);
            if (s.flash != null) still.set(CaptureRequest.CONTROL_AE_MODE, s.flash);
            CaptureRequest request = still.build();
            final int stills = s.more + 1;
            CameraCaptureSession.CaptureCallback failed = new CameraCaptureSession.CaptureCallback() {
                int done;
                @Override public void onCaptureCompleted(CameraCaptureSession cs, CaptureRequest req, TotalCaptureResult r) {
                    finished();
                }
                @Override public void onCaptureFailed(CameraCaptureSession cs, CaptureRequest req,
                                                      CaptureFailure failure) {
                    if (!paused && !lost) disconnect(client.socket);
                    finished();
                }
                private void finished() {
                    if (s.flash == null || ++done < stills) return;
                    if (s.opened != generation || session == null || previewRequest == null || shot != null) return;
                    try {
                        session.setRepeatingRequest(previewRequest, stats, handler);
                    } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { lose(); }
                }
            };
            for (int i = 0; i < stills; i++) session.capture(request, failed, handler);
            if (focuses() && previewRequest != null) {  // back to continuous focus
                CaptureRequest.Builder cancel = builder(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
                cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(cancel.build(), null, handler);
            }
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) { lose(); }
    }

    /** Isla: the camera's best noise reduction, sharpening and lens correction, where it has them. */
    private void highQuality(CaptureRequest.Builder b) {
        CameraCharacteristics info = cameraInfo;
        if (info == null) return;
        if (has(info.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
                CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY))
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY);
        if (has(info.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES), CameraMetadata.EDGE_MODE_HIGH_QUALITY))
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY);
        if (has(info.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES),
                CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY))
            b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY);
    }

    private static boolean has(int[] modes, int mode) {
        if (modes != null) for (int m : modes) if (m == mode) return true;
        return false;
    }

    /** Isla: which of the phone maker's own processing (HDR, night) other apps may use, for later. */
    private void logExtensions(String id) {
        if (extensionsLogged || Build.VERSION.SDK_INT < 31) return;
        extensionsLogged = true;
        try {
            CameraManager manager = activity.getSystemService(CameraManager.class);
            if (manager == null) return;
            List<Integer> supported = manager.getCameraExtensionCharacteristics(id).getSupportedExtensions();
            Log.i("iDroidCamera", "Camera2 " + id + " extensions " + supported
                  + " (0 auto, 1 face retouch, 2 bokeh, 3 HDR, 4 night)");
        } catch (RuntimeException | CameraAccessException e) {
            Log.w("iDroidCamera", "no camera extensions", e);
        }
    }

    /** Camera handler only. The camera is gone or was not to be had: ask again shortly, and
     *  whenever Android says it is free. */
    private void lose() {
        lost = true;
        handler.removeCallbacks(retry);
        if (retries < LIMIT) handler.postDelayed(retry, 500L << retries++);
    }

    private void recover() {
        Client client = current;
        if (lost && !paused && !closed && client != null && errors < LIMIT) open(client);
    }

    private void releaseCameraIf(Client owner) {
        if (activeClient == owner) releaseCamera();
    }

    private void releaseCamera() {
        generation++;
        activeClient = null;
        shot = null;
        previewRequest = null;
        if (session != null) { session.close(); session = null; }
        if (camera != null) { camera.close(); camera = null; }
        if (reader != null) { reader.close(); reader = null; }
        if (stillReader != null) { stillReader.close(); stillReader = null; }
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    /** The activity is out of sight: let Android's camera go, but keep the guest's connection.
     *  iOS does not reconnect a stream that is cut, and its preview stayed frozen. */
    void pause() {
        paused = true;
        Log.i("iDroidCamera", "paused, " + (current != null ? "iOS connected" : "no stream"));
        releaseNow();
    }

    void resume() {
        if (!paused && !lost) return;
        paused = false;
        lost = false;
        retries = errors = 0;
        Client client = current;
        Log.i("iDroidCamera", "resumed, " + (client != null ? "iOS connected" : "no stream"));
        if (client != null) startWhenAllowed(client);
    }

    private void releaseNow() {
        if (Thread.currentThread() == thread) {
            releaseCamera();
        } else {
            CountDownLatch released = new CountDownLatch(1);
            if (handler.post(() -> {
                try { releaseCamera(); }
                finally { released.countDown(); }
            })) {
                try { released.await(1, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    @Override public void close() {
        Client peer;
        synchronized (this) {
            closed = true;
            peer = current;
            current = null;
        }
        if (live == this) live = null;
        if (peer != null) disconnect(peer.socket);
        try { listener.close(); } catch (IOException ignored) {}
        try { bound.close(); } catch (IOException ignored) {}
        path.delete();
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager != null) manager.unregisterAvailabilityCallback(availability);
        releaseNow();
        thread.quitSafely();
        socketThread.quitSafely();
    }
}
