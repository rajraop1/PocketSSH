package com.pocketssh.app.nativeprocess;

import java.io.IOException;

/** JNI entry points for {@link NativePtyProcess}. */
final class NativePtyBridge {
    static final int STILL_RUNNING = Integer.MIN_VALUE;

    static {
        System.loadLibrary("pocketssh_pty");
    }

    private NativePtyBridge() {
    }

    static native long nativeSpawn(
            String[] arguments,
            String[] environment,
            String workingDirectory,
            int rows,
            int columns,
            int outputModeFlags) throws IOException;

    static native int nativeRead(long handle, byte[] buffer, int offset, int length)
            throws IOException;

    static native void nativeWrite(long handle, byte[] buffer, int offset, int length)
            throws IOException;

    static native void nativeResize(long handle, int rows, int columns) throws IOException;

    static native void nativeSignal(long handle, int signalNumber) throws IOException;

    static native int nativeWait(long handle) throws IOException;

    static native int nativePoll(long handle) throws IOException;

    static native void nativeRelease(long handle);
}
