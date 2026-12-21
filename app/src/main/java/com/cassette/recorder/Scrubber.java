package com.cassette.recorder;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Process;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * Звук перемотки — как у магнитофона в режиме CUE/REVIEW: лента идёт мимо головки
 * быстрее или назад, и голос превращается в «щебет» с соответствующим тоном.
 *
 * Запись заранее декодируется в фоне в компактную копию (8 кГц, 8-бит µ-law —
 * около 29 МБ на час), а при перемотке поток читает её с переменной скоростью,
 * в том числе в обратную сторону, и отдаёт в AudioTrack. Позиция головки плавно
 * догоняет позицию ленты, которую задаёт катушка, — так звук не щёлкает.
 */
final class Scrubber {

    private static final int SRC_RATE = 8000;
    private static final int OUT_RATE = 22050;
    private static final int BLOCK = 256;
    private static final long MAX_SAMPLES = SRC_RATE * 3600L * 2; // до 2 часов звука
    private static final double MAX_SPEED = 48_000;             // мс ленты в секунду: 48×
    private static final float[] ULAW = new float[256];

    static {
        for (int i = 0; i < 256; i++) {
            int u = ~i & 0xFF;
            int sign = u & 0x80, exp = (u >> 4) & 7, mant = u & 0x0F;
            int s = (((mant << 3) + 0x84) << exp) - 0x84;
            ULAW[i] = (sign != 0 ? -s : s) / 32768f;
        }
    }

    private static byte toUlaw(int sample) {
        int sign = (sample >> 8) & 0x80;
        if (sign != 0) sample = -sample;
        if (sample > 32635) sample = 32635;
        sample += 0x84;
        int top = (sample >> 7) & 0xFF;
        int exp = top == 0 ? 0 : 31 - Integer.numberOfLeadingZeros(top);
        int mant = (sample >> (exp + 3)) & 0x0F;
        return (byte) ~(sign | (exp << 4) | mant);
    }

    private final Object lock = new Object();

    // декодированная копия
    private File loaded;
    private volatile int generation; // каждый новый файл — новое поколение; старый декодер бросает работу
    private volatile byte[] pcm;
    private volatile int decoded;

    // воспроизведение
    private Thread player;
    private volatile boolean active;
    private volatile double target;      // мс — куда «смотрит» катушка
    private volatile double resetTo = -1; // мс — с какой точки начать
    private volatile float volume = 0.9f;

    /** Начать готовить копию записи (в фоне). Повторный вызов с тем же файлом ничего не делает. */
    void prepare(File f) {
        synchronized (lock) {
            if (f == null || f.equals(loaded)) return;
            int gen = ++generation;
            loaded = f;
            pcm = null;
            decoded = 0;
            new Thread(() -> decode(f, gen), "scrub-decode").start();
        }
    }

    void begin(File f, double ms) {
        prepare(f);
        synchronized (lock) {
            target = ms;
            resetTo = ms;
            active = true;
            if (player == null) {
                player = new Thread(this::playLoop, "scrub-audio");
                player.start();
            }
        }
    }

    void setTarget(double ms) {
        target = ms;
    }

    /** Отпустить катушку: звук плавно затихает и поток останавливается сам. */
    void end() {
        active = false;
    }

    void release() {
        synchronized (lock) {
            active = false;
            generation++;
            loaded = null;
            pcm = null;
            decoded = 0;
        }
    }

    // ------------------------------------------------------------------ декодирование

    private void decode(File f, int gen) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(f.getAbsolutePath());
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat tf = ex.getTrackFormat(i);
                String mime = tf.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    ex.selectTrack(i);
                    fmt = tf;
                    break;
                }
            }
            if (fmt == null) return;
            long durUs = fmt.containsKey(MediaFormat.KEY_DURATION) ? fmt.getLong(MediaFormat.KEY_DURATION)
                    : Tapes.durationMs(f) * 1000;
            if (durUs <= 0) durUs = 30L * 60 * 1_000_000; // неизвестно — с запасом
            int cap = (int) Math.min(MAX_SAMPLES, durUs * SRC_RATE / 1_000_000 + SRC_RATE);
            byte[] out = new byte[cap];
            synchronized (lock) {
                if (gen != generation) return;
                pcm = out;
            }

            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();
            int inRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int ch = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            long acc = 0;
            int accN = 0, phase = 0, n = 0;

            while (gen == generation && n < cap) {
                if (!inputDone) {
                    int ii = codec.dequeueInputBuffer(10_000);
                    if (ii >= 0) {
                        ByteBuffer ib = codec.getInputBuffer(ii);
                        int size = ib == null ? -1 : ex.readSampleData(ib, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(ii, 0, size, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oi = codec.dequeueOutputBuffer(info, 10_000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    inRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                } else if (oi >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(oi);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset).limit(info.offset + info.size);
                        ShortBuffer sb = ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                        int frames = sb.remaining() / Math.max(1, ch);
                        for (int fr = 0; fr < frames && n < cap; fr++) {
                            int sum = 0;
                            for (int c = 0; c < ch; c++) sum += sb.get();
                            acc += sum / ch;
                            accN++;
                            phase += SRC_RATE;
                            if (phase >= inRate) { // усреднение по окну — заодно простой ФНЧ
                                phase -= inRate;
                                out[n++] = toUlaw((int) (acc / accN));
                                acc = 0;
                                accN = 0;
                            }
                        }
                        if (gen == generation) decoded = n;
                    }
                    codec.releaseOutputBuffer(oi, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
        } catch (Exception ignored) {
            // нет звука перемотки — не беда, сама перемотка работает
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                }
                codec.release();
            }
            ex.release();
        }
    }

    // ------------------------------------------------------------------ звук

    private float sample(byte[] buf, int avail, double si, double step) {
        double a = Math.abs(step);
        if (a <= 1.0) {
            int i = (int) Math.floor(si);
            if (i < 0 || i + 1 >= avail) return 0f;
            float fr = (float) (si - i);
            return ULAW[buf[i] & 0xFF] * (1 - fr) + ULAW[buf[i + 1] & 0xFF] * fr;
        }
        // Быстрая перемотка: среднее по пройденному отрезку, чтобы не было «звона» от наложения частот.
        int from = (int) Math.floor(step > 0 ? si : si + step);
        int cnt = Math.min(64, (int) Math.ceil(a));
        int stride = Math.max(1, (int) (a / cnt));
        float sum = 0;
        int got = 0;
        for (int k = 0; k < cnt; k++) {
            int i = from + k * stride;
            if (i >= 0 && i < avail) {
                sum += ULAW[buf[i] & 0xFF];
                got++;
            }
        }
        return got == 0 ? 0f : sum / got;
    }

    private void playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        int min = AudioTrack.getMinBufferSize(OUT_RATE, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack track;
        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(OUT_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(Math.max(min, BLOCK * 2 * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
            track.play();
        } catch (Exception e) {
            synchronized (lock) {
                player = null;
            }
            return;
        }

        short[] out = new short[BLOCK];
        double pos = 0, vel = 0;
        float env = 0, hpIn = 0, hpOut = 0;
        try {
            while (true) {
                double reset = resetTo;
                if (reset >= 0) {
                    pos = reset;
                    resetTo = -1;
                }
                boolean act = active;
                double tgt = target;
                double gap = tgt - pos;
                if (act && Math.abs(gap) > 4000) { // сильно отстали — подтягиваемся рывком
                    pos = tgt - Math.signum(gap) * 4000;
                    gap = tgt - pos;
                }
                double want = act ? Math.max(-MAX_SPEED, Math.min(MAX_SPEED, gap / 0.07)) : 0;
                vel += (want - vel) * 0.3;
                double speed = Math.abs(vel);
                // На почти остановленной ленте звука нет; громкость растёт со скоростью.
                float envTarget = act ? (float) Math.max(0, Math.min(1, (speed - 120) / 500)) : 0f;

                byte[] buf = pcm;
                int avail = buf == null ? 0 : decoded;
                double step = vel / 1000.0 * SRC_RATE / OUT_RATE; // отсчётов копии на один выходной
                double msPerOut = vel / OUT_RATE;
                float gain = volume * 32767f * 0.9f;
                for (int i = 0; i < BLOCK; i++) {
                    env += (envTarget - env) * 0.004f;
                    float s = buf == null ? 0f : sample(buf, avail, pos / 1000.0 * SRC_RATE, step);
                    pos += msPerOut;
                    float y = s - hpIn + 0.995f * hpOut; // убираем постоянную составляющую
                    hpIn = s;
                    hpOut = y;
                    float v = y * env * gain;
                    out[i] = (short) Math.max(-32768, Math.min(32767, v));
                }
                track.write(out, 0, BLOCK);

                synchronized (lock) {
                    if (!active && env < 0.001f) {
                        player = null;
                        break;
                    }
                }
            }
        } finally {
            try {
                track.stop();
            } catch (Exception ignored) {
            }
            track.release();
        }
    }
}
