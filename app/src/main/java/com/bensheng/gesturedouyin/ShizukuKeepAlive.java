package com.bensheng.gesturedouyin;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

import rikka.shizuku.Shizuku;

/**
 * 借 Shizuku（shell 权限）做后台保活授权：电池优化白名单 + 后台运行 AppOps
 * + 待机分组调到 active。没有 Shizuku 时不影响其它功能，App 内另有手动引导。
 */
public class ShizukuKeepAlive {

    public interface Callback { void onResult(boolean ok, String message); }

    private static final int REQ_CODE = 1001;

    public static boolean isRunning() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean hasPermission() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 申请 Shizuku 授权，拿到后自动执行保活命令。 */
    public static void requestAndApply(Context context, Callback cb) {
        if (!isRunning()) {
            cb.onResult(false, "Shizuku 没在运行，先打开 Shizuku 启动服务再回来点");
            return;
        }
        if (hasPermission()) {
            apply(context, cb);
            return;
        }
        Shizuku.OnRequestPermissionResultListener listener =
                new Shizuku.OnRequestPermissionResultListener() {
                    @Override
                    public void onRequestPermissionResult(int requestCode, int grantResult) {
                        if (requestCode != REQ_CODE) return;
                        Shizuku.removeRequestPermissionResultListener(this);
                        if (grantResult == PackageManager.PERMISSION_GRANTED) {
                            apply(context, cb);
                        } else {
                            cb.onResult(false, "Shizuku 授权被拒绝了");
                        }
                    }
                };
        Shizuku.addRequestPermissionResultListener(listener);
        try {
            Shizuku.requestPermission(REQ_CODE);
        } catch (Throwable t) {
            Shizuku.removeRequestPermissionResultListener(listener);
            cb.onResult(false, "申请 Shizuku 授权失败：" + t.getMessage());
        }
    }

    private static void apply(Context context, Callback cb) {
        String pkg = context.getPackageName();
        String[] cmds = {
                "dumpsys deviceidle whitelist +" + pkg,
                "cmd appops set " + pkg + " RUN_IN_BACKGROUND allow",
                "cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow",
                "cmd activity set-standby-bucket " + pkg + " active",
        };
        new Thread(() -> {
            int ok = 0;
            StringBuilder detail = new StringBuilder();
            for (String cmd : cmds) {
                String out = exec(cmd);
                if (out != null) ok++;
                detail.append(cmd.split(" ")[0]).append(": ")
                        .append(out == null ? "失败" : (out.isEmpty() ? "ok" : out.trim()))
                        .append("\n");
            }
            boolean success = ok >= 2;
            String msg = success
                    ? "Shizuku 保活已生效（" + ok + "/" + cmds.length + " 条）"
                    : "Shizuku 保活没生效\n" + detail;
            new Handler(Looper.getMainLooper()).post(() -> cb.onResult(success, msg));
        }).start();
    }

    /** Shizuku.newProcess 是隐藏 API，反射调用。返回 stdout，失败返回 null。 */
    private static String exec(String cmd) {
        try {
            Method m = Shizuku.class.getDeclaredMethod("newProcess",
                    String[].class, String[].class, String.class);
            m.setAccessible(true);
            Process p = (Process) m.invoke(null,
                    new String[]{"sh", "-c", cmd}, null, null);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append("\n");
            }
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }
}
