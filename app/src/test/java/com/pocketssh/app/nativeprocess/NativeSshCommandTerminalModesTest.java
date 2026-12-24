package com.pocketssh.app.nativeprocess;

import static org.junit.Assert.assertEquals;

import org.apache.sshd.common.channel.PtyMode;
import org.junit.Test;

import java.util.EnumMap;
import java.util.Map;

public final class NativeSshCommandTerminalModesTest {
    @Test
    public void absentModesUseSaneInteractiveOutputDefaults() {
        assertEquals(
                NativePtyProcess.OUTPUT_POST_PROCESSING
                        | NativePtyProcess.OUTPUT_MAP_NEWLINE_TO_CRLF,
                NativeSshCommand.terminalOutputModeFlags(null));
        assertEquals(
                NativePtyProcess.OUTPUT_POST_PROCESSING
                        | NativePtyProcess.OUTPUT_MAP_NEWLINE_TO_CRLF,
                NativeSshCommand.terminalOutputModeFlags(new EnumMap<>(PtyMode.class)));
    }

    @Test
    public void clientCanDisablePostProcessingAndNewlineMapping() {
        Map<PtyMode, Integer> modes = new EnumMap<>(PtyMode.class);
        modes.put(PtyMode.OPOST, 0);
        modes.put(PtyMode.ONLCR, 0);

        assertEquals(0, NativeSshCommand.terminalOutputModeFlags(modes));
    }

    @Test
    public void everySshOutputModeIsMappedIndependently() {
        Map<PtyMode, Integer> modes = new EnumMap<>(PtyMode.class);
        modes.put(PtyMode.OPOST, 1);
        modes.put(PtyMode.ONLCR, 0);
        modes.put(PtyMode.OCRNL, 7);
        modes.put(PtyMode.ONOCR, 1);
        modes.put(PtyMode.ONLRET, 2);
        modes.put(PtyMode.OLCUC, 1);

        assertEquals(
                NativePtyProcess.OUTPUT_POST_PROCESSING
                        | NativePtyProcess.OUTPUT_MAP_CARRIAGE_RETURN_TO_NEWLINE
                        | NativePtyProcess.OUTPUT_DISCARD_CARRIAGE_RETURN_AT_COLUMN_ZERO
                        | NativePtyProcess.OUTPUT_NEWLINE_PERFORMS_CARRIAGE_RETURN
                        | NativePtyProcess.OUTPUT_MAP_LOWERCASE_TO_UPPERCASE,
                NativeSshCommand.terminalOutputModeFlags(modes));
    }
}
