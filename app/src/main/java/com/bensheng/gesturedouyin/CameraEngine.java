package com.bensheng.gesturedouyin;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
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
import android.util.Log;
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

    public volatile String status = "未启动";

    public long lastImageAgeMs() {
        long t = lastImageAt;
        return t == 0 ? Long.MAX_VALUE : System.currentTimeMillis() - t;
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
        lastImageAt = System.currentTimeMillis();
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
            long now = System.currentTimeMillis();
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
        lastImageAt = System.currentTimeMillis() + delay; // 重连期间不触发看门狗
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
                    android.hardware.camera2.params.StreamConfigurationMap map =
                            cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (map != null) {
                        Size best = null;
                        for (Size s : map.getOutputSizes(ImageFormat.YUV_420_888)) {
                            if (s.getWidth() <= 800 && s.getHeight() <= 600) {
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
            long now = System.currentTimeMillis();
            lastImageAt = now;
            reconnectAttempts = 0;
            if (!"识别中".equals(status)) status = "识别中";
            // 限帧约 20fps，上一帧没处理完就丢帧，宁可漏认不堆积
            if (now - lastFrameAt < 50 || busy.get() || landmarker == null) return;
            lastFrameAt = now;
            busy.set(true);
            busySince = now;
            Bitmap bmp = yuvToBitmap(image);
            image.close(); image = null;
            Bitmap upright = rotateUpright(bmp);
            if (upright != bmp) bmp.recycle();
            MPImage mp = new BitmapImageBuilder(upright).build();
            HandLandmarkerResult result = landmarker.detectForVideo(mp, now);
            List<List<NormalizedLandmark>> hands = result.landmarks();
            if (hands == null || hands.isEmpty()) {
                detector.onNoHand(now);
            } else {
                List<NormalizedLandmark> lm = hands.get(0);
                float[][] pts = new float[21][2];
                for (int i = 0; i < 21 && i < lm.size(); i++) {
                    pts[i][0] = lm.get(i).x();
                    pts[i][1] = lm.get(i).y();
                }
                detector.aspect = (float) upright.getWidth() / upright.getHeight();
                detector.onLandmarks(pts, now);
            }
            upright.recycle();
        } catch (Exception e) {
            Log.e(TAG, "frame", e);
        } finally {
            if (image != null) image.close();
            busy.set(false);
        }
    }

    /** 前置摄像头转正：旋转 sensorOrientation 度（竖屏使用时）。镜像不影响左右对称规则。 */
    private Bitmap rotateUpright(Bitmap bmp) {
        int deg = sensorOrientation % 360;
        if (deg == 0) return bmp;
        Matrix m = new Matrix();
        m.postRotate(deg);
        return Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
    }

    private Bitmap yuvToBitmap(Image image) {
        int w = image.getWidth(), h = image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuf = planes[0].getBuffer();
        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();
        int yRow = planes[0].getRowStride();
        int uvRow = planes[1].getRowStride();
        int uvPix = planes[1].getPixelStride();
        byte[] yBytes = new byte[yBuf.remaining()]; yBuf.get(yBytes);
        byte[] uBytes = new byte[uBuf.remaining()]; uBuf.get(uBytes);
        byte[] vBytes = new byte[vBuf.remaining()]; vBuf.get(vBytes);
        int[] pixels = new int[w * h];
        for (int row = 0; row < h; row++) {
            int yOff = row * yRow;
            int uvOff = (row / 2) * uvRow;
            for (int col = 0; col < w; col++) {
                int y = (yBytes[yOff + col] & 0xFF) - 16;
                if (y < 0) y = 0;
                int uvIdx = uvOff + (col / 2) * uvPix;
                int u = (uBytes[uvIdx] & 0xFF) - 128;
                int v = (vBytes[uvIdx] & 0xFF) - 128;
                int r = (int) (1.164f * y + 1.596f * v);
                int g = (int) (1.164f * y - 0.813f * v - 0.391f * u);
                int b = (int) (1.164f * y + 2.018f * u);
                r = Math.max(0, Math.min(255, r));
                g = Math.max(0, Math.min(255, g));
                b = Math.max(0, Math.min(255, b));
                pixels[row * w + col] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pixels, 0, w, 0, 0, w, h);
        return bmp;
    }
}
