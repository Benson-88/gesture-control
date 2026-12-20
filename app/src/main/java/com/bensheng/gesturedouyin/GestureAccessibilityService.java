package com.bensheng.gesturedouyin;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.SharedPreferences;
import android.graphics.Path;
import android.util.DisplayMetrics;
import android.os.Handler;
import android.view.accessibility.AccessibilityEvent;

/**
 * 无障碍服务：只判断抖音是否在前台（不读屏幕内容），
 * 并用 dispatchGesture 模拟滑动 / 点赞 / 收藏点击。
 */
public class GestureAccessibilityService extends AccessibilityService {

    public static volatile GestureAccessibilityService instance;
    public static volatile boolean douyinForeground = false;

    private final Handler handler = new Handler(android.os.Looper.getMainLooper());
    // 离开抖音延迟 2.5 秒再关摄像头：悬浮窗/弹窗/小窗切换不会误关，
    // 真切走也只多开 2.5 秒。期间回到抖音则取消关闭。
    private final Runnable turnOff = () -> {
        if (douyinForeground) {
            douyinForeground = false;
            GestureService.onDouyinForegroundChanged(false);
        }
    };

    private static final String[] DOUYIN_PKGS = {
            "com.ss.android.ugc.aweme",        // 抖音
            "com.ss.android.ugc.aweme.lite",   // 抖音极速版
    };

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();
        boolean isDouyin = false;
        for (String d : DOUYIN_PKGS) if (d.equals(pkg)) isDouyin = true;
        if (isDouyin) {
            handler.removeCallbacks(turnOff);
            if (!douyinForeground) {
                douyinForeground = true;
                GestureService.onDouyinForegroundChanged(true);
            }
        } else if (!pkg.equals(getPackageName()) && !pkg.equals("com.android.systemui")) {
            if (douyinForeground) {
                handler.removeCallbacks(turnOff);
                handler.postDelayed(turnOff, 2500);
            }
        }
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        douyinForeground = false;
        GestureService.onDouyinForegroundChanged(false);
        return super.onUnbind(intent);
    }

    public void perform(GestureDetector.Action action) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float w = dm.widthPixels, h = dm.heightPixels;
        SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
        // V3 坐标修复：旧默认 63%/81% 整体低一个图标（点赞落评论、收藏落分享），
        // 按竖屏抖音右侧栏实测位置定默认：爱心约 55%、星星约 72%。
        // 旧版微调值一律清掉，避免覆盖安装时残留错位值。
        if (sp.getInt("coordVer", 0) < 3) {
            sp.edit().remove("likeY").remove("collectY").putInt("coordVer", 3).apply();
        }
        float likeY = sp.getFloat("likeY", 0.55f);
        float collectY = sp.getFloat("collectY", 0.72f);
        switch (action) {
            case NEXT: swipe(w * 0.5f, h * 0.75f, w * 0.5f, h * 0.25f, 250); break;
            case PREV: swipe(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.75f, 250); break;
            case LIKE: tap(w * 0.92f, h * likeY); break;
            case COLLECT: tap(w * 0.92f, h * collectY); break;
            case PAUSE: tap(w * 0.5f, h * 0.5f); break; // OK/语音暂停继续：点屏幕中央
        }
    }

    private void swipe(float x1, float y1, float x2, float y2, long durationMs) {
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        dispatchGesture(gesture, null, null);
    }

    private void tap(float x, float y) {
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 60))
                .build();
        dispatchGesture(gesture, null, null);
    }
}
