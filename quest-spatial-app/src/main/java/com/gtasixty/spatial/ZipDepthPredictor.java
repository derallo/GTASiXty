package com.gtasixty.spatial;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;

/**
 * Asynchronous background ONNX Runtime inference engine for {@code fabiotosi92/ZipDepth}
 * ({@code zipdepth_base_npu_320x192.onnx}).
 *
 * <p>Accepts bottom-up RGBA8 frames from a non-blocking GL PBO readback, flips Y and scales RGB
 * into {@code [0, 1]} (matching {@code ZipDepth.forward()}, which applies ImageNet mean/std
 * internally), runs inference on a dedicated thread, and normalizes the inverse-depth output back
 * into OpenGL bottom-up double-buffered textures with zero per-frame heap allocations.
 */
final class ZipDepthPredictor {

    private static final String TAG = "GTA60-Depth";
    private static final String MODEL_ASSET_PATH = "models/zipdepth_base_npu_320x192.onnx";
    static final int MODEL_W = GtaDepthEnhancer.MODEL_W;
    static final int MODEL_H = GtaDepthEnhancer.MODEL_H;
    private static final int PIXEL_COUNT = MODEL_W * MODEL_H;
    private static final long[] INPUT_SHAPE = new long[]{1L, 3L, MODEL_H, MODEL_W};

    private final Context appContext;
    private final GtaDepthEnhancer enhancer = new GtaDepthEnhancer();

    private final Object jobLock = new Object();
    private final Object outLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile boolean modelReady = false;
    private volatile boolean workerBusy = false;
    private volatile boolean hasPendingInput = false;
    private volatile boolean hasValidPrediction = false;
    private volatile boolean resetRequested = false;

    // Pre-allocated staging buffers (zero per-frame GC allocations).
    private final byte[] rgbaBottomUp = new byte[PIXEL_COUNT * 4];
    private final float[] chwInput = new float[3 * PIXEL_COUNT];
    private final FloatBuffer tensorBuf = FloatBuffer.wrap(chwInput);
    private final float[] rawDepthTopDown = new float[PIXEL_COUNT];
    private final short[] normHalfScratch = new short[PIXEL_COUNT];
    private final byte[] normU8Scratch = new byte[PIXEL_COUNT];

    private final ByteBuffer[] halfOutBufs = new ByteBuffer[]{
            ByteBuffer.allocateDirect(PIXEL_COUNT * 2).order(ByteOrder.nativeOrder()),
            ByteBuffer.allocateDirect(PIXEL_COUNT * 2).order(ByteOrder.nativeOrder())
    };
    private final ByteBuffer[] u8OutBufs = new ByteBuffer[]{
            ByteBuffer.allocateDirect(PIXEL_COUNT).order(ByteOrder.nativeOrder()),
            ByteBuffer.allocateDirect(PIXEL_COUNT).order(ByteOrder.nativeOrder())
    };
    private volatile int publishedSlot = 0;
    private volatile long publishedSeq = 0L;
    private long lastPolledSeq = 0L;

    private Thread workerThread;
    private OrtEnvironment ortEnv;
    private OrtSession ortSession;

    ZipDepthPredictor(Context context) {
        this.appContext = context.getApplicationContext();
        this.workerThread = new Thread(this::runWorker, "GTA60-ZipDepth");
        this.workerThread.setDaemon(true);
        this.workerThread.start();
    }

    boolean isReadyForFrame() {
        return !closed.get() && modelReady && !workerBusy && !hasPendingInput;
    }

    boolean hasValidPrediction() {
        return hasValidPrediction;
    }

    void resetHistory() {
        resetRequested = true;
        hasValidPrediction = false;
    }

    /**
     * Copies an OpenGL bottom-up {@code 320x192 RGBA8} PBO mapping into staging memory and wakes
     * the ONNX inference thread if idle.
     */
    boolean trySubmitBottomUpRgba(ByteBuffer mappedPbo) {
        if (mappedPbo == null || !isReadyForFrame()) return false;
        if (mappedPbo.remaining() < rgbaBottomUp.length) return false;
        synchronized (jobLock) {
            if (closed.get() || workerBusy || hasPendingInput) return false;
            mappedPbo.get(rgbaBottomUp, 0, rgbaBottomUp.length);
            hasPendingInput = true;
            jobLock.notifyAll();
            return true;
        }
    }

    /**
     * Copies an OpenGL bottom-up {@code 320x192 RGB8} byte array into staging memory and wakes
     * the ONNX inference thread if idle.
     */
    boolean trySubmitBottomUpRgbBytes(byte[] rgbSrc, int offset, int length) {
        if (rgbSrc == null || offset < 0 || length < PIXEL_COUNT * 3 || offset + length > rgbSrc.length) {
            return false;
        }
        if (!isReadyForFrame()) return false;
        synchronized (jobLock) {
            if (closed.get() || workerBusy || hasPendingInput) return false;
            for (int i = 0, s = offset, d = 0; i < PIXEL_COUNT; i++, s += 3, d += 4) {
                rgbaBottomUp[d] = rgbSrc[s];
                rgbaBottomUp[d + 1] = rgbSrc[s + 1];
                rgbaBottomUp[d + 2] = rgbSrc[s + 2];
                rgbaBottomUp[d + 3] = (byte) 0xFF;
            }
            hasPendingInput = true;
            jobLock.notifyAll();
            return true;
        }
    }

    /**
     * Returns the latest normalized OpenGL bottom-up depth buffer if a new inference result has
     * arrived since the last poll, or {@code null} if nothing new is ready.
     */
    ByteBuffer pollLatestDepth(boolean preferHalf16) {
        if (!hasValidPrediction) return null;
        synchronized (outLock) {
            if (publishedSeq == lastPolledSeq) return null;
            lastPolledSeq = publishedSeq;
            final ByteBuffer buf = preferHalf16 ? halfOutBufs[publishedSlot] : u8OutBufs[publishedSlot];
            buf.position(0);
            return buf;
        }
    }

    /**
     * Copies the latest normalized OpenGL bottom-up {@code U8} depth map into {@code out} when
     * a new inference result has arrived since the last poll.
     */
    boolean pollLatestDepthU8Bytes(byte[] out) {
        if (out == null || out.length < PIXEL_COUNT || !hasValidPrediction) return false;
        synchronized (outLock) {
            if (publishedSeq == lastPolledSeq) return false;
            lastPolledSeq = publishedSeq;
            final ByteBuffer buf = u8OutBufs[publishedSlot];
            buf.position(0);
            buf.get(out, 0, PIXEL_COUNT);
            buf.position(0);
            return true;
        }
    }

    void close() {
        if (closed.getAndSet(true)) return;
        synchronized (jobLock) {
            jobLock.notifyAll();
        }
        final Thread t = workerThread;
        workerThread = null;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closeOrt();
    }

    private void runWorker() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        } catch (Throwable ignored) {}

        if (!initOrtSession()) {
            return;
        }
        modelReady = true;

        long statFrames = 0L;
        double statInferMsSum = 0.0;
        long statLastLogMs = System.currentTimeMillis();

        while (!closed.get()) {
            synchronized (jobLock) {
                while (!closed.get() && !hasPendingInput) {
                    try {
                        jobLock.wait(250);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (closed.get()) break;
                hasPendingInput = false;
                workerBusy = true;
            }

            try {
                if (resetRequested) {
                    resetRequested = false;
                    enhancer.reset();
                }

                // Convert GL bottom-up RGBA8 into top-down CHW float32 in [0.0, 1.0].
                final int rPlane = 0;
                final int gPlane = PIXEL_COUNT;
                final int bPlane = 2 * PIXEL_COUNT;
                final float inv255 = 1.0f / 255.0f;
                for (int modelRow = 0; modelRow < MODEL_H; modelRow++) {
                    final int glRow = MODEL_H - 1 - modelRow;
                    final int srcRowOff = glRow * MODEL_W * 4;
                    final int dstRowOff = modelRow * MODEL_W;
                    for (int col = 0; col < MODEL_W; col++) {
                        final int s = srcRowOff + col * 4;
                        final int d = dstRowOff + col;
                        chwInput[rPlane + d] = (rgbaBottomUp[s] & 0xFF) * inv255;
                        chwInput[gPlane + d] = (rgbaBottomUp[s + 1] & 0xFF) * inv255;
                        chwInput[bPlane + d] = (rgbaBottomUp[s + 2] & 0xFF) * inv255;
                    }
                }

                tensorBuf.position(0);
                final long t0 = System.nanoTime();
                try (OnnxTensor inputTensor = OnnxTensor.createTensor(ortEnv, tensorBuf, INPUT_SHAPE);
                     OrtSession.Result res = ortSession.run(Collections.singletonMap("image", inputTensor))) {
                    final OnnxTensor outTensor = (OnnxTensor) res.get(0);
                    final FloatBuffer outFb = outTensor.getFloatBuffer();
                    if (outFb != null && outFb.remaining() >= PIXEL_COUNT) {
                        outFb.get(rawDepthTopDown, 0, PIXEL_COUNT);
                    } else {
                        continue;
                    }
                }
                final double inferMs = (System.nanoTime() - t0) / 1e6;

                enhancer.normalizeInverseDepth(
                        rawDepthTopDown, MODEL_W, MODEL_H, normHalfScratch, normU8Scratch);

                final int writeSlot = 1 - publishedSlot;
                final ByteBuffer halfDst = halfOutBufs[writeSlot];
                halfDst.clear();
                halfDst.asShortBuffer().put(normHalfScratch, 0, PIXEL_COUNT);
                halfDst.position(0);
                halfDst.limit(PIXEL_COUNT * 2);

                final ByteBuffer u8Dst = u8OutBufs[writeSlot];
                u8Dst.clear();
                u8Dst.put(normU8Scratch, 0, PIXEL_COUNT);
                u8Dst.position(0);
                u8Dst.limit(PIXEL_COUNT);

                synchronized (outLock) {
                    publishedSlot = writeSlot;
                    publishedSeq++;
                    hasValidPrediction = true;
                }

                statFrames++;
                statInferMsSum += inferMs;
                final long nowMs = System.currentTimeMillis();
                if (nowMs - statLastLogMs >= 2000L) {
                    final double avgMs = statFrames > 0 ? (statInferMsSum / statFrames) : 0.0;
                    final double fps = (statFrames * 1000.0) / Math.max(1L, nowMs - statLastLogMs);
                    Log.i(TAG, String.format(Locale.US,
                            "[ZipDepth] inferMs=%.2f inferFps=%.1f ready=%s",
                            avgMs, fps, hasValidPrediction));
                    statFrames = 0L;
                    statInferMsSum = 0.0;
                    statLastLogMs = nowMs;
                }
            } catch (Throwable t) {
                Log.w(TAG, "ZipDepth inference error: " + t.getMessage());
            } finally {
                workerBusy = false;
            }
        }
    }

    private boolean initOrtSession() {
        try {
            final byte[] modelBytes;
            try (InputStream is = appContext.getAssets().open(MODEL_ASSET_PATH);
                 ByteArrayOutputStream baos = new ByteArrayOutputStream(24 * 1024 * 1024)) {
                final byte[] tmp = new byte[65536];
                int n;
                while ((n = is.read(tmp)) != -1) {
                    baos.write(tmp, 0, n);
                }
                modelBytes = baos.toByteArray();
            }

            ortEnv = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = null;
            try {
                opts = new OrtSession.SessionOptions();
                opts.setIntraOpNumThreads(3);
                opts.setInterOpNumThreads(1);
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                try {
                    opts.addConfigEntry("session.intra_op.allow_spinning", "0");
                    opts.addXnnpack(Collections.singletonMap("intra_op_num_threads", "3"));
                    ortSession = ortEnv.createSession(modelBytes, opts);
                    Log.i(TAG, String.format(Locale.US,
                            "ZipDepth ORT session ready (XNNPACK, %dB, %dx%d)",
                            modelBytes.length, MODEL_W, MODEL_H));
                    return true;
                } catch (Throwable xnnEx) {
                    Log.i(TAG, "XNNPACK unavailable, falling back to ORT CPU: " + xnnEx.getMessage());
                }
            } finally {
                if (opts != null) {
                    try { opts.close(); } catch (Throwable ignored) {}
                }
            }

            try (OrtSession.SessionOptions cpuOpts = new OrtSession.SessionOptions()) {
                cpuOpts.setIntraOpNumThreads(3);
                cpuOpts.setInterOpNumThreads(1);
                cpuOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                ortSession = ortEnv.createSession(modelBytes, cpuOpts);
                Log.i(TAG, String.format(Locale.US,
                        "ZipDepth ORT session ready (CPU, %dB, %dx%d)",
                        modelBytes.length, MODEL_W, MODEL_H));
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to initialize ZipDepth ORT session", t);
            closeOrt();
            return false;
        }
    }

    private void closeOrt() {
        if (ortSession != null) {
            try { ortSession.close(); } catch (Throwable ignored) {}
            ortSession = null;
        }
        ortEnv = null;
    }
}
