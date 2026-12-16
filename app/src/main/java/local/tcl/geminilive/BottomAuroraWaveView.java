package local.tcl.geminilive;

import android.content.Context;
import android.graphics.BlurMaskFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

public class BottomAuroraWaveView extends View {

    public enum Mode {
        CONNECTING,
        LISTENING,
        SPEAKING,
        MUTED,
        ERROR
    }

    private Mode mode = Mode.CONNECTING;
    private volatile float audioLevel = 0f;

    private final Paint mistPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wavePaint1 = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wavePaint2 = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wavePaint3 = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path wavePath = new Path();
    private final Matrix mistMatrix = new Matrix();
    private final Matrix waveMatrix = new Matrix();

    private RadialGradient centerMist;
    private RadialGradient centerAura;
    private LinearGradient listeningGrad;
    private LinearGradient speakingGrad;
    private LinearGradient mutedGrad;
    private LinearGradient errorGrad;

    private int widthPx = 0;
    private int heightPx = 0;
    private long startTimeMs = SystemClock.uptimeMillis();
    private boolean animating = false;

    private final Runnable frameTicker = new Runnable() {
        @Override
        public void run() {
            if (!animating) return;
            invalidate();
            postOnAnimation(this);
        }
    };

    public BottomAuroraWaveView(Context context) {
        super(context);
        init();
    }

    public BottomAuroraWaveView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public BottomAuroraWaveView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        setLayerType(LAYER_TYPE_SOFTWARE, null);

        mistPaint.setStyle(Paint.Style.FILL);
        glowPaint.setStyle(Paint.Style.FILL);

        wavePaint1.setStyle(Paint.Style.STROKE);
        wavePaint1.setStrokeCap(Paint.Cap.ROUND);
        wavePaint1.setMaskFilter(new BlurMaskFilter(10f, BlurMaskFilter.Blur.NORMAL));

        wavePaint2.setStyle(Paint.Style.STROKE);
        wavePaint2.setStrokeCap(Paint.Cap.ROUND);
        wavePaint2.setMaskFilter(new BlurMaskFilter(5f, BlurMaskFilter.Blur.NORMAL));

        wavePaint3.setStyle(Paint.Style.STROKE);
        wavePaint3.setStrokeCap(Paint.Cap.ROUND);
    }

    public void setMode(Mode newMode) {
        if (this.mode != newMode) {
            this.mode = newMode;
            invalidate();
        }
    }

    public void setAudioLevel(float level) {
        float clamped = Math.max(0f, Math.min(1f, level));
        this.audioLevel = this.audioLevel * 0.68f + clamped * 0.32f;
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
        widthPx = w;
        heightPx = h;
        if (w <= 0 || h <= 0) return;

        // Deepest midnight mist at bottom-center, feathering smoothly to 0% alpha at edges & top
        centerMist = new RadialGradient(
                0f, 0f, 1f,
                new int[]{0xEE050A1C, 0xCC070F26, 0x6608122B, 0x00050A1C},
                new float[]{0f, 0.42f, 0.74f, 1f},
                Shader.TileMode.CLAMP
        );
        mistMatrix.reset();
        mistMatrix.setScale(w * 0.56f, h * 1.15f);
        mistMatrix.postTranslate(w * 0.5f, h * 1.05f);
        centerMist.setLocalMatrix(mistMatrix);
        mistPaint.setShader(centerMist);

        // Soft glowing aurora ambient core at bottom-center
        centerAura = new RadialGradient(
                0f, 0f, 1f,
                new int[]{0x553A7CFF, 0x339B4DFF, 0x0000D4FF},
                new float[]{0f, 0.48f, 1f},
                Shader.TileMode.CLAMP
        );
        Matrix auraMatrix = new Matrix();
        auraMatrix.setScale(w * 0.38f, h * 0.95f);
        auraMatrix.postTranslate(w * 0.5f, h * 0.98f);
        centerAura.setLocalMatrix(auraMatrix);
        glowPaint.setShader(centerAura);

        // Horizontal aurora wave gradients: fully transparent at left/right edges, vivid in the center
        listeningGrad = new LinearGradient(
                0, 0, w, 0,
                new int[]{0x0000D4FF, 0xAA00E5FF, 0xEE4D88FF, 0xEE9D5CFF, 0xAA00E5FF, 0x0000D4FF},
                new float[]{0.05f, 0.25f, 0.44f, 0.58f, 0.76f, 0.95f},
                Shader.TileMode.CLAMP
        );
        speakingGrad = new LinearGradient(
                0, 0, w, 0,
                new int[]{0x0000F0FF, 0xBB00F0FF, 0xFF5A7CFF, 0xFFC44DFF, 0xFFFF4DA6, 0xBB3DFFBE, 0x0000F0FF},
                new float[]{0.04f, 0.22f, 0.38f, 0.52f, 0.66f, 0.80f, 0.96f},
                Shader.TileMode.CLAMP
        );
        mutedGrad = new LinearGradient(
                0, 0, w, 0,
                new int[]{0x003A4B66, 0x885A6F94, 0xAA7B92B8, 0x885A6F94, 0x003A4B66},
                new float[]{0.10f, 0.32f, 0.50f, 0.68f, 0.90f},
                Shader.TileMode.CLAMP
        );
        errorGrad = new LinearGradient(
                0, 0, w, 0,
                new int[]{0x00FF4D5A, 0xCCFF5A67, 0xFFFF8866, 0xCCFF5A67, 0x00FF4D5A},
                new float[]{0.10f, 0.32f, 0.50f, 0.68f, 0.90f},
                Shader.TileMode.CLAMP
        );
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (widthPx <= 0 || heightPx <= 0) return;

        float t = (SystemClock.uptimeMillis() - startTimeMs) / 1000f;

        // 1. Borderless feathered midnight mist (deepest in center, transparent at edges & top)
        canvas.drawRect(0, 0, widthPx, heightPx, mistPaint);

        // 2. Subtle breathing aurora ambient core in bottom center
        float breathe = 0.65f + 0.35f * (float) Math.sin(t * 2.2f);
        float energy = (mode == Mode.SPEAKING || mode == Mode.LISTENING)
                ? Math.min(1f, 0.25f + audioLevel * 0.95f)
                : 0.2f;
        glowPaint.setAlpha((int) (255 * Math.min(1f, breathe * (0.45f + energy * 0.55f))));
        canvas.drawRect(0, 0, widthPx, heightPx, glowPaint);

        // 3. Ethereal multi-layered aurora soundwave ribbons dancing across the bottom
        LinearGradient grad;
        float speed;
        float baseAmp;
        switch (mode) {
            case SPEAKING:
                grad = speakingGrad;
                speed = 4.8f;
                baseAmp = heightPx * (0.14f + audioLevel * 0.26f);
                break;
            case CONNECTING:
                grad = listeningGrad;
                speed = 3.4f;
                baseAmp = heightPx * 0.12f;
                break;
            case MUTED:
                grad = mutedGrad;
                speed = 1.0f;
                baseAmp = heightPx * 0.04f;
                break;
            case ERROR:
                grad = errorGrad;
                speed = 2.0f;
                baseAmp = heightPx * 0.08f;
                break;
            case LISTENING:
            default:
                grad = listeningGrad;
                speed = 2.8f;
                baseAmp = heightPx * (0.09f + audioLevel * 0.24f);
                break;
        }

        float shift = (float) Math.sin(t * 0.9f) * widthPx * 0.06f;
        waveMatrix.setTranslate(shift, 0);
        grad.setLocalMatrix(waveMatrix);

        float baselineY = heightPx * 0.62f;

        wavePaint1.setShader(grad);
        wavePaint1.setStrokeWidth(14f);
        wavePaint1.setAlpha(155);
        drawWave(canvas, baselineY, baseAmp * 1.15f, 2.2f, t * speed, wavePaint1);

        wavePaint2.setShader(grad);
        wavePaint2.setStrokeWidth(6f);
        wavePaint2.setAlpha(215);
        drawWave(canvas, baselineY + 2f, baseAmp * 0.85f, 3.1f, -t * speed * 1.25f + 1.3f, wavePaint2);

        wavePaint3.setShader(grad);
        wavePaint3.setStrokeWidth(2.4f);
        wavePaint3.setAlpha(245);
        drawWave(canvas, baselineY - 1f, baseAmp * 0.58f, 4.3f, t * speed * 1.55f + 2.7f, wavePaint3);
    }

    private void drawWave(Canvas canvas, float baseY, float amp, float freq, float phase, Paint paint) {
        wavePath.reset();
        int steps = 72;
        for (int i = 0; i <= steps; i++) {
            float u = (float) i / steps; // 0..1
            float x = u * widthPx;
            // Smooth Hann window envelope: 0 at both edges, 1 at center
            float env = (float) Math.pow(Math.sin(Math.PI * u), 1.8);
            float yOff = (float) (Math.sin(u * Math.PI * 2.0 * freq + phase) * 0.68
                    + Math.sin(u * Math.PI * 2.0 * (freq * 1.73f) - phase * 1.3f) * 0.32);
            float y = baseY + yOff * amp * env;
            if (i == 0) {
                wavePath.moveTo(x, y);
            } else {
                wavePath.lineTo(x, y);
            }
        }
        canvas.drawPath(wavePath, paint);
    }
}
