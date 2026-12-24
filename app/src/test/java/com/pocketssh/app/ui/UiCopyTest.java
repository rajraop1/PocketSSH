package com.pocketssh.app.ui;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class UiCopyTest {
    @Test
    public void mainNavigationUsesFourShortLabels() {
        assertArrayEquals(
                new String[] {"Home", "Monitor", "Users", "Settings"},
                UiCopy.mainTabs());
    }

    @Test
    public void sshKeySummaryIsShortAndPluralized() {
        assertEquals("No SSH keys", UiCopy.sshKeySummary(0));
        assertEquals("1 SSH key", UiCopy.sshKeySummary(1));
        assertEquals("2 SSH keys", UiCopy.sshKeySummary(2));
    }

    @Test
    public void authenticationSummaryDistinguishesPasswordAndKeyOnlyAccounts() {
        assertEquals("No sign-in method", UiCopy.authenticationSummary(false, 0));
        assertEquals("Key only", UiCopy.authenticationSummary(false, 1));
        assertEquals("2 SSH keys", UiCopy.authenticationSummary(false, 2));
        assertEquals("Password only", UiCopy.authenticationSummary(true, 0));
        assertEquals("Password + 1 SSH key", UiCopy.authenticationSummary(true, 1));
        assertEquals("Password + 2 SSH keys", UiCopy.authenticationSummary(true, 2));
    }

    @Test(expected = IllegalArgumentException.class)
    public void sshKeySummaryRejectsNegativeCounts() {
        UiCopy.sshKeySummary(-1);
    }

    @Test(expected = IllegalArgumentException.class)
    public void authenticationSummaryRejectsNegativeCounts() {
        UiCopy.authenticationSummary(true, -1);
    }

    @Test
    public void uptimeUsesCompactLabels() {
        assertEquals("0m", UiCopy.compactUptime(-1L));
        assertEquals("14m", UiCopy.compactUptime(14L * 60_000L));
        assertEquals("2h 14m", UiCopy.compactUptime((2L * 60L + 14L) * 60_000L));
        assertEquals("1d 3h", UiCopy.compactUptime(27L * 60L * 60_000L));
    }
}
