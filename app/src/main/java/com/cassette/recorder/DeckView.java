package com.cassette.recorder;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/**
 * Рисует левую половину кассеты, торчащую из деки, стрелочный VU-индикатор,
 * счётчик времени и лампу. Всё — на Canvas, без картинок.
 *
 * Левую катушку можно крутить пальцем (или вращая телефон — см. {@link #feedGyro}),
 * как карандашом: против часовой — лента вперёд, по часовой — назад.
 * После броска катушка докручивается по инерции.
 */
public class DeckView extends View {

    public static final int MODE_IDLE = 0;
    public static final int MODE_REC = 1;
    public static final int MODE_PAUSE = 2;
    public static final int MODE_PLAY = 3;
    public static final int MODE_CUE = 4;

    /** Слушатель перемотки. Угол — в радианах ленты «вперёд», скорость — рад/с. */
    public interface ScrubListener {
        void onScrubStart();

        void onScrub(float forwardRad, float omega);

        void onScrubEnd();
    }

    private static final float GYRO_DEAD = 1.6f;   // рад/с: обычные движения руки не перематывают
    private static final float GYRO_GAIN = 2.5f;   // поворот телефона → оборот катушки
    private static final float FRICTION_S = 0.45f; // постоянная времени затухания инерции

    private static final long SIDE_MS = 30L * 60 * 1000; // сторона C-60
    private static final float CASSETTE = 1.2f;          // ширина кассеты / ширина вида
    private static final float VISIBLE = 0.51f;          // видимая доля кассеты (до середины окна)
    private static final float ASPECT = CASSETTE / 1.58f + 0.03f;
    private static final float[] VU_MARKS = {-20, -10, -7, -5, -3, -2, -1, 0, 1, 2, 3};

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final RectF oval = new RectF();
    private final Path path = new Path();

    private Typeface hand, mono, bold;

    private int mode = MODE_IDLE;
    private long elapsedMs;
    private float targetNeedle, needle;
    private float angleL, angleR;
    private long lastFrame;
    private String label = "";
    private String lcdSub = "";
    private float progress = -1f; // доля ленты, перемотанной вправо; −1 — считать по времени
    private int cueDir;

    // перемотка
    private ScrubListener scrubListener;
    private boolean scrubEnabled, scrubbing, touching;
    private float reelX, reelY, reelR, panelX;
    private float rL = 1f, rR = 1f;
    private float lastTouchAngle, omega, hapticAcc;
    private long lastTouchTime;
    private float gyroZ;
    private long gyroTime;

    public DeckView(Context c) {
        super(c);
        init();
    }

    public DeckView(Context c, AttributeSet a) {
        super(c, a);
        init();
    }

    private void init() {
        hand = Typeface.create("casual", Typeface.NORMAL);
        mono = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD);
        bold = Typeface.create("sans-serif-condensed", Typeface.BOLD);
    }

    /**
     * @param progress доля ленты на правой катушке (0..1) или −1, чтобы считать по стороне C-60.
     */
    public void setState(int mode, long elapsedMs, float amplitude, float progress) {
        boolean live = mode == MODE_REC || mode == MODE_PLAY || mode == MODE_CUE;
        float target = live ? amplitudeToNeedle(amplitude) : 0f;
        boolean changed = mode != this.mode || elapsedMs / 1000 != this.elapsedMs / 1000
                || target != targetNeedle || progress != this.progress;
        this.mode = mode;
        this.elapsedMs = elapsedMs;
        this.progress = progress;
        targetNeedle = target;
        if (changed || mode != MODE_IDLE) postInvalidateOnAnimation();
    }

    public void setCueDirection(int dir) {
        cueDir = dir;
    }

    /** Мелкая строка под счётчиком: длина записи, формат. */
    public void setLcdSub(String s) {
        if (s == null) s = "";
        if (!s.equals(lcdSub)) {
            lcdSub = s;
            invalidate();
        }
    }

    public void setScrubListener(ScrubListener l) {
        scrubListener = l;
    }

    public void setScrubEnabled(boolean on) {
        if (on == scrubEnabled) return;
        scrubEnabled = on;
        if (!on) {
            touching = false;
            endScrub();
        }
    }

    public boolean isScrubbing() {
        return scrubbing;
    }

    /** Лента упёрлась в конец — гасим инерцию. */
    public void haltReel() {
        omega = 0f;
    }

    /**
     * Угловая скорость телефона вокруг оси, перпендикулярной экрану (рад/с, против часовой > 0).
     * Катушка держится «карандашом» на месте, а кассета-телефон вращается вокруг неё:
     * повернули телефон по часовой — лента пошла вперёд.
     */
    public void feedGyro(float z) {
        gyroZ = z;
        gyroTime = SystemClock.uptimeMillis();
        if (scrubEnabled && !touching && Math.abs(z) > GYRO_DEAD) {
            if (!scrubbing) beginScrub();
            postInvalidateOnAnimation();
        }
    }

    private void beginScrub() {
        if (scrubbing) return;
        scrubbing = true;
        hapticAcc = 0f;
        if (scrubListener != null) scrubListener.onScrubStart();
    }

    private void endScrub() {
        omega = 0f;
        if (!scrubbing) return;
        scrubbing = false;
        if (scrubListener != null) scrubListener.onScrubEnd();
    }

    /** Повернуть левую катушку; положительный угол — лента вперёд (против часовой). */
    private void turnReel(float fwd) {
        if (fwd == 0f) return;
        angleL = (angleL - (float) Math.toDegrees(fwd)) % 360f;
        angleR = (angleR - (float) Math.toDegrees(fwd * rL / Math.max(1f, rR))) % 360f;
        if (touching) { // щелчок на каждую спицу ступицы
            hapticAcc += Math.abs(fwd);
            if (hapticAcc > Math.PI / 3) {
                hapticAcc = 0f;
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
        }
        if (scrubListener != null) scrubListener.onScrub(fwd, omega);
    }

    private float touchAngle(MotionEvent e) {
        return (float) Math.atan2(e.getY() - reelY, e.getX() - reelX);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                if (!scrubEnabled || reelR <= 0) return false;
                float dx = e.getX() - reelX, dy = e.getY() - reelY;
                float d = (float) Math.hypot(dx, dy);
                if (e.getX() > panelX || d > reelR * 1.55f || d < reelR * 0.12f) return false;
                touching = true;
                omega = 0f;
                lastTouchAngle = touchAngle(e);
                lastTouchTime = e.getEventTime();
                getParent().requestDisallowInterceptTouchEvent(true);
                beginScrub();
                postInvalidateOnAnimation();
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (!touching) return false;
                float a = touchAngle(e);
                float d = a - lastTouchAngle;
                if (d > Math.PI) d -= (float) (2 * Math.PI);
                if (d < -Math.PI) d += (float) (2 * Math.PI);
                float dt = (e.getEventTime() - lastTouchTime) / 1000f;
                float fwd = -d; // на экране y вниз: d > 0 — по часовой, это назад
                if (dt > 0) omega = omega * 0.5f + (fwd / dt) * 0.5f;
                lastTouchAngle = a;
                lastTouchTime = e.getEventTime();
                turnReel(fwd);
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (!touching) return false;
                touching = false;
                if (e.getEventTime() - lastTouchTime > 80) omega = 0f; // палец остановился — без броска
                if (Math.abs(omega) < 0.5f && !gyroActive()) endScrub();
                postInvalidateOnAnimation();
                return true;
            }
        }
        return false;
    }

    private boolean gyroActive() {
        return SystemClock.uptimeMillis() - gyroTime < 120 && Math.abs(gyroZ) > GYRO_DEAD;
    }

    /** Инерция и гироскоп — шаг физики на каждый кадр. */
    private void stepReel(float dt) {
        if (!scrubbing || touching || dt <= 0) return;
        if (gyroActive()) {
            float z = gyroZ - Math.signum(gyroZ) * GYRO_DEAD;
            omega = -z * GYRO_GAIN;
        } else {
            omega *= (float) Math.exp(-dt / FRICTION_S);
        }
        if (Math.abs(omega) < 0.4f && !gyroActive()) {
            endScrub();
            return;
        }
        turnReel(omega * dt);
    }

    public void setLabel(String label) {
        if (label == null) label = "";
        if (!label.equals(this.label)) {
            this.label = label;
            invalidate();
        }
    }

    // --- шкала VU: линейная по амплитуде, -20 dB слева, +3 dB справа
    private static float dbToFrac(float db) {
        double lin = Math.pow(10, db / 20.0);
        return (float) ((lin - 0.1) / (Math.pow(10, 3 / 20.0) - 0.1));
    }

    private static float amplitudeToNeedle(float a) {
        if (a <= 0.0001f) return 0f;
        float db = (float) (20 * Math.log10(a)) + 10f; // +10 dB: обычная речь ≈ 0 VU
        db = Math.max(-20f, Math.min(3f, db));
        return Math.max(0f, Math.min(1f, dbToFrac(db)));
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        int h = resolveSize((int) (w * ASPECT), heightSpec);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas c) {
        float W = getWidth();
        if (W <= 0) return;

        long now = SystemClock.uptimeMillis();
        float dt = lastFrame == 0 ? 0f : Math.min(0.1f, (now - lastFrame) / 1000f);
        lastFrame = now;
        stepReel(dt);

        float prog = progress >= 0 ? Math.min(1f, progress) : (elapsedMs % SIDE_MS) / (float) SIDE_MS;
        float cw = W * CASSETTE;
        float ch = cw / 1.58f;
        float cx = W * 0.012f;
        float cy = W * 0.006f;
        panelX = cx + cw * VISIBLE;

        // Кассета торчит из деки: правая половина спрятана под панелью.
        c.save();
        c.clipRect(0, 0, panelX + W * 0.02f, getHeight());
        drawCassette(c, cx, cy, cw, ch, prog, dt);
        c.restore();

        float k = targetNeedle > needle ? 18f : 4.5f; // быстрый подъём, плавный спад
        needle += (targetNeedle - needle) * Math.min(1f, dt * k);
        drawPanel(c, panelX, cy - W * 0.004f, W - panelX, ch + W * 0.008f, now);

        boolean animate = mode != MODE_IDLE || scrubbing || Math.abs(needle - targetNeedle) > 0.002f;
        if (animate) postInvalidateOnAnimation();
        else lastFrame = 0;
    }

    // ------------------------------------------------------------------ кассета

    private void drawCassette(Canvas c, float cx, float cy, float cw, float ch, float prog, float dt) {
        float rr = cw * 0.035f;

        // тень
        p.setStyle(Paint.Style.FILL);
        p.setShader(null);
        p.setColor(0x70000000);
        r.set(cx + cw * 0.006f, cy + cw * 0.014f, cx + cw - cw * 0.006f, cy + ch + cw * 0.014f);
        c.drawRoundRect(r, rr, rr, p);

        // корпус
        r.set(cx, cy, cx + cw, cy + ch);
        p.setShader(new LinearGradient(0, cy, 0, cy + ch, 0xFF3D3D41, 0xFF1D1D20, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, rr, rr, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(cw * 0.004f);
        p.setColor(0xFF56565B);
        c.drawRoundRect(r, rr, rr, p);
        p.setStyle(Paint.Style.FILL);

        // наклейка
        float lx0 = cx + cw * 0.07f, lx1 = cx + cw * 0.93f;
        float ly0 = cy + ch * 0.08f, ly1 = cy + ch * 0.69f;
        r.set(lx0, ly0, lx1, ly1);
        p.setColor(0xFFECE3CF);
        c.drawRoundRect(r, cw * 0.015f, cw * 0.015f, p);

        // цветные полосы
        p.setColor(0xFFE8742A);
        c.drawRect(lx0, cy + ch * 0.30f, lx1, cy + ch * 0.42f, p);
        p.setColor(0xFFC8372D);
        c.drawRect(lx0, cy + ch * 0.42f, lx1, cy + ch * 0.47f, p);

        // сторона «A»
        float bs = cw * 0.055f;
        float bx = lx0 + cw * 0.018f, by = ly0 + ch * 0.035f;
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(cw * 0.004f);
        p.setColor(0xFF3A2F25);
        r.set(bx, by, bx + bs, by + bs);
        c.drawRoundRect(r, bs * 0.15f, bs * 0.15f, p);
        p.setStyle(Paint.Style.FILL);
        tp.setShadowLayer(0, 0, 0, 0);
        tp.setTypeface(bold);
        tp.setTextAlign(Paint.Align.CENTER);
        tp.setColor(0xFF3A2F25);
        tp.setTextSize(bs * 0.8f);
        c.drawText("A", bx + bs / 2f, by + bs / 2f - (tp.descent() + tp.ascent()) / 2f, tp);

        // подпись от руки
        float tx = bx + bs + cw * 0.03f;
        float visR = Math.min(lx1, cx + cw * VISIBLE) - cw * 0.03f;
        float avail = visR - tx;
        tp.setTypeface(hand);
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setColor(0xFF23335A);
        tp.setTextSize(cw * 0.052f);
        float tw = tp.measureText(label);
        if (tw > avail && tw > 0) tp.setTextSize(Math.max(cw * 0.03f, tp.getTextSize() * avail / tw));
        String shown = label;
        int fit = tp.breakText(label, true, avail, null);
        if (fit < label.length()) shown = label.substring(0, Math.max(0, fit - 1)) + "…";
        c.drawText(shown, tx, ly0 + ch * 0.15f, tp);
        p.setColor(0xFFB9AD94);
        c.drawRect(tx, ly0 + ch * 0.175f, visR, ly0 + ch * 0.175f + cw * 0.0025f, p);

        // окно
        float wx0 = cx + cw * 0.2f, wx1 = cx + cw * 0.8f;
        float wy0 = cy + ch * 0.27f, wy1 = cy + ch * 0.635f;

        // надписи на полосах
        tp.setTypeface(bold);
        tp.setTextAlign(Paint.Align.CENTER);
        tp.setColor(0xFFFFF6E6);
        tp.setTextSize(cw * 0.05f);
        float bandMid = cy + ch * 0.36f;
        c.drawText("C-60", (wx1 + lx1) / 2f, bandMid - (tp.descent() + tp.ascent()) / 2f, tp);
        tp.setTextSize(cw * 0.03f);
        c.drawText("TYPE I", (lx0 + wx0) / 2f, bandMid - (tp.descent() + tp.ascent()) / 2f, tp);
        tp.setColor(0xFF6B5E4B);
        tp.setTextSize(cw * 0.024f);
        c.drawText("NORMAL", (lx0 + wx0) / 2f, cy + ch * 0.56f, tp);
        c.drawText("120 μs", (lx0 + wx0) / 2f, cy + ch * 0.61f, tp);
        c.drawText("SIDE A", (wx1 + lx1) / 2f, cy + ch * 0.56f, tp);
        c.drawText("30 MIN", (wx1 + lx1) / 2f, cy + ch * 0.61f, tp);

        // катушки: площадь ленты сохраняется, r² слева + r² справа = const
        float rHub = cw * 0.06f, rMax = cw * 0.135f;
        float span = rMax * rMax - rHub * rHub;
        rL = (float) Math.sqrt(rHub * rHub + (1f - prog) * span);
        rR = (float) Math.sqrt(rHub * rHub + prog * span);
        if (mode == MODE_REC || mode == MODE_PLAY) {
            float k = 2.6f * rHub; // постоянная линейная скорость ленты
            angleL = (angleL - (float) Math.toDegrees(k / rL * dt)) % 360f;
            angleR = (angleR - (float) Math.toDegrees(k / rR * dt)) % 360f;
        }
        float rlx = cx + cw * 0.335f, rrx = cx + cw * 0.665f, ry = (wy0 + wy1) / 2f;
        reelX = rlx;
        reelY = ry;
        reelR = rMax;

        path.reset();
        r.set(wx0, wy0, wx1, wy1);
        path.addRoundRect(r, cw * 0.02f, cw * 0.02f, Path.Direction.CW);
        c.save();
        c.clipPath(path);
        p.setColor(0xFF15110E);
        c.drawRect(r, p);
        drawPack(c, rlx, ry, rL);
        drawPack(c, rrx, ry, rR);
        drawHub(c, rlx, ry, rHub, angleL);
        drawHub(c, rrx, ry, rHub, angleR);
        // блик на стекле
        path.reset();
        path.moveTo(wx0 + cw * 0.08f, wy0);
        path.lineTo(wx0 + cw * 0.2f, wy0);
        path.lineTo(wx0 + cw * 0.06f, wy1);
        path.lineTo(wx0 - cw * 0.06f, wy1);
        path.close();
        p.setColor(0x16FFFFFF);
        c.drawPath(path, p);
        c.restore();
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(cw * 0.006f);
        p.setColor(0xFF0B0B0B);
        r.set(wx0, wy0, wx1, wy1);
        c.drawRoundRect(r, cw * 0.02f, cw * 0.02f, p);
        p.setStyle(Paint.Style.FILL);

        // нижняя трапеция с окнами под головку
        path.reset();
        path.moveTo(cx + cw * 0.19f, cy + ch);
        path.lineTo(cx + cw * 0.235f, cy + ch * 0.76f);
        path.lineTo(cx + cw * 0.765f, cy + ch * 0.76f);
        path.lineTo(cx + cw * 0.81f, cy + ch);
        path.close();
        p.setColor(0xFF29292C);
        c.drawPath(path, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(cw * 0.003f);
        p.setColor(0xFF46464B);
        c.drawPath(path, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF3A2416); // лента у кромки
        c.drawRect(cx + cw * 0.22f, cy + ch * 0.965f, cx + cw * 0.78f, cy + ch * 0.99f, p);
        p.setColor(0xFF0E0E0F);
        c.drawCircle(cx + cw * 0.31f, cy + ch * 0.875f, cw * 0.022f, p);
        c.drawCircle(cx + cw * 0.69f, cy + ch * 0.875f, cw * 0.022f, p);
        c.drawRect(cx + cw * 0.385f, cy + ch * 0.84f, cx + cw * 0.415f, cy + ch * 0.9f, p);
        c.drawRect(cx + cw * 0.585f, cy + ch * 0.84f, cx + cw * 0.615f, cy + ch * 0.9f, p);
        c.drawRect(cx + cw * 0.47f, cy + ch * 0.86f, cx + cw * 0.53f, cy + ch * 0.92f, p);

        // винты
        float sr = cw * 0.017f;
        drawScrew(c, cx + cw * 0.04f, cy + ch * 0.07f, sr);
        drawScrew(c, cx + cw * 0.96f, cy + ch * 0.07f, sr);
        drawScrew(c, cx + cw * 0.04f, cy + ch * 0.93f, sr);
        drawScrew(c, cx + cw * 0.96f, cy + ch * 0.93f, sr);
        drawScrew(c, cx + cw * 0.5f, cy + ch * 0.725f, sr);
    }

    private void drawPack(Canvas c, float x, float y, float rad) {
        p.setShader(new RadialGradient(x, y, rad,
                new int[]{0xFF22150C, 0xFF4B2F1C, 0xFF3A2416}, new float[]{0.35f, 0.85f, 1f},
                Shader.TileMode.CLAMP));
        c.drawCircle(x, y, rad, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(rad * 0.012f + 0.5f);
        p.setColor(0x22000000);
        c.drawCircle(x, y, rad * 0.75f, p);
        c.drawCircle(x, y, rad * 0.9f, p);
        p.setStyle(Paint.Style.FILL);
    }

    private void drawHub(Canvas c, float x, float y, float rh, float angle) {
        p.setColor(0xFFE8E2D6);
        c.drawCircle(x, y, rh, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(rh * 0.06f);
        p.setColor(0xFFBDB6A8);
        c.drawCircle(x, y, rh * 0.9f, p);
        p.setStyle(Paint.Style.FILL);

        c.save();
        c.rotate(angle, x, y);
        p.setColor(0xFF15110E);
        c.drawCircle(x, y, rh * 0.52f, p);
        p.setColor(0xFFE8E2D6);
        for (int i = 0; i < 6; i++) {
            c.save();
            c.rotate(i * 60f, x, y);
            r.set(x - rh * 0.09f, y - rh * 0.56f, x + rh * 0.09f, y - rh * 0.3f);
            c.drawRect(r, p);
            c.restore();
        }
        p.setColor(0xFF8A8276); // метка — чтобы было видно вращение
        c.drawCircle(x, y - rh * 0.74f, rh * 0.08f, p);
        c.restore();
    }

    private void drawScrew(Canvas c, float x, float y, float rad) {
        p.setColor(0xFF909095);
        c.drawCircle(x, y, rad, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(rad * 0.28f);
        p.setColor(0xFF3A3A3D);
        c.drawLine(x - rad * 0.6f, y, x + rad * 0.6f, y, p);
        c.drawLine(x, y - rad * 0.6f, x, y + rad * 0.6f, p);
        p.setStyle(Paint.Style.FILL);
    }

    // ------------------------------------------------------------------ панель

    /** Корпус деки справа: в него «вставлена» кассета. Сверху вниз — счётчик, VU, лампа. */
    private void drawPanel(Canvas c, float x, float y, float w, float h, long now) {
        float U = getWidth();
        // тень, которую панель отбрасывает на кассету
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(x - U * 0.06f, 0, x, 0, 0x00000000, 0xB0000000, Shader.TileMode.CLAMP));
        c.drawRect(x - U * 0.06f, y, x, y + h, p);
        p.setShader(null);

        float rad = U * 0.022f;
        r.set(x, y, x + w + rad, y + h); // правый край уходит за границу — без скругления
        p.setShader(new LinearGradient(x, 0, x + w, 0, 0xFF34332F, 0xFF22211F, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, rad, rad, p);
        p.setShader(null);
        // щель, в которую уходит кассета
        p.setColor(0xFF0A0A09);
        c.drawRect(x, y + h * 0.04f, x + U * 0.012f, y + h * 0.96f, p);
        p.setColor(0xFF4A4843);
        c.drawRect(x + U * 0.012f, y + h * 0.04f, x + U * 0.015f, y + h * 0.96f, p);

        float pad = U * 0.025f;
        float x0 = x + U * 0.04f, x1 = x + w - pad;
        float iw = x1 - x0;
        float lcdH = U * 0.2f;
        float vuH = iw / 1.25f;
        float top = y + pad;
        float lcdB = top + lcdH;
        float vuT = lcdB + pad;
        float vuB = vuT + vuH;
        drawLcd(c, x0, top, x1, lcdB, U);
        drawVu(c, x0, vuT, x1, vuB, U);
        drawLamp(c, x0, vuB + pad * 0.5f, x1, y + h - pad * 0.5f, now);
    }

    private float vuAngle(float frac) {
        return -48f + 96f * frac;
    }

    private void drawVu(Canvas c, float x0, float y0, float x1, float y1, float U) {
        float mw = x1 - x0, mh = y1 - y0;
        float rad = U * 0.012f;
        boolean lit = mode != MODE_IDLE;
        r.set(x0, y0, x1, y1);
        p.setShader(new RadialGradient((x0 + x1) / 2f, y1, mw * 0.8f,
                lit ? 0xFFFFEBBE : 0xFFD8CCAF, lit ? 0xFFE6C27E : 0xFFB3A78C, Shader.TileMode.CLAMP));
        c.drawRoundRect(r, rad, rad, p);
        p.setShader(null);

        c.save();
        c.clipRect(r);
        float R = Math.min(mh * 0.95f, mw * 0.6f);
        float px = x0 + mw / 2f, py = y1 + R * 0.06f; // ось стрелки прячется под козырьком
        float f0 = dbToFrac(0);
        oval.set(px - R * 0.8f, py - R * 0.8f, px + R * 0.8f, py + R * 0.8f);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(R * 0.018f);
        p.setColor(0xFF2B2520);
        c.drawArc(oval, -90f + vuAngle(0), 96f * f0, false, p);
        p.setStrokeWidth(R * 0.05f);
        p.setColor(0xFFC8322A);
        c.drawArc(oval, -90f + vuAngle(f0), 96f * (1f - f0), false, p);

        tp.setTypeface(bold);
        tp.setTextAlign(Paint.Align.CENTER);
        tp.setTextSize(R * 0.1f);
        tp.setShadowLayer(0, 0, 0, 0);
        for (float db : VU_MARKS) {
            double a = Math.toRadians(vuAngle(dbToFrac(db)));
            float s = (float) Math.sin(a), co = (float) Math.cos(a);
            p.setStrokeWidth(R * 0.016f);
            p.setColor(db > 0 ? 0xFFC8322A : 0xFF2B2520);
            c.drawLine(px + s * R * 0.8f, py - co * R * 0.8f, px + s * R * 0.89f, py - co * R * 0.89f, p);
            if (db == -20 || db == -10 || db == -5 || db == 0 || db == 3) {
                tp.setColor(db > 0 ? 0xFFC8322A : 0xFF2B2520);
                String t = db > 0 ? "+" + (int) db : String.valueOf((int) Math.abs(db));
                c.drawText(t, px + s * R * 0.98f, py - co * R * 0.98f + tp.getTextSize() * 0.35f, tp);
            }
        }
        tp.setColor(0xFF2B2520);
        tp.setTextSize(R * 0.15f);
        c.drawText("VU", px, py - R * 0.5f, tp);

        // стрелка
        double na = Math.toRadians(vuAngle(needle));
        p.setStrokeWidth(R * 0.02f);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setColor(0xFF141414);
        c.drawLine(px, py, px + (float) Math.sin(na) * R * 0.95f, py - (float) Math.cos(na) * R * 0.95f, p);
        p.setStrokeCap(Paint.Cap.BUTT);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF2A2724); // нижний козырёк
        c.drawRect(x0, y1 - mh * 0.13f, x1, y1, p);
        c.restore();

        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(U * 0.004f);
        p.setColor(0xFF0F0F0F);
        c.drawRoundRect(r, rad, rad, p);
        p.setStyle(Paint.Style.FILL);
    }

    private void drawLcd(Canvas c, float x0, float y0, float x1, float y1, float U) {
        float rad = U * 0.012f;
        r.set(x0, y0, x1, y1);
        p.setColor(0xFF140D07);
        c.drawRoundRect(r, rad, rad, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(U * 0.004f);
        p.setColor(0xFF050302);
        c.drawRoundRect(r, rad, rad, p);
        p.setStyle(Paint.Style.FILL);

        float h = y1 - y0;
        boolean active = mode != MODE_IDLE;
        String t = Tapes.formatMs(elapsedMs);
        String ghost = t.replaceAll("\\d", "8");
        tp.setTypeface(mono);
        tp.setTextAlign(Paint.Align.CENTER);
        tp.setTextSize(h * 0.42f);
        float tw = tp.measureText(ghost), maxW = (x1 - x0) * 0.86f;
        if (tw > maxW) tp.setTextSize(tp.getTextSize() * maxW / tw);
        float cxm = (x0 + x1) / 2f;
        float base = y0 + h * 0.42f - (tp.descent() + tp.ascent()) / 2f;
        tp.setShadowLayer(0, 0, 0, 0);
        tp.setColor(0x1FFFA43A);
        c.drawText(ghost, cxm, base, tp);
        if (active) tp.setShadowLayer(h * 0.08f, 0, 0, 0xAAFF8C1A);
        tp.setColor(active ? 0xFFFFB04A : 0xFF7A5020);
        c.drawText(t, cxm, base, tp);
        tp.setShadowLayer(0, 0, 0, 0);

        if (!lcdSub.isEmpty()) {
            tp.setTextSize(h * 0.15f);
            float sw = tp.measureText(lcdSub);
            if (sw > maxW) tp.setTextSize(tp.getTextSize() * maxW / sw);
            tp.setColor(active ? 0xB0FFB04A : 0xFF6A461C);
            c.drawText(lcdSub, cxm, y0 + h * 0.84f, tp);
        }
    }

    private void drawLamp(Canvas c, float x0, float y0, float x1, float y1, long now) {
        float cyl = (y0 + y1) / 2f;
        float lr = Math.min((y1 - y0) * 0.17f, (x1 - x0) * 0.06f);
        float lx = x0 + lr * 1.6f;
        boolean on;
        int color;
        String text;
        switch (mode) {
            case MODE_REC:
                on = true; color = 0xFFFF3B2A; text = "ЗАПИСЬ";
                break;
            case MODE_PAUSE:
                on = (now / 450) % 2 == 0; color = 0xFFFF3B2A; text = "ПАУЗА";
                break;
            case MODE_PLAY:
                on = true; color = 0xFF5BD46A; text = "ВОСПР.";
                break;
            case MODE_CUE:
                on = true; color = 0xFFFFB04A; text = cueDir < 0 ? "◀◀ НАЗАД" : "ВПЕРЁД ▶▶";
                break;
            default:
                on = false; color = 0xFFFF3B2A; text = "СТОП";
        }
        if (on) {
            p.setColor((color & 0x00FFFFFF) | 0x50000000);
            c.drawCircle(lx, cyl, lr * 1.9f, p);
            p.setColor(color);
        } else {
            p.setColor(0xFF3A1512);
        }
        c.drawCircle(lx, cyl, lr, p);
        p.setColor(0x55FFFFFF);
        c.drawCircle(lx - lr * 0.3f, cyl - lr * 0.3f, lr * 0.3f, p);

        tp.setTypeface(bold);
        tp.setTextAlign(Paint.Align.LEFT);
        tp.setTextSize(lr * 1.9f);
        tp.setColor(0xFFCFC8BA);
        float tx = lx + lr * 2.4f;
        float avail = x1 - tx;
        float tw = tp.measureText(text);
        if (tw > avail && tw > 0) tp.setTextSize(tp.getTextSize() * avail / tw);
        c.drawText(text, tx, cyl - (tp.descent() + tp.ascent()) / 2f, tp);
    }
}
