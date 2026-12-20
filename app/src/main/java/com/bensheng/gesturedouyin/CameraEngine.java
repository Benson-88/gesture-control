package com.bensheng.gesturedouyin;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;

import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 前置摄像头 Camera2 取帧 -> 转正 Bitmap -> MediaPipe Hand Landmarker (VIDEO 模式)
 * -> GestureDetector。只在被要求时开摄像头，画面不出手机。
 */
public class CameraEngine {

    private static final String TAG = "GestureCam";

    private final Context context;
    private final GestureDetector detector;
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandLandmarker landmarker;
    private int sensorOrientation = 270;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean busy = new AtomicBoolean(false);
    private long lastFrameAt = 0;
    private volatile long lastImageAt = 0;      // 最近一次收到摄像头帧（看门狗用）
    private volatile long busySince = 0;
    private int reconnectAttempts = 0;
    public volatile int restartCount = 0;       // 自愈重启次数（状态面板显示）

    private volatile long handActiveUntil = 0;  // 最近见过手 -> 到这个时刻前保持高帧率
    private Range<Integer> fpsRange = null;       // 传感器出帧帧率上限（省电）
    // 复用缓冲，避免每帧 new 几 MB 对象造成 GC 抖动和发热
    private byte[] yBytes, uBytes, vBytes;
    private int[] pixels;
    private Bitmap outBmp;

    public volatile String status = "未启动";

    public long lastImageAgeMs() {
        long t = lastImageAt;
        return t == 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - t;
    }

    public CameraEngine(Context context, GestureDetector detector) {
        this.context = context.getApplicationContext();
        this.detector = detector;
    }

    public boolean isRunning() { return running.get(); }

    public synchronized void start() {
        if (running.get()) return;
        running.set(true);
        reconnectAttempts = 0;
        lastImageAt = SystemClock.elapsedRealtime();
        thread = new HandlerThread("gesture-cam");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(this::openCamera);
        handler.postDelayed(watchdog, 2000);
    }

    public synchronized void stop() {
        if (!running.getAndSet(false)) return;
        status = "已停止";
        if (handler != null) {
            handler.removeCallbacks(watchdog);
            handler.post(() -> {
                closeCamera();
                if (landmarker != null) { landmarker.close(); landmarker = null; }
                if (outBmp != null) { outBmp.recycle(); outBmp = null; }
            });
            handler.postDelayed(() -> { if (thread != null) thread.quitSafely(); }, 300);
        }
    }

    /** 强制重启整条管线（服务看门狗调用）。 */
    public synchronized void forceRestart(String why) {
        Log.w(TAG, "forceRestart: " + why);
        stop();
        // 等旧线程把摄像头/模型关干净再开，避免旧 close 关掉新管线
        new Handler(android.os.Looper.getMainLooper()).postDelayed(this::start, 700);
    }

    /**
     * 看门狗：每 2 秒查一次。摄像头断开/被系统回收/帧流停滞时自动重开，
     * 不再像 V3 那样断了就一直没反应。
     */
    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (!running.get() || handler == null) return;
            long now = SystemClock.elapsedRealtime();
            if (busy.get() && busySince > 0 && now - busySince > 3000) {
                busy.set(false); // 识别卡死兜底
            }
            if (now - lastImageAt > 4000) {
                restartCount++;
                status = "摄像头无帧，自动重启中（第" + restartCount + "次）";
                Log.w(TAG, "watchdog: no frames for " + (now - lastImageAt) + "ms, reopening");
                lastImageAt = now; // 给重开留出时间，避免连环重启
                closeCamera();
                if (landmarker != null) { try { landmarker.close(); } catch (Exception ignored) {} landmarker = null; }
                handler.postDelayed(() -> { if (running.get()) openCamera(); }, 500);
            }
            handler.postDelayed(this, 2000);
        }
    };

    /** 断开/报错后带退避自动重连（0.8s 起，封顶 5s）。 */
    private void scheduleReconnect(String why) {
        if (!running.get() || handler == null) return;
        closeCamera();
        long delay = Math.min(5000, 800L << Math.min(reconnectAttempts, 3));
        reconnectAttempts++;
        restartCount++;
        status = why + "，自动重连中（第" + restartCount + "次）";
        lastImageAt = SystemClock.elapsedRealtime() + delay; // 重连期间不触发看门狗
        handler.postDelayed(() -> { if (running.get()) openCamera(); }, delay);
    }

    private void ensureLandmarker() {
        if (landmarker != null) return;
        BaseOptions base = BaseOptions.builder()
                .setModelAssetPath("hand_landmarker.task")
                .build();
        HandLandmarker.HandLandmarkerOptions options =
                HandLandmarker.HandLandmarkerOptions.builder()
                        .setBaseOptions(base)
                        .setRunningMode(RunningMode.VIDEO)
                        .setNumHands(1)
                        .setMinHandDetectionConfidence(0.5f)
                        .setMinHandPresenceConfidence(0.5f)
                        .setMinTrackingConfidence(0.5f)
                        .build();
        landmarker = HandLandmarker.createFromOptions(context, options);
    }

    private void openCamera() {
        try {
            ensureLandmarker();
            CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            String frontId = null;
            Size chosen = new Size(640, 480);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    frontId = id;
                    Integer so = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    if (so != null) sensorOrientation = so;
                    Range<Integer>[] ranges = cc.get(
                            CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                    fpsRange = null;
                    if (ranges != null) {
                        // 上限不超过 24fps 里取最高的；同上限取下限最低的（暗处允许更长曝光）
                        for (Range<Integer> r : ranges) {
                            if (r.getUpper() > 24) continue;
                            if (fpsRange == null || r.getUpper() > fpsRange.getUpper()
                                    || (r.getUpper().equals(fpsRange.getUpper())
                                    && r.getLower() < fpsRange.getLower())) fpsRange = r;
                        }
                    }
                    android.hardware.camera2.params.StreamConfigurationMap map =
                            cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (map != null) {
                        Size best = null;
                        for (Size s : map.getOutputSizes(ImageFormat.YUV_420_888)) {
                            if (s.getWidth() <= 640 && s.getHeight() <= 480) {
                                if (best == null || s.getWidth() * s.getHeight()
                                        > best.getWidth() * best.getHeight()) best = s;
                            }
                        }
                        if (best != null) chosen = best;
                    }
                    break;
                }
            }
            if (frontId == null) { scheduleReconnect("没找到前置摄像头"); return; }
            reader = ImageReader.newInstance(chosen.getWidth(), chosen.getHeight(),
                    ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this::onImage, handler);
            cm.openCamera(frontId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    camera = device;
                    try {
                        device.createCaptureSession(
                                Collections.singletonList(reader.getSurface()),
                                new CameraCaptureSession.StateCallback() {
                                    @Override public void onConfigured(CameraCaptureSession s) {
                                        session = s;
                                        try {
                                            CaptureRequest.Builder b = device.createCaptureRequest(
                                                    CameraDevice.TEMPLATE_PREVIEW);
                                            b.addTarget(reader.getSurface());
                                            b.set(CaptureRequest.CONTROL_AF_MODE,
                                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                            if (fpsRange != null) {
                                                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
                                            }
                                            s.setRepeatingRequest(b.build(), null, handler);
                                            status = "识别中";
                                        } catch (CameraAccessException e) {
                                            Log.e(TAG, "request", e);
                                            scheduleReconnect("摄像头启动失败");
                                        }
                                    }
                                    @Override public void onConfigureFailed(CameraCaptureSession s) {
                                        scheduleReconnect("摄像头配置失败");
                                    }
                                }, handler);
                    } catch (CameraAccessException e) {
                        Log.e(TAG, "session", e);
                        scheduleReconnect("摄像头启动失败");
                    }
                }
                @Override public void onDisconnected(CameraDevice device) {
                    device.close(); camera = null;
                    scheduleReconnect("摄像头断开");
                }
                @Override public void onError(CameraDevice device, int error) {
                    device.close(); camera = null;
                    scheduleReconnect("摄像头出错 " + error);
                }
            }, handler);
        } catch (SecurityException e) {
            status = "没有摄像头权限";
        } catch (Exception e) {
            Log.e(TAG, "open", e);
            scheduleReconnect("启动失败");
        }
    }

    private void closeCamera() {
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        try { if (camera != null) camera.close(); } catch (Exception ignored) {}
        try { if (reader != null) reader.close(); } catch (Exception ignored) {}
        session = null; camera = null; reader = null;
    }

    private void onImage(ImageReader r) {
        Image image = null;
        try {
            image = r.acquireLatestImage();
            if (image == null) return;
            long now = SystemClock.elapsedRealtime();
            lastImageAt = now;
            reconnectAttempts = 0;
            if (!"识别中".equals(status)) status = "识别中";
            // 自适应限帧：有手时约 20fps；没手时降到约 9fps 省电。
            // 上一帧没处理完就丢帧，宁可漏认不堆积
            long minGap = now < handActiveUntil ? 50 : 110;
            if (now - lastFrameAt < minGap || busy.get() || landmarker == null) return;
            lastFrameAt = now;
            busy.set(true);
            busySince = now;
            Bitmap upright = yuvToUprightBitmap(image);   // 转换+转正一步完成，复用同一个 Bitmap
            image.close(); image = null;
            MPImage mp = new BitmapImageBuilder(upright).build();
            HandLandmarkerResult result = landmarker.detectForVideo(mp, now);
            List<List<NormalizedLandmark>> hands = result.landmarks();
            if (hands == null || hands.isEmpty()) {
                detector.onNoHand(now);
            } else {
                handActiveUntil = now + 1500;
                List<NormalizedLandmark> lm = hands.get(0);
                float[][] pts = new float[21][2];
                for (int i = 0; i < 21 && i < lm.size(); i++) {
                    pts[i][0] = lm.get(i).x();
                    pts[i][1] = lm.get(i).y();
                }
                detector.aspect = (float) upright.getWidth() / upright.getHeight();
                detector.onLandmarks(pts, now);
            }
        } catch (Exception e) {
            Log.e(TAG, "frame", e);
        } finally {
            if (image != null) image.close();
            busy.set(false);
        }
    }

    /**
     * YUV_420_888 -> ARGB，同时按 sensorOrientation 顺时针转正（效果等同原来的
     * yuvToBitmap + Matrix.postRotate，但不再产生中间 Bitmap，缓冲全部复用）。
     * 镜像不影响左右对称规则。
     */
    private Bitmap yuvToUprightBitmap(Image image) {
        int w = image.getWidth(), h = image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int uvRow = planes[1].getRowStride();
        int uvPix = planes[1].getPixelStride();
        int ys = yBuf.remaining(), us = uBuf.remaining(), vs = vBuf.remaining();
        if (yBytes == null || yBytes.length < ys) yBytes = new byte[ys];
        if (uBytes == null || uBytes.length < us) uBytes = new byte[us];
        if (vBytes == null || vBytes.length < vs) vBytes = new byte[vs];
        yBuf.get(yBytes, 0, ys);
        uBuf.get(uBytes, 0, us);
        vBuf.get(vBytes, 0, vs);
        if (pixels == null || pixels.length < w * h) pixels = new int[w * h];

        int deg = ((sensorOrientation % 360) + 360) % 360;
        int dw = (deg == 90 || deg == 270) ? h : w;
        int dh = (deg == 90 || deg == 270) ? w : h;
        int base, colStep, rowStep;   // 目标下标 = base + col*colStep + row*rowStep
        switch (deg) {
            case 90:  base = h - 1;         colStep = h;  rowStep = -1; break;
            case 180: base = w * h - 1;     colStep = -1; rowStep = -w; break;
            case 270: base = (w - 1) * h;   colStep = -h; rowStep = 1;  break;
            default:  base = 0;             colStep = 1;  rowStep = w;  break;
        }
        for (int row = 0; row < h; row++) {
            int yOff = row * yRow;
            int uvOff = (row >> 1) * uvRow;
            int dst = base + row * rowStep;
            for (int col = 0; col < w; col++, dst += colStep) {
                int y = ((yBytes[yOff + col] & 0xFF) - 16);
                if (y < 0) y = 0;
                int uvIdx = uvOff + (col >> 1) * uvPix;
                int u = (uBytes[uvIdx] & 0xFF) - 128;
                int v = (vBytes[uvIdx] & 0xFF) - 128;
                int y1192 = 1192 * y;
                int r = (y1192 + 1634 * v) >> 10;
                int g = (y1192 - 833 * v - 400 * u) >> 10;
                int b = (y1192 + 2066 * u) >> 10;
                r = r < 0 ? 0 : (r > 255 ? 255 : r);
                g = g < 0 ? 0 : (g > 255 ? 255 : g);
                b = b < 0 ? 0 : (b > 255 ? 255 : b);
                pixels[dst] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        if (outBmp == null || outBmp.getWidth() != dw || outBmp.getHeight() != dh) {
            if (outBmp != null) outBmp.recycle();
            outBmp = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888);
        }
        outBmp.setPixels(pixels, 0, dw, 0, 0, dw, dh);
        return outBmp;
    }
}
