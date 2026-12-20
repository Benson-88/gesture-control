package com.bensheng.gesturedouyin;

/**
 * 手势判定（V6，针对实测手型优化）：
 * 拇指朝上 = 下一条，拇指朝下 = 上一条，
 * 一根食指 = 点赞，剪刀手 = 收藏。左右手都行。
 *
 * V6 相对 V3 的改动（照他 2026-12-19 发的右手照片）：
 * - 手指伸直/弯曲改以 PIP 关节角度为主判据，手腕距离比为辅。
 *   握拳朝向镜头、剪刀手拇指压住无名指/小指时，距离比会失真，角度不会。
 * - 归一化坐标做宽高比校正（x 乘 aspect）：竖屏帧 x/y 单位不等长，
 *   不校正时角度和方向都会偏。
 * - 食指手势不查拇指：他做食指时拇指是横着伸开的（L 形），查拇指会漏认。
 * - 拇指上下加「拇指尖离拳头够远」守卫：握拳时拇指藏在拳里，
 *   关键点估算容易把藏着的拇指判成朝下误触发上一条。
 * - 保持计时容忍 150ms 内的掉帧/误判帧，不再一帧不对就清零重计；
 *   关键点做 EMA 平滑。保持时长拇指 250ms / 食指剪刀手 300ms，冷却 600ms。
 * 触发后锁定该手势，必须收回（该姿势消失 >=150ms）才能再触发；
 * 例外：拇指朝上/朝下一直保持时持续滑动，滑一条停一小会儿
 * （两次触发间隔 1.3 秒）再滑下一条，不连着突突。点赞/收藏不连发。
 * 坐标 y 向下为正，输入为归一化关键点 [21][2]。
 */
public class GestureDetector {

    public enum Action { NEXT, PREV, LIKE, COLLECT, PAUSE }

    public interface Listener { void onAction(Action a); }

    private final Listener listener;
    /** 上下方向反了时置 true（不同手机前置朝向差异的兜底开关） */
    public volatile boolean invertY = false;
    /** 帧宽/高（竖屏约 0.75），CameraEngine 每帧前写入，用于坐标校正 */
    public volatile float aspect = 0.75f;

    private Action candidate = null;      // 当前保持计时的姿势
    private long candidateSince = 0;      // 该姿势连续保持的起始时刻
    private long candidateLastSeen = 0;   // 该姿势最近一次被识别到的时刻
    private Action latched = null;        // 已触发、等收回才解锁的手势
    private long latchedAbsentSince = 0;  // latched 姿势消失的起始时刻
    private long lastTriggerAt = 0;
    private long lastHandAt = 0;
    private float[][] smoothed = null;    // EMA 平滑后的关键点

    public volatile float debugVy = 0f;
    public volatile String debugPose = "无手";

    public GestureDetector(Listener l) { this.listener = l; }

    /** 校正后距离：x 乘 aspect，使 x/y 同尺度 */
    private double dist(float[][] p, int a, int b) {
        double dx = (p[a][0] - p[b][0]) * aspect, dy = p[a][1] - p[b][1];
        return Math.hypot(dx, dy);
    }

    /** 关节角度（度）：顶点 b，a-b-c。伸直接近 180，弯曲明显变小 */
    private double angle(float[][] p, int a, int b, int c) {
        double v1x = (p[a][0] - p[b][0]) * aspect, v1y = p[a][1] - p[b][1];
        double v2x = (p[c][0] - p[b][0]) * aspect, v2y = p[c][1] - p[b][1];
        double n1 = Math.hypot(v1x, v1y), n2 = Math.hypot(v2x, v2y);
        if (n1 < 1e-6 || n2 < 1e-6) return 180;
        double cos = (v1x * v2x + v1y * v2y) / (n1 * n2);
        cos = Math.max(-1, Math.min(1, cos));
        return Math.toDegrees(Math.acos(cos));
    }

    /**
     * 手指伸直：PIP 角度 > 145°，或角度 > 125° 且指尖明显比指根离手腕远。
     * mcp/pip/tip 为该指三点（拇指用 2/3/4）。
     */
    private boolean extended(float[][] p, int mcp, int pip, int tip) {
        double ang = angle(p, mcp, pip, tip);
        if (ang > 145) return true;
        return ang > 125 && dist(p, tip, 0) > dist(p, mcp, 0) * 1.18;
    }

    /** 手指弯曲：PIP 角度 < 125°，或指尖已收回到不比指根远。 */
    private boolean bent(float[][] p, int mcp, int pip, int tip) {
        if (angle(p, mcp, pip, tip) < 125) return true;
        return dist(p, tip, 0) < dist(p, mcp, 0) * 1.02;
    }

    public synchronized void onNoHand(long now) {
        if (now - lastHandAt > 300) {
            candidate = null;
            candidateSince = 0;
            latched = null;
            latchedAbsentSince = 0;
            smoothed = null;
            debugPose = "无手";
        }
    }

    public synchronized void onLandmarks(float[][] raw, long now) {
        lastHandAt = now;
        // EMA 平滑，压关键点抖动（alpha 0.75：跟手又不飘）
        if (smoothed == null) {
            smoothed = new float[21][2];
            for (int i = 0; i < 21; i++) {
                smoothed[i][0] = raw[i][0];
                smoothed[i][1] = raw[i][1];
            }
        } else {
            for (int i = 0; i < 21; i++) {
                smoothed[i][0] += (raw[i][0] - smoothed[i][0]) * 0.75f;
                smoothed[i][1] += (raw[i][1] - smoothed[i][1]) * 0.75f;
            }
        }
        float[][] p = smoothed;

        double vx = (p[9][0] - p[0][0]) * aspect;
        double vy = p[9][1] - p[0][1];
        double handLen = Math.hypot(vx, vy);
        if (handLen < 0.03) { debugPose = "手太远"; update(null, now); return; }
        double nvy = vy / handLen;
        if (invertY) nvy = -nvy;
        debugVy = (float) nvy;
        double s = invertY ? -1 : 1; // y 方向符号，翻转开关时整体取反

        boolean thumbExt = extended(p, 2, 3, 4);
        boolean idxExt = extended(p, 5, 6, 8);
        boolean midExt = extended(p, 9, 10, 12);
        boolean idxBent = bent(p, 5, 6, 8);
        boolean midBent = bent(p, 9, 10, 12);
        boolean ringBent = bent(p, 13, 14, 16);
        boolean pinkyBent = bent(p, 17, 18, 20);
        boolean ringExt = extended(p, 13, 14, 16);
        boolean pinkyExt = extended(p, 17, 18, 20);
        boolean fourBent = idxBent && midBent && ringBent && pinkyBent;

        // 拇指方向：拇指根(2)->拇指尖(4) 向量的 y 分量归一化（x 已校正）
        double tdx = (p[4][0] - p[2][0]) * aspect, tdy = (p[4][1] - p[2][1]) * s;
        double thumbLen = Math.hypot(tdx, tdy);
        double tnvy = thumbLen > 0.01 ? tdy / thumbLen : 0;
        double thumbTipRelWrist = (p[4][1] - p[0][1]) * s; // 负=尖在手腕上方
        // 拇指尖离拳头（中指根）的距离：真伸出时远，握拳藏着时近
        double thumbSep = dist(p, 4, 9) / handLen;

        Action pose = null;
        // OK 手势（V13，训练图：拇指食指成圈、其余三指伸直，左右手正反面都行）
        // 拇指尖与食指尖相触成圈，中指/无名指/小指伸直，与其他手势天然区分，先判。
        if (midExt && ringExt && pinkyExt && idxBent
                && dist(p, 4, 8) < 0.38 * handLen) {
            pose = Action.PAUSE; // 比 OK = 暂停/继续（点屏幕中央）
        } else if (idxExt && midExt && ringBent && pinkyBent
                && dist(p, 8, 12) > 0.18 * handLen && nvy < -0.2) {
            pose = Action.COLLECT; // 剪刀手（先判，中指伸直与食指手势天然区分；拇指压指不查）
        } else if (idxExt && midBent && ringBent && pinkyBent
                && (p[8][1] - p[5][1]) * s < -0.25 * handLen) {
            pose = Action.LIKE; // 一根食指朝上（拇指横伸不查，他就是这么做的）
        } else if (thumbExt && fourBent && thumbSep > 0.48 && tnvy < -0.45
                && thumbTipRelWrist < -0.05 * handLen) {
            pose = Action.NEXT; // 拇指朝上
        } else if (thumbExt && fourBent && thumbSep > 0.48 && tnvy > 0.45
                && thumbTipRelWrist > 0.05 * handLen) {
            pose = Action.PREV; // 拇指朝下
        }

        debugPose = pose == null ? "无手势"
                : pose == Action.NEXT ? "拇指朝上"
                : pose == Action.PREV ? "拇指朝下"
                : pose == Action.LIKE ? "一根食指"
                : pose == Action.PAUSE ? "OK手势" : "剪刀手";
        update(pose, now);
    }

    private void update(Action pose, long now) {
        // 锁定解锁：触发过的姿势消失满 150ms 才允许再触发（防保持不动连发/抖动重发）
        if (latched != null) {
            if (pose == latched) {
                latchedAbsentSince = 0;
            } else {
                if (latchedAbsentSince == 0) latchedAbsentSince = now;
                else if (now - latchedAbsentSince >= 150) {
                    latched = null;
                    latchedAbsentSince = 0;
                }
            }
        }

        if (pose != null && pose == candidate) {
            candidateLastSeen = now;
        } else if (candidate != null && now - candidateLastSeen <= 150) {
            // 掉帧/单帧误判容忍：150ms 内姿势回来，保持计时不清零
            return;
        } else {
            candidate = pose;
            candidateSince = now;
            candidateLastSeen = now;
            return;
        }
        if (pose == null) return;
        if (pose == latched) {
            // 拇指上下保持不动：持续滑动，间隔 1.3 秒滑一条，中间停一小会儿
            if ((pose == Action.NEXT || pose == Action.PREV)
                    && now - lastTriggerAt >= 1300) {
                lastTriggerAt = now;
                listener.onAction(pose);
            }
            return;
        }

        long holdMs = (pose == Action.NEXT || pose == Action.PREV) ? 250 : 300;
        if (now - candidateSince >= holdMs && now - lastTriggerAt >= 600) {
            latched = pose;
            latchedAbsentSince = 0;
            lastTriggerAt = now;
            listener.onAction(pose);
        }
    }
}
