package local.tcl.geminilive;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements GeminiLiveClient.Listener, AudioDuplexManager.Callback {
    private static final String TAG = "TvMainActivity";
    private static final int REQ_RECORD_AUDIO = 1001;

    private BottomAuroraWaveView auroraWaveView;
    private LinearLayout layoutVoice;
    private LinearLayout layoutPlayer;

    private TextView tvStatus;
    private TextView tvTranscript;
    private Button btnInterrupt;
    private Button btnMute;
    private Button btnWakeToggle;
    private Button btnEnd;

    private TextView tvTrackTitle;
    private TextView tvTrackTime;
    private Button btnPrev;
    private Button btnPlayPause;
    private Button btnNext;
    private Button btnBackVoice;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService playerNetPool = Executors.newSingleThreadExecutor();
    private GeminiLiveClient liveClient;
    private AudioDuplexManager audioManager;
    private GeminiLiveClient.Config config;

    private MediaPlayer mediaPlayer;
    private String currentTrackName = "";
    private boolean inPlayerMode = false;

    private final StringBuilder aiTextBuf = new StringBuilder();
    private boolean isConnected = false;
    private boolean isErrorState = false;
    private boolean aiSpeaking = false;
    private boolean poweringOff = false;

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (!inPlayerMode || mediaPlayer == null) return;
            try {
                if (mediaPlayer.isPlaying()) {
                    int pos = mediaPlayer.getCurrentPosition();
                    int dur = mediaPlayer.getDuration();
                    tvTrackTime.setText(formatMs(pos) + " / " + formatMs(dur));
                    auroraWaveView.setAudioLevel(0.45f);
                } else {
                    auroraWaveView.setAudioLevel(0f);
                }
            } catch (Exception ignored) {}
            mainHandler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        setContentView(R.layout.activity_main);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        lp.gravity = Gravity.BOTTOM;
        getWindow().setAttributes(lp);

        auroraWaveView = findViewById(R.id.auroraWaveView);
        layoutVoice = findViewById(R.id.layoutVoice);
        layoutPlayer = findViewById(R.id.layoutPlayer);

        tvStatus = findViewById(R.id.tvStatus);
        tvTranscript = findViewById(R.id.tvTranscript);
        btnInterrupt = findViewById(R.id.btnInterrupt);
        btnMute = findViewById(R.id.btnMute);
        btnWakeToggle = findViewById(R.id.btnWakeToggle);
        btnEnd = findViewById(R.id.btnEnd);

        tvTrackTitle = findViewById(R.id.tvTrackTitle);
        tvTrackTime = findViewById(R.id.tvTrackTime);
        btnPrev = findViewById(R.id.btnPrev);
        btnPlayPause = findViewById(R.id.btnPlayPause);
        btnNext = findViewById(R.id.btnNext);
        btnBackVoice = findViewById(R.id.btnBackVoice);

        liveClient = new GeminiLiveClient(this, this);
        audioManager = new AudioDuplexManager(this, this);

        btnInterrupt.setOnClickListener(v -> {
            if (isErrorState) {
                startSession();
            } else {
                interruptAiPlayback();
            }
        });
        btnMute.setOnClickListener(v -> toggleMute());
        btnWakeToggle.setOnClickListener(v -> toggleWakeWord());
        btnEnd.setOnClickListener(v -> endAndExit());

        btnPlayPause.setOnClickListener(v -> toggleStoryPlayPause());
        btnPrev.setOnClickListener(v -> stepStory("prev"));
        btnNext.setOnClickListener(v -> stepStory("next"));
        btnBackVoice.setOnClickListener(v -> {
            stopStoryPlayer();
            inPlayerMode = false;
            layoutPlayer.setVisibility(View.GONE);
            layoutVoice.setVisibility(View.VISIBLE);
            btnInterrupt.requestFocus();
            startSession();
        });

        refreshWakeToggleUi();
        auroraWaveView.startAnimation();
        btnInterrupt.requestFocus();

        // Pause background wake listener while live voice session owns the mic
        if (WakeWordService.isWakeEnabled(this)) {
            WakeWordService.sendAction(this, WakeWordService.ACTION_PAUSE);
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
        } else {
            startSession();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (WakeWordService.isWakeEnabled(this)) {
            WakeWordService.sendAction(this, WakeWordService.ACTION_PAUSE);
        }
        if (!isConnected && !inPlayerMode) {
            startSession();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_BACK) {
                endAndExit();
                return true;
            }
            if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER)
                    && !inPlayerMode && isConnected
                    && (aiSpeaking || audioManager.isAiCurrentlyPlaying())) {
                View focused = getCurrentFocus();
                if (focused == null || focused == btnInterrupt) {
                    interruptAiPlayback();
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void interruptAiPlayback() {
        if (isConnected && (aiSpeaking || audioManager.isAiCurrentlyPlaying())) {
            audioManager.clearPlayback();
            aiSpeaking = false;
            aiTextBuf.setLength(0);
            if (!audioManager.isMuted()) {
                auroraWaveView.setMode(BottomAuroraWaveView.Mode.LISTENING);
                tvStatus.setText("已打断，请说…");
            }
        }
    }

    private void toggleWakeWord() {
        boolean next = !WakeWordService.isWakeEnabled(this);
        WakeWordService.setWakeEnabled(this, next);
        refreshWakeToggleUi();
        if (next) {
            Toast.makeText(this, "已开启「小谷同学」待机唤醒（退出通话后生效）", Toast.LENGTH_SHORT).show();
        } else {
            WakeWordService.sendAction(this, WakeWordService.ACTION_STOP);
            Toast.makeText(this, "已关闭「小谷同学」待机唤醒", Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshWakeToggleUi() {
        boolean enabled = WakeWordService.isWakeEnabled(this);
        btnWakeToggle.setText(enabled ? "唤醒:开" : "唤醒:关");
        btnWakeToggle.setTextColor(enabled ? 0xFFA8FFD0 : 0xFF9FB0CC);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startSession();
            } else {
                showError("需要麦克风权限");
            }
        }
    }

    private void startSession() {
        stopStoryPlayer();
        inPlayerMode = false;
        layoutPlayer.setVisibility(View.GONE);
        layoutVoice.setVisibility(View.VISIBLE);

        isErrorState = false;
        isConnected = false;
        aiSpeaking = false;
        aiTextBuf.setLength(0);

        btnInterrupt.setText("打断");
        btnMute.setVisibility(View.VISIBLE);
        btnMute.setText("静音");
        btnMute.setTextColor(0xFFE6F0FF);

        config = GeminiLiveClient.loadConfig(this);
        if (!config.isValid()) {
            showError("未配置 Gemini API Key（files/gemini_config.properties）");
            return;
        }

        auroraWaveView.setMode(BottomAuroraWaveView.Mode.CONNECTING);
        tvStatus.setText("连接中…");
        tvTranscript.setText("模型: " + config.model + " · 音色: " + config.voice);

        liveClient.close();
        audioManager.stop();
        liveClient.connect(config);
    }

    private void startTvStoryPlayback(String trackName, String audioUrl) {
        isConnected = false;
        aiSpeaking = false;
        audioManager.stop();
        liveClient.close();

        inPlayerMode = true;
        currentTrackName = trackName == null ? "" : trackName;
        layoutVoice.setVisibility(View.GONE);
        layoutPlayer.setVisibility(View.VISIBLE);
        tvTrackTitle.setText(currentTrackName);
        tvTrackTime.setText("缓冲中…");
        btnPlayPause.setText("暂停");
        btnPlayPause.requestFocus();
        auroraWaveView.setMode(BottomAuroraWaveView.Mode.SPEAKING);

        stopStoryPlayer();
        try {
            mediaPlayer = new MediaPlayer();
            mediaPlayer.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            mediaPlayer.setDataSource(audioUrl);
            mediaPlayer.setOnPreparedListener(mp -> {
                if (!inPlayerMode) {
                    mp.release();
                    return;
                }
                mp.start();
                tvTrackTime.setText("00:00 / " + formatMs(mp.getDuration()));
                mainHandler.removeCallbacks(progressTicker);
                mainHandler.post(progressTicker);
            });
            mediaPlayer.setOnCompletionListener(mp -> {
                if (inPlayerMode) {
                    stepStory("next");
                }
            });
            mediaPlayer.setOnErrorListener((mp, what, extra) -> {
                Log.e(TAG, "MediaPlayer error: what=" + what + " extra=" + extra);
                tvTrackTime.setText("播放失败(" + what + ")");
                auroraWaveView.setMode(BottomAuroraWaveView.Mode.ERROR);
                return true;
            });
            mediaPlayer.prepareAsync();
        } catch (Exception e) {
            Log.e(TAG, "Failed to start MediaPlayer", e);
            tvTrackTime.setText("播放启动失败");
            auroraWaveView.setMode(BottomAuroraWaveView.Mode.ERROR);
        }
    }

    private void toggleStoryPlayPause() {
        if (mediaPlayer == null) return;
        try {
            if (mediaPlayer.isPlaying()) {
                mediaPlayer.pause();
                btnPlayPause.setText("播放");
                auroraWaveView.setMode(BottomAuroraWaveView.Mode.MUTED);
            } else {
                mediaPlayer.start();
                btnPlayPause.setText("暂停");
                auroraWaveView.setMode(BottomAuroraWaveView.Mode.SPEAKING);
            }
        } catch (Exception ignored) {}
    }

    private void stepStory(String action) {
        if (config == null) return;
        tvTrackTime.setText("切换中…");
        playerNetPool.execute(() -> {
            TvToolExecutor exec = new TvToolExecutor(this, config.bridgeUrl);
            TvToolExecutor.ExecResult res = exec.stepLocalTrack(action, currentTrackName);
            exec.shutdown();
            mainHandler.post(() -> {
                if (!inPlayerMode) return;
                if ("watch".equals(res.mode) && res.url != null && !res.url.isEmpty()) {
                    startTvStoryPlayback(res.track, res.url);
                } else {
                    tvTrackTime.setText(res.resultText.isEmpty() ? "没有更多集数" : res.resultText);
                }
            });
        });
    }

    private void stopStoryPlayer() {
        mainHandler.removeCallbacks(progressTicker);
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
            } catch (Exception ignored) {}
            try { mediaPlayer.release(); } catch (Exception ignored) {}
            mediaPlayer = null;
        }
    }

    private static String formatMs(int ms) {
        if (ms <= 0) return "00:00";
        int totalSec = ms / 1000;
        int min = totalSec / 60;
        int sec = totalSec % 60;
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    private void toggleMute() {
        if (!isConnected) return;
        boolean nextMuted = !audioManager.isMuted();
        audioManager.setMuted(nextMuted);
        if (nextMuted) {
            btnMute.setText("已静音");
            btnMute.setTextColor(0xFFFFB3BA);
            auroraWaveView.setMode(BottomAuroraWaveView.Mode.MUTED);
            tvStatus.setText("已静音");
        } else {
            btnMute.setText("静音");
            btnMute.setTextColor(0xFFE6F0FF);
            auroraWaveView.setMode(aiSpeaking ? BottomAuroraWaveView.Mode.SPEAKING : BottomAuroraWaveView.Mode.LISTENING);
            tvStatus.setText(aiSpeaking ? "小谷回复中" : "正在聆听");
        }
    }

    private void showError(String msg) {
        if (inPlayerMode) return;
        isErrorState = true;
        isConnected = false;
        audioManager.stop();
        auroraWaveView.setMode(BottomAuroraWaveView.Mode.ERROR);
        tvStatus.setText("连接异常");
        tvTranscript.setText(msg);
        btnMute.setVisibility(View.GONE);
        btnInterrupt.setText("重新连接");
        btnInterrupt.requestFocus();
    }

    private void endAndExit() {
        cleanupSession();
        resumeWakeIfEnabled();
        finish();
    }

    private void resumeWakeIfEnabled() {
        if (poweringOff) {
            WakeWordService.sendAction(this, WakeWordService.ACTION_PAUSE);
            return;
        }
        if (WakeWordService.isWakeEnabled(this)) {
            WakeWordService.sendAction(this, WakeWordService.ACTION_RESUME);
        } else {
            WakeWordService.sendAction(this, WakeWordService.ACTION_STOP);
        }
    }

    private void cleanupSession() {
        isConnected = false;
        inPlayerMode = false;
        stopStoryPlayer();
        if (audioManager != null) {
            audioManager.stop();
        }
        if (liveClient != null) {
            liveClient.close();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        cleanupSession();
        auroraWaveView.stopAnimation();
        resumeWakeIfEnabled();
        if (!isFinishing()) {
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        cleanupSession();
        auroraWaveView.stopAnimation();
        playerNetPool.shutdownNow();
    }

    // --- GeminiLiveClient.Listener ---

    @Override
    public void onConnecting() {
        mainHandler.post(() -> {
            if (inPlayerMode) return;
            auroraWaveView.setMode(BottomAuroraWaveView.Mode.CONNECTING);
            tvStatus.setText("连接中…");
        });
    }

    @Override
    public void onReady() {
        if (inPlayerMode) return;
        boolean audioOk = audioManager.start();
        mainHandler.post(() -> {
            if (inPlayerMode) return;
            if (!audioOk) {
                showError("电视麦克风启动失败，请检查麦克风权限");
                return;
            }
            isConnected = true;
            auroraWaveView.setMode(BottomAuroraWaveView.Mode.LISTENING);
            tvStatus.setText("小谷同学");
            tvTranscript.setText("你好，我是谷歌 Gemini");
            liveClient.sendTextPrompt("（已唤醒，请只说一句：你好，我是谷歌 Gemini。）");
        });
    }

    @Override
    public void onAudioChunk(byte[] pcm24k) {
        if (inPlayerMode) return;
        audioManager.enqueuePlayback(pcm24k);
        if (!aiSpeaking) {
            aiSpeaking = true;
            mainHandler.post(() -> {
                if (inPlayerMode) return;
                if (!audioManager.isMuted()) {
                    auroraWaveView.setMode(BottomAuroraWaveView.Mode.SPEAKING);
                }
                tvStatus.setText("小谷同学");
            });
        }
    }

    @Override
    public void onInterrupted() {
        if (inPlayerMode) return;
        audioManager.clearPlayback();
        aiSpeaking = false;
        mainHandler.post(() -> {
            if (inPlayerMode) return;
            aiTextBuf.setLength(0);
            if (!audioManager.isMuted()) {
                auroraWaveView.setMode(BottomAuroraWaveView.Mode.LISTENING);
            }
            tvStatus.setText("正在聆听");
        });
    }

    @Override
    public void onTurnComplete() {
        if (inPlayerMode) return;
        aiSpeaking = false;
        mainHandler.post(() -> {
            if (!inPlayerMode && isConnected && !audioManager.isMuted()) {
                auroraWaveView.setMode(BottomAuroraWaveView.Mode.LISTENING);
                tvStatus.setText("正在聆听");
            }
        });
    }

    @Override
    public void onInputTranscript(String text) {
        mainHandler.post(() -> {
            if (inPlayerMode) return;
            aiTextBuf.setLength(0);
            tvTranscript.setText("你: " + text.trim());
        });
    }

    @Override
    public void onOutputTranscript(String text) {
        mainHandler.post(() -> {
            if (inPlayerMode) return;
            aiTextBuf.append(text);
            String full = aiTextBuf.toString().trim();
            if (full.length() > 160) {
                full = "…" + full.substring(full.length() - 156);
            }
            tvTranscript.setText(full);
        });
    }

    @Override
    public void onToolRunning(String displayLabel) {
        mainHandler.post(() -> {
            if (inPlayerMode) return;
            tvStatus.setText(displayLabel);
            auroraWaveView.setMode(BottomAuroraWaveView.Mode.CONNECTING);
        });
    }

    @Override
    public void onPlayOnTv(String trackName, String audioUrl) {
        mainHandler.post(() -> startTvStoryPlayback(trackName, audioUrl));
    }

    @Override
    public void onRequestCloseAfterAction(String toastMsg) {
        mainHandler.postDelayed(() -> {
            if (toastMsg != null && !toastMsg.isEmpty()) {
                Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show();
            }
            endAndExit();
        }, 600);
    }

    @Override
    public void onRequestPowerOff() {
        mainHandler.post(() -> {
            poweringOff = true;
            Toast.makeText(this, "正在关闭电视…", Toast.LENGTH_SHORT).show();
            // Release mic and pause wake-word listener FIRST so TCL hardware DSP regains standby far-field wake
            cleanupSession();
            if (WakeWordService.isWakeEnabled(this)) {
                WakeWordService.sendAction(this, WakeWordService.ACTION_PAUSE);
            }
            mainHandler.postDelayed(() -> {
                TvPowerAccessibilityService.performPowerOff();
                finish();
            }, 400);
        });
    }

    @Override
    public void onError(String message) {
        mainHandler.post(() -> showError(message));
    }

    @Override
    public void onClosed(String reason) {
        mainHandler.post(() -> showError(reason));
    }

    // --- AudioDuplexManager.Callback ---

    @Override
    public void onMicPcm(byte[] pcm, int len, float level) {
        if (inPlayerMode) return;
        liveClient.sendPcmAudio(pcm, len);
        if (!aiSpeaking) {
            auroraWaveView.setAudioLevel(level);
        }
    }

    @Override
    public void onPlaybackLevel(float level) {
        if (!inPlayerMode && level > 0.01f) {
            auroraWaveView.setAudioLevel(level);
        }
    }
}
