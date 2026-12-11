package ru.shrinkingworld;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ShrinkingWorldModTest {
    @Test
    void ceilingMovesAtConfiguredIntervalsAndStopsAtBottom() {
        long interval = 1_200L;
        assertEquals(319, ShrinkingWorldMod.heightAt(0L, interval));
        assertEquals(319, ShrinkingWorldMod.heightAt(1_199L, interval));
        assertEquals(318, ShrinkingWorldMod.heightAt(1_200L, interval));
        assertEquals(0, ShrinkingWorldMod.heightAt(319L * interval, interval));
        assertEquals(-64, ShrinkingWorldMod.heightAt(383L * interval, interval));
        assertEquals(-64, ShrinkingWorldMod.heightAt(900_000L, interval));
    }

    @Test
    void intervalCanBeConfiguredWithoutChangingStartingOrEndingHeight() {
        assertEquals(318, ShrinkingWorldMod.heightAt(20L, 20L));
        assertEquals(319, ShrinkingWorldMod.heightAt(19L, 20L));
        assertEquals(-64, ShrinkingWorldMod.heightAt(383L * 40L, 40L));
    }

    @Test
    void chunkDiscoveryRadiusTracksViewDistanceWithSafetyMargin() {
        assertEquals(12, ShrinkingWorldMod.chunkDiscoveryRadius(10));
        assertEquals(14, ShrinkingWorldMod.chunkDiscoveryRadius(12));
        assertEquals(34, ShrinkingWorldMod.chunkDiscoveryRadius(32));
        assertEquals(8, ShrinkingWorldMod.chunkDiscoveryRadius(4));
    }

    @Test
    void hudUsesReferenceColorStages() {
        assertEquals(0x55FF55, ShrinkingWorldMod.colorForHeight(310));
        assertEquals(0x55FF55, ShrinkingWorldMod.colorForHeight(230));
        assertEquals(0xFFFF55, ShrinkingWorldMod.colorForHeight(168));
        assertEquals(0xFFAA00, ShrinkingWorldMod.colorForHeight(121));
        assertEquals(0xFFAA00, ShrinkingWorldMod.colorForHeight(77));
        assertEquals(0xFF5555, ShrinkingWorldMod.colorForHeight(32));
        assertEquals(0xFF5555, ShrinkingWorldMod.colorForHeight(-64));
    }
}
