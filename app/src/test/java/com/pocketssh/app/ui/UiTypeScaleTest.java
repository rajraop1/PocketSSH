package com.pocketssh.app.ui;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

public final class UiTypeScaleTest {
    @Test
    public void approvedScaleKeepsSmallTextReadable() {
        assertTrue(UiTypeScale.NAVIGATION >= 12f);
        assertTrue(UiTypeScale.CAPTION >= 13f);
        assertTrue(UiTypeScale.GRAPH_AXIS >= 12f);
        assertTrue(UiTypeScale.BODY >= 16f);
        assertTrue(UiTypeScale.ACTION >= 16f);
        assertTrue(UiTypeScale.INPUT >= 16f);
    }

    @Test
    public void approvedScaleKeepsClearHierarchy() {
        assertTrue(UiTypeScale.PAGE_TITLE > UiTypeScale.STATUS);
        assertTrue(UiTypeScale.STATUS > UiTypeScale.SECTION);
        assertTrue(UiTypeScale.SECTION > UiTypeScale.BODY);
        assertTrue(UiTypeScale.BODY > UiTypeScale.CAPTION);
    }
}
