package local.tcl.geminilive;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

public class LiveAuroraRingView extends View {

    public enum Mode {
        CONNECTING,
        LISTENING,
        SPEAKING,
        MUTED,
        ERROR
    }

    private Mode mode = Mode.CONNECTING;
    private volatile float audioLevel = 0f;

    private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint innerGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix sweepMatrix = new Matrix();

    private SweepGradient blueSweep;
    private SweepGradient rainbowSweep;
    private SweepGradient mutedSweep;
    private SweepGradient errorSweep;

    private float cx, cy, outerRadius;
    private long startTimeMs = SystemClock.uptimeMillis();
    private boolean animating = false;

    private static final int[] BLUE_COLORS = new int[]{
            0xFF00D4FF, 0xFF1A7BFF, 0xFF0055FF, 0xFF00F0FF, 0xFF00D4FF
    };
    private static final int[] RAINBOW_COLORS = new int[]{
            0xFF00F0FF, 0xFF4D7CFF, 0xFFB84DFF, 0xFFFF4D94,
            0xFFFF9A3C, 0xFF3DFF9E, 0xFF00F0FF
    };
    private static final int[] MUTED_COLORS = new int[]{
            0xFF3A4B66, 0xFF243248, 0xFF4A5D7A, 0xFF3A4B66
    };
    private static final int[] ERROR_COLORS = new int[]{
            0xFFFF4D5A, 0xFFFF7A59, 0xFFD92638, 0xFFFF4D5A
    };

    private final Runnable frameTicker = new Runnable() {
        @Override
        public void run() {
            if (!animating) return;
            invalidate();
            postOnAnimation(this);
        }
    };

    public LiveAuroraRingView(Context context) {
        super(context);
        init();
    }

    public LiveAuroraRingView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public LiveAuroraRingView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        rimPaint.setStyle(Paint.Style.STROKE);
        innerGlowPaint.setStyle(Paint.Style.FILL);
    }

    public void setMode(Mode newMode) {
        if (this.mode != newMode) {
            this.mode = newMode;
            invalidate();
        }
    }

    public void setAudioLevel(float level) {
        float clamped = Math.max(0f, Math.min(1f, level));
        this.audioLevel = this.audioLevel * 0.72f + clamped * 0.28f;
    }

    public void startAnimation() {
        if (animating) return;
        animating = true;
        startTimeMs = SystemClock.uptimeMillis();
        postOnAnimation(frameTicker);
    }

    public void stopAnimation() {
        animating = false;
        removeCallbacks(frameTicker);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        cx = w * 0.5f;
        cy = h * 0.5f;
        outerRadius = Math.min(w, h) * 0.5f;

        blueSweep = new SweepGradient(cx, cy, BLUE_COLORS, null);
        rainbowSweep = new SweepGradient(cx, cy, RAINBOW_COLORS, null);
        mutedSweep = new SweepGradient(cx, cy, MUTED_COLORS, null);
        errorSweep = new SweepGradient(cx, cy, ERROR_COLORS, null);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (outerRadius <= 0) return;

        float t = (SystemClock.uptimeMillis() - startTimeMs) / 1000f;
        float speed;
        SweepGradient sweep;
        int glowColor;

        switch (mode) {
            case CONNECTING:
                speed = 160f;
                sweep = blueSweep;
                glowColor = 0x5500C8FF;
                break;
            case SPEAKING:
                speed = 95f;
                sweep = rainbowSweep;
                glowColor = 0x669B5CFF;
                break;
            case MUTED:
                speed = 18f;
                sweep = mutedSweep;
                glowColor = 0x2A3A4B66;
                break;
            case ERROR:
                speed = 35f;
                sweep = errorSweep;
                glowColor = 0x55FF4D5A;
                break;
            case LISTENING:
            default:
                speed = 45f;
                sweep = blueSweep;
                glowColor = 0x4800B4FF;
                break;
        }

        float pulse = (float) (0.5 + 0.5 * Math.sin(t * 2.8));
        float levelBoost = (mode == Mode.LISTENING || mode == Mode.SPEAKING) ? audioLevel * 14f : 0f;
        float ringStroke = outerRadius * 0.085f + pulse * 3.5f + levelBoost;

        float innerStop = Math.max(0.50f, 0.70f - audioLevel * 0.10f);
        RadialGradient rg = new RadialGradient(
                cx, cy, outerRadius,
                new int[]{0x00000000, 0x00000000, glowColor},
                new float[]{0f, innerStop, 1f},
                Shader.TileMode.CLAMP
        );
        innerGlowPaint.setShader(rg);
        canvas.drawCircle(cx, cy, outerRadius, innerGlowPaint);

        sweepMatrix.setRotate((t * speed) % 360f, cx, cy);
        sweep.setLocalMatrix(sweepMatrix);
        rimPaint.setShader(sweep);
        rimPaint.setStrokeWidth(ringStroke);
        canvas.drawCircle(cx, cy, outerRadius - ringStroke * 0.45f, rimPaint);
    }
}
