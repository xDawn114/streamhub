package com.limelight.streamhub;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class HubAuroraPolicyTest {
    @Test public void travelUsesSpeedAndLoopsWithoutGeometryJump() {
        assertTrue(HubAurora.phaseRate(1) > 4 * HubAurora.phaseRate(0));
        assertEquals(0f, HubAurora.motionEnvelope(0), 0f);
        assertEquals(1f, HubAurora.motionEnvelope(1), 0f);
        var tracks = new HubAurora.Tracks();
        tracks.at(0, true, .78f);
        float baseX = tracks.shape[0][0], secondX = tracks.shape[1][0], baseGain = tracks.gain[0];
        tracks.at(4.55f, true, .78f);
        assertTrue(Math.abs(baseX - tracks.shape[0][0]) > 35);
        tracks.at(1.4f, true, .78f);
        assertTrue(Math.abs(secondX - tracks.shape[1][0]) > 35);
        tracks.at(6.2831855f, true, .78f);
        assertEquals(baseX, tracks.shape[0][0], .001f);
        assertEquals(baseGain, tracks.gain[0], .001f);
        tracks.at(0, true, 0);
        assertEquals(0f, tracks.gain[0], 0f);
    }

    @Test public void edgeGlowsOutsideTheHitAreaAndFadesAt72Dp() {
        float near = HubEdge.proximity(40, 20, 140, 60, 30, 40, 72);
        float far = HubEdge.proximity(40, 20, 140, 60, -20, 40, 72);
        assertTrue(near > .9f && far > 0f && far < near);
        assertEquals(0f, HubEdge.proximity(40, 20, 140, 60, -32, 40, 72), 0f);
        assertEquals(1f, HubEdge.proximity(40, 20, 140, 60, 80, 40, 72), 0f);
    }
    @Test public void backgroundPositionsExcludePointerAndPulseSettles() {
        assertEquals(0, HubOptics.DEFAULT.location);
        assertEquals("中心柔光", HubOptics.LOCATIONS[0]);
        assertEquals(5, HubOptics.locationAt(4));
        assertEquals(6, HubOptics.locationAt(5));
        assertEquals(7, HubOptics.locationAt(6));
        assertEquals("对角双星", HubOptics.LOCATIONS[4]);
        assertEquals("自定义", HubOptics.LOCATIONS[5]);
        assertEquals(.5f, HubOptics.DEFAULT.anchorX(), 0f);
        assertEquals(.5f, HubOptics.DEFAULT.anchorY(), 0f);
        assertEquals(1f, HubAurora.pointerOpacity(0), 0f);
        assertEquals(.5f, HubAurora.pointerOpacity(260), 0f);
        assertEquals(0f, HubAurora.pointerOpacity(520), 0f);
        assertEquals(0f, HubAurora.pointerOpacity(5000), 0f);
    }
    @Test public void onlyVisibleAcceleratedIdleManagementCanAnimate() {
        assertTrue(HubAurora.shouldAnimate(33, true, true, true, false, false, false));
        assertFalse(HubAurora.shouldAnimate(32, true, true, true, false, false, false));
        assertFalse(HubAurora.shouldAnimate(33, false, true, true, false, false, false));
        assertFalse(HubAurora.shouldAnimate(33, true, false, true, false, false, false));
        assertFalse(HubAurora.shouldAnimate(33, true, true, false, false, false, false));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, true, false, false));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, false, true, false));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, false, false, true));
    }

    @Test public void modeAndMasterSwitchDoNotOverrideSafetyGates() {
        assertTrue(HubAurora.shouldAnimate(33, true, true, true, false, false, false, true, 2, 9000, true));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, false, false, true, true, 2, 9000, true));
        assertTrue(HubAurora.shouldAnimate(33, true, true, true, false, false, false, true, 0, 9000));
        assertTrue(HubAurora.shouldAnimate(33, true, true, true, false, false, false, true, 1, 2799));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, false, false, false, true, 1, 2800));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, false, false, false, true, 2, 0));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, false, false, false, false, 0, 0));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, true, false, false, true, 0, 0));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, false, true, false, true, 0, 0));
        assertFalse(HubAurora.shouldAnimate(33, true, true, true, false, false, true, true, 0, 0));
        assertFalse(HubAurora.shouldAnimate(33, true, false, true, false, false, false, true, 0, 0));
    }
}
