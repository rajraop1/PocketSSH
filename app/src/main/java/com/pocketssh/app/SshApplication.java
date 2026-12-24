package com.pocketssh.app;

import android.app.Application;

import com.pocketssh.app.storage.FolderAccessManager;

import org.apache.sshd.common.util.OsUtils;
import org.apache.sshd.common.util.io.PathUtils;

import java.nio.file.Path;

/** Configures Apache MINA SSHD's process paths before the server is first used. */
public final class SshApplication extends Application {
    public SshApplication() {
        OsUtils.setAndroid(Boolean.TRUE);
        System.setProperty("user.name", "android");
        OsUtils.setCurrentUser("android");
    }

    @Override
    public void onCreate() {
        super.onCreate();
        FolderAccessManager.releaseUnusedPersistedPermissions(this);
        Path filesPath = getFilesDir().toPath();
        System.setProperty("user.home", filesPath.toString());
        PathUtils.setUserHomeFolderResolver(() -> filesPath);
        System.setProperty("user.dir", filesPath.toString());
        OsUtils.setCurrentWorkingDirectoryResolver(() -> filesPath);
    }
}
