package com.pocketssh.app.shell;

import java.io.IOException;

/** Distinct control-flow signal for a terminal interrupt (normally Ctrl-C). */
final class TerminalInterruptException extends IOException {
    TerminalInterruptException() {
        super("terminal interrupt");
    }
}
