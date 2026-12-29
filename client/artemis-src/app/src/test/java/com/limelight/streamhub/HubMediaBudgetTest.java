package com.limelight.streamhub;

import org.junit.Test;
import static org.junit.Assert.*;

public final class HubMediaBudgetTest {
    private static final int BLOCK = 256 * 1024;
    private final HubMediaBudget budget = new HubMediaBudget();
    private final HubNetworkLadder live = budget.start("pc-wifi-remote", 32000, 0);

    @Test public void healthyStreamAndRenderingLoadDoNotThrottleTransfers() {
        budget.sample(live, 0, 0, 20, 15);
        budget.sample(live, 1000, 0, 0, 0);
        assertEquals(0, budget.fileDelay(1000, BLOCK));
        assertEquals(0, budget.fileDelay(1000, BLOCK));
    }

    @Test public void rateUsesBytesAndIncludesTimeSpentWaitingForHost() {
        budget.sample(live, 1000, 2, 100, 20);
        assertEquals(0, budget.fileDelay(1010, BLOCK));
        assertEquals(65, budget.fileDelay(1070, BLOCK / 2));
        assertEquals(63, budget.fileDelay(1135, BLOCK));
        assertEquals(0, budget.fileDelay(1500, BLOCK));
    }

    @Test public void severeLossThenHighRttAndGradualRecovery() {
        budget.sample(live, 1000, 8, 100, 12);
        assertEquals(0, budget.fileDelay(1000, BLOCK));
        assertEquals(250, budget.fileDelay(1000, BLOCK));
        budget.sample(live, 2000, 0, 0, 300);
        assertEquals(0, budget.fileDelay(2000, BLOCK));
        assertEquals(500, budget.fileDelay(2000, BLOCK));
        for (int i = 1; i <= 9; i++) {
            long now = 2000 + i * 1000;
            budget.sample(live, now, 0, 60, 12);
            assertEquals(0, budget.fileDelay(now, BLOCK));
            assertEquals(new int[]{500,250,125,0}[i / 3], budget.fileDelay(now, BLOCK));
        }
    }

    @Test public void partialRecoveryKeepsTheReservationAtTheNewRate() {
        budget.sample(live, 0, 8, 100, 15);
        budget.sample(live, 1000, 8, 100, 15);
        budget.sample(live, 2000, 0, 60, 15);
        budget.sample(live, 3000, 0, 60, 15);
        assertEquals(0, budget.fileDelay(3600, BLOCK));
        assertEquals(450, budget.fileDelay(3650, BLOCK));
        // The second block is already scheduled for 4100 when the rate changes.
        budget.sample(live, 4000, 0, 60, 15);
        assertEquals(450, budget.fileDelay(4150, BLOCK));

        budget.sample(live, 5000, 0, 60, 15);
        budget.sample(live, 6000, 0, 60, 15);
        assertEquals(0, budget.fileDelay(6800, BLOCK));
        assertEquals(200, budget.fileDelay(6850, BLOCK));
        budget.sample(live, 7000, 0, 60, 15);
        assertEquals(200, budget.fileDelay(7100, BLOCK));
    }

    @Test public void stoppedAndExpiredSamplesStopThrottling() {
        budget.sample(live, 1000, 8, 100, 12);
        budget.fileDelay(9000, BLOCK);
        assertEquals(0, budget.fileDelay(9001, BLOCK));
        budget.sample(live, 10000, 8, 100, 12);
        budget.fileDelay(10000, BLOCK);
        budget.stop(live);
        budget.sample(live, 10001, 8, 100, 500);
        assertEquals(0, budget.fileDelay(10001, BLOCK));
        assertEquals(0, budget.fileDelay(10001, BLOCK));
    }

    @Test public void retiredStreamCannotSlowOrStopReplacement() {
        HubNetworkLadder next = budget.start("next", 32000, 1000);
        budget.sample(live, 1100, 10, 100, 300);
        assertEquals(0, budget.fileDelay(1101, BLOCK));
        assertEquals(0, budget.fileDelay(1102, BLOCK));
        budget.stop(live);
        budget.sample(next, 1200, 2, 100, 30);
        assertEquals(0, budget.fileDelay(1200, BLOCK));
        assertEquals(125, budget.fileDelay(1200, BLOCK));
    }

    private void reserveTwoBlocks() {
        budget.sample(live, 0, 10, 100, 30);
        budget.sample(live, 1000, 10, 100, 30);
        assertEquals(0, budget.fileDelay(1000, BLOCK));
        assertEquals(500, budget.fileDelay(1000, BLOCK));
    }

    @Test public void earlyWakeKeepsTheOriginalDeadlineThroughPartialRecovery() {
        reserveTwoBlocks();
        for (int i = 1; i <= 3; i++) budget.sample(live, 1000 + i * 100, 0, 60, 15);
        assertFalse(budget.fileSlotReady(1300, BLOCK));
        assertFalse(budget.fileSlotReady(1499, BLOCK));
        assertTrue(budget.fileSlotReady(1500, BLOCK));
        assertEquals(500, budget.fileDelay(1500, BLOCK));
        assertEquals(250, budget.fileDelay(2000, BLOCK));
    }

    @Test public void replacementChargesOnlyItsOwnFirstBlock() {
        reserveTwoBlocks();
        HubNetworkLadder next = budget.start("next", 32000, 1010);
        budget.sample(next, 1020, 2, 100, 30);
        budget.stop(live);
        assertTrue(budget.fileSlotReady(1020, BLOCK / 2));
        assertEquals(63, budget.fileDelay(1020, BLOCK));
    }

    @Test public void cancelledReservationPreservesJustThePreviousDeadline() {
        reserveTwoBlocks();
        assertFalse(budget.fileSlotReady(1200, BLOCK));
        budget.cancelFileWait();
        assertEquals(300, budget.fileDelay(1200, BLOCK));
        budget.cancelFileWait();
        assertEquals(0, budget.fileDelay(1500, BLOCK));
    }

    @Test public void expiredSampleReleasesAnOutstandingWaitAtTheTtlBoundary() {
        budget.sample(live, 1000, 8, 100, 20);
        assertEquals(0, budget.fileDelay(8990, BLOCK));
        assertEquals(250, budget.fileDelay(8990, BLOCK));
        assertFalse(budget.fileSlotReady(9000, BLOCK));
        assertTrue(budget.fileSlotReady(9001, BLOCK));
        budget.sample(live, 9010, 8, 100, 20);
        assertEquals(0, budget.fileDelay(9010, BLOCK));
        assertEquals(250, budget.fileDelay(9010, BLOCK));
    }

    @Test public void completeRecoveryReleasesTheWaitWithoutClearingFreshPressure() {
        reserveTwoBlocks();
        for (int i = 1; i <= 9; i++) budget.sample(live, 1000 + i * 10, 0, 60, 15);
        budget.sample(live, 1100, 10, 100, 30);
        assertTrue(budget.fileSlotReady(1100, BLOCK));
        assertEquals(250, budget.fileDelay(1100, BLOCK));
    }

    private void degrade() {
        budget.sample(live, 0, 10, 100, 30);
        budget.sample(live, 5000, 10, 100, 30);
        assertEquals(32000, live.initialKbps());
        assertEquals(25000, live.recommendationKbps());
        budget.stop(live);
    }

    @Test public void sameRouteStartsLowerOnlyAfterSustainedLossThenRecovers() {
        degrade();
        HubNetworkLadder next = budget.start("pc-wifi-remote", 32000, 6000);
        assertEquals(25000, next.initialKbps());
        for (int i = 0; i <= 6; i++) budget.sample(next, 6000 + i * 5000L, 0, 120, 18);
        assertEquals(32000, next.recommendationKbps());
        assertEquals(32000, budget.start("pc-wifi-remote", 32000, 37000).initialKbps());
    }

    @Test public void newPathNeverInheritsReducedBitrate() {
        degrade();
        assertEquals(32000, budget.start("pc-usb-remote", 32000, 5100).initialKbps());
    }

    @Test public void newPresetNeverInheritsReducedBitrate() {
        degrade();
        assertEquals(28000, budget.start("pc-wifi-remote", 28000, 5100).initialKbps());
    }

    @Test public void manualAndUnknownPathsNeverInheritReducedBitrate() {
        HubNetworkLadder manual = budget.start("", 32000, 0);
        budget.sample(manual, 0, 10, 100, 30);
        budget.sample(manual, 5000, 10, 100, 30);
        assertEquals(32000, budget.start("", 32000, 6000).initialKbps());
    }

    @Test public void emptyTickCanCloseAPopulatedLossWindow() {
        budget.sample(live, 0, 10, 100, 30);
        budget.sample(live, 5000, 0, 0, 0);
        assertEquals(25000, live.recommendationKbps());
        budget.stop(live);
        assertEquals(25000, budget.start("pc-wifi-remote", 32000, 5001).initialKbps());
    }

    @Test public void emptyTickCanCloseTheFinalRecoveryWindow() {
        budget.sample(live, 0, 10, 100, 30);
        budget.sample(live, 5000, 10, 100, 30);
        for (int i = 6; i < 35; i++) budget.sample(live, i * 1000L, 0, 60, 15);
        assertEquals(25000, live.recommendationKbps());
        budget.sample(live, 35000, 0, 0, 0);
        assertEquals(32000, live.recommendationKbps());
        budget.stop(live);
        assertEquals(32000, budget.start("pc-wifi-remote", 32000, 35001).initialKbps());
    }

    @Test public void emptyTicksAloneDoNotRenewAdviceOrThrottleTransfers() {
        budget.sample(live, 0, 10, 100, 30);
        budget.sample(live, 5000, 10, 100, 30);
        for (int i = 6; i <= 14; i++) budget.sample(live, i * 1000L, 0, 0, 0);
        assertEquals(0, budget.fileDelay(14000, BLOCK));
        assertEquals(0, budget.fileDelay(14000, BLOCK));
        budget.stop(live);
        assertEquals(32000, budget.start("pc-wifi-remote", 32000, 125000).initialKbps());
    }

    @Test public void oldAdviceExpires() {
        degrade();
        assertEquals(32000, budget.start("pc-wifi-remote", 32000, 125000).initialKbps());
    }

    @Test public void inheritedRateRequiresNewEvidenceToCarryToAnotherReconnect() {
        degrade();
        HubNetworkLadder next = budget.start("pc-wifi-remote", 32000, 6000);
        assertEquals(25000, next.initialKbps());
        budget.sample(next, 7000, 0, 60, 20);
        budget.stop(next);
        budget.sample(live, 7500, 20, 60, 310);
        assertEquals(32000, budget.start("pc-wifi-remote", 32000, 8000).initialKbps());
    }

    private HubNetworkLadder lowerTabletRate() {
        HubNetworkLadder tablet = budget.start("tablet", 8000, 0);
        for (int i = 0; i <= 10; i++) budget.sample(tablet, i * 1000L, 6, 60, 35);
        assertEquals(4000, tablet.recommendationKbps());
        return tablet;
    }

    private void recoverOneStep(HubNetworkLadder tablet) {
        for (int i = 11; i <= 41; i++) budget.sample(tablet, i * 1000L, 0, 60, 35);
        assertEquals(6000, tablet.recommendationKbps());
    }

    @Test public void recoveryCannotReissueConsumedAdvice() {
        lowerTabletRate();
        HubNetworkLadder replacement = budget.start("tablet", 8000, 11000);
        assertEquals(4000, replacement.initialKbps());
        recoverOneStep(replacement);
        assertEquals(8000, budget.start("tablet", 8000, 42000).initialKbps());
    }

    @Test public void partialRecoveryRelaxesUnspentAdvice() {
        recoverOneStep(lowerTabletRate());
        assertEquals(6000, budget.start("tablet", 8000, 129999).initialKbps());
    }

    @Test public void partialRecoveryDoesNotExtendAdvice() {
        recoverOneStep(lowerTabletRate());
        assertEquals(8000, budget.start("tablet", 8000, 130000).initialKbps());
    }

    @Test public void lossWithoutRttBreaksHealthyStreakWithoutRenewingPressure() {
        HubNetworkLadder tablet = lowerTabletRate();
        budget.sample(tablet, 11000, 0, 60, 35);
        budget.sample(tablet, 12000, 0, 60, 35);
        budget.sample(tablet, 13000, 1, 60, 0);
        budget.sample(tablet, 14000, 0, 60, 35);
        assertEquals(0, budget.fileDelay(14000, BLOCK));
        assertEquals(500, budget.fileDelay(14000, BLOCK));
        for (int i = 15; i <= 22; i++) budget.sample(tablet, i * 1000L, 1, 60, 0);
        assertEquals(0, budget.fileDelay(22000, BLOCK));
        assertEquals(500, budget.fileDelay(22000, BLOCK));
        assertEquals(0, budget.fileDelay(22001, BLOCK));
    }

    @Test public void intermittentLossWithoutRttStillBreaksLossFreeInterval() {
        HubNetworkLadder tablet = lowerTabletRate();
        for (int i = 11; i <= 34; i++) budget.sample(tablet, i * 1000L, i % 2, 60, i % 2 == 1 ? 0 : 110);
        assertEquals(0, budget.fileDelay(34000, BLOCK));
        assertEquals(500, budget.fileDelay(34000, BLOCK));
    }

    @Test public void sustainedLossAtFloorRenewsTheLowerRate() {
        for (int round = 0; round < 3; round++) {
            long start = round * 6000L;
            HubNetworkLadder next = budget.start("tablet", 6000, start);
            assertEquals(round == 0 ? 6000 : 4000, next.initialKbps());
            budget.sample(next, start, 6, 60, 35);
            budget.sample(next, start + 5000, 6, 60, 35);
        }
    }

    @Test public void lossFreeHigherRttGraduallyReleasesReservationsWithoutRaisingBitrate() {
        budget.sample(live, 0, 10, 100, 30);
        budget.sample(live, 5000, 10, 100, 30);
        for (int i = 1; i <= 24; i++) {
            long now = 5000 + i * 1000L;
            budget.sample(live, now, 0, 60, 110);
            assertEquals(0, budget.fileDelay(now, BLOCK));
            assertEquals(new int[]{500, 250, 125, 0}[i / 8], budget.fileDelay(now, BLOCK));
        }
        assertEquals(25000, live.recommendationKbps());
    }

    @Test public void missingRttDoesNotProlongOldPressureButFreshLossStillCounts() {
        budget.sample(live, 0, 10, 100, 30);
        for (int i = 1; i <= 9; i++) budget.sample(live, i * 1000L, 0, 60, 0);
        assertEquals(0, budget.fileDelay(9000, BLOCK));
        assertEquals(0, budget.fileDelay(9000, BLOCK));
        budget.sample(live, 10000, 6, 60, 0);
        assertEquals(0, budget.fileDelay(10000, BLOCK));
        assertEquals(250, budget.fileDelay(10000, BLOCK));
    }

    @Test public void isolatedLossFreeTicksCannotReleasePersistentLoss() {
        budget.sample(live, 0, 10, 100, 30);
        budget.sample(live, 5000, 10, 100, 30);
        for (int i = 6; i <= 36; i++) budget.sample(live, i * 1000L, i % 2, 100, 110);
        assertEquals(0, budget.fileDelay(36000, BLOCK));
        assertEquals(500, budget.fileDelay(36000, BLOCK));
    }
}
