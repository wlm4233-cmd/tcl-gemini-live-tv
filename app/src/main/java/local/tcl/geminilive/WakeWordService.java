package local.tcl.geminilive;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotterResult;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

public class WakeWordService extends Service {
    private static final String TAG = "TvWakeWordService";
    private static final String CHANNEL_ID = "tcl_gemini_wake_channel";
    private static final int NOTIF_ID = 4102;
    private static final String PREFS = "tcl_gemini_prefs";
    private static final String KEY_WAKE_ENABLED = "wake_enabled";

    public static final String ACTION_START = "local.tcl.geminilive.WAKE_START";
    public static final String ACTION_PAUSE = "local.tcl.geminilive.WAKE_PAUSE";
    public static final String ACTION_RESUME = "local.tcl.geminilive.WAKE_RESUME";
    public static final String ACTION_STOP = "local.tcl.geminilive.WAKE_STOP";
    public static final String EXTRA_FROM_WAKE = "from_wake_word";

    private static final int SAMPLE_RATE = 16000;
    private static final int CHUNK_SAMPLES = 1600; // 100ms

    private KeywordSpotter kws;
    private AudioRecord audioRecord;
    private Thread listenThread;
    private volatile boolean listening = false;
    private volatile boolean paused = false;
    private volatile boolean screenOff = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable delayedResumeTask = () -> {
        if (!screenOff && isWakeEnabled(WakeWordService.this)) {
            paused = false;
            Log.i(TAG, "Screen ON resume -> starting WakeWord listener");
            updateNotification("「小谷同学」离线唤醒待命中");
            startListening();
        }
    };
    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String act = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                screenOff = true;
                mainHandler.removeCallbacks(delayedResumeTask);
                Log.i(TAG, "Screen OFF -> releasing mic for hardware standby wake");
                stopListening();
                updateNotification("「小谷同学」待机休眠中（已交还远场麦）");
            } else if (Intent.ACTION_SCREEN_ON.equals(act)) {
                screenOff = false;
                Log.i(TAG, "Screen ON received -> scheduling WakeWord resume in 2s");
                mainHandler.removeCallbacks(delayedResumeTask);
                mainHandler.postDelayed(delayedResumeTask, 2000L);
            }
        }
    };

    public static boolean isWakeEnabled(Context context) {
        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        return sp.getBoolean(KEY_WAKE_ENABLED, true);
    }

    public static void setWakeEnabled(Context context, boolean enabled) {
        SharedPreferences sp = context.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        sp.edit().putBoolean(KEY_WAKE_ENABLED, enabled).apply();
    }

    public static void sendAction(Context context, String action) {
        Intent i = new Intent(context.getApplicationContext(), WakeWordService.class);
        i.setAction(action);
        if (ACTION_STOP.equals(action)) {
            context.getApplicationContext().stopService(i);
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.getApplicationContext().startForegroundService(i);
            } else {
                context.getApplicationContext().startService(i);
            }
        } catch (Exception e) {
            Log.e(TAG, "sendAction failed: " + action, e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ensureChannel();
        startAsForeground("「小谷同学」离线唤醒待命中");
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(screenReceiver, filter);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_START;
        Log.i(TAG, "onStartCommand action=" + action);

        if (ACTION_STOP.equals(action) || !isWakeEnabled(this)) {
            stopListening();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_PAUSE.equals(action)) {
            paused = true;
            stopListening();
            updateNotification("「小谷同学」通话中（已暂停唤醒监听）");
            return START_STICKY;
        }
        if (ACTION_RESUME.equals(action) || ACTION_START.equals(action)) {
            paused = false;
            updateNotification("「小谷同学」离线唤醒待命中");
            startListening();
            return START_STICKY;
        }
        return START_STICKY;
    }

    private synchronized boolean ensureKwsInitialized() {
        if (kws != null) return true;
        try {
            FeatureConfig feat = new FeatureConfig();
            feat.setSampleRate(SAMPLE_RATE);
            feat.setFeatureDim(80);

            OnlineTransducerModelConfig transducer = new OnlineTransducerModelConfig();
            transducer.setEncoder("kws/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx");
            transducer.setDecoder("kws/decoder-epoch-12-avg-2-chunk-16-left-64.onnx");
            transducer.setJoiner("kws/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx");

            OnlineModelConfig modelConfig = new OnlineModelConfig();
            modelConfig.setTransducer(transducer);
            modelConfig.setTokens("kws/tokens.txt");
            modelConfig.setNumThreads(2);
            modelConfig.setDebug(false);
            modelConfig.setProvider("cpu");

            KeywordSpotterConfig cfg = new KeywordSpotterConfig();
            cfg.setFeatConfig(feat);
            cfg.setModelConfig(modelConfig);
            cfg.setMaxActivePaths(4);
            cfg.setKeywordsFile("kws/keywords.txt");
            cfg.setKeywordsScore(1.85f);
            cfg.setKeywordsThreshold(0.20f);
            cfg.setNumTrailingBlanks(1);

            kws = new KeywordSpotter(getAssets(), cfg);
            Log.i(TAG, "Sherpa-ONNX KeywordSpotter initialized for 小谷同学");
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to initialize KeywordSpotter", t);
            kws = null;
            return false;
        }
    }

    private synchronized void startListening() {
        if (listening || paused) return;
        listening = true;
        listenThread = new Thread(this::listenLoop, "TvWakeWordThread");
        listenThread.start();
    }

    private synchronized void stopListening() {
        listening = false;
        if (listenThread != null) {
            listenThread.interrupt();
            listenThread = null;
        }
        releaseRecorder();
    }

    private synchronized void releaseRecorder() {
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Exception ignored) {}
            try { audioRecord.release(); } catch (Exception ignored) {}
            audioRecord = null;
        }
    }

    private AudioRecord openRecorder() {
        int minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf * 2, CHUNK_SAMPLES * 2 * 4);
        int[] sources = new int[]{
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION
        };
        for (int src : sources) {
            try {
                AudioRecord rec = new AudioRecord(
                        src,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                );
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "WakeWord AudioRecord opened with source=" + src);
                    return rec;
                }
                rec.release();
            } catch (Exception e) {
                Log.w(TAG, "WakeWord source " + src + " failed: " + e.getMessage());
            }
        }
        return null;
    }

    private void listenLoop() {
        if (!ensureKwsInitialized()) {
            listening = false;
            return;
        }
        AudioRecord rec = openRecorder();
        if (rec == null) {
            Log.e(TAG, "WakeWord failed to open AudioRecord");
            listening = false;
            return;
        }
        synchronized (this) {
            if (!listening || paused) {
                rec.release();
                return;
            }
            audioRecord = rec;
        }

        OnlineStream stream = null;
        try {
            stream = kws.createStream("");
            rec.startRecording();
            short[] pcm = new short[CHUNK_SAMPLES];
            float[] samples = new float[CHUNK_SAMPLES];
            long lastLogMs = System.currentTimeMillis();
            float peak = 0f;
            int logCount = 0;

            while (listening && !paused) {
                int n = rec.read(pcm, 0, pcm.length);
                if (n <= 0) {
                    if (n < 0) break;
                    continue;
                }
                // Dynamic soft AGC for far-field living room voice capture
                double sumSq = 0.0;
                for (int i = 0; i < n; i++) {
                    float f = pcm[i] / 32768.0f;
                    samples[i] = f;
                    sumSq += f * f;
                }
                float rms = (float) Math.sqrt(sumSq / n);
                float gain = 1.0f;
                if (rms > 0.004f) {
                    gain = Math.min(6.0f, Math.max(1.3f, 0.14f / rms));
                } else {
                    gain = 1.3f;
                }
                for (int i = 0; i < n; i++) {
                    float boosted = samples[i] * gain;
                    if (boosted > 0.98f) boosted = 0.98f;
                    else if (boosted < -0.98f) boosted = -0.98f;
                    samples[i] = boosted;
                    float af = Math.abs(boosted);
                    if (af > peak) peak = af;
                }
                long now = System.currentTimeMillis();
                if (now - lastLogMs >= 5000L) {
                    if (logCount < 3) {
                        Log.i(TAG, String.format("WakeWord mic boostedPeak(5s)=%.3f lastRms=%.4f gain=%.1fx", peak, rms, gain));
                        logCount++;
                    }
                    peak = 0f;
                    lastLogMs = now;
                }

                float[] feed = (n == samples.length) ? samples : java.util.Arrays.copyOf(samples, n);
                stream.acceptWaveform(feed, SAMPLE_RATE);
                while (kws.isReady(stream)) {
                    kws.decode(stream);
                }
                KeywordSpotterResult res = kws.getResult(stream);
                if (res != null && res.getKeyword() != null && !res.getKeyword().trim().isEmpty()) {
                    String kw = res.getKeyword().trim();
                    Log.i(TAG, "WAKE WORD TRIGGERED: " + kw);
                    kws.reset(stream);
                    paused = true;
                    listening = false;
                    releaseRecorder();
                    launchVoiceActivity();
                    break;
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "WakeWord listenLoop error", t);
        } finally {
            if (stream != null) {
                try { stream.release(); } catch (Exception ignored) {}
            }
            releaseRecorder();
            listening = false;
        }
    }

    private void launchVoiceActivity() {
        try {
            // Wake screen & dismiss AerialDream screensaver if active
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock wl = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "TclGeminiLive:WakeFromScreensaver"
                );
                wl.acquire(3000L);
            }
        } catch (Exception e) {
            Log.w(TAG, "WakeLock acquire failed: " + e.getMessage());
        }
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            i.putExtra(EXTRA_FROM_WAKE, true);
            startActivity(i);
        } catch (Exception e) {
            Log.e(TAG, "Failed to launch MainActivity from wake word", e);
        }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "小谷同学离线唤醒",
                    NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("谷歌语音 · 小谷同学")
                .setContentText(text)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void startAsForeground(String text) {
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(text));
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacks(delayedResumeTask);
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) {}
        stopListening();
        if (kws != null) {
            try { kws.release(); } catch (Exception ignored) {}
            kws = null;
        }
        Log.i(TAG, "WakeWordService destroyed");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
