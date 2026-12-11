package ru.shrinkingworld;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ShrinkingWorldModTest {
    @Test
    void ceilingMovesOncePerTwelveHundredTicksAndStopsAtBottom() {
        assertEquals(319, ShrinkingWorldMod.heightAt(10_000L, 10_000L));
        assertEquals(319, ShrinkingWorldMod.heightAt(10_000L, 11_199L));
        assertEquals(318, ShrinkingWorldMod.heightAt(10_000L, 11_200L));
        assertEquals(0, ShrinkingWorldMod.heightAt(10_000L, 392_800L));
        assertEquals(-64, ShrinkingWorldMod.heightAt(10_000L, 469_600L));
        assertEquals(-64, ShrinkingWorldMod.heightAt(10_000L, 900_000L));
    }

    @Test
    void ceilingNeverMovesBeforeTheTimerStarts() {
        assertEquals(319, ShrinkingWorldMod.heightAt(-1L, 50_000L));
        assertEquals(319, ShrinkingWorldMod.heightAt(10_000L, 9_000L));
    }

    @Test
    void chunkDiscoveryCoversServerViewDistanceWithSafetyMargin() {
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
