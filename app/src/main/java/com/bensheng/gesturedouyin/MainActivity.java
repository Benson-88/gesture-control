package com.bensheng.gesturedouyin;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 三界面 UI：主界面（运行）/ 配置（配对设置）/ 关于（免责与打赏）。
 * 黑白简约线型：白底、黑字、细线分隔，底部线型导航切换。
 * 图标待整合后再打包，本版代码不单独发布。
 */
public class MainActivity extends Activity {

    private static final int BLACK = Color.BLACK;
    private static final int GRAY = Color.parseColor("#767676");
    private static final int ACCENT = Color.BLACK;
    private static final int BG = Color.WHITE;
    private static final int LINE = Color.parseColor("#E5E5E5");

    // 运行状态每行一个指示灯：绿=运行/正常，红=停/未就绪
    private static final int GREEN = Color.parseColor("#2ECC71");
    private static final int RED = Color.parseColor("#E74C3C");
    private final View[] statusDots = new View[10];
    private final TextView[] statusVals = new TextView[10];
    private static final String[] STATUS_LABELS = {
            "摄像头权限", "无障碍服务", "手势服务", "电池白名单",
            "抖音前台", "测试模式", "摄像头", "当前姿势", "最近触发", "语音控制"};
    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences sp;
    private TextView statusLine;
    private final LinearLayout[] pages = new LinearLayout[3];
    private final TextView[] tabLabels = new TextView[3];
    private final View[] tabLines = new View[3];

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences("cfg", MODE_PRIVATE);

        // 三界面：0 主界面（运行） 1 配置（配对设置） 2 关于（免责/打赏）
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(BG);
        FrameLayout pageHost = new FrameLayout(this);
        pageHost.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        shell.addView(pageHost);
        String[] pageTitles = {"手势控制", "配置", "关于"};
        String[] pageSubs = {
                "手湿也能刷。只在抖音前台开摄像头，画面不出手机。",
                "权限、无障碍、后台保护与点击位置，一次配好。",
                "免责声明、作者与打赏。"};
        for (int i = 0; i < 3; i++) {
            ScrollView scroll = new ScrollView(this);
            scroll.setBackgroundColor(BG);
            scroll.setFillViewport(true);
            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setPadding(dp(20), dp(34), dp(20), dp(24));
            scroll.addView(root);
            TextView eyebrow = text("手势刷抖音", 12, GRAY, true);
            eyebrow.setLetterSpacing(0.22f);
            root.addView(eyebrow);
            TextView title = text(pageTitles[i], 32, BLACK, true);
            title.setPadding(0, dp(8), 0, 0);
            root.addView(title);
            TextView sub = text(pageSubs[i], 13, GRAY, false);
            sub.setPadding(0, dp(8), 0, dp(20));
            root.addView(sub);
            pages[i] = root;
            pageHost.addView(scroll);
        }
        LinearLayout root = pages[0];
        LinearLayout configRoot = pages[1];
        LinearLayout aboutRoot = pages[2];

        // 主操作卡：开启服务 / 打开抖音 分开
        LinearLayout actionCard = card(Color.WHITE);
        actionCard.addView(sectionLabel("操作"));
        statusLine = text("服务未启动", 13, GRAY, false);
        statusLine.setPadding(0, dp(6), 0, dp(14));
        actionCard.addView(statusLine);
        LinearLayout mainBtns = new LinearLayout(this);
        mainBtns.setOrientation(LinearLayout.HORIZONTAL);
        Button startBtn = primaryButton("开启服务", v -> startGestureService());
        startBtn.setTextSize(17);
        startBtn.setLayoutParams(new LinearLayout.LayoutParams(
                0, dp(64), 1f));
        Button dyBtn = outlineButton("打开抖音", v -> {
            if (GestureService.instance == null) {
                Toast.makeText(this, "服务还没开，先点「开启服务」手势才生效",
                        Toast.LENGTH_LONG).show();
            }
            openDouyin();
        });
        dyBtn.setTextSize(17);
        LinearLayout.LayoutParams dyLp = new LinearLayout.LayoutParams(
                0, dp(64), 1f);
        dyLp.leftMargin = dp(12);
        dyBtn.setLayoutParams(dyLp);
        mainBtns.addView(startBtn);
        mainBtns.addView(dyBtn);
        actionCard.addView(mainBtns);
        TextView actionHint = text("先开启服务，再打开抖音。两步分开，想停随时停。",
                12, GRAY, false);
        actionHint.setPadding(0, dp(10), 0, dp(14));
        actionCard.addView(actionHint);
        LinearLayout rowBtns = new LinearLayout(this);
        rowBtns.setOrientation(LinearLayout.HORIZONTAL);
        Button stop = outlineButton("停止服务", v -> {
            stopService(new Intent(this, GestureService.class));
            Toast.makeText(this, "服务已停止", Toast.LENGTH_SHORT).show();
        });
        stop.setLayoutParams(new LinearLayout.LayoutParams(
                0, dp(52), 1f));
        Button test = outlineButton("测试模式", v -> {
            GestureService.testMode = !GestureService.testMode;
            if (GestureService.instance != null) GestureService.instance.updateCamera();
            Toast.makeText(this, GestureService.testMode
                    ? "测试模式开：对着前置摄像头做手势看下方状态"
                    : "测试模式关", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(
                0, dp(52), 1f);
        testLp.leftMargin = dp(10);
        test.setLayoutParams(testLp);
        rowBtns.addView(stop);
        rowBtns.addView(test);
        actionCard.addView(rowBtns);
        root.addView(actionCard);

        // 深色状态卡
        LinearLayout statusCard = card(Color.WHITE);
        TextView statusLabel = text("运行状态", 12, GRAY, true);
        statusLabel.setLetterSpacing(0.18f);
        statusCard.addView(statusLabel);
        for (int i = 0; i < STATUS_LABELS.length; i++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(8), 0, 0);
            View dot = new View(this);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(9), dp(9));
            dotLp.rightMargin = dp(11);
            dot.setLayoutParams(dotLp);
            statusDots[i] = dot;
            setDot(i, false);
            row.addView(dot);
            TextView label = text(STATUS_LABELS[i], 14, GRAY, false);
            label.setLayoutParams(new LinearLayout.LayoutParams(
                    dp(92), ViewGroup.LayoutParams.WRAP_CONTENT));
            row.addView(label);
            statusVals[i] = text("—", 14, BLACK, false);
            row.addView(statusVals[i]);
            statusCard.addView(row);
        }
        root.addView(statusCard);

        // 手势说明卡
        LinearLayout gestureCard = card(Color.WHITE);
        gestureCard.addView(sectionLabel("手势"));
        String[][] rows = {
                {"↑", "拇指朝上", "下一条"},
                {"↓", "拇指朝下", "上一条"},
                {"♥", "一根食指", "点赞"},
                {"★", "剪刀手", "收藏"},
                {"◎", "比 OK", "暂停 / 继续"},
        };
        for (int i = 0; i < rows.length; i++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(12), 0, i == rows.length - 1 ? 0 : dp(12));
            TextView sym = text(rows[i][0], 17, ACCENT, true);
            sym.setGravity(Gravity.CENTER);
            sym.setLayoutParams(new LinearLayout.LayoutParams(
                    dp(36), ViewGroup.LayoutParams.WRAP_CONTENT));
            row.addView(sym);
            TextView name = text(rows[i][1], 16, BLACK, true);
            name.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(name);
            row.addView(text(rows[i][2], 15, GRAY, false));
            gestureCard.addView(row);
            if (i < rows.length - 1) gestureCard.addView(divider());
        }
        root.addView(gestureCard);

        // 功能勾选卡（V13）：每个手势单独开关 + 语音开关，可同时开也可单独用
        LinearLayout featCard = card(Color.WHITE);
        featCard.addView(sectionLabel("功能开关"));
        TextView featTip = text("勾掉的功能不会触发。比如禁掉点赞，比一也不会点赞。"
                + "语音和手势可以同时开，也可以只开一个。", 13, GRAY, false);
        featTip.setPadding(0, dp(8), 0, dp(6));
        featCard.addView(featTip);
        featCard.addView(featRow("拇指朝上 · 下一条", "feat_next", true));
        featCard.addView(featRow("拇指朝下 · 上一条", "feat_prev", true));
        featCard.addView(featRow("一根食指 · 点赞", "feat_like", true));
        featCard.addView(featRow("剪刀手 · 收藏", "feat_collect", true));
        featCard.addView(featRow("比 OK · 暂停/继续", "feat_pause", true));
        featCard.addView(divider());
        featCard.addView(featRow("语音控制（离线识别）", "feat_voice", false));
        TextView voiceTip = text("语音词：点赞、取消点赞、收藏、取消收藏、上一条、下一条、"
                + "向下、向上、下、上、暂停、继续。只在抖音前台监听，本地识别不联网。"
                + "抖音外放声音可能被误认，戴耳机最稳。", 13, GRAY, false);
        voiceTip.setLineSpacing(dp(4), 1f);
        voiceTip.setPadding(0, dp(6), 0, dp(12));
        featCard.addView(voiceTip);
        featCard.addView(outlineButton("授予麦克风权限（语音用）", v ->
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2)));
        configRoot.addView(featCard);

        // 首次设置卡
        LinearLayout setupCard = card(Color.WHITE);
        setupCard.addView(sectionLabel("首次设置"));
        setupCard.addView(spacer(12));
        setupCard.addView(outlineButton("1 · 授予摄像头权限", v ->
                requestPermissions(new String[]{Manifest.permission.CAMERA,
                        Manifest.permission.POST_NOTIFICATIONS}, 1)));
        setupCard.addView(outlineButton("2 · 打开无障碍设置", v -> {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            Toast.makeText(this, "找到「已安装的应用」→ 手势控制 → 开启。\n若提示受限设置：先到应用信息页右上角 ⋮ → 允许受限设置。",
                    Toast.LENGTH_LONG).show();
        }));
        configRoot.addView(setupCard);

        // 后台保护卡
        LinearLayout keepCard = card(Color.WHITE);
        keepCard.addView(sectionLabel("后台保护"));
        TextView keepTip = text("用一会儿没反应多半是被系统杀后台。下面三步都做一遍最稳，"
                + "摄像头断了也会自动重连。", 13, GRAY, false);
        keepTip.setPadding(0, dp(8), 0, dp(12));
        keepCard.addView(keepTip);
        keepCard.addView(outlineButton("忽略电池优化（加白名单）", v -> {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, "已经在白名单里了", Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                openAppDetails();
            }
        }));
        keepCard.addView(outlineButton("OPPO 后台耗电管理", v -> openOppoBattery()));
        keepCard.addView(primaryButton("Shizuku 一键保活授权", v ->
                ShizukuKeepAlive.requestAndApply(this, (ok, msg) ->
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show())));
        TextView keepTip2 = text("再到最近任务里把本应用下拉锁定；"
                + "OPPO 后台耗电管理里选「允许后台运行」。",
                13, GRAY, false);
        keepTip2.setPadding(0, dp(4), 0, 0);
        keepCard.addView(keepTip2);
        configRoot.addView(keepCard);

        // 微调卡
        LinearLayout tuneCard = card(Color.WHITE);
        tuneCard.addView(sectionLabel("点击位置微调"));
        TextView tuneTip = text("点赞 / 收藏点不准时调，每次 1%。", 13, GRAY, false);
        tuneTip.setPadding(0, dp(8), 0, dp(12));
        tuneCard.addView(tuneTip);
        tuneCard.addView(tuneRow("点赞", "likeY"));
        tuneCard.addView(tuneRow("收藏", "collectY"));
        tuneCard.addView(outlineButton("上下方向反了？点这里翻转", v -> {
            boolean inv = !sp.getBoolean("invertY", false);
            sp.edit().putBoolean("invertY", inv).apply();
            if (GestureService.instance != null) {
                GestureService.instance.detector().invertY = inv;
            }
            Toast.makeText(this, inv ? "已翻转上下" : "已恢复正常上下", Toast.LENGTH_SHORT).show();
        }));
        configRoot.addView(tuneCard);

        // 第三界面：免责声明全文 + 署名 + 打赏二维码（直接展示，不藏弹窗）
        LinearLayout disclaimerCard = card(Color.WHITE);
        disclaimerCard.addView(sectionLabel("免责声明"));
        TextView disclaimerText = text(DISCLAIMER_BODY, 13, BLACK, false);
        disclaimerText.setLineSpacing(dp(5), 1f);
        disclaimerText.setPadding(0, dp(12), 0, 0);
        disclaimerCard.addView(disclaimerText);
        aboutRoot.addView(disclaimerCard);

        LinearLayout donateCard = card(Color.WHITE);
        donateCard.addView(sectionLabel("打赏作者"));
        TextView donateTip = text("软件全部免费，用着顺手的话请作者喝杯奶茶吧，谢谢支持！",
                14, BLACK, false);
        donateTip.setLineSpacing(dp(4), 1f);
        donateTip.setPadding(0, dp(12), 0, dp(6));
        donateCard.addView(donateTip);
        ImageView qr = new ImageView(this);
        qr.setImageResource(R.drawable.donate_qr);
        qr.setAdjustViewBounds(true);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(
                dp(240), ViewGroup.LayoutParams.WRAP_CONTENT);
        qrLp.gravity = Gravity.CENTER_HORIZONTAL;
        qrLp.topMargin = dp(8);
        qr.setLayoutParams(qrLp);
        donateCard.addView(qr);
        TextView author = text("作者：王某_WangMou\n手势控制 V13 · 全部免费使用", 13, GRAY, false);
        author.setGravity(Gravity.CENTER);
        author.setLineSpacing(dp(4), 1f);
        author.setPadding(0, dp(14), 0, 0);
        donateCard.addView(author);
        aboutRoot.addView(donateCard);

        // 使用要点
        TextView tips = text("使用要点\n"
                + "· 手机放支架上，手离镜头 30–60cm\n"
                + "· 每个手势保持约 0.3 秒触发\n"
                + "· 拇指朝上/朝下一直保持会持续滑动，滑一条停一小会儿再滑下一条\n"
                + "· 点赞/收藏触发后收回才能再触发；触发会震一下\n"
                + "· 洗澡水汽糊镜头会漏认，不会乱跳",
                13, GRAY, false);
        tips.setLineSpacing(dp(4), 1f);
        tips.setPadding(dp(4), dp(6), dp(4), 0);
        root.addView(tips);

        // 底部线型导航：细线 + 文字，选中项黑字加粗并带下划线
        View navTopLine = new View(this);
        navTopLine.setBackgroundColor(LINE);
        navTopLine.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        shell.addView(navTopLine);
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(Color.WHITE);
        String[] tabNames = {"主界面", "配置", "关于"};
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout tab = new LinearLayout(this);
            tab.setOrientation(LinearLayout.VERTICAL);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(0, dp(10), 0, dp(12));
            tab.setLayoutParams(new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView label = text(tabNames[i], 15, GRAY, false);
            label.setGravity(Gravity.CENTER);
            tabLabels[i] = label;
            tab.addView(label);
            View line = new View(this);
            line.setBackgroundColor(Color.BLACK);
            LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(dp(28), dp(2));
            lineLp.topMargin = dp(6);
            line.setLayoutParams(lineLp);
            tabLines[i] = line;
            tab.addView(line);
            tab.setOnClickListener(v -> showPage(idx));
            nav.addView(tab);
        }
        shell.addView(nav);
        showPage(0);
        setContentView(shell);
        handler.post(statusTicker);
        if (!sp.getBoolean("agreedV7", false)) showFirstUse();
    }

    private static final String DISCLAIMER_BODY =
            "1. 本软件为个人开发的免费工具，仅供个人学习与日常使用，不得用于任何商业用途或违法违规活动。\n\n"
            + "2. 本软件通过摄像头在本地识别手势，并借助系统无障碍服务模拟滑动与点击。所有识别运算均在本机完成，不上传、不存储、不分享任何画面或个人数据。\n\n"
            + "3. 手势识别受光线、距离、遮挡等因素影响，可能出现漏认或误认。误触导致的点赞、收藏、滑动等后果，由使用者自行承担，作者不承担任何责任。\n\n"
            + "4. 使用本软件操作第三方应用时，请遵守该应用的用户协议与平台规则。因使用本软件导致的账号风险（如限流、封禁等），作者概不负责。\n\n"
            + "5. 本软件按「现状」提供，不提供任何明示或默示的保证。作者有权随时修改或停止维护本软件，恕不另行通知。\n\n"
            + "6. 继续使用本软件，即视为您已阅读并同意本声明的全部内容。";

    private void showDisclaimer() {
        TextView tv = text("免责声明\n\n" + DISCLAIMER_BODY, 14, BLACK, false);
        tv.setPadding(dp(22), dp(18), dp(22), dp(8));
        tv.setLineSpacing(dp(5), 1f);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setView(sv)
                .setPositiveButton("知道了", null)
                .show();
    }

    private void showFirstUse() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(16), dp(22), dp(4));
        TextView tv = text("欢迎使用「手势控制」\n\n"
                + "· 本软件全部免费使用\n"
                + "· 手势识别全部在手机本地运算\n"
                + "· 借助系统无障碍服务模拟滑动与点击\n"
                + "· 不上传任何画面或数据，保护你的隐私\n\n"
                + "使用前请阅读并同意免责声明（设置里也能随时查看）。",
                15, BLACK, false);
        tv.setLineSpacing(dp(5), 1f);
        box.addView(tv);
        CheckBox cb = new CheckBox(this);
        cb.setText("我已阅读并同意免责声明");
        cb.setTextSize(14);
        cb.setPadding(0, dp(14), 0, 0);
        box.addView(cb);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("首次使用说明")
                .setView(box)
                .setCancelable(false)
                .setPositiveButton("同意，进入应用", (d, w) ->
                        sp.edit().putBoolean("agreedV7", true).apply())
                .setNegativeButton("不同意，退出", (d, w) -> finish())
                .create();
        dialog.setOnShowListener(d -> {
            Button ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            ok.setEnabled(false);
            cb.setOnCheckedChangeListener((b, checked) -> ok.setEnabled(checked));
        });
        dialog.show();
    }

    private void showDonate() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(22), dp(16), dp(22), dp(4));
        TextView tv = text("软件全部免费，用着顺手的话\n请作者喝杯奶茶吧，谢谢支持！",
                15, BLACK, false);
        tv.setGravity(Gravity.CENTER);
        tv.setLineSpacing(dp(5), 1f);
        box.addView(tv);
        ImageView qr = new ImageView(this);
        qr.setImageResource(R.drawable.donate_qr);
        qr.setAdjustViewBounds(true);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(
                dp(240), ViewGroup.LayoutParams.WRAP_CONTENT);
        qrLp.topMargin = dp(14);
        qr.setLayoutParams(qrLp);
        box.addView(qr);
        TextView sign = text("作者：王某_WangMou", 13, GRAY, false);
        sign.setPadding(0, dp(12), 0, 0);
        box.addView(sign);
        new AlertDialog.Builder(this)
                .setTitle("打赏作者")
                .setView(box)
                .setPositiveButton("关闭", null)
                .show();
    }


    private void showPage(int idx) {
        for (int i = 0; i < 3; i++) {
            View scroll = (View) pages[i].getParent();
            scroll.setVisibility(i == idx ? View.VISIBLE : View.GONE);
            tabLabels[i].setTextColor(i == idx ? BLACK : GRAY);
            tabLabels[i].setTypeface(i == idx ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tabLines[i].setVisibility(i == idx ? View.VISIBLE : View.INVISIBLE);
        }
    }

    private void startGestureService() {
        boolean camOk = checkSelfPermission(Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
        boolean voiceOnly = sp.getBoolean("feat_voice", false)
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        if (!camOk && !voiceOnly) {
            Toast.makeText(this, "先授予摄像头权限（配置页「首次设置」）", Toast.LENGTH_SHORT).show();
            return;
        }
        if (sp.getBoolean("feat_voice", false)
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "语音开着但没麦克风权限，语音不会生效",
                    Toast.LENGTH_LONG).show();
        }
        Intent i = new Intent(this, GestureService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
        else startService(i);
        boolean accOn = GestureAccessibilityService.instance != null;
        Toast.makeText(this, accOn ? "服务已开启，再点「打开抖音」"
                : "服务已开启（无障碍没开，手势不会生效）",
                Toast.LENGTH_SHORT).show();
    }

    private TextView sectionLabel(String s) {
        TextView t = text(s, 12, GRAY, true);
        t.setLetterSpacing(0.18f);
        return t;
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
        return v;
    }


    private void openDouyin() {
        for (String pkg : new String[]{"com.ss.android.ugc.aweme",
                "com.ss.android.ugc.aweme.lite"}) {
            Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    startActivity(launch);
                    return;
                } catch (Exception ignored) {}
            }
        }
        Toast.makeText(this, "没找到抖音，手动打开抖音即可",
                Toast.LENGTH_LONG).show();
    }

    private void openAppDetails() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception ignored) {}
    }

    private void openOppoBattery() {
        String[][] candidates = {
                {"com.coloros.oppoguardelf",
                        "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"},
                {"com.oplus.battery",
                        "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity"},
                {"com.coloros.safecenter",
                        "com.coloros.privacypermissionsentry.PermissionTopActivity"},
        };
        for (String[] c : candidates) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(c[0], c[1]));
                i.putExtra("package_name", getPackageName());
                startActivity(i);
                Toast.makeText(this, "找到「手势控制」→ 允许后台运行", Toast.LENGTH_LONG).show();
                return;
            } catch (Exception ignored) {}
        }
        openAppDetails();
        Toast.makeText(this, "在应用信息里找耗电管理 → 允许后台运行", Toast.LENGTH_LONG).show();
    }

    private CheckBox featRow(String label, String key, boolean def) {
        CheckBox cb = new CheckBox(this);
        cb.setText(label);
        cb.setTextSize(15);
        cb.setTextColor(BLACK);
        cb.setPadding(0, dp(7), 0, dp(7));
        cb.setChecked(sp.getBoolean(key, def));
        cb.setOnCheckedChangeListener((b, checked) -> {
            sp.edit().putBoolean(key, checked).apply();
            if ("feat_voice".equals(key) && checked
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
                Toast.makeText(this, "语音需要麦克风权限，授予后才生效",
                        Toast.LENGTH_LONG).show();
            }
            if (GestureService.instance != null) GestureService.instance.refresh();
        });
        return cb;
    }

    private LinearLayout tuneRow(String label, String key) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(label, 15, BLACK, true);
        name.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(name);
        Button up = outlineButton("上移", v -> adjust(key, -0.01f));
        Button down = outlineButton("下移", v -> adjust(key, 0.01f));
        for (Button b : new Button[]{up, down}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    dp(84), ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(10);
            b.setLayoutParams(lp);
            row.addView(b);
        }
        return row;
    }

    private void adjust(String key, float delta) {
        float cur = sp.getFloat(key, key.equals("likeY") ? 0.55f : 0.72f);
        float next = Math.max(0.3f, Math.min(0.95f, cur + delta));
        sp.edit().putFloat(key, next).apply();
        Toast.makeText(this, (key.equals("likeY") ? "点赞" : "收藏")
                + "位置 = " + Math.round(next * 100) + "%", Toast.LENGTH_SHORT).show();
    }

    // ---------- UI helpers ----------

    private TextView text(String s, int spSize, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(spSize);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout card(int bgColor) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(16));
        if (bgColor == Color.WHITE) bg.setStroke(dp(1), LINE);
        c.setBackground(bg);
        c.setPadding(dp(20), dp(20), dp(20), dp(20));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        c.setLayoutParams(lp);
        return c;
    }

    private View spacer(int h) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(h)));
        return v;
    }

    private Button primaryButton(String label, View.OnClickListener l) {
        Button b = baseButton(label, l);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BLACK);
        bg.setCornerRadius(dp(14));
        b.setBackground(bg);
        b.setTextColor(Color.WHITE);
        return b;
    }

    private Button outlineButton(String label, View.OnClickListener l) {
        Button b = baseButton(label, l);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), Color.parseColor("#D9D9D9"));
        b.setBackground(bg);
        b.setTextColor(BLACK);
        return b;
    }

    private Button baseButton(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        lp.bottomMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void setDot(int i, boolean on) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(on ? GREEN : RED);
        statusDots[i].setBackground(d);
    }

    private void setStatus(int i, boolean on, String val) {
        setDot(i, on);
        statusVals[i].setText(val);
    }

    private final Runnable statusTicker = new Runnable() {
        @Override public void run() {
            boolean cam = checkSelfPermission(Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED;
            boolean acc = GestureAccessibilityService.instance != null;
            boolean svc = GestureService.instance != null;
            PowerManager pm = getSystemService(PowerManager.class);
            boolean whitelist = pm != null
                    && pm.isIgnoringBatteryOptimizations(getPackageName());
            setStatus(0, cam, cam ? "已授予" : "未授予");
            setStatus(1, acc, acc ? "已开启" : "未开启");
            setStatus(2, svc, svc ? "运行中" : "未启动");
            setStatus(3, whitelist, whitelist ? "已加入" : "未加入");
            boolean dy = GestureAccessibilityService.douyinForeground;
            setStatus(4, dy, dy ? "是" : "否");
            setStatus(5, GestureService.testMode,
                    GestureService.testMode ? "开" : "关");
            if (svc) {
                String cs = GestureService.instance.engine().status;
                int rc = GestureService.instance.engine().restartCount;
                setStatus(6, "识别中".equals(cs),
                        cs + (rc > 0 ? "（自愈 " + rc + " 次）" : ""));
                String pose = GestureService.instance.detector().debugPose;
                setStatus(7, !"无手".equals(pose) && !"无手势".equals(pose)
                        && !"手太远".equals(pose), pose);
            } else {
                setStatus(6, false, "未启动");
                setStatus(7, false, "—");
            }
            if (statusLine != null) statusLine.setText(svc
                    ? (acc ? "服务运行中 · 无障碍已开" : "服务运行中 · 无障碍未开")
                    : "服务未启动");
            setStatus(8, !"—".equals(GestureService.lastAction),
                    GestureService.lastAction);
            boolean voiceOn = sp.getBoolean("feat_voice", false);
            String voiceState = !voiceOn ? "关"
                    : svc && GestureService.instance.voice() != null
                    ? GestureService.instance.voice().status : "开（服务未启动）";
            setStatus(9, voiceOn && "监听中".equals(voiceState), voiceState);
            handler.postDelayed(this, 400);
        }
    };

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(statusTicker);
        super.onDestroy();
    }
}
