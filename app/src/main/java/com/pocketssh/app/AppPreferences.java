package com.pocketssh.app;

import android.content.Context;
import android.content.SharedPreferences;

/** Small, validated settings store for server-wide options. */
public final class AppPreferences {
    public static final int DEFAULT_PORT = 2222;
    public static final int MIN_PORT = 1024;
    public static final int MAX_PORT = 65535;

    private static final String PREFS_NAME = "pocket_ssh_settings";
    private static final String KEY_PORT = "server_port";
    private static final String KEY_THEME_MODE = "theme_mode";
    private static final String KEY_ALLOW_SSH_TUNNELING = "allow_ssh_tunneling";

    private final SharedPreferences preferences;

    public AppPreferences(Context context) {
        preferences = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public int getPort() {
        int port = preferences.getInt(KEY_PORT, DEFAULT_PORT);
        return isValidPort(port) ? port : DEFAULT_PORT;
    }

    public void setPort(int port) {
        if (!isValidPort(port)) {
            throw new IllegalArgumentException("Port must be between 1024 and 65535");
        }
        if (!preferences.edit().putInt(KEY_PORT, port).commit()) {
            throw new IllegalStateException("Unable to save the SSH port");
        }
    }

    public ThemeMode getThemeMode() {
        String stored = preferences.getString(KEY_THEME_MODE, ThemeMode.LIGHT.name());
        try {
            return ThemeMode.valueOf(stored == null ? ThemeMode.LIGHT.name() : stored);
        } catch (IllegalArgumentException ignored) {
            return ThemeMode.LIGHT;
        }
    }

    public void setThemeMode(ThemeMode mode) {
        if (mode == null) {
            throw new NullPointerException("mode");
        }
        if (!preferences.edit().putString(KEY_THEME_MODE, mode.name()).commit()) {
            throw new IllegalStateException("Unable to save the appearance setting");
        }
    }

    public boolean isSshTunnelingAllowed() {
        return preferences.getBoolean(KEY_ALLOW_SSH_TUNNELING, false);
    }

    public void setSshTunnelingAllowed(boolean allowed) {
        if (!preferences.edit().putBoolean(KEY_ALLOW_SSH_TUNNELING, allowed).commit()) {
            throw new IllegalStateException("Unable to save the SSH tunneling setting");
        }
    }

    public static boolean isValidPort(int port) {
        return port >= MIN_PORT && port <= MAX_PORT;
    }

    public enum ThemeMode {
        LIGHT("Light"),
        DARK("Dark"),
        SYSTEM("System");

        private final String label;

        ThemeMode(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }
}
