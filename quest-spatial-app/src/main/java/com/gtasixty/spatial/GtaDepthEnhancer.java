package com.gtasixty.spatial;

/**
 * Pure-JVM GTA depth normalizer, camera/motion-parallax analyzer, and stereo disparity helper.
 *
 * <p>Consumes top-down inverse depth (closeness) from ZipDepth ({@code 320x192}) and bottom-up
 * {@code 32x18} optical-flow telemetry from {@link CaptureGlRenderer}, outputs OpenGL bottom-up
 * normalized inverse-depth textures (FP16 / U8), and computes GTA-specific parameters for
 * ego-vehicle / ego-player locking and forward-motion parallax enhancement.
 */
final class GtaDepthEnhancer {

    static final int MODEL_W = 224;
    static final int MODEL_H = 128;
    static final float DEFAULT_CONVERGENCE_DEPTH = 0.45f;

    private static final float CENTER_NORM = 128.0f / 255.0f;
    private static final float NORM_EMA_ALPHA = 0.16f;
    private static final int HIST_BINS = 128;

    static final class FrameParams {
        float carWeight;
        float playerWeight;
        float fwdMotionWeight;
        float groundWeight;
        float foeX = 0.5f;
        float horizonV = 0.52f;
        float steerShiftX = 0.0f;
        float fwdExpansion = 0.0f;
        float maxDisparityUv = 0.016f;
        float convergenceDepth = DEFAULT_CONVERGENCE_DEPTH;
    }

    private final int[] hist = new int[HIST_BINS];
    private final float[] cdfTable = new float[HIST_BINS];
    private final float[] emaLut = new float[HIST_BINS];
    private boolean hasNormHistory = false;
    private float emaFar = 0.0f;
    private float emaSpan = 1.0f;
    private float prevMed = 0.5f;

    private float autoCarEma = 0.55f;
    private float autoPlayerEma = 0.35f;

    void reset() {
        hasNormHistory = false;
        emaFar = 0.0f;
        emaSpan = 1.0f;
        prevMed = 0.5f;
        autoCarEma = 0.55f;
        autoPlayerEma = 0.35f;
    }

    /**
     * Normalizes top-down raw inverse-depth values from ZipDepth into OpenGL bottom-up {@code [0..1]}
     * FP16 and/or U8 buffers while ignoring HUD regions and preventing temporal pumping.
     */
    void normalizeInverseDepth(
            float[] rawTopDown,
            int w,
            int h,
            short[] outBottomUpHalf,
            byte[] outBottomUpU8) {
        if (rawTopDown == null || w <= 0 || h <= 0 || rawTopDown.length < w * h) {
            return;
        }

        float minV = Float.POSITIVE_INFINITY;
        float maxV = Float.NEGATIVE_INFINITY;
        int validCount = 0;

        float skySum = 0.0f;
        float skySum2 = 0.0f;
        int skyCount = 0;

        for (int row = 0; row < h; row++) {
            // Convert top-down model row into OpenGL bottom-up V in [0..1] (0=bottom, 1=top).
            final float vGl = 1.0f - (row + 0.5f) / h;
            final int rowOff = row * w;
            for (int col = 0; col < w; col++) {
                final float u = (col + 0.5f) / w;
                if (isHudZone(u, vGl)) continue;
                final float val = rawTopDown[rowOff + col];
                if (!Float.isFinite(val)) continue;
                if (val < minV) minV = val;
                if (val > maxV) maxV = val;
                validCount++;
                if (vGl > 0.78f && u <= 0.75f) {
                    skySum += val;
                    skySum2 += val * val;
                    skyCount++;
                }
            }
        }

        if (validCount < 16 || !(maxV > minV)) {
            fillNeutral(w, h, outBottomUpHalf, outBottomUpU8);
            return;
        }

        final float rawRange = Math.max(maxV - minV, 1e-4f);
        for (int i = 0; i < HIST_BINS; i++) {
            hist[i] = 0;
        }
        int histCount = 0;
        final float invRange = (HIST_BINS - 1) / rawRange;

        for (int row = 0; row < h; row++) {
            final float vGl = 1.0f - (row + 0.5f) / h;
            final int rowOff = row * w;
            for (int col = 0; col < w; col++) {
                final float u = (col + 0.5f) / w;
                if (isHudZone(u, vGl)) continue;
                final float val = rawTopDown[rowOff + col];
                if (!Float.isFinite(val)) continue;
                int bin = (int) ((val - minV) * invRange);
                if (bin < 0) bin = 0;
                else if (bin >= HIST_BINS) bin = HIST_BINS - 1;
                hist[bin]++;
                histCount++;
            }
        }

        final float p05 = quantileFromHist(minV, rawRange, histCount, 0.05f);
        final float p50 = quantileFromHist(minV, rawRange, histCount, 0.50f);
        final float p95 = quantileFromHist(minV, rawRange, histCount, 0.95f);

        float farRef = p05;
        final float rawSpan = Math.max(p95 - p05, 1e-3f);
        if (skyCount >= 16) {
            final float skyMean = skySum / skyCount;
            final float skyVar = Math.max(0.0f, (skySum2 / skyCount) - skyMean * skyMean);
            final float skyStd = (float) Math.sqrt(skyVar);
            if (skyStd < 0.08f * rawSpan && skyMean < p05 + 0.15f * rawSpan) {
                farRef = Math.min(p05, skyMean);
            }
        }
        final float targetSpan = Math.max(p95 - farRef, 1e-3f);
        final boolean isCut = !hasNormHistory || Math.abs(p50 - prevMed) > 2.2f * Math.max(emaSpan, 1e-4f);

        if (isCut) {
            emaFar = farRef;
            emaSpan = targetSpan;
            prevMed = p50;
            hasNormHistory = true;
        } else {
            emaFar = emaFar * (1.0f - NORM_EMA_ALPHA) + farRef * NORM_EMA_ALPHA;
            emaSpan = Math.max(1e-3f, emaSpan * (1.0f - NORM_EMA_ALPHA) + targetSpan * NORM_EMA_ALPHA);
            prevMed = p50;
        }

        // Build cumulative histogram CDF over [minV..maxV] so skewed 1/Z outdoor scenes spread
        // midground trees/cars/buildings across stereo volume instead of bunching near the sky.
        final float invHistCount = 1.0f / Math.max(histCount, 1);
        int running = 0;
        for (int i = 0; i < HIST_BINS; i++) {
            final int c = hist[i];
            cdfTable[i] = (running + 0.5f * c) * invHistCount;
            running += c;
        }
        final float cdfLow = sampleCdfAtRaw(farRef, minV, invRange);
        final float cdfHigh = Math.max(cdfLow + 0.10f, sampleCdfAtRaw(farRef + targetSpan, minV, invRange));
        final float invCdfSpan = 1.0f / (cdfHigh - cdfLow);

        for (int i = 0; i < HIST_BINS; i++) {
            final float t = i / (float) (HIST_BINS - 1);
            final float rawAtT = emaFar + t * emaSpan;
            final float cdfNorm = clamp((sampleCdfAtRaw(rawAtT, minV, invRange) - cdfLow) * invCdfSpan, 0.0f, 1.0f);
            final float skyAnchor = smoothstep(0.0f, 0.08f, t);
            float shaped = 0.48f * t + 0.52f * cdfNorm * skyAnchor;
            shaped = (float) Math.pow(clamp(shaped, 0.0f, 1.0f), 0.84);
            if (isCut) {
                emaLut[i] = shaped;
            } else {
                emaLut[i] = emaLut[i] * (1.0f - NORM_EMA_ALPHA) + shaped * NORM_EMA_ALPHA;
            }
        }

        final float invSpan = 1.0f / Math.max(emaSpan, 1e-3f);
        final float lutScale = HIST_BINS - 1;
        for (int row = 0; row < h; row++) {
            final int srcRowOff = row * w;
            final int dstRowOff = (h - 1 - row) * w;
            for (int col = 0; col < w; col++) {
                final float raw = rawTopDown[srcRowOff + col];
                float d = 0.45f;
                if (Float.isFinite(raw)) {
                    final float t = clamp((raw - emaFar) * invSpan, 0.0f, 1.0f) * lutScale;
                    final int idx0 = Math.min(HIST_BINS - 1, (int) t);
                    final int idx1 = Math.min(HIST_BINS - 1, idx0 + 1);
                    final float frac = t - idx0;
                    d = clamp(emaLut[idx0] + (emaLut[idx1] - emaLut[idx0]) * frac, 0.0f, 1.0f);
                }
                final int dstIdx = dstRowOff + col;
                if (outBottomUpHalf != null) {
                    outBottomUpHalf[dstIdx] = floatToHalf(d);
                }
                if (outBottomUpU8 != null) {
                    outBottomUpU8[dstIdx] = (byte) Math.max(0, Math.min(255, Math.round(d * 255.0f)));
                }
            }
        }
    }

    private float sampleCdfAtRaw(float rawVal, float minV, float invRange) {
        final float fBin = clamp((rawVal - minV) * invRange, 0.0f, HIST_BINS - 1.0f);
        final int b0 = (int) fBin;
        final int b1 = Math.min(HIST_BINS - 1, b0 + 1);
        return cdfTable[b0] + (cdfTable[b1] - cdfTable[b0]) * (fBin - b0);
    }

    private float quantileFromHist(float minV, float rawRange, int total, float q) {
        if (total <= 0) return minV;
        final int target = Math.max(1, Math.round(total * q));
        int acc = 0;
        for (int i = 0; i < HIST_BINS; i++) {
            acc += hist[i];
            if (acc >= target) {
                return minV + ((i + 0.5f) / HIST_BINS) * rawRange;
            }
        }
        return minV + rawRange;
    }

    private static void fillNeutral(int w, int h, short[] outHalf, byte[] outU8) {
        final short halfHalf = floatToHalf(0.5f);
        final int n = w * h;
        for (int i = 0; i < n; i++) {
            if (outHalf != null) outHalf[i] = halfHalf;
            if (outU8 != null) outU8[i] = (byte) 128;
        }
    }

    /**
     * Analyzes camera affine motion and {@code 32x18} flow telemetry to automatically compute GTA
     * driving/on-foot weights, dynamic Focus of Expansion, hood steering shift, and disparity budget.
     */
    FrameParams analyzeGtaFrame(
            int zipDepthMode,
            int strengthPct,
            float tx,
            float ty,
            float sx,
            float sy,
            byte[] tinyFlowRgba,
            int flowW,
            int flowH,
            float maxUv) {
        final FrameParams p = new FrameParams();
        final float clampedStrength = clamp(
                strengthPct,
                SpatialDisplayBridge.MIN_DEPTH_STRENGTH_PCT,
                SpatialDisplayBridge.MAX_DEPTH_STRENGTH_PCT);
        p.maxDisparityUv = 0.005f + (clampedStrength / 100.0f) * 0.017f;
        p.convergenceDepth = DEFAULT_CONVERGENCE_DEPTH;

        // Forward motion in CaptureGlRenderer (prevUv - currUv) produces negative radial divergence.
        p.fwdExpansion = clamp(-(sx + sy) * 0.5f, 0.0f, 0.12f);
        p.foeX = 0.5f - clamp(tx / Math.max(p.fwdExpansion, 0.015f), -0.28f, 0.28f);
        p.horizonV = 0.52f - clamp(ty * 3.5f, -0.14f, 0.14f);
        p.steerShiftX = clamp(-tx * 0.8f, -0.06f, 0.06f);

        if (zipDepthMode == SpatialDisplayBridge.ZIP_DEPTH_OFF
                || zipDepthMode == SpatialDisplayBridge.ZIP_DEPTH_STANDARD) {
            p.carWeight = 0.0f;
            p.playerWeight = 0.0f;
            p.fwdMotionWeight = 0.0f;
            p.groundWeight = 0.0f;
            return p;
        }

        // ZIP_DEPTH_GTA: classify driving vs on-foot vs cutscenes/pans smoothly with hysteresis.
        float targetCar = autoCarEma;
        float targetPlayer = autoPlayerEma;

        if (tinyFlowRgba != null && flowW > 0 && flowH > 0
                && tinyFlowRgba.length >= flowW * flowH * 4 && maxUv > 0.0f) {
            double flankSum = 0.0;
            int flankN = 0;

            double carSum = 0.0;
            int carQuiet = 0;
            int carN = 0;

            double playerSum = 0.0;
            int playerQuiet = 0;
            int playerN = 0;

            int upperQuiet = 0;
            int upperN = 0;

            for (int y = 0; y < flowH; y++) {
                final float v = (y + 0.5f) / flowH;
                for (int x = 0; x < flowW; x++) {
                    final float u = (x + 0.5f) / flowW;
                    if (isHudZone(u, v)) continue;
                    final int off = (y * flowW + x) * 4;
                    final float conf = (tinyFlowRgba[off + 3] & 0xFF) / 255.0f;
                    if (conf < 0.20f) continue;

                    final float vx = (((tinyFlowRgba[off] & 0xFF) / 255.0f) - CENTER_NORM) * 2.0f * maxUv;
                    final float vy = (((tinyFlowRgba[off + 1] & 0xFF) / 255.0f) - CENTER_NORM) * 2.0f * maxUv;
                    final float speed = (float) Math.hypot(vx, vy);

                    if (v < 0.34f && Math.abs(u - 0.5f) > 0.22f) {
                        flankSum += speed;
                        flankN++;
                    }
                    if (v >= 0.08f && v <= 0.36f && Math.abs(u - (0.5f + p.steerShiftX)) < 0.17f) {
                        carSum += speed;
                        if (speed < 0.008f) carQuiet++;
                        carN++;
                    }
                    if (v >= 0.04f && v <= 0.52f && Math.abs(u - 0.48f) < 0.09f) {
                        playerSum += speed;
                        if (speed < 0.008f) playerQuiet++;
                        playerN++;
                    }
                    if (v >= 0.36f && v <= 0.52f && Math.abs(u - 0.48f) < 0.08f) {
                        if (speed < 0.008f) upperQuiet++;
                        upperN++;
                    }
                }
            }

            final float flankSpeed = flankN > 0 ? (float) (flankSum / flankN) : 0.0f;
            final float carSpeed = carN > 0 ? (float) (carSum / carN) : 0.0f;
            final float carQuietRatio = carN > 0 ? (float) carQuiet / carN : 0.0f;
            final float playerQuietRatio = playerN > 0 ? (float) playerQuiet / playerN : 0.0f;
            final float upperQuietRatio = upperN > 0 ? (float) upperQuiet / upperN : 0.0f;

            final boolean movingForward = (p.fwdExpansion > 0.006f) || (flankSpeed > 0.006f);
            final boolean wideStationaryCar = carQuietRatio > 0.45f
                    && (flankSpeed <= 0.003f || carSpeed < flankSpeed * 0.72f);
            final boolean tallStationaryPlayer = playerQuietRatio > 0.45f && upperQuietRatio > 0.50f;

            if (movingForward && wideStationaryCar && !(tallStationaryPlayer && p.fwdExpansion < 0.009f)) {
                targetCar = 1.0f;
                targetPlayer = 0.0f;
            } else if (tallStationaryPlayer && (!movingForward || p.fwdExpansion < 0.010f)) {
                targetCar = 0.10f;
                targetPlayer = 1.0f;
            } else if (movingForward) {
                targetCar = 0.85f;
                targetPlayer = 0.15f;
            } else {
                // Cutscenes, menus, or camera pans: relax ego priors to avoid artificial foreground bumps.
                targetCar = 0.20f;
                targetPlayer = 0.20f;
            }
        }

        autoCarEma = smoothHysteresis(autoCarEma, targetCar);
        autoPlayerEma = smoothHysteresis(autoPlayerEma, targetPlayer);

        p.carWeight = clamp(autoCarEma, 0.0f, 1.0f);
        p.playerWeight = clamp(autoPlayerEma, 0.0f, 1.0f);
        p.fwdMotionWeight = clamp(0.65f + 0.35f * p.carWeight, 0.0f, 1.0f);
        p.groundWeight = clamp(0.55f + 0.45f * p.carWeight, 0.0f, 1.0f);
        return p;
    }

    private static float smoothHysteresis(float current, float target) {
        final float alpha = (target > current) ? 0.12f : 0.06f;
        return current * (1.0f - alpha) + target * alpha;
    }

    /**
     * Computes the horizontal source-UV coordinate for stereo DIBR sampling at {@code outUvX}
     * ({@code eyeSign = -1} left eye, {@code +1} right eye) with border pop-out comfort tapering.
     */
    static float computeStereoSampleUvX(
            float outUvX,
            float eyeSign,
            float depth01,
            float hudWeight,
            float maxDispUv,
            float convDepth) {
        final float edgeFade = smoothstep(0.0f, 0.08f, outUvX) * smoothstep(1.0f, 0.92f, outUvX);
        float p = depth01 - convDepth;
        if (p > 0.0f) {
            p *= edgeFade;
        }
        final float disp = eyeSign * maxDispUv * p * (1.0f - clamp(hudWeight, 0.0f, 1.0f));
        return clamp(outUvX + disp, 0.0f, 1.0f);
    }

    /** Exact IEEE-754 float32 -> float16 bit representation (for GL_R16F texture uploads). */
    static short floatToHalf(float val) {
        if (!Float.isFinite(val)) return 0;
        final int fbits = Float.floatToIntBits(val);
        final int sign = (fbits >>> 16) & 0x8000;
        final int mant = fbits & 0x007FFFFF;
        final int exp = (fbits >>> 23) & 0xFF;

        if (exp == 0) return (short) sign;
        int newExp = exp - 112;
        if (newExp >= 31) return (short) (sign | 0x7BFF);
        if (newExp <= 0) {
            if (newExp < -10) return (short) sign;
            int m = (mant | 0x00800000) >>> (1 - newExp);
            if ((m & 0x00001000) != 0) m += 0x00002000;
            return (short) (sign | (m >>> 13));
        }
        int roundMant = mant + 0x00001000;
        if ((roundMant & 0x00800000) != 0) {
            roundMant = 0;
            newExp++;
            if (newExp >= 31) return (short) (sign | 0x7BFF);
        }
        return (short) (sign | (newExp << 10) | (roundMant >>> 13));
    }

    static boolean isHudZone(float u, float vGl) {
        return (u < 0.24f && vGl < 0.28f) || (u > 0.77f && vGl > 0.78f);
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        final float t = clamp((x - edge0) / (edge1 - edge0), 0.0f, 1.0f);
        return t * t * (3.0f - 2.0f * t);
    }

    private static float clamp(float val, float min, float max) {
        return Math.max(min, Math.min(max, val));
    }
}
