package com.bensheng.gesturedouyin;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.app.AlarmManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;

/**
 * 前台服务（camera 类型）：保活 + 合法在后台用摄像头。
 * 摄像头只在抖音前台（或测试模式）时打开，离开抖音自动关。
 */
public class GestureService extends Service implements GestureDetector.Listener, VoiceEngine.Listener {

    public static volatile GestureService instance;
    public static volatile boolean testMode = false;
    public static volatile String lastAction = "—";

    private CameraEngine engine;
    private VoiceEngine voice;
    private GestureDetector detector;
    private PowerManager.WakeLock wakeLock;
    private final Handler watchdogHandler = new Handler(android.os.Looper.getMainLooper());
    private boolean userStopped = false;

    public static void onDouyinForegroundChanged(boolean foreground) {
        GestureService s = instance;
        if (s != null) s.updateCamera();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
        detector = new GestureDetector(this);
        detector.invertY = sp.getBoolean("invertY", false);
        engine = new CameraEngine(this, detector);
        voice = new VoiceEngine(this, this);
        try {
            startForegroundWithNotification();
        } catch (Exception e) {
            // Android 12+/14：后台拉起时不允许启动 camera 类型前台服务，别直接崩
            android.util.Log.w("GestureService", "startForeground refused", e);
            userStopped = true;
            stopSelf();
            return;
        }
        updateCamera();
        watchdogHandler.postDelayed(serviceWatchdog, 3000);
    }

    /** 服务级看门狗：该开摄像头却没开/帧流停滞超过 8 秒，强制重启管线。 */
    private final Runnable serviceWatchdog = new Runnable() {
        @Override public void run() {
            if (instance == GestureService.this && !userStopped) {
                boolean shouldRun = (testMode || GestureAccessibilityService.douyinForeground)
                        && anyGestureEnabled();
                updateWakeLock(shouldRun || (voice != null && voice.isRunning()));
                if (shouldRun && engine != null) {
                    if (!engine.isRunning()) engine.start();
                    else if (engine.lastImageAgeMs() > 8000) {
                        engine.forceRestart("service watchdog: frame stall");
                    }
                }
                watchdogHandler.postDelayed(this, 3000);
            }
        }
    };

    private void startForegroundWithNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(new NotificationChannel(
                    "gesture", "手势控制", NotificationManager.IMPORTANCE_LOW));
        }
        Intent stop = new Intent(this, GestureService.class).setAction("STOP");
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "gesture")
                .setContentTitle("手势控制运行中")
                .setContentText("只在抖音前台开摄像头识别手势")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, "停止", stopPi).build())
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            int types = 0;
            if (checkSelfPermission(android.Manifest.permission.CAMERA)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            }
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                types |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
            if (types == 0) types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
            startForeground(1, n, types);
        } else {
            startForeground(1, n);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            userStopped = true;
            stopSelf();
            return START_NOT_STICKY;
        }
        updateCamera();
        return START_STICKY;
    }

    /** 功能勾选（V13）：每个手势单独开关，语音单独开关，状态持久保存。 */
    public static boolean featEnabled(android.content.Context ctx, String key, boolean def) {
        return ctx.getSharedPreferences("cfg", MODE_PRIVATE).getBoolean(key, def);
    }

    public boolean anyGestureEnabled() {
        return featEnabled(this, "feat_next", true) || featEnabled(this, "feat_prev", true)
                || featEnabled(this, "feat_like", true)
                || featEnabled(this, "feat_collect", true)
                || featEnabled(this, "feat_pause", true);
    }

    public boolean voiceEnabled() { return featEnabled(this, "feat_voice", false); }

    public VoiceEngine voice() { return voice; }

    /** 开关变化后调用：按勾选状态启停摄像头与语音监听。 */
    public synchronized void refresh() { updateCamera(); }

    public synchronized void updateCamera() {
        if (engine == null || userStopped) return;
        boolean shouldRun = testMode || GestureAccessibilityService.douyinForeground;
        boolean camRun = shouldRun && anyGestureEnabled();
        if (camRun && !engine.isRunning()) engine.start();
        else if (!camRun && engine.isRunning()) engine.stop();
        boolean micOk = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        boolean voiceRun = shouldRun && voiceEnabled() && micOk;
        if (voice != null) {
            if (voiceRun && !voice.isRunning()) voice.start();
            else if (!voiceRun && voice.isRunning()) voice.stop();
        }
        updateWakeLock(camRun || voiceRun);
    }

    /** 识别期间持部分唤醒锁，防息屏/Doze 把摄像头管线冻住；离开抖音即释放。 */
    private void updateWakeLock(boolean hold) {
        try {
            if (hold) {
                if (wakeLock == null) {
                    PowerManager pm = getSystemService(PowerManager.class);
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                            "gesturedouyin:camera");
                    wakeLock.setReferenceCounted(false);
                }
                wakeLock.acquire(10 * 60 * 1000L); // 重复 acquire 会刷新超时，由看门狗每 3 秒续期
            } else if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {}
    }

    /** 从最近任务划掉时（OPPO 常连带杀服务）1 秒后自动拉起，用户主动停止除外。 */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!userStopped) {
            Intent restart = new Intent(getApplicationContext(), GestureService.class);
            PendingIntent pi = PendingIntent.getForegroundService(this, 3, restart,
                    PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager am = getSystemService(AlarmManager.class);
            if (am != null) {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + 1000, pi);
            }
        }
        super.onTaskRemoved(rootIntent);
    }

    public GestureDetector detector() { return detector; }
    public CameraEngine engine() { return engine; }

    private boolean gestureActionEnabled(GestureDetector.Action a) {
        switch (a) {
            case NEXT: return featEnabled(this, "feat_next", true);
            case PREV: return featEnabled(this, "feat_prev", true);
            case LIKE: return featEnabled(this, "feat_like", true);
            case COLLECT: return featEnabled(this, "feat_collect", true);
            case PAUSE: return featEnabled(this, "feat_pause", true);
            default: return true;
        }
    }

    @Override
    public void onAction(GestureDetector.Action action) {
        // 功能勾选：被禁用的手势直接忽略（如禁点赞，比一不点赞）
        if (!gestureActionEnabled(action)) return;
        performAction(action);
    }

    @Override
    public void onVoiceAction(GestureDetector.Action action, String word) {
        // 语音独立开关：手势被禁不影响语音说同一动作
        if (!voiceEnabled()) return;
        lastAction = "语音「" + word + "」";
        performAction(action);
    }

    private void performAction(GestureDetector.Action action) {
        if (!lastAction.startsWith("语音")) {
            lastAction = action.name() + " " + new java.text.SimpleDateFormat("HH:mm:ss",
                    java.util.Locale.CHINA).format(new java.util.Date());
        }
        GestureAccessibilityService acc = GestureAccessibilityService.instance;
        if (acc != null && (GestureAccessibilityService.douyinForeground)) {
            acc.perform(action);
        }
        // 震一下确认触发（洗澡时不用看屏幕）
        Vibrator v = getSystemService(Vibrator.class);
        if (v != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                v.vibrate(60);
            }
        }
    }

    @Override
    public void onDestroy() {
        watchdogHandler.removeCallbacks(serviceWatchdog);
        updateWakeLock(false);
        if (engine != null) engine.stop();
        if (voice != null) voice.stop();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
