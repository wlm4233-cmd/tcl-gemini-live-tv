package local.tcl.geminilive;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.util.Log;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public class AudioDuplexManager {
    private static final String TAG = "TvAudioDuplex";
    private static final int INPUT_RATE = 16000;
    private static final int OUTPUT_RATE = 24000;
    private static final int CHUNK_BYTES = 3200; // 100ms of 16kHz 16-bit mono

    public interface Callback {
        void onMicPcm(byte[] pcm, int len, float level);
        void onPlaybackLevel(float level);
    }

    private final Context context;
    private final Callback callback;
    private final AudioManager audioManager;

    private AudioRecord audioRecord;
    private AcousticEchoCanceler aec;
    private NoiseSuppressor ns;
    private AudioTrack audioTrack;

    private final LinkedBlockingQueue<byte[]> playbackQueue = new LinkedBlockingQueue<>(400);
    private volatile boolean running = false;
    private volatile boolean muted = false;
    private volatile boolean isAiSpeaking = false;
    private volatile long lastPlaybackEndMs = 0L;
    private static final long ECHO_TAIL_GUARD_MS = 450L;
    private final byte[] silenceBuf = new byte[CHUNK_BYTES];

    private Thread recordThread;
    private Thread playThread;

    private int savedAudioMode = AudioManager.MODE_NORMAL;
    private boolean savedSpeakerOn = false;

    public AudioDuplexManager(Context context, Callback callback) {
        this.context = context.getApplicationContext();
        this.callback = callback;
        this.audioManager = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
    }

    public boolean start() {
        if (running) return true;
        try {
            if (audioManager != null) {
                savedAudioMode = audioManager.getMode();
                savedSpeakerOn = audioManager.isSpeakerphoneOn();
                audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                audioManager.setSpeakerphoneOn(true);
            }

            int minRecBuf = AudioRecord.getMinBufferSize(
                    INPUT_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int recBufSize = Math.max(minRecBuf * 2, CHUNK_BYTES * 4);

            audioRecord = createAudioRecord(recBufSize);
            if (audioRecord == null || audioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord init failed on all sources");
                stop();
                return false;
            }

            int sessionId = audioRecord.getAudioSessionId();
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId);
                if (aec != null) {
                    aec.setEnabled(true);
                    Log.i(TAG, "Hardware AEC enabled");
                }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId);
                if (ns != null) {
                    ns.setEnabled(true);
                    Log.i(TAG, "Hardware NS enabled");
                }
            }

            int minPlayBuf = AudioTrack.getMinBufferSize(
                    OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int playBufSize = Math.max(minPlayBuf * 4, 38400);

            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            AudioFormat playFormat = new AudioFormat.Builder()
                    .setSampleRate(OUTPUT_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();

            audioTrack = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(playFormat)
                    .setBufferSizeInBytes(playBufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();

            running = true;
            playbackQueue.clear();
            audioRecord.startRecording();
            audioTrack.play();

            recordThread = new Thread(this::recordLoop, "TvGeminiMicThread");
            playThread = new Thread(this::playLoop, "TvGeminiPlayThread");
            recordThread.start();
            playThread.start();
            Log.i(TAG, "AudioDuplexManager started, source=" + audioRecord.getAudioSource());
            return true;
        } catch (SecurityException se) {
            Log.e(TAG, "Missing RECORD_AUDIO permission", se);
            stop();
            return false;
        } catch (Exception e) {
            Log.e(TAG, "AudioDuplexManager start error", e);
            stop();
            return false;
        }
    }

    private AudioRecord createAudioRecord(int recBufSize) {
        int[] sources = new int[]{
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC
        };
        for (int src : sources) {
            try {
                AudioRecord rec = new AudioRecord(
                        src,
                        INPUT_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        recBufSize
                );
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "Initialized AudioRecord with source=" + src);
                    return rec;
                }
                rec.release();
            } catch (Exception e) {
                Log.w(TAG, "AudioRecord source " + src + " failed: " + e.getMessage());
            }
        }
        return null;
    }

    private void recordLoop() {
        byte[] buf = new byte[CHUNK_BYTES];
        long lastLogMs = 0L;
        float peakSinceLog = 0f;
        while (running && audioRecord != null) {
            int read = audioRecord.read(buf, 0, buf.length);
            if (read > 0) {
                if (!muted) {
                    long now = System.currentTimeMillis();
                    boolean echoGuarded = isAiSpeaking || !playbackQueue.isEmpty()
                            || (now - lastPlaybackEndMs < ECHO_TAIL_GUARD_MS);
                    if (echoGuarded) {
                        // Send silence during AI playback + 450ms tail to prevent TV speaker echo from triggering Gemini barge-in
                        callback.onMicPcm(silenceBuf, read, 0f);
                    } else {
                        applyFarFieldGain(buf, read, 2.5f);
                        float level = computeLevel(buf, read);
                        if (level > peakSinceLog) peakSinceLog = level;
                        if (now - lastLogMs >= 3000L) {
                            Log.d(TAG, String.format("Mic RMS peak (3s): %.3f", peakSinceLog));
                            peakSinceLog = 0f;
                            lastLogMs = now;
                        }
                        callback.onMicPcm(buf, read, level);
                    }
                }
            } else if (read < 0) {
                break;
            }
        }
    }

    private void playLoop() {
        while (running) {
            try {
                byte[] chunk = playbackQueue.poll(180, TimeUnit.MILLISECONDS);
                if (chunk == null) {
                    if (isAiSpeaking) {
                        isAiSpeaking = false;
                        lastPlaybackEndMs = System.currentTimeMillis();
                        callback.onPlaybackLevel(0f);
                    }
                    continue;
                }
                isAiSpeaking = true;
                AudioTrack track = audioTrack;
                if (track != null && running) {
                    callback.onPlaybackLevel(computeLevel(chunk, chunk.length));
                    track.write(chunk, 0, chunk.length);
                    lastPlaybackEndMs = System.currentTimeMillis();
                }
            } catch (InterruptedException ignored) {
                break;
            } catch (Exception e) {
                Log.w(TAG, "playLoop write error: " + e.getMessage());
            }
        }
    }

    public boolean isAiCurrentlyPlaying() {
        return isAiSpeaking || !playbackQueue.isEmpty()
                || (System.currentTimeMillis() - lastPlaybackEndMs < ECHO_TAIL_GUARD_MS);
    }

    public void enqueuePlayback(byte[] pcm24k) {
        if (!running || pcm24k == null || pcm24k.length == 0) return;
        playbackQueue.offer(pcm24k);
    }

    public void clearPlayback() {
        playbackQueue.clear();
        isAiSpeaking = false;
        lastPlaybackEndMs = 0L;
        AudioTrack track = audioTrack;
        if (track != null) {
            try {
                track.pause();
                track.flush();
                track.play();
            } catch (Exception ignored) {}
        }
    }

    public void setMuted(boolean muted) {
        this.muted = muted;
    }

    public boolean isMuted() {
        return muted;
    }

    private void applyFarFieldGain(byte[] pcm, int len, float gain) {
        for (int i = 0; i + 1 < len; i += 2) {
            short s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int boosted = Math.round(s * gain);
            if (boosted > 32767) boosted = 32767;
            else if (boosted < -32768) boosted = -32768;
            pcm[i] = (byte) (boosted & 0xFF);
            pcm[i + 1] = (byte) ((boosted >> 8) & 0xFF);
        }
    }

    private float computeLevel(byte[] pcm, int len) {
        long sumSq = 0;
        int samples = len / 2;
        if (samples <= 0) return 0f;
        for (int i = 0; i + 1 < len; i += 2) {
            short s = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            sumSq += (long) s * s;
        }
        double rms = Math.sqrt((double) sumSq / samples);
        return (float) Math.min(1.0, rms / 6000.0);
    }

    public void stop() {
        running = false;
        playbackQueue.clear();
        if (recordThread != null) {
            recordThread.interrupt();
            recordThread = null;
        }
        if (playThread != null) {
            playThread.interrupt();
            playThread = null;
        }
        if (aec != null) {
            try { aec.release(); } catch (Exception ignored) {}
            aec = null;
        }
        if (ns != null) {
            try { ns.release(); } catch (Exception ignored) {}
            ns = null;
        }
        if (audioRecord != null) {
            try { audioRecord.stop(); } catch (Exception ignored) {}
            try { audioRecord.release(); } catch (Exception ignored) {}
            audioRecord = null;
        }
        if (audioTrack != null) {
            try {
                audioTrack.pause();
                audioTrack.flush();
                audioTrack.stop();
            } catch (Exception ignored) {}
            try { audioTrack.release(); } catch (Exception ignored) {}
            audioTrack = null;
        }
        if (audioManager != null) {
            try {
                audioManager.setSpeakerphoneOn(savedSpeakerOn);
                audioManager.setMode(AudioManager.MODE_NORMAL);
            } catch (Exception ignored) {}
        }
    }
}
