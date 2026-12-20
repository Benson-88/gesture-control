package com.bensheng.gesturedouyin;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;
import org.vosk.android.StorageService;

import java.io.IOException;

/**
 * 离线语音控制（V13）：Vosk 中文小模型（assets/model-cn，本地运算），
 * 语法约束只认命令词，不联网（应用无 INTERNET 权限）、不上传、不保存录音。
 * 只在抖音前台（或测试模式）且语音开关打开时监听，离开自动停。
 * 注意：抖音外放声音会被麦克风收进去，可能误触发，戴耳机最稳。
 */
public class VoiceEngine implements RecognitionListener {

    public interface Listener { void onVoiceAction(GestureDetector.Action a, String word); }

    private static final String GRAMMAR =
            "[\"点赞\",\"取消点赞\",\"收藏\",\"取消收藏\",\"上一条\",\"下一条\","
            + "\"向下\",\"向上\",\"下\",\"上\",\"暂停\",\"继续\",\"[unk]\"]";

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Model model;
    private SpeechService speech;
    private boolean wantRunning = false;
    private boolean unpacking = false;
    private long lastTriggerAt = 0;
    private GestureDetector.Action lastAction = null;
    public volatile String status = "未启动";
    public volatile String lastWord = "—";

    public VoiceEngine(Context ctx, Listener l) {
        this.context = ctx.getApplicationContext();
        this.listener = l;
    }

    public synchronized void start() {
        wantRunning = true;
        if (speech != null) { status = "监听中"; return; }
        if (model != null) { startSpeech(); return; }
        if (unpacking) return;
        unpacking = true;
        status = "加载离线模型…";
        StorageService.unpack(context, "model-cn", "model",
                m -> {
                    synchronized (VoiceEngine.this) {
                        unpacking = false;
                        model = m;
                        if (wantRunning) startSpeech();
                    }
                },
                e -> {
                    synchronized (VoiceEngine.this) {
                        unpacking = false;
                        status = "模型加载失败";
                    }
                });
    }

    private void startSpeech() {
        try {
            Recognizer rec = new Recognizer(model, 16000.0f, GRAMMAR);
            speech = new SpeechService(rec, 16000.0f);
            speech.startListening(this);
            status = "监听中";
        } catch (IOException e) {
            status = "语音启动失败";
            speech = null;
        }
    }

    public synchronized void stop() {
        wantRunning = false;
        if (speech != null) {
            speech.stop();
            speech.shutdown();
            speech = null;
        }
        status = "未启动";
    }

    public boolean isRunning() { return speech != null; }

    @Override public void onPartialResult(String hypothesis) {}

    @Override public void onResult(String hypothesis) { handle(hypothesis); }

    @Override public void onFinalResult(String hypothesis) { handle(hypothesis); }

    @Override public void onError(Exception exception) {
        synchronized (this) {
            if (speech != null) { speech.shutdown(); speech = null; }
            status = "语音出错";
        }
        // 出错后若仍该监听，2 秒后自愈重启
        main.postDelayed(() -> {
            synchronized (VoiceEngine.this) {
                if (wantRunning && speech == null && model != null) startSpeech();
            }
        }, 2000);
    }

    @Override public void onTimeout() {
        synchronized (this) {
            if (wantRunning && speech != null) speech.startListening(this);
        }
    }

    private void handle(String json) {
        String text;
        try {
            text = new JSONObject(json).optString("text", "").replace(" ", "");
        } catch (Exception e) { return; }
        if (text.isEmpty()) return;
        GestureDetector.Action a = null;
        // 长词优先：取消点赞里含点赞，先判取消类（动作同为再点同一按钮）
        if (text.contains("取消点赞") || text.equals("点赞")) a = GestureDetector.Action.LIKE;
        else if (text.contains("取消收藏") || text.equals("收藏")) a = GestureDetector.Action.COLLECT;
        else if (text.contains("下一条") || text.contains("向下") || text.equals("下"))
            a = GestureDetector.Action.NEXT;
        else if (text.contains("上一条") || text.contains("向上") || text.equals("上"))
            a = GestureDetector.Action.PREV;
        else if (text.contains("暂停") || text.contains("继续"))
            a = GestureDetector.Action.PAUSE;
        if (a == null) return;
        long now = System.currentTimeMillis();
        // 同一动作 1.2 秒内只触发一次，防一句话被拆成多次结果连发
        if (a == lastAction && now - lastTriggerAt < 1200) return;
        lastAction = a;
        lastTriggerAt = now;
        lastWord = text;
        listener.onVoiceAction(a, text);
    }
}
