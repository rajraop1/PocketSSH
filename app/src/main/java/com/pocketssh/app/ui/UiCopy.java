package com.pocketssh.app.ui;

/** Approved short labels and small dynamic summaries used by the control UI. */
public final class UiCopy {
    public static final String HOME = "Home";
    public static final String MONITOR = "Monitor";
    public static final String USERS = "Users";
    public static final String SETTINGS = "Settings";

    private static final String[] MAIN_TABS = {HOME, MONITOR, USERS, SETTINGS};

    private UiCopy() {
    }

    public static String[] mainTabs() {
        return MAIN_TABS.clone();
    }

    public static String sshKeySummary(int count) {
        if (count < 0) {
            throw new IllegalArgumentException("count must not be negative");
        }
        if (count == 0) {
            return "No SSH keys";
        }
        return count == 1 ? "1 SSH key" : count + " SSH keys";
    }

    public static String authenticationSummary(boolean passwordEnabled, int keyCount) {
        if (keyCount < 0) {
            throw new IllegalArgumentException("keyCount must not be negative");
        }
        if (!passwordEnabled) {
            if (keyCount == 0) {
                return "No sign-in method";
            }
            return keyCount == 1 ? "Key only" : keyCount + " SSH keys";
        }
        if (keyCount == 0) {
            return "Password only";
        }
        return keyCount == 1
                ? "Password + 1 SSH key"
                : "Password + " + keyCount + " SSH keys";
    }

    public static String compactUptime(long uptimeMillis) {
        long totalMinutes = Math.max(0L, uptimeMillis) / 60_000L;
        long days = totalMinutes / (24L * 60L);
        long hours = (totalMinutes / 60L) % 24L;
        long minutes = totalMinutes % 60L;
        if (days > 0L) {
            return days + "d " + hours + "h";
        }
        if (hours > 0L) {
            return hours + "h " + minutes + "m";
        }
        return totalMinutes + "m";
    }
}
