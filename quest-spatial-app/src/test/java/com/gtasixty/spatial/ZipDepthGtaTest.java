package com.gtasixty.spatial;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Pure-JVM unit tests for ZipDepth inverse-depth normalization, OpenGL Y-flip orientation,
 * GTA-specific car/player/forward-motion enhancement, and stereoscopic DIBR disparity polarity.
 */
public class ZipDepthGtaTest {

    @Test
    public void floatToHalf_convertsKeyValuesAccurately() {
        assertEquals((short) 0x0000, GtaDepthEnhancer.floatToHalf(0.0f));
        assertEquals((short) 0x3800, GtaDepthEnhancer.floatToHalf(0.5f));
        assertEquals((short) 0x3C00, GtaDepthEnhancer.floatToHalf(1.0f));
        assertEquals((short) 0xBC00, GtaDepthEnhancer.floatToHalf(-1.0f));
        assertEquals((short) 0x7BFF, GtaDepthEnhancer.floatToHalf(100000.0f));
        assertEquals((short) 0x0000, GtaDepthEnhancer.floatToHalf(Float.NaN));
    }

    @Test
    public void normalizeInverseDepth_flipsYIgnoresHudAndResetsOnCut() {
        final int w = GtaDepthEnhancer.MODEL_W;
        final int h = GtaDepthEnhancer.MODEL_H;
        final float[] rawTopDown = new float[w * h];
        final short[] outHalf = new short[w * h];
        final byte[] outU8 = new byte[w * h];

        // Top-down: row 0 is sky (far = 0.2), bottom rows are near road (1.2).
        for (int row = 0; row < h; row++) {
            float val = (row < h / 2) ? 0.2f : 1.2f;
            for (int col = 0; col < w; col++) {
                float u = (col + 0.5f) / w;
                float vGl = 1.0f - (row + 0.5f) / h;
                // Inject extreme HUD outlier inside bottom-left minimap and top-right HUD.
                if (GtaDepthEnhancer.isHudZone(u, vGl)) {
                    rawTopDown[row * w + col] = (u < 0.5f) ? 999.0f : -999.0f;
                } else {
                    rawTopDown[row * w + col] = val;
                }
            }
        }

        GtaDepthEnhancer enhancer = new GtaDepthEnhancer();
        enhancer.normalizeInverseDepth(rawTopDown, w, h, outHalf, outU8);

        // OpenGL row 0 is bottom of frame (near road -> ~255), top row h-1 is sky (far -> ~0).
        int glBottomCenter = outU8[10 * w + (w / 2)] & 0xFF;
        int glTopCenter = outU8[(h - 10) * w + (w / 2)] & 0xFF;
        assertTrue("Bottom road should be near (~255), got " + glBottomCenter, glBottomCenter > 220);
        assertTrue("Top sky should be far (~0), got " + glTopCenter, glTopCenter < 35);

        // Small frame change should smooth via EMA rather than jumping immediately.
        float[] shifted = new float[w * h];
        for (int row = 0; row < h; row++) {
            float val = (row < h / 2) ? 0.4f : 1.4f;
            for (int col = 0; col < w; col++) {
                shifted[row * w + col] = val;
            }
        }
        enhancer.normalizeInverseDepth(shifted, w, h, outHalf, outU8);
        int smoothedTop = outU8[(h - 10) * w + (w / 2)] & 0xFF;
        assertTrue("EMA smoothing should keep gradual shift bounded", smoothedTop > 10 && smoothedTop < 120);

        // Large scene cut should snap immediately so new scene spans [0..255].
        float[] cutScene = new float[w * h];
        for (int row = 0; row < h; row++) {
            float val = (row < h / 2) ? 10.0f : 20.0f;
            for (int col = 0; col < w; col++) {
                cutScene[row * w + col] = val;
            }
        }
        enhancer.normalizeInverseDepth(cutScene, w, h, outHalf, outU8);
        int cutBottom = outU8[10 * w + (w / 2)] & 0xFF;
        int cutTop = outU8[(h - 10) * w + (w / 2)] & 0xFF;
        assertTrue("Scene cut bottom should snap near 255, got " + cutBottom, cutBottom > 220);
        assertTrue("Scene cut top should snap near 0, got " + cutTop, cutTop < 35);
    }

    @Test
    public void normalizeInverseDepth_expandsSkewedOutdoorMidgroundWhileAnchoringSky() {
        final int w = GtaDepthEnhancer.MODEL_W;
        final int h = GtaDepthEnhancer.MODEL_H;
        final float[] skewed = new float[w * h];
        final short[] outHalf = new short[w * h];
        final byte[] outU8 = new byte[w * h];

        // Realistic outdoor 1/Z skew:
        // - Top 35% sky: 0.03
        // - Next 35% distant buildings/trees: 0.08
        // - Next 15% midground traffic/road: 0.16
        // - Bottom 15% close bumper/asphalt: 0.95
        for (int row = 0; row < h; row++) {
            float frac = (float) row / h;
            float val;
            if (frac < 0.35f) {
                val = 0.03f;
            } else if (frac < 0.70f) {
                val = 0.08f;
            } else if (frac < 0.85f) {
                val = 0.16f;
            } else {
                val = 0.95f;
            }
            for (int col = 0; col < w; col++) {
                skewed[row * w + col] = val;
            }
        }

        GtaDepthEnhancer enhancer = new GtaDepthEnhancer();
        enhancer.normalizeInverseDepth(skewed, w, h, outHalf, outU8);

        int skyGlRow = h - 8;
        int treesGlRow = (int) (h * 0.45f);
        int midTrafficGlRow = (int) (h * 0.22f);
        int nearRoadGlRow = 6;

        int sky = outU8[skyGlRow * w + (w / 2)] & 0xFF;
        int trees = outU8[treesGlRow * w + (w / 2)] & 0xFF;
        int midTraffic = outU8[midTrafficGlRow * w + (w / 2)] & 0xFF;
        int nearRoad = outU8[nearRoadGlRow * w + (w / 2)] & 0xFF;

        // Pure linear [0.03..0.95] would crush trees (0.08 -> ~14) and midTraffic (0.16 -> ~36).
        // CDF-blended normalization keeps sky anchored near 0 while expanding trees & midground traffic!
        assertTrue("Sky must stay anchored near 0, got " + sky, sky < 20);
        assertTrue("Trees/buildings should expand well above linear (~14), got " + trees, trees > 55);
        assertTrue("Midground traffic should reach near screen convergence (~115+), got " + midTraffic, midTraffic > 105);
        assertTrue("Near road should reach foreground (>230), got " + nearRoad, nearRoad > 230);
    }

    @Test
    public void analyzeGtaFrame_detectsDrivingOnFootSteeringAndPureModes() {
        final int w = 32;
        final int h = 18;
        final float maxUv = 0.20f;
        byte[] drivingFlow = encodeFlowGrid(w, h, maxUv, (u, v) -> {
            // Ego car center (v in [0.08, 0.36], |u - 0.5| < 0.17) stays stationary
            if (v >= 0.08f && v <= 0.36f && Math.abs(u - 0.5f) < 0.17f) {
                return new float[]{0.0f, 0.0f, 0.95f};
            }
            // Lower flanks stream rapidly past
            if (v < 0.34f && Math.abs(u - 0.5f) > 0.22f) {
                return new float[]{0.05f * (u < 0.5f ? 1f : -1f), 0.04f, 0.95f};
            }
            return new float[]{-0.04f * (u - 0.5f), -0.04f * (v - 0.5f), 0.9f};
        });

        GtaDepthEnhancer enhancer = new GtaDepthEnhancer();
        GtaDepthEnhancer.FrameParams driveP = null;
        for (int i = 0; i < 20; i++) {
            // Steering right -> pan tx = -0.03, forward expansion sx = sy = -0.04
            driveP = enhancer.analyzeGtaFrame(
                    SpatialDisplayBridge.ZIP_DEPTH_GTA, 60,
                    -0.03f, 0.01f, -0.04f, -0.04f,
                    drivingFlow, w, h, maxUv);
        }
        assertNotNull(driveP);
        assertTrue("GTA Auto should boost driving weight, got " + driveP.carWeight, driveP.carWeight > 0.80f);
        assertTrue("GTA Auto should suppress player weight while driving, got " + driveP.playerWeight, driveP.playerWeight < 0.20f);
        assertTrue("Steering right should shift FOE right (>0.5), got " + driveP.foeX, driveP.foeX > 0.5f);
        assertTrue("Steering right should shift hood prior right (>0), got " + driveP.steerShiftX, driveP.steerShiftX > 0.0f);
        assertEquals(0.04f, driveP.fwdExpansion, 1e-4f);

        // Transition to on-foot walking: tall narrow player quiet, flanks slow
        byte[] footFlow = encodeFlowGrid(w, h, maxUv, (u, v) -> {
            if (v >= 0.04f && v <= 0.52f && Math.abs(u - 0.48f) < 0.09f) {
                return new float[]{0.0f, 0.0f, 0.95f};
            }
            return new float[]{0.002f, 0.001f, 0.9f};
        });
        GtaDepthEnhancer.FrameParams footP = null;
        for (int i = 0; i < 40; i++) {
            footP = enhancer.analyzeGtaFrame(
                    SpatialDisplayBridge.ZIP_DEPTH_GTA, 60,
                    0.0f, 0.0f, -0.002f, -0.002f,
                    footFlow, w, h, maxUv);
        }
        assertNotNull(footP);
        assertTrue("GTA Auto should transition to on-foot weight, got " + footP.playerWeight, footP.playerWeight > 0.75f);
        assertTrue("GTA Auto should decay car weight on foot, got " + footP.carWeight, footP.carWeight < 0.30f);

        // Standard ZipDepth mode must zero all GTA priors
        GtaDepthEnhancer.FrameParams stdP = enhancer.analyzeGtaFrame(
                SpatialDisplayBridge.ZIP_DEPTH_STANDARD, 80,
                0.02f, -0.01f, -0.05f, -0.05f,
                drivingFlow, w, h, maxUv);
        assertEquals(0.0f, stdP.carWeight, 1e-6f);
        assertEquals(0.0f, stdP.playerWeight, 1e-6f);
        assertEquals(0.0f, stdP.fwdMotionWeight, 1e-6f);
        assertEquals(0.0f, stdP.groundWeight, 1e-6f);
        // Direct-mode optical-flow scale (maxUv = 0.08f) must also classify GTA driving cleanly.
        byte[] directDrivingFlow = encodeFlowGrid(w, h, 0.08f, (u, v) -> {
            if (v >= 0.08f && v <= 0.36f && Math.abs(u - 0.5f) < 0.17f) {
                return new float[]{0.0f, 0.0f, 0.95f};
            }
            if (v < 0.34f && Math.abs(u - 0.5f) > 0.22f) {
                return new float[]{0.03f * (u < 0.5f ? 1f : -1f), 0.025f, 0.95f};
            }
            return new float[]{-0.03f * (u - 0.5f), -0.03f * (v - 0.5f), 0.9f};
        });
        GtaDepthEnhancer directEnhancer = new GtaDepthEnhancer();
        GtaDepthEnhancer.FrameParams directDriveP = null;
        for (int i = 0; i < 20; i++) {
            directDriveP = directEnhancer.analyzeGtaFrame(
                    SpatialDisplayBridge.ZIP_DEPTH_GTA, 70,
                    -0.025f, 0.005f, -0.03f, -0.03f,
                    directDrivingFlow, w, h, 0.08f);
        }
        assertNotNull(directDriveP);
        assertTrue("Direct maxUv=0.08 GTA driving should boost carWeight", directDriveP.carWeight > 0.80f);
        assertTrue("Direct maxUv=0.08 steering right should shift FOE right", directDriveP.foeX > 0.5f);
    }

    @Test
    public void stereoDisparity_matchesCrossedNearAndUncrossedFarOpticsAndPinsHud() {
        final float maxDisp = 0.020f;
        final float conv = GtaDepthEnhancer.DEFAULT_CONVERGENCE_DEPTH;
        final float center = 0.50f;

        // Near object (d = 0.95 > conv): Left Eye samples left of output (appears shifted right),
        // Right Eye samples right of output (appears shifted left) => crossed pop-out.
        float leftNearSample = GtaDepthEnhancer.computeStereoSampleUvX(center, -1.0f, 0.95f, 0.0f, maxDisp, conv);
        float rightNearSample = GtaDepthEnhancer.computeStereoSampleUvX(center, 1.0f, 0.95f, 0.0f, maxDisp, conv);
        assertTrue("Near object Left Eye sample should be < center", leftNearSample < center);
        assertTrue("Near object Right Eye sample should be > center", rightNearSample > center);

        // Far object (d = 0.05 < conv): Left Eye samples right of output (appears shifted left),
        // Right Eye samples left of output (appears shifted right) => uncrossed depth behind screen.
        float leftFarSample = GtaDepthEnhancer.computeStereoSampleUvX(center, -1.0f, 0.05f, 0.0f, maxDisp, conv);
        float rightFarSample = GtaDepthEnhancer.computeStereoSampleUvX(center, 1.0f, 0.05f, 0.0f, maxDisp, conv);
        assertTrue("Far object Left Eye sample should be > center", leftFarSample > center);
        assertTrue("Far object Right Eye sample should be < center", rightFarSample < center);

        // HUD element (hudWeight = 1.0): zero parallax regardless of depth.
        assertEquals(center, GtaDepthEnhancer.computeStereoSampleUvX(center, -1.0f, 0.95f, 1.0f, maxDisp, conv), 1e-6f);
        assertEquals(center, GtaDepthEnhancer.computeStereoSampleUvX(center, 1.0f, 0.05f, 1.0f, maxDisp, conv), 1e-6f);
    }

    private interface FlowSampleFn {
        float[] sample(float u, float v);
    }

    private static byte[] encodeFlowGrid(int w, int h, float maxUv, FlowSampleFn fn) {
        byte[] buf = new byte[w * h * 4];
        for (int y = 0; y < h; y++) {
            float v = (y + 0.5f) / h;
            for (int x = 0; x < w; x++) {
                float u = (x + 0.5f) / w;
                float[] vc = fn.sample(u, v);
                int r = Math.max(0, Math.min(255, Math.round(((vc[0] / maxUv) * 0.5f + (128.0f / 255.0f)) * 255.0f)));
                int g = Math.max(0, Math.min(255, Math.round(((vc[1] / maxUv) * 0.5f + (128.0f / 255.0f)) * 255.0f)));
                int a = Math.max(0, Math.min(255, Math.round(vc[2] * 255.0f)));
                int off = (y * w + x) * 4;
                buf[off] = (byte) r;
                buf[off + 1] = (byte) g;
                buf[off + 2] = 0;
                buf[off + 3] = (byte) a;
            }
        }
        return buf;
    }
}
