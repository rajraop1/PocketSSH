package com.pocketssh.app.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class ThroughputGraphViewTest {
    @Test
    public void readableScaleUsesNiceCeilingsAndMinimum() {
        assertEquals(2_000L, ThroughputGraphView.chooseReadableScale(0L));
        assertEquals(2_000L, ThroughputGraphView.chooseReadableScale(1_024L));
        assertEquals(2_000L, ThroughputGraphView.chooseReadableScale(2_000L));
        assertEquals(5_000L, ThroughputGraphView.chooseReadableScale(2_001L));
        assertEquals(10_000L, ThroughputGraphView.chooseReadableScale(9_999L));
        assertEquals(Long.MAX_VALUE, ThroughputGraphView.chooseReadableScale(Long.MAX_VALUE));
    }

    @Test
    public void yAxisTicksMatchAllFiveGridLines() {
        assertEquals(2_000L, ThroughputGraphView.axisTickValue(2_000L, 0));
        assertEquals(1_500L, ThroughputGraphView.axisTickValue(2_000L, 1));
        assertEquals(1_000L, ThroughputGraphView.axisTickValue(2_000L, 2));
        assertEquals(500L, ThroughputGraphView.axisTickValue(2_000L, 3));
        assertEquals(0L, ThroughputGraphView.axisTickValue(2_000L, 4));
    }

    @Test
    public void yAxisTicksDoNotOverflowAtLongMaximum() {
        long previous = Long.MAX_VALUE;
        for (int division = 0; division <= 4; division++) {
            long value = ThroughputGraphView.axisTickValue(Long.MAX_VALUE, division);
            assertTrue(value >= 0L);
            assertTrue(value <= previous);
            previous = value;
        }
        assertEquals(Long.MAX_VALUE, ThroughputGraphView.axisTickValue(Long.MAX_VALUE, 0));
        assertEquals(0L, ThroughputGraphView.axisTickValue(Long.MAX_VALUE, 4));
    }

    @Test
    public void axisUnitChangesAtDecimalBoundaries() {
        assertEquals(0, ThroughputGraphView.chooseAxisUnitIndex(999L));
        assertEquals(1, ThroughputGraphView.chooseAxisUnitIndex(1_000L));
        assertEquals(1, ThroughputGraphView.chooseAxisUnitIndex(999_999L));
        assertEquals(2, ThroughputGraphView.chooseAxisUnitIndex(1_000_000L));
        assertEquals(6, ThroughputGraphView.chooseAxisUnitIndex(Long.MAX_VALUE));
    }

    @Test(expected = IllegalArgumentException.class)
    public void yAxisRejectsInvalidDivision() {
        ThroughputGraphView.axisTickValue(2_000L, 5);
    }
}
