package com.lanlan.yanzha;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayList;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig;
import com.k2fsa.sherpa.onnx.OfflinePunctuation;
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig;
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;

/**
 * 言札 · 录音转文字（离线）
 * WebView 负责界面，本类负责录音与 sherpa-onnx 推理，全程不联网。
 */
public class MainActivity extends Activity {

    private static final String TAG = "YanZha";
    private static final int SR = 16000;
    private static final int REQ_REC = 1001;
    private static final int REQ_FILE = 1002;
    private static final int REQ_SAVE = 1003;
    /** 单次最长录音：10 分钟。16k 单声道 float 约 38 MB 内存，再长会 OOM。 */
    private static final int MAX_SECONDS = 600;

    /** 文件转写中：不允许同时录音 */
    private volatile boolean importing = false;
    /** 用户点了取消：解码和识别都尽快收尾，已经转出来的部分保留 */
    private volatile boolean cancelImport = false;
    /** 正在转写的文件名，用来给自动存盘的文件起名 */
    private volatile String importName = "音频";
    /** 结果超过这个字数就自动存一份到「下载/言札」，防止装新版或被杀进程时丢掉 */
    private static final int AUTOSAVE_MIN_CHARS = 100;
    /** 等用户在保存对话框里选位置时，先把要写入的内容存在这里 */
    private String pendingSave = null;

    /** 用户开着「保留录音」：这次录音边录边写成 wav，转写完一起留档 */
    private volatile boolean keepWav = false;
    private WavSink wavSink = null;
    /** 本次自动存稿对应的 content uri / 绝对路径，用来「删除这份存稿」 */
    private String lastTxtUri = "";
    /** 本次存下来的录音文件名（没存就是空） */
    private String lastWavName = "";
    /** 用户点过取消：录音不保留（半截录音留着只会让人困惑） */
    private volatile boolean dropWav = false;

    private WebView web;
    private OfflineRecognizer recognizer;
    /** 增强版标记：assets/models/meta.txt 写 sense_voice 就是增强版（模型自带标点） */
    private boolean pro = false;
    /** 标点模型；加载失败不影响识别，退化为无标点原文。 */
    private OfflinePunctuation punct;
    private String loadError = "";

    private AudioRecord audioRecord;
    private volatile boolean recording = false;
    private Thread recThread;
    private float[] pcm = new float[SR * 60];
    private int pcmLen = 0;
    private double energy = 0;
    private long startAt = 0;

    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        web.setBackgroundColor(0xFFF2F4F7);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.addJavascriptInterface(new Bridge(), "Native");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);

        askMic();
        loadModelAsync();

        // 调试入口：adb shell am start -n com.lanlan.yanzha/.MainActivity -e yzpath /sdcard/xxx.mp3
        final String dbg = getIntent() == null ? null : getIntent().getStringExtra("yzpath");
        if (dbg != null) {
            ui.postDelayed(new Runnable() {
                public void run() {
                    if (recognizer == null || importing) {
                        ui.postDelayed(this, 500);
                        return;
                    }
                    Log.i(TAG, "debug import: " + dbg);
                    startImportPath(dbg);
                }
            }, 800);
        }

        // 从别的应用「分享/打开方式」送进来的音视频，直接转
        handleIncoming(getIntent());
    }

    /** 支持 ACTION_VIEW / ACTION_SEND 送进来的文件 */
    private void handleIncoming(Intent it) {
        if (it == null) return;
        Uri u = it.getData();
        if (u == null) {
            Object o = it.getParcelableExtra(Intent.EXTRA_STREAM);
            if (o instanceof Uri) u = (Uri) o;
        }
        if (u == null) return;
        // 转写中又从微信/文件管理分享一个进来：必须给个说法，否则用户以为坏了
        if (importing) {
            emit("onError", q("正在转写中，等这次完成后再打开新文件"));
            return;
        }
        final Uri fu = u;
        Log.i(TAG, "incoming uri: " + fu);
        ui.postDelayed(new Runnable() {
            int tries = 0;

            public void run() {
                if (importing) {
                    emit("onError", q("正在转写中，等这次完成后再打开新文件"));
                    return;
                }
                if (recognizer == null) {
                    if (!loadError.isEmpty() || ++tries > 60) {
                        emit("onError", q("引擎没加载成功，暂时打不开这个文件"));
                        return;
                    }
                    ui.postDelayed(this, 500);
                    return;
                }
                startImport(fu);
            }
        }, 900);
    }

    @Override
    protected void onNewIntent(Intent it) {
        super.onNewIntent(it);
        setIntent(it);
        handleIncoming(it);
    }

    // ---------------- 模型 ----------------

    /** 读 assets 里的小文本文件；读不到返回空串（当成标准版）。 */
    private String readAssetText(String name) {
        InputStream in = null;
        try {
            in = getAssets().open(name);
            byte[] buf = new byte[256];
            int n = in.read(buf);
            return n > 0 ? new String(buf, 0, n, "UTF-8") : "";
        } catch (Throwable e) {
            return "";
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private void loadModelAsync() {
        new Thread(new Runnable() {
            public void run() {
                long t0 = System.currentTimeMillis();
                try {
                    // 两个安装包共用同一份代码，靠 resources 里的标注区分，避免两套源码走偏：
                    //   models/meta.txt = "sense_voice" → 增强版（SenseVoice，自带标点，慢一些但更准）
                    //   其它                             → 标准版（Paraformer 小模型 + 独立标点模型）
                    pro = readAssetText("models/meta.txt").startsWith("sense_voice");

                    OfflineModelConfig mc = new OfflineModelConfig();
                    if (pro) {
                        OfflineSenseVoiceModelConfig sv = new OfflineSenseVoiceModelConfig();
                        sv.setModel("models/model.int8.onnx");
                        sv.setLanguage("zh");
                        sv.setUseInverseTextNormalization(true);
                        mc.setSenseVoice(sv);
                        mc.setModelType("sense_voice");
                    } else {
                        OfflineParaformerModelConfig pm = new OfflineParaformerModelConfig();
                        pm.setModel("models/model.int8.onnx");
                        mc.setParaformer(pm);
                        mc.setModelType("paraformer");
                    }
                    mc.setTokens("models/tokens.txt");
                    mc.setNumThreads(4);
                    mc.setProvider("cpu");
                    mc.setDebug(false);

                    FeatureConfig fc = new FeatureConfig();
                    fc.setSampleRate(SR);
                    fc.setFeatureDim(80);

                    OfflineRecognizerConfig rc = new OfflineRecognizerConfig();
                    rc.setFeatConfig(fc);
                    rc.setModelConfig(mc);
                    rc.setDecodingMethod("greedy_search");

                    recognizer = new OfflineRecognizer(getAssets(), rc);
                    long tAsr = System.currentTimeMillis();

                    // 标点模型单独加载：即使它加载失败，识别照常可用，只是结果不带标点
                    // 增强版的模型自己出标点，不装这个包，也省 72 MB
                    if (!pro) try {
                        OfflinePunctuationModelConfig pmc = new OfflinePunctuationModelConfig();
                        pmc.setCtTransformer("models/punct.int8.onnx");
                        pmc.setNumThreads(2);
                        pmc.setProvider("cpu");
                        pmc.setDebug(false);
                        punct = new OfflinePunctuation(getAssets(), new OfflinePunctuationConfig(pmc));
                        Log.i(TAG, "punct ready in " + (System.currentTimeMillis() - tAsr) + " ms");
                    } catch (Throwable e) {
                        punct = null;
                        Log.w(TAG, "punct load failed, continue without punctuation", e);
                    }

                    final long cost = System.currentTimeMillis() - t0;
                    Log.i(TAG, "model ready in " + cost + " ms, punct=" + (punct != null));
                    emit("onEngine", "{\"ok\":true,\"ms\":" + cost
                            + ",\"punct\":" + (punct != null)
                            + ",\"pro\":" + pro + "}");
                } catch (Throwable e) {
                    loadError = e.getClass().getSimpleName() + ": " + e.getMessage();
                    Log.e(TAG, "model load failed", e);
                    emit("onEngine", "{\"ok\":false,\"err\":" + q(loadError) + "}");
                }
            }
        }, "asr-load").start();
    }

    // ---------------- 录音 ----------------

    private void askMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_REC);
        }
    }

    private boolean hasMic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean startRec() {
        if (recording) return true;
        if (importing) {
            emit("onError", q("正在转写文件，等它跑完再录"));
            return false;
        }
        if (recognizer == null) {
            emit("onError", q(loadError.isEmpty() ? "模型还没加载完，请稍等" : loadError));
            return false;
        }
        if (!hasMic()) {
            askMic();
            emit("onError", q("需要麦克风权限"));
            return false;
        }
        int minBuf = AudioRecord.getMinBufferSize(SR,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = 4096;
        try {
            audioRecord = new AudioRecord(MediaRecorder.AudioSource.MIC, SR,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 4);
        } catch (Throwable e) {
            emit("onError", q("无法打开麦克风：" + e.getMessage()));
            return false;
        }
        if (audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            emit("onError", q("麦克风被占用，请关掉其它录音应用"));
            audioRecord.release();
            audioRecord = null;
            return false;
        }

        pcmLen = 0;
        energy = 0;
        if (pcm.length < SR * 60) pcm = new float[SR * 60];
        dropWav = false;
        lastWavName = "";
        // 「保留录音」开着才落地，默认不留：16k 单声道 10 分钟约 19 MB
        if (keepWav) {
            try {
                wavSink = new WavSink(getCacheDir());
            } catch (Throwable e) {
                wavSink = null;
                Log.w(TAG, "wav sink open failed, keep memory only", e);
                emit("onError", q("录音暂时存不下来，这次只转文字"));
            }
        } else {
            wavSink = null;
        }
        recording = true;
        startAt = System.currentTimeMillis();
        final AudioRecord ar = audioRecord;
        final WavSink sink = wavSink;

        recThread = new Thread(new Runnable() {
            public void run() {
                short[] tmp = new short[1600];
                ar.startRecording();
                long lastLevel = 0;
                while (recording) {
                    int n = ar.read(tmp, 0, tmp.length);
                    if (n <= 0) continue;
                    if (sink != null) sink.write(tmp, 0, n);
                    ensure(pcmLen + n);
                    int peak = 0;
                    for (int i = 0; i < n; i++) {
                        float v = tmp[i] / 32768.0f;
                        pcm[pcmLen++] = v;
                        energy += v * v;
                        int a = Math.abs(tmp[i]);
                        if (a > peak) peak = a;
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastLevel > 100) {
                        lastLevel = now;
                        final int lv = Math.min(100, peak * 100 / 8000);
                        emit("onLevel", String.valueOf(lv));
                        emit("onTick", String.valueOf((now - startAt) / 1000));
                    }
                    if (pcmLen >= SR * MAX_SECONDS) {
                        recording = false;
                        emit("onError", "本次录音已达 10 分钟上限，正在识别…");
                        ui.post(new Runnable() {
                            public void run() { doStop(); }
                        });
                        break;
                    }
                }
                try {
                    ar.stop();
                } catch (Throwable ignore) {
                }
                ar.release();
            }
        }, "rec");
        recThread.start();
        return true;
    }

    private void ensure(int need) {
        if (need <= pcm.length) return;
        int cap = pcm.length;
        while (cap < need) cap += SR * 30;
        float[] np = new float[cap];
        System.arraycopy(pcm, 0, np, 0, pcmLen);
        pcm = np;
    }

    private void stopRec() {
        recording = false;
        if (recThread != null) {
            try {
                recThread.join(1500);
            } catch (InterruptedException ignore) {
            }
            recThread = null;
        }
        // 录完了才回填 wav 头（录制中长度未知）
        if (wavSink != null) {
            try {
                wavSink.finish(SR);
            } catch (Throwable e) {
                Log.w(TAG, "wav finish failed", e);
            }
        }
    }

    /** 丢掉这次没用的临时录音（取消、没听到声音、太短） */
    private void dropWav() {
        if (wavSink != null) {
            try {
                wavSink.discard();
            } catch (Throwable ignore) {
            }
            wavSink = null;
        }
    }

    /** UI 线程调用：停止录音并后台识别 */
    private void doStop() {
        stopRec();
        final int n = pcmLen;
        final double rms = n > 0 ? Math.sqrt(energy / n) : 0;
        final double sec = Math.round(n * 10.0 / SR) / 10.0;
        // 太短或全程近乎无声：不送模型。否则模型会在静音上编出一段假文字。
        if (n < SR / 3 || rms < 0.003) {
            dropWav();
            emit("onResult", "{\"text\":\"\",\"ms\":0,\"audio\":" + sec + ",\"quiet\":true}");
            emit("onBusy", "0");
            return;
        }
        final float[] data = new float[n];
        System.arraycopy(pcm, 0, data, 0, n);
        Log.i(TAG, "stop: n=" + n + " sec=" + sec + " rms=" + rms);
        emit("onBusy", "1");
        new Thread(new Runnable() {
            public void run() {
                long t0 = System.currentTimeMillis();
                try {
                    if (recognizer == null) {
                        emit("onError", q("模型未就绪"));
                        return;
                    }
                    // 这个模型单段最多吃 24 秒左右：再长就只吐几个字甚至 0 字。
                    // 所以录音也按段切，别整段硬塞。
                    String text = runLong(data, n);
                    Log.i(TAG, "asr done: cost=" + (System.currentTimeMillis() - t0)
                            + "ms len=" + text.length()
                            + " head=" + (text.length() > 30 ? text.substring(0, 30) : text));
                    if (!text.isEmpty()) text = punctuate(text);
                    long cost = System.currentTimeMillis() - t0;
                    // 录音这条路以前不落盘，装新版或被杀进程转好的字就没了，和文件转写对齐
                    String saved = null;
                    if (!text.isEmpty() && text.length() >= AUTOSAVE_MIN_CHARS) {
                        saved = autoSave(text);
                    }
                    String wav = text.isEmpty() ? null : saveWav();
                    String js = "{\"text\":" + q(text)
                            + ",\"ms\":" + cost + ",\"audio\":" + sec
                            + (saved == null ? "" : ",\"saved\":" + q(saved))
                            + (wav == null ? "" : ",\"wav\":" + q(wav))
                            + "}";
                    emit("onResult", js);
                } catch (Throwable e) {
                    Log.e(TAG, "decode failed", e);
                    emit("onError", q("识别失败：" + e.getMessage()));
                } finally {
                    emit("onBusy", "0");
                }
            }
        }, "asr-run").start();
    }

    /** 给识别结果补标点。超长文本切块送模型，避免 attention 占满内存。 */
    private String punctuate(String text) {
        if (punct == null || text == null || text.isEmpty()) return text;
        try {
            if (text.length() <= 400) return punct.addPunctuation(text).trim();
            StringBuilder sb = new StringBuilder(text.length() + 32);
            int i = 0;
            while (i < text.length()) {
                int end = Math.min(text.length(), i + 400);
                sb.append(punct.addPunctuation(text.substring(i, end)).trim());
                i = end;
            }
            return sb.toString();
        } catch (Throwable e) {
            Log.w(TAG, "punctuate failed, keep raw text", e);
            return text;
        }
    }

    // ---------------- 音频文件转写 ----------------

    private void openPicker() {
        if (recognizer == null) {
            emit("onError", q("引擎还没加载完，请稍等"));
            return;
        }
        if (importing || recording) {
            emit("onError", q("正在忙，等这次跑完"));
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
        try {
            startActivityForResult(i, REQ_FILE);
        } catch (Throwable e) {
            emit("onError", q("打不开文件选择器：" + e.getMessage()));
        }
    }

    private void startImport(final Uri uri) {
        startImport0(uri, null, uri == null ? "音频文件" : queryName(uri));
    }

    /** 调试/内部入口：直接按文件路径转写，跳过选择器 */
    private void startImportPath(final String path) {
        String name = path;
        int i = path.lastIndexOf('/');
        if (i >= 0) name = path.substring(i + 1);
        final java.io.File src = new java.io.File(path);
        Log.i(TAG, "debug file exists=" + src.exists() + " canRead=" + src.canRead()
                + " len=" + src.length());
        // targetSdk 34 下 /sdcard 路径可能读不到，先拷进应用自己的 cache 再解
        String real = path;
        try {
            java.io.File dst = new java.io.File(getCacheDir(), "dbg.audio");
            java.io.InputStream in = new java.io.FileInputStream(src);
            java.io.OutputStream os = new java.io.FileOutputStream(dst);
            byte[] b = new byte[256 * 1024];
            int n;
            while ((n = in.read(b)) > 0) os.write(b, 0, n);
            in.close();
            os.close();
            real = dst.getAbsolutePath();
            Log.i(TAG, "debug copied -> " + real + " (" + dst.length() + " B)");
        } catch (Throwable e) {
            Log.e(TAG, "debug copy failed, use original path", e);
        }
        startImport0(null, real, name);
    }

    private void startImport0(final Uri uri, final String path, final String name) {
        if (recognizer == null || importing) return;
        importing = true;
        cancelImport = false;
        importName = (name == null || name.trim().isEmpty()) ? "音频" : name;
        // 转写要跑几分钟，屏幕一灭系统就会降频、甚至把进程冻住
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        emit("onFile", "{\"stage\":\"open\",\"name\":" + q(name) + "}");
        emit("onBusy", "1");
        new Thread(new Runnable() {
            public void run() {
                try {
                    decodeAndRun(uri, path);
                } catch (Throwable e) {
                    Log.e(TAG, "import failed", e);
                    String m = e.getMessage();
                    if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
                    emit("onError", q("这个文件转不了：" + m));
                } finally {
                    importing = false;
                    ui.post(new Runnable() {
                        public void run() {
                            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        }
                    });
                    emit("onBusy", "0");
                }
            }
        }, "file-import").start();
    }

    private String queryName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0) {
                    String s = c.getString(i);
                    if (s != null && !s.isEmpty()) return s;
                }
            }
        } catch (Throwable ignore) {
        } finally {
            if (c != null) c.close();
        }
        String s = uri.getLastPathSegment();
        return s == null ? "音频文件" : s;
    }

    /** 让用户选个位置把结果存成 txt，转一小时播客出一万多字时用得上 */
    private void openSave(final String text) {
        if (text == null || text.trim().isEmpty()) {
            emit("onError", q("还没有文字可以保存"));
            return;
        }
        pendingSave = text;
        String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.CHINA)
                .format(new java.util.Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TITLE, "言札-" + stamp + ".txt");
        try {
            startActivityForResult(i, REQ_SAVE);
        } catch (Throwable e) {
            pendingSave = null;
            emit("onError", q("打不开保存对话框：" + e.getMessage()));
        }
    }

    /**
     * 转写完成后自动存一份到「下载/言札/」，返回给人看的相对路径。
     * 存不上不算错（用户还能手动「存成文件」），静默返回 null。
     */
    private String autoSave(String text) {
        String fname;
        try {
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.CHINA)
                    .format(new java.util.Date());
            fname = "言札-" + safeName(importName) + "-" + stamp + ".txt";
            byte[] data = text.getBytes("UTF-8");

            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, fname);
                cv.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/言札");
                cv.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (u == null) return null;
                lastTxtUri = u.toString();
                OutputStream os = getContentResolver().openOutputStream(u);
                if (os == null) return null;
                try {
                    os.write(data);
                } finally {
                    try {
                        os.close();
                    } catch (Throwable ignore) {
                    }
                }
                cv.clear();
                cv.put(MediaStore.Downloads.IS_PENDING, 0);
                getContentResolver().update(u, cv, null, null);
            } else {
                java.io.File dir = new java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "言札");
                if (!dir.exists() && !dir.mkdirs()) return null;
                java.io.File f = new java.io.File(dir, fname);
                FileOutputStream fo = new FileOutputStream(f);
                try {
                    fo.write(data);
                } finally {
                    try {
                        fo.close();
                    } catch (Throwable ignore) {
                    }
                }
                lastTxtUri = f.getAbsolutePath();
            }
            Log.i(TAG, "autosave ok: " + fname + " (" + data.length + " B)");
            return "下载/言札/" + fname;
        } catch (Throwable e) {
            Log.w(TAG, "autosave failed", e);
            return null;
        }
    }

    /** 文件名里不能出现的字符一律换掉，太长就截断 */
    private static String safeName(String s) {
        if (s == null) return "音频";
        int dot = s.lastIndexOf('.');
        if (dot > 0) s = s.substring(0, dot);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 18; i++) {
            char c = s.charAt(i);
            if (c < 0x20 || "\\/:*?\"<>|".indexOf(c) >= 0) continue;
            sb.append(c);
        }
        String r = sb.toString().trim();
        return r.isEmpty() ? "音频" : r;
    }

    // ---------------- 录音存档（用户自己开） ----------------

    /**
     * 边录边写 wav。先写进 cache 的临时文件（可以 seek，录完回填长度），
     * 转写成功才拷进「下载/言札/录音/」；取消、没听到声音、太短就删掉临时件。
     * 格式固定 16 kHz / 单声道 / 16 bit，和识别用的是同一份 PCM，没有二次转码。
     */
    private static final class WavSink {
        private final java.io.File tmp;
        private java.io.RandomAccessFile raf;
        private long dataBytes = 0;
        private boolean done = false;

        WavSink(java.io.File dir) throws Exception {
            tmp = java.io.File.createTempFile("yz-rec-", ".wav", dir);
            raf = new java.io.RandomAccessFile(tmp, "rw");
            raf.write(new byte[44]);            // 头先占位，录完回填
        }

        synchronized void write(short[] buf, int off, int n) {
            if (raf == null || done) return;
            byte[] b = new byte[n * 2];
            for (int i = 0; i < n; i++) {
                short v = buf[off + i];
                b[i * 2] = (byte) (v & 0xff);
                b[i * 2 + 1] = (byte) ((v >> 8) & 0xff);
            }
            try {
                raf.write(b);
                dataBytes += b.length;
            } catch (Throwable e) {
                // 存不下来也不能影响识别：直接放弃这份录音
                Log.w(TAG, "wav write failed, give up recording file", e);
                done = true;
            }
        }

        synchronized long bytes() {
            return dataBytes;
        }

        synchronized void finish(int sr) throws Exception {
            if (raf == null || done) {
                closeQuietly();
                return;
            }
            done = true;
            byte[] h = header(dataBytes, sr);
            raf.seek(0);
            raf.write(h);
            closeQuietly();
        }

        synchronized void discard() {
            done = true;
            closeQuietly();
            try {
                tmp.delete();
            } catch (Throwable ignore) {
            }
        }

        java.io.File file() {
            return tmp;
        }

        private void closeQuietly() {
            if (raf != null) {
                try {
                    raf.close();
                } catch (Throwable ignore) {
                }
                raf = null;
            }
        }

        /** 标准 44 字节 wav 头 */
        private static byte[] header(long dataLen, int sr) {
            byte[] h = new byte[44];
            putAscii(h, 0, "RIFF");
            putInt(h, 4, (int) (36 + dataLen));
            putAscii(h, 8, "WAVE");
            putAscii(h, 12, "fmt ");
            putInt(h, 16, 16);          // fmt 块长度
            putShort(h, 20, 1);         // PCM
            putShort(h, 22, 1);         // 单声道
            putInt(h, 24, sr);
            putInt(h, 28, sr * 2);      // 字节率
            putShort(h, 32, 2);         // 块对齐
            putShort(h, 34, 16);        // 位深
            putAscii(h, 36, "data");
            putInt(h, 40, (int) dataLen);
            return h;
        }

        private static void putAscii(byte[] h, int off, String s) {
            for (int i = 0; i < s.length(); i++) h[off + i] = (byte) s.charAt(i);
        }

        private static void putInt(byte[] h, int off, int v) {
            h[off] = (byte) (v & 0xff);
            h[off + 1] = (byte) ((v >> 8) & 0xff);
            h[off + 2] = (byte) ((v >> 16) & 0xff);
            h[off + 3] = (byte) ((v >> 24) & 0xff);
        }

        private static void putShort(byte[] h, int off, int v) {
            h[off] = (byte) (v & 0xff);
            h[off + 1] = (byte) ((v >> 8) & 0xff);
        }
    }

    /**
     * 把这次的录音存进「下载/言札/录音/」，返回文件名。
     * 没开「保留录音」、点过取消、内容太短、写不进去，都返回 null。
     */
    private String saveWav() {
        WavSink sink = wavSink;
        wavSink = null;
        if (sink == null) return null;
        if (dropWav || sink.bytes() < SR / 2) {         // 不到半秒没有留的意义
            sink.discard();
            return null;
        }
        java.io.File src = sink.file();
        try {
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",
                    java.util.Locale.CHINA).format(new java.util.Date());
            String fname = "录音-" + stamp + ".wav";
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, fname);
                cv.put(MediaStore.Downloads.MIME_TYPE, "audio/wav");
                cv.put(MediaStore.Downloads.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS + "/言札/录音");
                cv.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (u == null) throw new Exception("无法建立文件");
                OutputStream os = getContentResolver().openOutputStream(u);
                if (os == null) throw new Exception("无法写入");
                try {
                    copyFile(src, os);
                } finally {
                    try {
                        os.close();
                    } catch (Throwable ignore) {
                    }
                }
                cv.clear();
                cv.put(MediaStore.Downloads.IS_PENDING, 0);
                getContentResolver().update(u, cv, null, null);
            } else {
                java.io.File dir = new java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "言札/录音");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("无法建立目录");
                FileOutputStream fo = new FileOutputStream(new java.io.File(dir, fname));
                try {
                    copyFile(src, fo);
                } finally {
                    try {
                        fo.close();
                    } catch (Throwable ignore) {
                    }
                }
            }
            lastWavName = fname;
            Log.i(TAG, "wav saved: " + fname + " (" + sink.bytes() + " B)");
            return fname;
        } catch (Throwable e) {
            Log.w(TAG, "wav save failed", e);
            return null;
        } finally {
            try {
                src.delete();
            } catch (Throwable ignore) {
            }
        }
    }

    private static void copyFile(java.io.File src, java.io.OutputStream os) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(src);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        } finally {
            try {
                in.close();
            } catch (Throwable ignore) {
            }
        }
    }

    /** 「下载/言札/」下的文件清单（txt 与录音），给「已存内容」面板用 */
    private String savedListJson() {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                String[] proj = {
                        MediaStore.Downloads._ID,
                        MediaStore.Downloads.DISPLAY_NAME,
                        MediaStore.Downloads.SIZE,
                        MediaStore.Downloads.DATE_MODIFIED,
                        MediaStore.Downloads.RELATIVE_PATH,
                };
                android.database.Cursor c = getContentResolver().query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj,
                        MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                        new String[]{"Download/言札/%"},
                        MediaStore.Downloads.DATE_MODIFIED + " DESC");
                if (c != null) {
                    try {
                        while (c.moveToNext()) {
                            String name = c.getString(1);
                            // 媒体库会把「录音」这个子目录本身也登记成一条（size、mime 都是空），
                            // 不过滤的话面板上会多一条 0 B 的假文件，点了还可能删到目录。
                            if (name == null || name.indexOf('.') < 0) continue;
                            if (c.isNull(2)) continue;
                            long size = c.getLong(2);
                            if (size <= 0) continue;
                            long sec = c.getLong(3);
                            String rel = c.getString(4);
                            String id = android.content.ContentUris.withAppendedId(
                                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)).toString();
                            first = appendSaved(sb, first, name, id, size, sec * 1000L, rel);
                        }
                    } finally {
                        c.close();
                    }
                }
            } else {
                // 安卓 9 及以下：直接列目录
                java.io.File base = new java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "言札");
                java.io.File[] dirs = {base, new java.io.File(base, "录音")};
                for (java.io.File d : dirs) {
                    java.io.File[] fs = d.listFiles();
                    if (fs == null) continue;
                    java.util.Arrays.sort(fs, new java.util.Comparator<java.io.File>() {
                        public int compare(java.io.File a, java.io.File b) {
                            return Long.compare(b.lastModified(), a.lastModified());
                        }
                    });
                    for (java.io.File f : fs) {
                        if (f.isDirectory()) continue;
                        String rel = d.getName().equals("录音")
                                ? "Download/言札/录音/" : "Download/言札/";
                        first = appendSaved(sb, first, f.getName(), f.getAbsolutePath(),
                                f.length(), f.lastModified(), rel);
                    }
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "list saved failed", e);
        }
        return sb.append("]").toString();
    }

    private boolean appendSaved(StringBuilder sb, boolean first, String name, String id,
                               long size, long time, String rel) {
        if (!first) sb.append(',');
        String kind = (rel != null && rel.indexOf("录音") >= 0) ? "wav" : "txt";
        sb.append("{\"name\":").append(q(name))
                .append(",\"id\":").append(q(id))
                .append(",\"size\":").append(size)
                .append(",\"time\":").append(time)
                .append(",\"kind\":").append(q(kind))
                .append('}');
        return false;
    }

    /** 删一条：id 是 content uri 或绝对路径 */
    private boolean deleteSaved(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            if (id.startsWith("content://")) {
                // 只删真实文件：目录条目（size 为空）一律不碰
                try {
                    android.database.Cursor c = getContentResolver().query(Uri.parse(id),
                            new String[]{MediaStore.Downloads.SIZE}, null, null, null);
                    if (c != null) {
                        try {
                            if (c.moveToFirst() && c.isNull(0)) return false;
                        } finally {
                            c.close();
                        }
                    }
                } catch (Throwable ignore) {
                }
                return getContentResolver().delete(Uri.parse(id), null, null) > 0;
            }
            return new java.io.File(id).delete();
        } catch (Throwable e) {
            Log.w(TAG, "delete saved failed: " + id, e);
            return false;
        }
    }

    /** 清空「下载/言札/」下所有文件，返回删掉的条数 */
    private int clearSaved() {
        int n = 0;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                n = getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        MediaStore.Downloads.RELATIVE_PATH + " LIKE ? AND "
                                + MediaStore.Downloads.SIZE + " > 0",
                        new String[]{"Download/言札/%"});
            } else {
                java.io.File base = new java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        "言札");
                java.io.File[] dirs = {base, new java.io.File(base, "录音")};
                for (java.io.File d : dirs) {
                    java.io.File[] fs = d.listFiles();
                    if (fs == null) continue;
                    for (java.io.File f : fs) {
                        if (!f.isDirectory() && f.delete()) n++;
                    }
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "clear saved failed", e);
        }
        lastTxtUri = "";
        lastWavName = "";
        return n;
    }

    /**
     * 用系统解码器把任意音频/视频解成 16k 单声道，边解边识别。
     * 累积缓冲只留尾部几十秒，所以一小时的录音也只占几 MB 内存。
     */
    /** 每段的目标准长度（秒）。模型单段只能吃约 24 秒，超了直接丢字，
     *  所以切点放在 12~18 秒之间找静音处（和录音路径同一套参数）。 */
    private static final int SEG_SEC = 18;
    /** 段缓冲上限（秒） */
    private static final int SEG_MAX_SEC = 20;

    // 全程复用的缓冲。之前每个解码输出都 new 一个 float[]，
    // 一小时的文件要申请十几万次，低内存机器上 GC 一停就是几十毫秒，
    // 解码线程被拖住，越跑越慢。
    private float[] monoBuf = new float[SR * 8];
    private float[] rsBuf = new float[SR * 8];
    private short[] pcmShort = new short[SR * 8];
    private float[] segBuf = new float[SR * SEG_MAX_SEC];

    private void decodeAndRun(Uri uri, String path) throws Exception {
        final long t0 = System.currentTimeMillis();
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        final PcmRing pipe = new PcmRing(SR * 60);
        Thread worker = null;
        try {
            if (path != null) ex.setDataSource(path);
            else ex.setDataSource(getApplicationContext(), uri, null);

            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) {
                    track = i;
                    fmt = f;
                    break;
                }
            }
            if (track < 0) throw new Exception("这个文件里没有音轨");
            ex.selectTrack(track);

            final int totalSec = fmt.containsKey(MediaFormat.KEY_DURATION)
                    ? (int) (fmt.getLong(MediaFormat.KEY_DURATION) / 1000000L) : 0;
            emit("onFile", "{\"stage\":\"ready\",\"sec\":" + totalSec + "}");

            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();

            // 识别线程先起来：边解边转，两条腿同时走
            final MediaCodec fc = codec;
            worker = new Thread(new Runnable() {
                public void run() {
                    asrLoop(pipe, totalSec, t0);
                }
            }, "asr-worker");
            worker.start();

            decodeLoop(fc, ex, pipe, fmt);
            worker.join();
        } finally {
            if (worker != null && worker.isAlive()) {
                worker.interrupt();
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignore) {
                }
                codec.release();
            }
            ex.release();
        }
    }

    /** 解码线程：只负责把压缩流解成 16k 单声道丢进环形缓冲 */
    private void decodeLoop(MediaCodec codec, MediaExtractor ex, PcmRing pipe, MediaFormat fmt)
            throws Exception {
        long t0 = System.currentTimeMillis();
        int srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int srcCh = Math.max(1, fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT));

        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        boolean inDone = false, outDone = false;
        int bufs = 0, iters = 0;
        long tPcm = 0, tRs = 0, tWait = 0, tPut = 0;
        double secs = 0;
        long lastOut = System.currentTimeMillis();

        // 解码线程抬一点优先级：识别线程内部有 4 条，别把大核全占了
        try {
            Process.setThreadPriority(-5);
        } catch (Throwable ignore) {
        }

        while (!outDone) {
            // 用户点了取消：立刻停手。识别线程那边会继续把缓冲排空再收尾，
            // 所以这里不用担心它还被 write() 卡着
            if (cancelImport) {
                Log.i(TAG, "decode canceled at " + (int) secs + "s");
                break;
            }
            iters++;
            int fed = 0;
            if (!inDone) {
                while (fed < 64) {
                    int ii = codec.dequeueInputBuffer(0);
                    if (ii < 0) break;
                    ByteBuffer ib = codec.getInputBuffer(ii);
                    int n = ib == null ? -1 : ex.readSampleData(ib, 0);
                    if (n < 0) {
                        codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inDone = true;
                        break;
                    }
                    codec.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0);
                    ex.advance();
                    fed++;
                }
            }

            // 没东西可喂就阻塞等输出。之前每帧只等 2ms 就返回，
            // 每次白烧 2ms，一集播客下来就是几百秒
            long w0 = System.currentTimeMillis();
            int oi = codec.dequeueOutputBuffer(bi, fed == 0 ? -1 : 0);
            tWait += System.currentTimeMillis() - w0;
            if (oi >= 0) lastOut = System.currentTimeMillis();
            else if (System.currentTimeMillis() - lastOut > 30000) {
                throw new Exception("解码卡住了（这个文件可能已损坏）");
            }

            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = codec.getOutputFormat();
                if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                    srcRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                }
                if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    srcCh = Math.max(1, of.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                }
            } else if (oi >= 0) {
                ByteBuffer ob = codec.getOutputBuffer(oi);
                if (bi.size > 0 && ob != null) {
                    long c0 = System.currentTimeMillis();
                    int n = pcmToMono(ob, bi.offset, bi.size, srcCh);
                    tPcm += System.currentTimeMillis() - c0;
                    float[] src = monoBuf;
                    if (srcRate != SR) {
                        long r0 = System.currentTimeMillis();
                        n = resample(src, n, srcRate, SR);
                        src = rsBuf;
                        tRs += System.currentTimeMillis() - r0;
                    }
                    if (n > 0) {
                        bufs++;
                        secs += n / (double) SR;
                        long p0 = System.currentTimeMillis();
                        pipe.write(src, n);      // 缓冲满了就等识别线程吃
                        tPut += System.currentTimeMillis() - p0;
                    }
                }
                codec.releaseOutputBuffer(oi, false);
                if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
            }
        }

        pipe.eof();
        Log.i(TAG, "decode done: audio=" + (int) secs + "s bufs=" + bufs + " iters=" + iters
                + " pcm=" + tPcm + "ms rs=" + tRs + "ms wait=" + tWait + "ms put=" + tPut
                + "ms total=" + (System.currentTimeMillis() - t0) + "ms rate=" + srcRate
                + " ch=" + srcCh);
    }

    /** 识别线程：从环形缓冲里凑够 18 秒就切一段送模型 */
    private void asrLoop(PcmRing pipe, int totalSec, long t0) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT);
        } catch (Throwable ignore) {
        }
        StringBuilder all = new StringBuilder();
        StringBuilder pending = new StringBuilder();
        float[] buf = segBuf;
        int len = 0, segCount = 0, sinceEmit = 0;
        double doneSecF = 0;
        long tAsr = 0;
        try {
            while (true) {
                int want = SEG_MAX_SEC * SR - len;
                if (want <= 0) break;
                int n = pipe.read(buf, len, want);
                if (n <= 0) break;              // 解码结束且缓冲已空
                len += n;

                // 取消之后只把缓冲排空（解码线程可能还卡在 write 里），不再送模型
                if (cancelImport) {
                    len = 0;
                    continue;
                }

                while (len >= SR * SEG_SEC && !cancelImport) {
                    int cut = findCut(buf, len);
                    long s0 = System.currentTimeMillis();
                    String t = runOne(slice(buf, 0, cut));
                    tAsr += System.currentTimeMillis() - s0;
                    segCount++;
                    if (!t.isEmpty()) {
                        all.append(t);
                        pending.append(t);
                    }
                    doneSecF += cut / (double) SR;
                    System.arraycopy(buf, cut, buf, 0, len - cut);
                    len -= cut;
                    sinceEmit++;
                    if (sinceEmit >= 2) {       // 每两段刷一次界面，少折腾 DOM
                        if (pending.length() > 0) {
                            emit("onPartial", "{\"text\":" + q(pending.toString()) + "}");
                            pending.setLength(0);
                        }
                        sinceEmit = 0;
                    }
                    emit("onFileProgress", "{\"done\":" + (int) Math.round(doneSecF)
                            + ",\"total\":" + totalSec + "}");
                }
            }

            if (!cancelImport && len > SR / 2) {
                long s0 = System.currentTimeMillis();
                String t = runOne(slice(buf, 0, len));
                tAsr += System.currentTimeMillis() - s0;
                segCount++;
                if (!t.isEmpty()) {
                    all.append(t);
                    pending.append(t);
                }
                doneSecF += len / (double) SR;
            }
            if (pending.length() > 0) {
                emit("onPartial", "{\"text\":" + q(pending.toString()) + "}");
                pending.setLength(0);
            }

            String body = all.toString();
            int doneSec = (int) Math.round(doneSecF);
            boolean canceled = cancelImport;
            if (body.isEmpty()) {
                emit("onResult", "{\"text\":\"\",\"ms\":0,\"audio\":" + doneSec
                        + ",\"final\":true,\"canceled\":" + canceled
                        + ",\"quiet\":" + (!canceled));
                return;
            }
            long p0 = System.currentTimeMillis();
            String text = punctuate(body);
            long tPunct = System.currentTimeMillis() - p0;
            long cost = System.currentTimeMillis() - t0;
            // 长结果自动落一份到「下载/言札」：装新版本、被系统杀进程都不会丢
            String saved = text.length() >= AUTOSAVE_MIN_CHARS ? autoSave(text) : null;
            Log.i(TAG, "import done: audio=" + doneSec + "s segs=" + segCount
                    + " asr=" + tAsr + "ms punct=" + tPunct + "ms total=" + cost
                    + "ms canceled=" + canceled + " saved=" + saved);
            emit("onResult", "{\"text\":" + q(text) + ",\"ms\":" + cost
                    + ",\"audio\":" + doneSec + ",\"final\":true"
                    + ",\"canceled\":" + canceled
                    + (saved == null ? "" : ",\"saved\":" + q(saved)) + "}");
        } catch (Throwable e) {
            Log.e(TAG, "asr failed", e);
            String m = e.getMessage();
            if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
            emit("onError", q("转写中断：" + m));
        }
    }

    /** 解码 → 识别的环形缓冲：一整块内存，写入读出都不分配 */
    private static final class PcmRing {
        private final float[] b;
        private final int cap;
        private int head = 0, tail = 0, count = 0;
        private boolean eof = false;

        PcmRing(int cap) {
            this.cap = cap;
            this.b = new float[cap];
        }

        synchronized void write(float[] src, int n) {
            int off = 0;
            while (off < n) {
                while (count == cap) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                int k = Math.min(Math.min(cap - count, cap - head), n - off);
                System.arraycopy(src, off, b, head, k);
                head += k;
                if (head == cap) head = 0;
                count += k;
                off += k;
                notifyAll();
            }
        }

        /** 读最多 want 个样本，返回实际数量；0 = 结束 */
        synchronized int read(float[] dst, int doff, int want) {
            while (count == 0 && !eof) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    return 0;
                }
            }
            int got = 0;
            while (got < want && count > 0) {
                int k = Math.min(Math.min(count, cap - tail), want - got);
                System.arraycopy(b, tail, dst, doff + got, k);
                tail += k;
                if (tail == cap) tail = 0;
                count -= k;
                got += k;
            }
            notifyAll();
            return got;
        }

        synchronized void eof() {
            eof = true;
            notifyAll();
        }
    }

    /** 识别一段：先做段内峰值归一（手机录的文件常常偏小声），再送模型 */
    /** 录音单段上限（秒）。实测模型 24 秒内正常，26 秒起明显丢字，30 秒以上归零 */
    private static final int REC_SEG = 18;
    /** 找切点的时间窗（秒）：段尾落在这一段里挑最安静的位置切 */
    private static final int REC_CUT_FROM = 12;
    private static final int REC_CUT_TO = 18;

    /** 把整段录音切成 <=18 秒的段，逐段识别再拼起来 */
    private String runLong(float[] data, int n) {
        StringBuilder sb = new StringBuilder();
        int pos = 0;
        while (pos < n) {
            int cut;
            if (n - pos <= SR * REC_CUT_TO) {
                cut = n;
            } else {
                int c = findCutLocal(data, pos, n);
                cut = (c > pos + SR * REC_CUT_FROM && c < n) ? c : pos + SR * REC_SEG;
                if (cut > n) cut = n;
            }
            String t = runOne(slice(data, pos, cut));
            if (t != null && !t.isEmpty()) {
                if (sb.length() > 0) sb.append(" ");
                sb.append(t);
            }
            pos = cut;
        }
        return sb.toString().trim();
    }

    /** 在 [pos+12s, pos+18s] 里找能量最低的 100ms 窗口，尽量别把一个字切开 */
    private int findCutLocal(float[] b, int pos, int n) {
        int win = SR / 10;
        int from = pos + SR * REC_CUT_FROM;
        int to = Math.min(n - win, pos + SR * REC_CUT_TO);
        int best = -1;
        double bestE = Double.MAX_VALUE;
        for (int p = from; p + win <= to; p += win / 2) {
            double e = 0;
            for (int i = p; i < p + win; i++) e += b[i] * b[i];
            if (e < bestE) {
                bestE = e;
                best = p + win / 2;
            }
        }
        return best;
    }

    private String runOne(float[] seg) {
        float peak = 0;
        for (int i = 0; i < seg.length; i++) {
            float a = Math.abs(seg[i]);
            if (a > peak) peak = a;
        }
        if (peak > 0.002f && peak < 0.6f) {
            float g = 0.85f / peak;
            for (int i = 0; i < seg.length; i++) seg[i] *= g;
        }
        OfflineStream st = recognizer.createStream();
        try {
            st.acceptWaveform(seg, SR);
            recognizer.decode(st);
            String t = recognizer.getResult(st).getText();
            return t == null ? "" : t.trim();
        } finally {
            st.release();
        }
    }

    private static float[] slice(float[] a, int from, int to) {
        float[] r = new float[to - from];
        System.arraycopy(a, from, r, 0, r.length);
        return r;
    }

    /** 在 22~34 秒之间找能量最低的 100ms 窗口切，尽量不切断字 */
    private int findCut(float[] b, int len) {
        int win = SR / 10;
        int from = SR * 12;
        int to = Math.min(len - win, SR * 18);
        int best = -1;
        double bestE = Double.MAX_VALUE;
        for (int p = from; p + win <= to; p += win / 2) {
            double e = 0;
            for (int i = p; i < p + win; i++) e += b[i] * b[i];
            if (e < bestE) {
                bestE = e;
                best = p + win / 2;
            }
        }
        return best > 0 ? best : SR * 15;
    }

    /** 解码输出 → 单声道 float，写进 monoBuf，返回样本数 */
    private int pcmToMono(ByteBuffer ob, int off, int size, int ch) {
        ob.order(ByteOrder.LITTLE_ENDIAN);
        ob.position(off);
        ob.limit(off + size);
        ShortBuffer sb = ob.asShortBuffer();
        int frames = sb.remaining() / ch;
        if (frames <= 0) return 0;
        int need = frames * ch;
        if (pcmShort.length < need) pcmShort = new short[need + SR];
        sb.get(pcmShort, 0, need);      // 批量取，逐个 get() 在长文件上要吃掉十几秒
        if (monoBuf.length < frames) monoBuf = new float[frames + SR];
        if (ch == 1) {
            for (int i = 0; i < frames; i++) monoBuf[i] = pcmShort[i] / 32768.0f;
        } else {
            for (int i = 0; i < frames; i++) {
                int sum = 0;
                int base = i * ch;
                for (int c = 0; c < ch; c++) sum += pcmShort[base + c];
                monoBuf[i] = sum / (float) ch / 32768.0f;
            }
        }
        return frames;
    }

    /** 线性重采样，结果写进 rsBuf，返回样本数 */
    private int resample(float[] in, int inLen, int from, int to) {
        if (inLen <= 0) return 0;
        if (from == to) {
            if (rsBuf.length < inLen) rsBuf = new float[inLen + SR];
            System.arraycopy(in, 0, rsBuf, 0, inLen);
            return inLen;
        }
        int n = (int) ((long) inLen * to / from);
        if (rsBuf.length < n) rsBuf = new float[n + SR];
        double step = (double) from / to;
        for (int i = 0; i < n; i++) {
            double x = i * step;
            int i0 = (int) x;
            if (i0 >= inLen) i0 = inLen - 1;
            int i1 = Math.min(inLen - 1, i0 + 1);
            double fr = x - i0;
            rsBuf[i] = (float) (in[i0] * (1 - fr) + in[i1] * fr);
        }
        return n;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_FILE) {
            if (res == RESULT_OK && data != null && data.getData() != null) {
                startImport(data.getData());
            }
        } else if (req == REQ_SAVE) {
            final String body = pendingSave;
            pendingSave = null;
            if (res != RESULT_OK || data == null || data.getData() == null || body == null) return;
            final Uri dst = data.getData();
            new Thread(new Runnable() {
                public void run() {
                    java.io.OutputStream os = null;
                    try {
                        os = getContentResolver().openOutputStream(dst);
                        if (os == null) throw new Exception("无法写入这个位置");
                        os.write(body.getBytes("UTF-8"));
                        os.flush();
                        emit("onSaved", "1");
                    } catch (Throwable e) {
                        Log.e(TAG, "save failed", e);
                        emit("onError", q("保存失败：" + e.getMessage()));
                    } finally {
                        if (os != null) {
                            try {
                                os.close();
                            } catch (Throwable ignore) {
                            }
                        }
                    }
                }
            }, "save-txt").start();
        }
    }

    // ---------------- JS 桥 ----------------

    public class Bridge {
        @JavascriptInterface
        public String state() {
            if (recognizer != null) return "ready";
            if (!loadError.isEmpty()) return "error:" + loadError;
            return "loading";
        }

        @JavascriptInterface
        public boolean startRecord() {
            return startRec();
        }

        @JavascriptInterface
        public void stopRecord() {
            ui.post(new Runnable() {
                public void run() { doStop(); }
            });
        }

        @JavascriptInterface
        public void cancelRecord() {
            ui.post(new Runnable() {
                public void run() {
                    stopRec();
                    dropWav();
                    emit("onBusy", "0");
                }
            });
        }

        /** 转写文件途中取消：已转出的部分保留 */
        @JavascriptInterface
        public void abortImport() {
            if (importing) {
                Log.i(TAG, "cancel requested");
                cancelImport = true;
                emit("onCancel", "1");
            }
        }

        @JavascriptInterface
        public String version() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Throwable e) {
                return "";
            }
        }

        @JavascriptInterface
        public void askPermission() {
            ui.post(new Runnable() {
                public void run() { askMic(); }
            });
        }

        @JavascriptInterface
        public void pickFile() {
            ui.post(new Runnable() {
                public void run() { openPicker(); }
            });
        }

        @JavascriptInterface
        public void saveText(final String text) {
            ui.post(new Runnable() {
                public void run() { openSave(text); }
            });
        }

        /** 界面上「保留录音」开关：只影响之后开始的录音 */
        @JavascriptInterface
        public void setKeepWav(boolean on) {
            keepWav = on;
        }

        @JavascriptInterface
        public boolean keepWavOn() {
            return keepWav;
        }

        /** 「下载/言札/」下的文件清单，JSON 数组字符串 */
        @JavascriptInterface
        public String savedList() {
            return savedListJson();
        }

        @JavascriptInterface
        public boolean removeSaved(String id) {
            return deleteSaved(id);
        }

        @JavascriptInterface
        public int removeAllSaved() {
            return clearSaved();
        }

        /** 删掉本次刚存的那份 txt（结果页的「删除这份存稿」） */
        @JavascriptInterface
        public boolean removeLastSaved() {
            String id = lastTxtUri;
            if (id == null || id.isEmpty()) return false;
            boolean ok = deleteSaved(id);
            if (ok) lastTxtUri = "";
            return ok;
        }

        /** 有没有本次存下来的文件，前端用来决定要不要显示删除按钮 */
        @JavascriptInterface
        public String lastSaved() {
            String txt = (lastTxtUri == null || lastTxtUri.isEmpty()) ? "" : "txt";
            String wav = (lastWavName == null || lastWavName.isEmpty()) ? "" : lastWavName;
            return "{\"txt\":\"" + txt + "\",\"wav\":" + q(wav) + "}";
        }
    }

    // ---------------- 工具 ----------------

    /** 把任意文本安全地塞进 JS 字符串字面量 */
    private static String q(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20 || c > 0x7e) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.append('"').toString();
    }

    private void emit(String fn, String arg) {
        final String code = "window.__native_ && window.__native_." + fn + "(" + arg + ");";
        ui.post(new Runnable() {
            public void run() {
                try {
                    web.evaluateJavascript(code, null);
                } catch (Throwable ignore) {
                }
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] g) {
        super.onRequestPermissionsResult(req, p, g);
        if (req == REQ_REC) {
            emit("onPerm", g.length > 0 && g[0] == PackageManager.PERMISSION_GRANTED ? "1" : "0");
        }
    }

    @Override
    public void onBackPressed() {
        if (importing) {
            emit("onError", q("正在转写，先点「取消」再退出"));
            return;
        }
        if (recording) {
            // 按返回键打断录音：和点「停止」走同一条路，否则按钮会卡在「停止」上
            doStop();
            return;
        }
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        recording = false;
        cancelImport = true;        // 让还活着的转写线程尽快收工
        if (punct != null) {
            try {
                punct.release();
            } catch (Throwable ignore) {
            }
            punct = null;
        }
        if (recognizer != null) {
            try {
                recognizer.release();
            } catch (Throwable ignore) {
            }
            recognizer = null;
        }
        super.onDestroy();
    }
}
