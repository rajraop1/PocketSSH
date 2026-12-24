package com.pocketssh.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import com.pocketssh.app.accounts.UserAccount;
import com.pocketssh.app.accounts.PublicKeyImporter;
import com.pocketssh.app.accounts.UserPublicKey;
import com.pocketssh.app.accounts.UserStore;
import com.pocketssh.app.monitor.MonitorSnapshot;
import com.pocketssh.app.monitor.MonitorState;
import com.pocketssh.app.net.WifiAddress;
import com.pocketssh.app.server.ServerSnapshot;
import com.pocketssh.app.server.ServerState;
import com.pocketssh.app.storage.FolderAccessManager;
import com.pocketssh.app.ui.ThroughputGraphView;
import com.pocketssh.app.ui.UiCopy;
import com.pocketssh.app.ui.UiTypeScale;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner;
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;

import java.lang.ref.WeakReference;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** Main control surface for the SSH/SFTP foreground service. */
public final class MainActivity extends Activity
        implements ServerState.Listener, MonitorState.Listener {
    private static final int REQUEST_FOLDER = 4101;
    private static final int REQUEST_STORAGE_PERMISSIONS = 4102;
    private static final int REQUEST_ALL_FILES_ACCESS = 4103;
    private static final String STATE_SELECTED_TAB = "selected_tab";
    private static final String STATE_DETAIL_PAGE = "detail_page";
    private static final String STATE_DETAIL_USERNAME = "detail_username";
    private static final String STATE_ALL_FILES_FOLLOW_UP = "all_files_follow_up";
    private static final Object QR_RESULT_LOCK = new Object();

    private static WeakReference<MainActivity> resumedQrActivity;
    private static QrScanResult pendingQrScanResult;
    private static long nextQrScanRequestId;
    private static long activeQrScanRequestId;

    private static final Typeface MEDIUM =
            Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private static final Typeface MONOSPACE =
            Typeface.create("monospace", Typeface.NORMAL);

    private enum Tab {
        HOME(UiCopy.HOME),
        MONITOR(UiCopy.MONITOR),
        USERS(UiCopy.USERS),
        SETTINGS(UiCopy.SETTINGS);

        private final String label;

        Tab(String label) {
            this.label = label;
        }
    }

    private enum QrScanResultType {
        SUCCESS,
        CANCELED,
        FAILURE
    }

    private enum DetailPage {
        NONE,
        ADD_USER,
        EDIT_USER,
        SSH_KEYS,
        ADD_KEY
    }

    private enum AllFilesAccessFollowUp {
        NONE,
        RETURN_ONLY,
        OPEN_FOLDER_CHOOSER
    }

    private static final class QrScanResult {
        private final long requestId;
        private final String username;
        private final QrScanResultType type;
        private final String rawValue;

        private QrScanResult(
                long requestId, String username, QrScanResultType type, String rawValue) {
            this.requestId = requestId;
            this.username = username;
            this.type = type;
            this.rawValue = rawValue;
        }

        private static QrScanResult success(long requestId, String username, String rawValue) {
            return new QrScanResult(
                    requestId, username, QrScanResultType.SUCCESS, rawValue);
        }

        private static QrScanResult canceled(long requestId, String username) {
            return new QrScanResult(
                    requestId, username, QrScanResultType.CANCELED, null);
        }

        private static QrScanResult failure(long requestId, String username) {
            return new QrScanResult(
                    requestId, username, QrScanResultType.FAILURE, null);
        }
    }

    private final ExecutorService credentialWorker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "pocketssh-account-editor");
        thread.setDaemon(true);
        return thread;
    });

    private AppPreferences preferences;
    private UserStore userStore;
    private FrameLayout contentHost;
    private LinearLayout bottomNavigation;
    private final Button[] tabButtons = new Button[Tab.values().length];
    private Tab selectedTab = Tab.HOME;
    private DetailPage detailPage = DetailPage.NONE;
    private String detailUsername = "";
    private ServerSnapshot serverSnapshot = ServerState.get();
    private MonitorSnapshot monitorSnapshot = MonitorState.get();
    private boolean listenersRegistered;
    private boolean openFolderAfterPermission;
    private AllFilesAccessFollowUp allFilesAccessFollowUp = AllFilesAccessFollowUp.NONE;
    private Object backCallback;

    private View homeStatusCard;
    private TextView homeStatusTitle;
    private TextView homeStatusMessage;
    private TextView homeAddress;
    private TextView homeSshCommand;
    private TextView homeSftpCommand;
    private TextView homeWifiPrerequisite;
    private TextView homeUserPrerequisite;
    private TextView homeFolderPrerequisite;
    private Button homeServerButton;

    private ThroughputGraphView monitorGraph;
    private TextView monitorLiveState;
    private TextView monitorReceiveRate;
    private TextView monitorSendRate;
    private TextView monitorTotalReceived;
    private TextView monitorTotalSent;
    private TextView monitorActiveSessions;
    private TextView monitorUptime;

    @Override
    protected void attachBaseContext(Context newBase) {
        AppPreferences.ThemeMode mode = new AppPreferences(newBase).getThemeMode();
        if (mode == AppPreferences.ThemeMode.SYSTEM) {
            super.attachBaseContext(newBase);
            return;
        }
        Configuration configuration = new Configuration(
                newBase.getResources().getConfiguration());
        int nightMode = mode == AppPreferences.ThemeMode.DARK
                ? Configuration.UI_MODE_NIGHT_YES
                : Configuration.UI_MODE_NIGHT_NO;
        configuration.uiMode = (configuration.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | nightMode;
        super.attachBaseContext(newBase.createConfigurationContext(configuration));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        preferences = new AppPreferences(this);
        userStore = new UserStore(this);
        if (savedInstanceState != null) {
            String savedTab = savedInstanceState.getString(STATE_SELECTED_TAB);
            if (savedTab != null) {
                try {
                    selectedTab = Tab.valueOf(savedTab);
                } catch (IllegalArgumentException ignored) {
                    selectedTab = Tab.HOME;
                }
            }
            String savedDetail = savedInstanceState.getString(STATE_DETAIL_PAGE);
            if (savedDetail != null) {
                try {
                    detailPage = DetailPage.valueOf(savedDetail);
                } catch (IllegalArgumentException ignored) {
                    detailPage = DetailPage.NONE;
                }
            }
            detailUsername = savedInstanceState.getString(STATE_DETAIL_USERNAME, "");
            String savedFollowUp = savedInstanceState.getString(STATE_ALL_FILES_FOLLOW_UP);
            if (savedFollowUp != null) {
                try {
                    allFilesAccessFollowUp = AllFilesAccessFollowUp.valueOf(savedFollowUp);
                } catch (IllegalArgumentException ignored) {
                    allFilesAccessFollowUp = AllFilesAccessFollowUp.NONE;
                }
            }
        }
        buildActivityShell();
        selectTab(selectedTab, false);
        updateKeepScreenOn(serverSnapshot);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback = BackNavigationApi33.register(this, this::handleBackNavigation);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putString(STATE_SELECTED_TAB, selectedTab.name());
        outState.putString(STATE_DETAIL_PAGE, detailPage.name());
        outState.putString(STATE_DETAIL_USERNAME, detailUsername);
        outState.putString(STATE_ALL_FILES_FOLLOW_UP, allFilesAccessFollowUp.name());
        super.onSaveInstanceState(outState);
    }

    @SuppressLint("GestureBackNavigation")
    @Override
    public void onBackPressed() {
        handleBackNavigation();
    }

    private void handleBackNavigation() {
        if (detailPage != DetailPage.NONE) {
            navigateBackFromDetail();
        } else {
            finishAfterTransition();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!listenersRegistered) {
            listenersRegistered = true;
            ServerState.addListener(this);
            MonitorState.addListener(this);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        serverSnapshot = ServerState.get();
        monitorSnapshot = MonitorState.get();
        if (serverSnapshot.status() == ServerSnapshot.Status.RUNNING
                && FolderAccessManager.needsAllFilesAccess()) {
            SshServerService.stop(this);
            toast("Server stopped because all files access was removed");
        }
        renderSelectedTab();
        updateKeepScreenOn(serverSnapshot);
        synchronized (QR_RESULT_LOCK) {
            resumedQrActivity = new WeakReference<>(this);
        }
        deliverPendingQrScanResult();
        if (allFilesAccessFollowUp != AllFilesAccessFollowUp.NONE) {
            contentHost.post(this::completeAllFilesAccessRequest);
        }
    }

    @Override
    protected void onPause() {
        synchronized (QR_RESULT_LOCK) {
            if (resumedQrActivity != null && resumedQrActivity.get() == this) {
                resumedQrActivity = null;
            }
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (listenersRegistered) {
            listenersRegistered = false;
            ServerState.removeListener(this);
            MonitorState.removeListener(this);
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallback != null) {
            BackNavigationApi33.unregister(this, backCallback);
            backCallback = null;
        }
        credentialWorker.shutdownNow();
        super.onDestroy();
    }

    @SuppressLint("NewApi")
    private static final class BackNavigationApi33 {
        private BackNavigationApi33() {
        }

        private static Object register(Activity activity, Runnable action) {
            OnBackInvokedCallback callback = action::run;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    callback);
            return callback;
        }

        private static void unregister(Activity activity, Object callback) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                    (OnBackInvokedCallback) callback);
        }
    }

    @Override
    public void onServerStateChanged(ServerSnapshot snapshot) {
        serverSnapshot = snapshot;
        updateKeepScreenOn(snapshot);
        renderSelectedTab();
    }

    @Override
    public void onMonitorChanged(MonitorSnapshot snapshot) {
        monitorSnapshot = snapshot;
        if (selectedTab == Tab.MONITOR) {
            updateMonitorPage();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_ALL_FILES_ACCESS) {
            contentHost.post(this::completeAllFilesAccessRequest);
            return;
        }
        if (requestCode != REQUEST_FOLDER || resultCode != RESULT_OK) {
            return;
        }
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        try {
            FolderAccessManager.persistSelectedTree(this, data);
            toast("Shared folder saved");
        } catch (FolderAccessManager.SelectionException exception) {
            showMessage("Folder not accepted", exception.getMessage());
        }
        renderSelectedTab();
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_STORAGE_PERMISSIONS) {
            return;
        }
        boolean granted = true;
        for (int result : grantResults) {
            granted &= result == PackageManager.PERMISSION_GRANTED;
        }
        if (grantResults.length == 0 || !granted) {
            openFolderAfterPermission = false;
            showMessage(
                    "File access needed",
                    "Allow both storage permissions in Android settings so SSH and SFTP can "
                            + "use the folder you select.");
            renderSelectedTab();
            return;
        }
        boolean shouldOpenPicker = openFolderAfterPermission;
        openFolderAfterPermission = false;
        if (shouldOpenPicker) {
            if (isConfigurationEditable()) {
                showFolderChoiceDialog();
            } else {
                showStoppedRequiredDialog();
            }
        } else {
            toast("File access allowed");
            renderSelectedTab();
        }
    }

    private void buildActivityShell() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(color(R.color.app_background));

        contentHost = new FrameLayout(this);
        root.addView(contentHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        View divider = new View(this);
        divider.setBackgroundColor(color(R.color.line));
        root.addView(divider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout navigation = new LinearLayout(this);
        bottomNavigation = navigation;
        navigation.setOrientation(LinearLayout.HORIZONTAL);
        navigation.setGravity(Gravity.CENTER);
        navigation.setPadding(dp(4), dp(4), dp(4), dp(4));
        navigation.setBackgroundColor(color(R.color.surface));
        Tab[] tabs = Tab.values();
        for (int index = 0; index < tabs.length; index++) {
            Tab tab = tabs[index];
            Button button = new Button(this);
            button.setText(tab.label);
            button.setTextSize(UiTypeScale.NAVIGATION);
            button.setAllCaps(false);
            button.setGravity(Gravity.CENTER);
            button.setMinHeight(dp(68));
            button.setMinimumWidth(0);
            button.setPadding(dp(2), dp(8), dp(2), dp(8));
            button.setSingleLine(false);
            button.setMaxLines(2);
            button.setOnClickListener(view -> selectTab(tab, true));
            tabButtons[index] = button;
            LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            navigation.addView(button, buttonParams);
        }
        root.addView(navigation, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);
    }

    private void selectTab(Tab tab, boolean announce) {
        if (announce) {
            detailPage = DetailPage.NONE;
            detailUsername = "";
        }
        selectedTab = tab;
        updateScreenTitle();
        for (int index = 0; index < tabButtons.length; index++) {
            boolean selected = Tab.values()[index] == tab;
            Button button = tabButtons[index];
            button.setSelected(selected);
            button.setTypeface(selected ? MEDIUM : Typeface.DEFAULT);
            button.setTextColor(color(selected ? R.color.primary : R.color.text_secondary));
            button.setBackgroundTintList(ColorStateList.valueOf(
                    color(selected ? R.color.primary_soft : R.color.surface)));
            button.setContentDescription(
                    Tab.values()[index].label + " tab" + (selected ? ", selected" : ""));
        }
        renderSelectedTab();
        if (announce && contentHost != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            contentHost.setAccessibilityPaneTitle(getTitle());
        }
    }

    private void renderSelectedTab() {
        if (contentHost == null) {
            return;
        }
        clearPageReferences();
        View page;
        if (detailPage != DetailPage.NONE) {
            page = buildDetailPage();
        } else switch (selectedTab) {
            case MONITOR:
                page = buildMonitorPage();
                break;
            case USERS:
                page = buildUsersPage();
                break;
            case SETTINGS:
                page = buildSettingsPage();
                break;
            case HOME:
            default:
                page = buildHomePage();
                break;
        }
        if (bottomNavigation != null) {
            bottomNavigation.setVisibility(
                    detailPage == DetailPage.NONE ? View.VISIBLE : View.GONE);
        }
        contentHost.removeAllViews();
        contentHost.addView(page, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        updateScreenTitle();
    }

    private View buildDetailPage() {
        switch (detailPage) {
            case ADD_USER:
                return buildAddUserPage();
            case EDIT_USER:
                return buildEditUserPage();
            case SSH_KEYS:
                return buildSshKeysPage();
            case ADD_KEY:
                return buildAddKeyPage();
            case NONE:
            default:
                detailPage = DetailPage.NONE;
                detailUsername = "";
                return buildUsersPage();
        }
    }

    private void openDetailPage(DetailPage page, String username) {
        selectedTab = Tab.USERS;
        detailPage = page;
        detailUsername = username == null ? "" : username;
        updateScreenTitle();
        renderSelectedTab();
        if (contentHost != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            contentHost.setAccessibilityPaneTitle(getTitle());
        }
    }

    private void navigateBackFromDetail() {
        switch (detailPage) {
            case ADD_KEY:
                detailPage = DetailPage.SSH_KEYS;
                break;
            case SSH_KEYS:
                detailPage = DetailPage.EDIT_USER;
                break;
            case ADD_USER:
            case EDIT_USER:
            case NONE:
            default:
                detailPage = DetailPage.NONE;
                detailUsername = "";
                break;
        }
        updateScreenTitle();
        renderSelectedTab();
        if (contentHost != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            contentHost.setAccessibilityPaneTitle(getTitle());
        }
    }

    private void updateScreenTitle() {
        String title;
        switch (detailPage) {
            case ADD_USER:
                title = "Add user";
                break;
            case EDIT_USER:
                title = "Edit user";
                break;
            case SSH_KEYS:
                title = "SSH keys";
                break;
            case ADD_KEY:
                title = "Add key";
                break;
            case NONE:
            default:
                title = selectedTab.label;
                break;
        }
        setTitle(title);
    }

    private LinearLayout createDetailPage(String eyebrow, String title, String subtitle) {
        LinearLayout page = createPage(title, subtitle);
        TextView appLabel = (TextView) page.getChildAt(0);
        appLabel.setText(eyebrow);
        Button back = createSecondaryButton("‹ Back");
        back.setContentDescription("Back");
        back.setOnClickListener(view -> navigateBackFromDetail());
        page.addView(back, 0, fullWidthMargins(dp(12)));
        return page;
    }

    private View buildHomePage() {
        LinearLayout page = createPage(
                UiCopy.HOME,
                "SSH + SFTP over Wi-Fi");

        LinearLayout statusCard = createCard();
        homeStatusCard = statusCard;
        homeStatusTitle = createText(
                "", UiTypeScale.STATUS, R.color.text_primary, MEDIUM);
        homeStatusMessage = createBodyText("");
        homeAddress = createText(
                "", 25f, R.color.text_primary, MEDIUM);
        homeServerButton = createActionButton("Start server", true);
        homeServerButton.setOnClickListener(view -> handleServerControl());
        statusCard.addView(homeStatusTitle);
        statusCard.addView(homeStatusMessage, topMargin(dp(6)));
        statusCard.addView(homeAddress, topMargin(dp(16)));
        statusCard.addView(homeServerButton, topMargin(dp(16)));
        page.addView(statusCard, cardMargins());

        LinearLayout connectionCard = createCard();
        connectionCard.addView(createSectionTitle("Connect"));
        homeSshCommand = createCommandText();
        homeSshCommand.setOnClickListener(view -> copyCommand("SSH command", homeSshCommand));
        connectionCard.addView(homeSshCommand, topMargin(dp(12)));
        homeSftpCommand = createCommandText();
        homeSftpCommand.setOnClickListener(view -> copyCommand("SFTP command", homeSftpCommand));
        connectionCard.addView(homeSftpCommand, topMargin(dp(8)));
        TextView copyHint = createCaption("Tap to copy.");
        connectionCard.addView(copyHint, topMargin(dp(8)));
        page.addView(connectionCard, cardMargins());

        page.addView(createHomeFolderCard(), cardMargins());

        if (serverSnapshot.status() != ServerSnapshot.Status.RUNNING) {
            LinearLayout prerequisites = createCard();
            prerequisites.addView(createSectionTitle("Setup"));
            homeWifiPrerequisite = createBodyText("");
            homeUserPrerequisite = createBodyText("");
            homeFolderPrerequisite = createBodyText("");
            prerequisites.addView(homeWifiPrerequisite, topMargin(dp(10)));
            prerequisites.addView(homeUserPrerequisite, topMargin(dp(8)));
            prerequisites.addView(homeFolderPrerequisite, topMargin(dp(8)));
            page.addView(prerequisites, cardMargins());
        }

        updateHomePage();
        return wrapPage(page);
    }

    private View createHomeFolderCard() {
        FolderAccessManager.AccessResult access = FolderAccessManager.inspectRawPathAccess(this);
        LinearLayout card = createCard();
        LinearLayout heading = new LinearLayout(this);
        heading.setOrientation(LinearLayout.HORIZONTAL);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        text.addView(createSectionTitle("Folder"));
        text.addView(createBodyText(FolderAccessManager.getSelectedFolderLabel(this)),
                topMargin(dp(6)));
        text.addView(createCaption(access.isReady() ? "Read and write" : "Needs setup"),
                topMargin(dp(3)));
        heading.addView(text, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button manage = createSecondaryButton("Manage");
        manage.setOnClickListener(view -> selectTab(Tab.SETTINGS, true));
        heading.addView(manage);
        card.addView(heading);
        return card;
    }

    private void updateHomePage() {
        if (homeServerButton == null) {
            return;
        }
        ServerSnapshot.Status status = serverSnapshot.status();
        int statusBackground;
        int statusText;
        String title;
        String statusMessage;
        switch (status) {
            case RUNNING:
                title = "Running";
                statusMessage = "Ready for SSH and SFTP.";
                statusBackground = R.color.success_soft;
                statusText = R.color.success;
                break;
            case STARTING:
                title = "Starting…";
                statusMessage = "Starting the server.";
                statusBackground = R.color.receive_soft;
                statusText = R.color.receive;
                break;
            case STOPPING:
                title = "Stopping…";
                statusMessage = "Closing the server.";
                statusBackground = R.color.receive_soft;
                statusText = R.color.receive;
                break;
            case ERROR:
                title = "Needs attention";
                statusMessage = serverSnapshot.message();
                statusBackground = R.color.danger_soft;
                statusText = R.color.danger;
                break;
            case STOPPED:
            default:
                title = "Stopped";
                statusMessage = "Start the server when setup is ready.";
                statusBackground = R.color.surface_soft;
                statusText = R.color.text_secondary;
                break;
        }
        homeStatusCard.setBackground(createRoundedBackground(color(statusBackground), dp(18)));
        homeStatusTitle.setText(title);
        homeStatusTitle.setTextColor(color(statusText));
        homeStatusTitle.setContentDescription(title);
        homeStatusMessage.setText(statusMessage);

        boolean transition = status == ServerSnapshot.Status.STARTING
                || status == ServerSnapshot.Status.STOPPING;
        if (status == ServerSnapshot.Status.RUNNING) {
            styleActionButton(homeServerButton, "Stop server", false);
            homeServerButton.setEnabled(true);
            homeServerButton.setContentDescription("Stop SSH and SFTP server");
        } else {
            styleActionButton(
                    homeServerButton,
                    status == ServerSnapshot.Status.STARTING ? "Starting…"
                            : status == ServerSnapshot.Status.STOPPING ? "Stopping…"
                            : "Start server",
                    true);
            homeServerButton.setEnabled(!transition);
            homeServerButton.setContentDescription("Start SSH and SFTP server");
        }

        String wifiHost = WifiAddress.find(this);
        String host = !serverSnapshot.host().isEmpty() ? serverSnapshot.host() : wifiHost;
        if (host == null || host.isEmpty()) {
            host = "<phone-wifi-ip>";
        }
        int port = serverSnapshot.port() > 0 ? serverSnapshot.port() : preferences.getPort();
        String username = firstEnabledUsername();
        String ssh = "ssh -p " + port + " " + username + "@" + host;
        String sftp = "sftp -P " + port + " " + username + "@" + host;
        homeAddress.setText("<phone-wifi-ip>".equals(host)
                ? "Not available" : host + ":" + port);
        homeAddress.setContentDescription("Address " + host + ", port " + port);
        homeSshCommand.setText(ssh);
        homeSshCommand.setContentDescription("SSH command. " + ssh + ". Tap to copy.");
        homeSftpCommand.setText(sftp);
        homeSftpCommand.setContentDescription("SFTP command. " + sftp + ". Tap to copy.");

        boolean hasWifi = wifiHost != null;
        boolean userStorageError = userStore.hasStorageError();
        boolean hasUser = !userStorageError && userStore.hasEnabledAccounts();
        FolderAccessManager.AccessResult folder = FolderAccessManager.inspectRawPathAccess(this);
        if (homeWifiPrerequisite != null) {
            setPrerequisite(
                    homeWifiPrerequisite,
                    hasWifi,
                    hasWifi ? "Wi-Fi: " + wifiHost : "Connect to Wi-Fi");
            setPrerequisite(
                    homeUserPrerequisite,
                    hasUser,
                    hasUser ? "User: Ready"
                            : userStorageError ? "User data could not be read"
                            : "Enable a user with a password or SSH key");
            setPrerequisite(
                    homeFolderPrerequisite,
                    folder.isReady(),
                    folder.isReady() ? "Folder: Ready" : folder.getMessage());
        }
    }

    private void handleServerControl() {
        ServerSnapshot.Status status = serverSnapshot.status();
        if (status == ServerSnapshot.Status.RUNNING) {
            SshServerService.stop(this);
            return;
        }
        if (status == ServerSnapshot.Status.STARTING || status == ServerSnapshot.Status.STOPPING) {
            return;
        }

        String wifi = WifiAddress.find(this);
        boolean userStorageError = userStore.hasStorageError();
        boolean usersReady = !userStorageError && userStore.hasEnabledAccounts();
        FolderAccessManager.AccessResult folder = FolderAccessManager.inspectRawPathAccess(this);
        if (wifi == null || !usersReady || !folder.isReady()) {
            StringBuilder message = new StringBuilder(
                    "Complete each item in Ready to start before launching the server.");
            if (wifi == null) {
                message.append("\n\n• Connect this phone to Wi-Fi.");
            }
            if (!usersReady) {
                message.append(userStorageError
                        ? "\n\n• Stored SSH user data could not be read. Existing data was not changed."
                        : "\n\n• Enable an SSH user with a password or SSH key.");
            }
            if (!folder.isReady()) {
                message.append("\n\n• ").append(folder.getMessage());
            }
            AlertDialog.Builder builder = new AlertDialog.Builder(this)
                    .setTitle("Setup incomplete")
                    .setMessage(message.toString())
                    .setPositiveButton("OK", null);
            if (!usersReady) {
                builder.setNeutralButton("Open Users", (dialog, which) -> selectTab(Tab.USERS, true));
            } else if (!folder.isReady()) {
                builder.setNeutralButton(
                        "Open Settings", (dialog, which) -> selectTab(Tab.SETTINGS, true));
            }
            builder.show();
            return;
        }
        try {
            SshServerService.start(this);
        } catch (RuntimeException exception) {
            showMessage("Could not start", errorMessage(exception, "Android refused to start the service."));
        }
    }

    private View buildMonitorPage() {
        LinearLayout page = createPage(
                UiCopy.MONITOR,
                "Live network activity");

        LinearLayout rates = new LinearLayout(this);
        rates.setOrientation(LinearLayout.HORIZONTAL);
        monitorReceiveRate = createMetricCard(rates, "Receive", R.color.receive);
        monitorSendRate = createMetricCard(rates, "Send", R.color.send);
        page.addView(rates, fullWidthMargins(dp(12)));

        LinearLayout graphCard = createCard();
        LinearLayout graphHeading = new LinearLayout(this);
        graphHeading.setOrientation(LinearLayout.HORIZONTAL);
        graphHeading.setGravity(Gravity.CENTER_VERTICAL);
        TextView graphTitle = createSectionTitle("Last 60 seconds");
        graphHeading.addView(graphTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        monitorLiveState = createPill("Idle", R.color.surface_soft, R.color.text_secondary);
        graphHeading.addView(monitorLiveState);
        graphCard.addView(graphHeading);

        monitorGraph = new ThroughputGraphView(this);
        monitorGraph.setAccessibilityLabel("SSH and SFTP network throughput");
        graphCard.addView(monitorGraph, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(210)));
        page.addView(graphCard, cardMargins());

        LinearLayout totals = new LinearLayout(this);
        totals.setOrientation(LinearLayout.HORIZONTAL);
        monitorTotalReceived = createMetricCard(totals, "Received", R.color.receive);
        monitorTotalSent = createMetricCard(totals, "Sent", R.color.send);
        page.addView(totals, fullWidthMargins(dp(8)));

        LinearLayout sessionMetrics = new LinearLayout(this);
        sessionMetrics.setOrientation(LinearLayout.HORIZONTAL);
        monitorActiveSessions = createMetricCard(
                sessionMetrics, "Sessions", R.color.text_primary);
        monitorUptime = createMetricCard(sessionMetrics, "Uptime", R.color.text_primary);
        page.addView(sessionMetrics, fullWidthMargins(dp(16)));

        updateMonitorPage();
        return wrapPage(page);
    }

    private void updateMonitorPage() {
        if (monitorGraph == null) {
            return;
        }
        monitorGraph.setSnapshot(monitorSnapshot);
        monitorReceiveRate.setText(formatRate(monitorSnapshot.getReceivedBytesPerSecond()));
        monitorSendRate.setText(formatRate(monitorSnapshot.getSentBytesPerSecond()));
        monitorTotalReceived.setText(formatBytes(monitorSnapshot.getTotalReceivedBytes()));
        monitorTotalSent.setText(formatBytes(monitorSnapshot.getTotalSentBytes()));
        monitorActiveSessions.setText(String.valueOf(monitorSnapshot.getActiveSessions()));
        monitorUptime.setText(formatUptime(monitorSnapshot.getUptimeMillis()));
        boolean live = monitorSnapshot.isServerRunning()
                || serverSnapshot.status() == ServerSnapshot.Status.RUNNING;
        monitorLiveState.setText(live ? "Running" : "Idle");
        monitorLiveState.setTextColor(color(live ? R.color.success : R.color.text_secondary));
        monitorLiveState.setBackground(createRoundedBackground(
                color(live ? R.color.success_soft : R.color.surface_soft), dp(20)));
    }

    private View buildUsersPage() {
        LinearLayout page = createPage(
                UiCopy.USERS,
                "App-managed SSH and SFTP accounts");
        boolean storageError = userStore.hasStorageError();
        boolean editable = isConfigurationEditable() && !storageError;

        if (storageError) {
            LinearLayout damaged = createCard();
            damaged.addView(createText(
                    "User data needs attention",
                    UiTypeScale.SECTION,
                    R.color.danger,
                    MEDIUM));
            damaged.addView(createBodyText(
                    "Stored accounts could not be read. Existing data was not changed."),
                    topMargin(dp(8)));
            page.addView(damaged, cardMargins());
        }

        if (!storageError && serverSnapshot.status() == ServerSnapshot.Status.RUNNING) {
            page.addView(createLiveChangesNotice(
                    "Changes apply to new logins. Current sessions stay open."),
                    cardMargins());
        } else if (!storageError && !editable) {
            page.addView(createLockedNotice(
                    "User editing returns when startup or shutdown finishes."),
                    cardMargins());
        }

        Button addUser = createActionButton("+ Add user", true);
        addUser.setEnabled(editable);
        addUser.setContentDescription(editable
                ? "Add SSH user" : "Add SSH user, temporarily unavailable");
        addUser.setOnClickListener(view -> openDetailPage(DetailPage.ADD_USER, ""));
        page.addView(addUser, fullWidthMargins(dp(18)));

        List<UserAccount> accounts = userStore.list();
        if (accounts.isEmpty() && !storageError) {
            LinearLayout empty = createCard();
            empty.addView(createSectionTitle("No users"));
            empty.addView(createBodyText("Add a user to accept logins."),
                    topMargin(dp(8)));
            page.addView(empty, cardMargins());
        } else {
            for (UserAccount account : accounts) {
                page.addView(createUserCard(account, editable), cardMargins());
            }
        }

        return wrapPage(page);
    }

    private View createUserCard(UserAccount account, boolean editable) {
        LinearLayout card = createCard();
        LinearLayout heading = new LinearLayout(this);
        heading.setOrientation(LinearLayout.HORIZONTAL);
        heading.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout identity = new LinearLayout(this);
        identity.setOrientation(LinearLayout.VERTICAL);
        TextView username = createText(
                account.username(), UiTypeScale.USERNAME, R.color.text_primary, MEDIUM);
        identity.addView(username);
        int keyCount = account.publicKeyCount();
        String detail = UiCopy.authenticationSummary(account.passwordEnabled(), keyCount)
                + " · " + (account.enabled() ? "Enabled" : "Disabled");
        identity.addView(createCaption(detail), topMargin(dp(4)));
        heading.addView(identity, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView chevron = createText("›", 26f, R.color.text_secondary, Typeface.DEFAULT);
        chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        heading.addView(chevron);
        card.addView(heading);
        card.setEnabled(editable);
        card.setClickable(true);
        card.setFocusable(true);
        card.setContentDescription(account.username() + ", " + detail + ". Open user settings.");
        card.setOnClickListener(view -> openDetailPage(DetailPage.EDIT_USER, account.username()));
        return card;
    }

    private View buildAddUserPage() {
        LinearLayout page = createDetailPage("Users", "Add user", "New SSH + SFTP login");
        boolean editable = isConfigurationEditable() && !userStore.hasStorageError();
        if (!editable) {
            page.addView(createLockedNotice("User editing is temporarily unavailable."),
                    cardMargins());
        }

        LinearLayout fields = createCard();
        fields.addView(createCaption("Username"));
        EditText username = createInput("Username", false);
        username.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        fields.addView(username, topMargin(dp(3)));
        fields.addView(createCaption("Password"), topMargin(dp(14)));
        EditText password = createInput("Password", true);
        fields.addView(password, topMargin(dp(3)));
        fields.addView(createCaption("Confirm password"), topMargin(dp(14)));
        EditText confirmation = createInput("Confirm password", true);
        fields.addView(confirmation, topMargin(dp(3)));
        page.addView(fields, cardMargins());

        Button create = createActionButton("Create user", true);
        create.setEnabled(editable);
        create.setOnClickListener(view -> submitNewUserPage(
                username, password, confirmation, create));
        page.addView(create, fullWidthMargins(dp(18)));
        return wrapPage(page);
    }

    private void submitNewUserPage(
            EditText usernameInput,
            EditText passwordInput,
            EditText confirmationInput,
            Button submit) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        String username = UserStore.normalizeUsername(usernameInput.getText().toString());
        char[] password = copyCharacters(passwordInput.getText());
        char[] confirmation = copyCharacters(confirmationInput.getText());
        passwordInput.getText().clear();
        confirmationInput.getText().clear();
        if (!Arrays.equals(password, confirmation)) {
            Arrays.fill(password, '\0');
            Arrays.fill(confirmation, '\0');
            confirmationInput.setError("Passwords do not match");
            return;
        }
        Arrays.fill(confirmation, '\0');
        submit.setEnabled(false);
        try {
            credentialWorker.execute(() -> {
                Throwable failure = null;
                try {
                    userStore.create(username, password);
                } catch (GeneralSecurityException | RuntimeException exception) {
                    failure = exception;
                } finally {
                    Arrays.fill(password, '\0');
                }
                Throwable result = failure;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (result == null) {
                        toast(username + " created");
                        detailPage = DetailPage.NONE;
                        detailUsername = "";
                        renderSelectedTab();
                    } else {
                        submit.setEnabled(true);
                        usernameInput.setError(errorMessage(result, "Could not create user"));
                    }
                });
            });
        } catch (RejectedExecutionException exception) {
            Arrays.fill(password, '\0');
            submit.setEnabled(true);
        }
    }

    private View buildEditUserPage() {
        UserAccount account = findAccount(detailUsername);
        if (account == null) {
            detailPage = DetailPage.NONE;
            detailUsername = "";
            return buildUsersPage();
        }
        boolean editable = isConfigurationEditable() && !userStore.hasStorageError();
        LinearLayout page = createDetailPage("User", account.username(), "SSH + SFTP access");

        LinearLayout accountCard = createCard();
        accountCard.addView(createCaption("Username"));
        accountCard.addView(createText(
                account.username(), UiTypeScale.BODY, R.color.text_primary, MEDIUM),
                topMargin(dp(5)));
        LinearLayout enabledRow = new LinearLayout(this);
        enabledRow.setOrientation(LinearLayout.HORIZONTAL);
        enabledRow.setGravity(Gravity.CENTER_VERTICAL);
        enabledRow.addView(createBodyText("Enabled"), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch enabled = new Switch(this);
        enabled.setChecked(account.enabled());
        enabled.setEnabled(editable);
        enabled.setContentDescription(
                (account.enabled() ? "Disable " : "Enable ") + account.username());
        enabled.setOnCheckedChangeListener((button, checked) -> {
            if (!button.isPressed()) {
                return;
            }
            if (!isConfigurationEditable()) {
                button.setChecked(account.enabled());
                showStoppedRequiredDialog();
                return;
            }
            try {
                userStore.setEnabled(account.username(), checked);
                toast(checked ? "User enabled" : "User disabled");
                renderSelectedTab();
            } catch (RuntimeException exception) {
                button.setChecked(account.enabled());
                showMessage("Could not update user", errorMessage(exception, "Try again."));
            }
        });
        enabledRow.addView(enabled);
        accountCard.addView(enabledRow, topMargin(dp(14)));
        Button password = createSecondaryButton(
                account.passwordEnabled() ? "Change password" : "Set password");
        password.setEnabled(editable);
        password.setOnClickListener(view -> showChangePasswordDialog(account));
        accountCard.addView(password, topMargin(dp(12)));
        page.addView(accountCard, cardMargins());

        LinearLayout keysCard = createCard();
        LinearLayout keysRow = new LinearLayout(this);
        keysRow.setOrientation(LinearLayout.HORIZONTAL);
        keysRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout keysText = new LinearLayout(this);
        keysText.setOrientation(LinearLayout.VERTICAL);
        keysText.addView(createSectionTitle("SSH keys"));
        keysText.addView(createCaption(UiCopy.sshKeySummary(account.publicKeyCount())),
                topMargin(dp(3)));
        keysRow.addView(keysText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button manageKeys = createSecondaryButton("Manage");
        manageKeys.setEnabled(editable);
        manageKeys.setOnClickListener(view ->
                openDetailPage(DetailPage.SSH_KEYS, account.username()));
        keysRow.addView(manageKeys);
        keysCard.addView(keysRow);
        page.addView(keysCard, cardMargins());

        Button delete = createActionButton("Delete user", false);
        delete.setEnabled(editable);
        delete.setOnClickListener(view -> confirmDeleteUser(account));
        page.addView(delete, fullWidthMargins(dp(18)));
        return wrapPage(page);
    }

    private View buildSshKeysPage() {
        UserAccount account = findAccount(detailUsername);
        if (account == null) {
            detailPage = DetailPage.NONE;
            detailUsername = "";
            return buildUsersPage();
        }
        boolean editable = isConfigurationEditable() && !userStore.hasStorageError();
        LinearLayout page = createDetailPage(account.username(), "SSH keys", "Sign-in keys");
        Button add = createActionButton("+ Add key", true);
        add.setEnabled(editable);
        add.setOnClickListener(view -> openDetailPage(DetailPage.ADD_KEY, account.username()));
        page.addView(add, fullWidthMargins(dp(14)));

        List<UserPublicKey> keys = userStore.listPublicKeys(account.username());
        if (keys.isEmpty()) {
            LinearLayout empty = createCard();
            empty.addView(createSectionTitle("No SSH keys"));
            empty.addView(createBodyText("Add a key by QR code or paste."), topMargin(dp(6)));
            page.addView(empty, cardMargins());
        } else {
            for (UserPublicKey key : keys) {
                LinearLayout card = createCard();
                card.addView(createText(
                        key.label(), UiTypeScale.BODY, R.color.text_primary, MEDIUM));
                card.addView(createCaption(
                        PublicKeyImporter.friendlyType(key.keyType())), topMargin(dp(4)));
                TextView fingerprint = createText(
                        key.fingerprint(), UiTypeScale.CAPTION,
                        R.color.text_secondary, MONOSPACE);
                fingerprint.setTextIsSelectable(true);
                card.addView(fingerprint, topMargin(dp(7)));
                Button delete = createSecondaryButton("Delete");
                delete.setTextColor(color(R.color.danger));
                delete.setEnabled(editable);
                delete.setOnClickListener(view -> confirmDeletePublicKey(account, key));
                card.addView(delete, topMargin(dp(10)));
                page.addView(card, cardMargins());
            }
        }
        return wrapPage(page);
    }

    private View buildAddKeyPage() {
        UserAccount account = findAccount(detailUsername);
        if (account == null) {
            detailPage = DetailPage.NONE;
            detailUsername = "";
            return buildUsersPage();
        }
        boolean editable = isConfigurationEditable() && !userStore.hasStorageError();
        LinearLayout page = createDetailPage("SSH keys", "Add key", account.username());
        Button scan = createActionButton("Scan QR", true);
        scan.setEnabled(editable);
        scan.setOnClickListener(view -> scanPublicKeyQr(account.username()));
        page.addView(scan, fullWidthMargins(dp(14)));

        LinearLayout pasteCard = createCard();
        pasteCard.addView(createSectionTitle("Paste public key"));
        EditText keyInput = createInput("ssh-ed25519 AAAA…", false);
        keyInput.setSingleLine(false);
        keyInput.setMinLines(4);
        keyInput.setMaxLines(7);
        keyInput.setGravity(Gravity.TOP | Gravity.START);
        keyInput.setTypeface(MONOSPACE);
        keyInput.setHorizontallyScrolling(false);
        keyInput.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        pasteCard.addView(keyInput, topMargin(dp(10)));
        Button paste = createSecondaryButton("Paste");
        paste.setEnabled(editable);
        paste.setOnClickListener(view -> pastePublicKeyFromClipboard(keyInput));
        pasteCard.addView(paste, topMargin(dp(8)));
        Button review = createActionButton("Review key", true);
        review.setEnabled(editable);
        review.setOnClickListener(view -> reviewPastedKey(account.username(), keyInput));
        pasteCard.addView(review, topMargin(dp(10)));
        page.addView(pasteCard, cardMargins());
        return wrapPage(page);
    }

    private void reviewPastedKey(String username, EditText keyInput) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        String rawKey = keyInput.getText().toString();
        try {
            PublicKeyImporter.ParsedKey parsed = PublicKeyImporter.parse(rawKey);
            showReviewPublicKeyDialog(username, rawKey, parsed);
        } catch (IllegalArgumentException exception) {
            keyInput.setError(exception.getMessage());
            keyInput.requestFocus();
        }
    }

    private void pastePublicKeyFromClipboard(EditText destination) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null || !clipboard.hasPrimaryClip()) {
            toast("Clipboard is empty");
            return;
        }
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            toast("Clipboard is empty");
            return;
        }
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        if (text == null || text.length() == 0) {
            toast("Clipboard does not contain text");
            return;
        }
        destination.setText(text);
        destination.setSelection(destination.length());
    }

    private void scanPublicKeyQr(String username) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        long requestId = beginQrScanRequest();
        try {
            GmsBarcodeScannerOptions options = new GmsBarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                    .enableAutoZoom()
                    .build();
            GmsBarcodeScanner scanner = GmsBarcodeScanning.getClient(this, options);
            scanner.startScan()
                    .addOnSuccessListener(barcode -> queueQrScanResult(QrScanResult.success(
                            requestId,
                            username,
                            barcode == null ? null : barcode.getRawValue())))
                    .addOnCanceledListener(() -> queueQrScanResult(
                            QrScanResult.canceled(requestId, username)))
                    .addOnFailureListener(exception -> queueQrScanResult(
                            QrScanResult.failure(requestId, username)));
        } catch (RuntimeException exception) {
            queueQrScanResult(QrScanResult.failure(requestId, username));
        }
    }

    private static long beginQrScanRequest() {
        synchronized (QR_RESULT_LOCK) {
            long requestId = ++nextQrScanRequestId;
            activeQrScanRequestId = requestId;
            pendingQrScanResult = null;
            return requestId;
        }
    }

    private static void queueQrScanResult(QrScanResult result) {
        MainActivity activity;
        synchronized (QR_RESULT_LOCK) {
            if (result.requestId != activeQrScanRequestId) {
                return;
            }
            pendingQrScanResult = result;
            activity = resumedQrActivity == null ? null : resumedQrActivity.get();
        }
        if (activity != null) {
            activity.runOnUiThread(activity::deliverPendingQrScanResult);
        }
    }

    private void deliverPendingQrScanResult() {
        QrScanResult result;
        synchronized (QR_RESULT_LOCK) {
            MainActivity resumed = resumedQrActivity == null ? null : resumedQrActivity.get();
            if (resumed != this || isFinishing() || isDestroyed()) {
                return;
            }
            result = pendingQrScanResult;
            if (result == null) {
                return;
            }
            pendingQrScanResult = null;
            activeQrScanRequestId = 0L;
        }

        switch (result.type) {
            case SUCCESS:
                handleScannedPublicKey(result.username, result.rawValue);
                break;
            case CANCELED:
                showPublicKeyManagerAfterScan(result.username);
                break;
            case FAILURE:
                showQrScannerFailure(result.username);
                break;
            default:
                throw new IllegalStateException("Unknown QR scan result");
        }
    }

    private void handleScannedPublicKey(String username, String rawKey) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        if (rawKey == null || rawKey.trim().isEmpty()) {
            showMessage("QR code not accepted", "The QR code did not contain text.");
            return;
        }
        try {
            PublicKeyImporter.ParsedKey parsed = PublicKeyImporter.parse(rawKey);
            showReviewPublicKeyDialog(username, rawKey, parsed);
        } catch (IllegalArgumentException exception) {
            showInvalidScannedKey(username, exception.getMessage());
        }
    }

    private void showPublicKeyManagerAfterScan(String username) {
        if (!isConfigurationEditable()) {
            return;
        }
        UserAccount account = findAccount(username);
        if (account != null) {
            openDetailPage(DetailPage.SSH_KEYS, username);
        }
    }

    private void showInvalidScannedKey(String username, String reason) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("QR code is not a public key")
                .setMessage(reason)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Paste instead", (dialog, which) ->
                        openDetailPage(DetailPage.ADD_KEY, username))
                .show();
    }

    private void showQrScannerFailure(String username) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("QR scanner unavailable")
                .setMessage("Google Play services could not open the QR scanner. You can still "
                        + "paste the public key.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Paste key", (dialog, which) ->
                        openDetailPage(DetailPage.ADD_KEY, username))
                .show();
    }

    private void showReviewPublicKeyDialog(
            String username, String rawKey, PublicKeyImporter.ParsedKey parsed) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        LinearLayout fields = createDialogFields();
        fields.addView(createCaption(
                "Check the fingerprint before adding this key."));
        fields.addView(createBodyText(
                "User: " + username + "\nType: "
                        + PublicKeyImporter.friendlyType(parsed.keyType())), topMargin(dp(12)));
        TextView fingerprint = createText(
                parsed.fingerprint(), UiTypeScale.CAPTION, R.color.text_primary, MONOSPACE);
        fingerprint.setTextIsSelectable(true);
        fingerprint.setPadding(dp(10), dp(10), dp(10), dp(10));
        fingerprint.setBackground(createRoundedBackground(color(R.color.surface_soft), dp(10)));
        fields.addView(fingerprint, topMargin(dp(10)));
        EditText label = createInput("Key name", false);
        label.setText(parsed.suggestedLabel());
        label.setSelection(label.length());
        fields.addView(label, topMargin(dp(10)));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Review SSH key")
                .setView(fields)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Add key", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(view -> submitPublicKey(
                        dialog, username, rawKey, label)));
        dialog.show();
    }

    private void submitPublicKey(
            AlertDialog dialog, String username, String rawKey, EditText labelInput) {
        if (!isConfigurationEditable()) {
            dialog.dismiss();
            showStoppedRequiredDialog();
            return;
        }
        String label = labelInput.getText().toString();
        Button submit = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        Button cancel = dialog.getButton(DialogInterface.BUTTON_NEGATIVE);
        submit.setEnabled(false);
        cancel.setEnabled(false);
        dialog.setCanceledOnTouchOutside(false);
        try {
            credentialWorker.execute(() -> {
                Throwable failure = null;
                try {
                    userStore.addPublicKey(username, rawKey, label);
                } catch (RuntimeException exception) {
                    failure = exception;
                }
                Throwable result = failure;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (result == null) {
                        dialog.dismiss();
                        toast("SSH key added for " + username);
                        openDetailPage(DetailPage.SSH_KEYS, username);
                    } else {
                        submit.setEnabled(true);
                        cancel.setEnabled(true);
                        dialog.setCanceledOnTouchOutside(true);
                        showMessage(
                                "Could not add SSH key",
                                errorMessage(result, "Check the key and try again."));
                    }
                });
            });
        } catch (RejectedExecutionException exception) {
            dialog.dismiss();
        }
    }

    private void confirmDeletePublicKey(UserAccount account, UserPublicKey key) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Delete " + key.label() + "?")
                .setMessage(key.fingerprint()
                        + "\n\nThe matching private key will no longer sign in as "
                        + account.username() + ".")
                .setNegativeButton("Cancel", (dialog, which) ->
                        returnToSshKeys(account.username()))
                .setPositiveButton("Delete", (dialog, which) -> {
                    if (!isConfigurationEditable()) {
                        showStoppedRequiredDialog();
                        return;
                    }
                    try {
                        userStore.deletePublicKey(account.username(), key.id());
                        toast("SSH key deleted");
                        openDetailPage(DetailPage.SSH_KEYS, account.username());
                    } catch (RuntimeException exception) {
                        showMessage(
                                "Could not delete SSH key",
                                errorMessage(exception, "Try again."));
                    }
                })
                .show();
    }

    private void returnToSshKeys(String username) {
        if (isFinishing() || isDestroyed() || !isConfigurationEditable()) {
            return;
        }
        openDetailPage(DetailPage.SSH_KEYS, username);
    }

    private UserAccount findAccount(String username) {
        for (UserAccount account : userStore.list()) {
            if (account.username().equals(username)) {
                return account;
            }
        }
        return null;
    }

    private void submitNewUser(
            AlertDialog dialog,
            EditText usernameInput,
            EditText passwordInput,
            EditText confirmationInput) {
        if (!isConfigurationEditable()) {
            dialog.dismiss();
            showStoppedRequiredDialog();
            return;
        }
        String username = UserStore.normalizeUsername(usernameInput.getText().toString());
        char[] password = copyCharacters(passwordInput.getText());
        char[] confirmation = copyCharacters(confirmationInput.getText());
        passwordInput.getText().clear();
        confirmationInput.getText().clear();
        if (!Arrays.equals(password, confirmation)) {
            Arrays.fill(password, '\0');
            Arrays.fill(confirmation, '\0');
            confirmationInput.setError("Passwords do not match");
            return;
        }
        Arrays.fill(confirmation, '\0');
        Button submit = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        Button cancel = dialog.getButton(DialogInterface.BUTTON_NEGATIVE);
        submit.setEnabled(false);
        cancel.setEnabled(false);
        dialog.setCanceledOnTouchOutside(false);
        try {
            credentialWorker.execute(() -> {
                Throwable failure = null;
                try {
                    userStore.create(username, password);
                } catch (GeneralSecurityException | RuntimeException exception) {
                    failure = exception;
                } finally {
                    Arrays.fill(password, '\0');
                }
                Throwable result = failure;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (result == null) {
                        dialog.dismiss();
                        toast(username + " created");
                        renderSelectedTab();
                    } else {
                        submit.setEnabled(true);
                        cancel.setEnabled(true);
                        dialog.setCanceledOnTouchOutside(true);
                        usernameInput.setError(errorMessage(result, "Could not create account"));
                    }
                });
            });
        } catch (RejectedExecutionException exception) {
            Arrays.fill(password, '\0');
            dialog.dismiss();
        }
    }

    private void showChangePasswordDialog(UserAccount account) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        LinearLayout fields = createDialogFields();
        EditText password = createInput("New password", true);
        EditText confirmation = createInput("Confirm new password", true);
        fields.addView(password);
        fields.addView(confirmation, topMargin(dp(8)));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle((account.passwordEnabled() ? "Change password for " : "Set password for ")
                        + account.username())
                .setView(fields)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(view -> submitChangedPassword(
                        dialog, account, password, confirmation)));
        dialog.show();
    }

    private void submitChangedPassword(
            AlertDialog dialog,
            UserAccount account,
            EditText passwordInput,
            EditText confirmationInput) {
        if (!isConfigurationEditable()) {
            dialog.dismiss();
            showStoppedRequiredDialog();
            return;
        }
        char[] password = copyCharacters(passwordInput.getText());
        char[] confirmation = copyCharacters(confirmationInput.getText());
        passwordInput.getText().clear();
        confirmationInput.getText().clear();
        if (!Arrays.equals(password, confirmation)) {
            Arrays.fill(password, '\0');
            Arrays.fill(confirmation, '\0');
            confirmationInput.setError("Passwords do not match");
            return;
        }
        Arrays.fill(confirmation, '\0');
        Button submit = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        Button cancel = dialog.getButton(DialogInterface.BUTTON_NEGATIVE);
        submit.setEnabled(false);
        cancel.setEnabled(false);
        dialog.setCanceledOnTouchOutside(false);
        try {
            credentialWorker.execute(() -> {
                Throwable failure = null;
                try {
                    userStore.changePassword(account.username(), password);
                } catch (GeneralSecurityException | RuntimeException exception) {
                    failure = exception;
                } finally {
                    Arrays.fill(password, '\0');
                }
                Throwable result = failure;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (result == null) {
                        dialog.dismiss();
                        toast(account.passwordEnabled() ? "Password updated" : "Password set");
                        renderSelectedTab();
                    } else {
                        submit.setEnabled(true);
                        cancel.setEnabled(true);
                        dialog.setCanceledOnTouchOutside(true);
                        passwordInput.setError(errorMessage(
                                result,
                                account.passwordEnabled()
                                        ? "Could not change password"
                                        : "Could not set password"));
                    }
                });
            });
        } catch (RejectedExecutionException exception) {
            Arrays.fill(password, '\0');
            dialog.dismiss();
        }
    }

    private void confirmDeleteUser(UserAccount account) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Delete " + account.username() + "?")
                .setMessage("This removes the login, password, and enrolled public keys. "
                        + "Shared files are not deleted. Existing SSH connections stay open, "
                        + "but this user cannot sign in again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (dialog, which) -> {
                    if (!isConfigurationEditable()) {
                        showStoppedRequiredDialog();
                        return;
                    }
                    try {
                        userStore.delete(account.username());
                        toast(account.username() + " deleted");
                        detailPage = DetailPage.NONE;
                        detailUsername = "";
                        renderSelectedTab();
                    } catch (RuntimeException exception) {
                        showMessage("Could not delete user", errorMessage(exception, "Try again."));
                    }
                })
                .show();
    }

    private void chooseFolder() {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        if (FolderAccessManager.needsAllFilesAccess()) {
            requestAllFilesAccess(true);
            return;
        }
        if (needsStoragePermission()) {
            requestStoragePermissions(true);
            return;
        }
        showFolderChoiceDialog();
    }

    private void requestAllFilesAccess(boolean openPickerWhenGranted) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        AllFilesAccessFollowUp followUp = openPickerWhenGranted
                ? AllFilesAccessFollowUp.OPEN_FOLDER_CHOOSER
                : AllFilesAccessFollowUp.RETURN_ONLY;
        if (!FolderAccessManager.needsAllFilesAccess()) {
            completeGrantedAllFilesAccess(followUp);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Allow all files access")
                .setMessage("Android requires this broader app permission for native commands. "
                        + "SSH and SFTP remain limited to the folder you select.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Open Android settings", (dialog, which) ->
                        launchAllFilesAccessSettings(followUp))
                .show();
    }

    @SuppressLint("InlinedApi")
    private void launchAllFilesAccessSettings(AllFilesAccessFollowUp followUp) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            completeGrantedAllFilesAccess(followUp);
            return;
        }
        allFilesAccessFollowUp = followUp;
        Intent appSettings = new Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + getPackageName()));
        try {
            startActivityForResult(appSettings, REQUEST_ALL_FILES_ACCESS);
            return;
        } catch (ActivityNotFoundException | SecurityException ignored) {
            // Some Android builds expose only the generic All files access screen.
        }
        try {
            startActivityForResult(
                    new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                    REQUEST_ALL_FILES_ACCESS);
        } catch (ActivityNotFoundException | SecurityException exception) {
            allFilesAccessFollowUp = AllFilesAccessFollowUp.NONE;
            showMessage(
                    "Android settings unavailable",
                    "Open Android Settings, find Special access, then allow Pocket SSH to "
                            + "manage all files.");
        }
    }

    private void completeAllFilesAccessRequest() {
        AllFilesAccessFollowUp followUp = allFilesAccessFollowUp;
        if (followUp == AllFilesAccessFollowUp.NONE) {
            return;
        }
        allFilesAccessFollowUp = AllFilesAccessFollowUp.NONE;
        if (FolderAccessManager.needsAllFilesAccess()) {
            showMessage(
                    "All files access is still off",
                    "Allow it in Android Settings before choosing a shared folder.");
            renderSelectedTab();
            return;
        }
        completeGrantedAllFilesAccess(followUp);
    }

    private void completeGrantedAllFilesAccess(AllFilesAccessFollowUp followUp) {
        if (followUp == AllFilesAccessFollowUp.OPEN_FOLDER_CHOOSER) {
            if (isConfigurationEditable()) {
                showFolderChoiceDialog();
            } else {
                showStoppedRequiredDialog();
            }
            return;
        }
        toast("All files access allowed");
        renderSelectedTab();
    }

    private void showFolderChoiceDialog() {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Choose shared folder")
                .setItems(
                        new String[] {
                                "Internal storage",
                                "Download",
                                "Choose another folder"
                        },
                        (dialog, which) -> {
                            if (which == 0) {
                                confirmDirectFolder(
                                        "Share all internal storage?",
                                        "",
                                        "Every SSH account will be able to read and change all "
                                                + "shared files Android allows Pocket SSH to "
                                                + "access. Android still enforces its protected "
                                                + "system and app-data locations.");
                            } else if (which == 1) {
                                confirmDirectFolder(
                                        "Share Download?",
                                        Environment.DIRECTORY_DOWNLOADS,
                                        "Every SSH account will be able to read and change files "
                                                + "in Download.");
                            } else {
                                launchFolderPicker();
                            }
                        })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDirectFolder(String title, String relativePath, String warning) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(warning
                        + "\n\nNew SSH and SFTP logins use this folder as /. Existing "
                        + "sessions keep their current folder.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Share folder", (dialog, which) -> {
                    if (!isConfigurationEditable()) {
                        showStoppedRequiredDialog();
                        return;
                    }
                    try {
                        FolderAccessManager.persistPrimaryRelativePath(this, relativePath);
                        toast("Shared folder saved");
                    } catch (FolderAccessManager.SelectionException exception) {
                        showMessage("Folder not accepted", exception.getMessage());
                    }
                    renderSelectedTab();
                })
                .show();
    }

    private void launchFolderPicker() {
        try {
            startActivityForResult(
                    FolderAccessManager.createDirectoryPickerIntent(), REQUEST_FOLDER);
        } catch (RuntimeException exception) {
            showMessage(
                    "Folder picker unavailable",
                    errorMessage(exception, "Android could not open the directory picker."));
        }
    }

    private void requestStoragePermissions(boolean openPickerWhenGranted) {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        openFolderAfterPermission = openPickerWhenGranted;
        requestPermissions(
                new String[] {
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                },
                REQUEST_STORAGE_PERMISSIONS);
    }

    private boolean needsStoragePermission() {
        return Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q
                && (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                                != PackageManager.PERMISSION_GRANTED
                        || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                != PackageManager.PERMISSION_GRANTED);
    }

    private void confirmClearFolder() {
        if (!isConfigurationEditable()) {
            showStoppedRequiredDialog();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Remove shared folder?")
                .setMessage("New SSH and SFTP logins cannot sign in until another folder "
                        + "is selected. Existing connections keep their current folder. No files "
                        + "will be deleted.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Remove", (dialog, which) -> {
                    if (!isConfigurationEditable()) {
                        showStoppedRequiredDialog();
                        return;
                    }
                    if (FolderAccessManager.clearSelectedTree(this)) {
                        toast("Shared folder removed");
                    } else {
                        showMessage("Could not remove folder", "The saved selection was not cleared.");
                    }
                    renderSelectedTab();
                })
                .show();
    }

    private View buildSettingsPage() {
        LinearLayout page = createPage(
                UiCopy.SETTINGS,
                "Connection, storage and appearance");
        boolean serverSettingsEditable = isServerSettingsEditable();
        boolean folderEditable = isConfigurationEditable();
        if (serverSnapshot.status() == ServerSnapshot.Status.RUNNING) {
            page.addView(createLiveChangesNotice(
                    "Changes are saved now. Port and tunneling apply next start; folder changes "
                            + "apply to new logins."),
                    cardMargins());
        } else if (!serverSettingsEditable || !folderEditable) {
            page.addView(createLockedNotice(
                    "Editing returns when startup or shutdown finishes."),
                    cardMargins());
        }

        LinearLayout connectionCard = createCard();
        connectionCard.addView(createSectionTitle("Connection"));
        LinearLayout portRow = new LinearLayout(this);
        portRow.setOrientation(LinearLayout.HORIZONTAL);
        portRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout portText = new LinearLayout(this);
        portText.setOrientation(LinearLayout.VERTICAL);
        portText.addView(createBodyText("Port"));
        TextView port = createText(String.valueOf(preferences.getPort()),
                25f, R.color.text_primary, MEDIUM);
        port.setContentDescription(serverSnapshot.status() == ServerSnapshot.Status.RUNNING
                ? "Saved next-start port " + preferences.getPort()
                        + ". Current server port " + serverSnapshot.port()
                : "Current port " + preferences.getPort());
        portText.addView(port, topMargin(dp(3)));
        portRow.addView(portText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button edit = createSecondaryButton("Change");
        edit.setEnabled(serverSettingsEditable);
        edit.setOnClickListener(view -> showPortDialog());
        portRow.addView(edit);
        connectionCard.addView(portRow, topMargin(dp(10)));

        LinearLayout tunnelingRow = new LinearLayout(this);
        tunnelingRow.setOrientation(LinearLayout.HORIZONTAL);
        tunnelingRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout tunnelingText = new LinearLayout(this);
        tunnelingText.setOrientation(LinearLayout.VERTICAL);
        tunnelingText.addView(createBodyText("SSH tunneling"));
        tunnelingText.addView(createCaption("-L, -R and -D"), topMargin(dp(2)));
        tunnelingRow.addView(tunnelingText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch allowTunneling = new Switch(this);
        allowTunneling.setShowText(false);
        allowTunneling.setChecked(preferences.isSshTunnelingAllowed());
        allowTunneling.setEnabled(serverSettingsEditable);
        allowTunneling.setContentDescription("Allow SSH -L, -R and -D tunneling");
        allowTunneling.setOnCheckedChangeListener((button, checked) -> {
            if (!button.isPressed()) {
                return;
            }
            if (!isServerSettingsEditable()) {
                button.setChecked(preferences.isSshTunnelingAllowed());
                showServerSettingsLockedDialog();
                return;
            }
            try {
                preferences.setSshTunnelingAllowed(checked);
                toast(ServerState.get().status() == ServerSnapshot.Status.RUNNING
                        ? "Tunneling setting saved for next server start"
                        : (checked ? "SSH tunneling enabled" : "SSH tunneling disabled"));
            } catch (RuntimeException exception) {
                button.setChecked(preferences.isSshTunnelingAllowed());
                showMessage("Could not save setting", exception.getMessage());
            }
        });
        tunnelingRow.addView(allowTunneling);
        connectionCard.addView(tunnelingRow, topMargin(dp(16)));
        if (serverSnapshot.status() == ServerSnapshot.Status.RUNNING) {
            connectionCard.addView(createCaption("Changes apply next server start."),
                    topMargin(dp(10)));
        }
        page.addView(connectionCard, cardMargins());

        boolean selected = FolderAccessManager.hasSelectedFolder(this);
        FolderAccessManager.AccessResult access = FolderAccessManager.inspectRawPathAccess(this);
        LinearLayout storageCard = createCard();
        storageCard.addView(createSectionTitle("Storage"));
        LinearLayout folderRow = new LinearLayout(this);
        folderRow.setOrientation(LinearLayout.HORIZONTAL);
        folderRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout folderText = new LinearLayout(this);
        folderText.setOrientation(LinearLayout.VERTICAL);
        folderText.addView(createBodyText("Shared folder"));
        folderText.addView(createCaption(FolderAccessManager.getSelectedFolderLabel(this)),
                topMargin(dp(2)));
        folderRow.addView(folderText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button changeFolder = createSecondaryButton(selected ? "Change" : "Choose");
        changeFolder.setEnabled(folderEditable);
        changeFolder.setOnClickListener(view -> chooseFolder());
        folderRow.addView(changeFolder);
        storageCard.addView(folderRow, topMargin(dp(10)));
        storageCard.addView(createCaption(access.isReady()
                ? "Read and write access" : access.getMessage()), topMargin(dp(8)));
        if (access.getStatus() == FolderAccessManager.AccessStatus.ALL_FILES_ACCESS_MISSING) {
            Button grant = createSecondaryButton("Allow all files access");
            grant.setEnabled(folderEditable);
            grant.setOnClickListener(view -> requestAllFilesAccess(false));
            storageCard.addView(grant, topMargin(dp(10)));
        } else if (access.getStatus()
                == FolderAccessManager.AccessStatus.RUNTIME_PERMISSION_MISSING) {
            Button grant = createSecondaryButton("Allow file access");
            grant.setEnabled(folderEditable);
            grant.setOnClickListener(view -> requestStoragePermissions(false));
            storageCard.addView(grant, topMargin(dp(10)));
        }
        if (selected) {
            Button removeFolder = createSecondaryButton("Remove folder");
            removeFolder.setTextColor(color(R.color.danger));
            removeFolder.setEnabled(folderEditable);
            removeFolder.setOnClickListener(view -> confirmClearFolder());
            storageCard.addView(removeFolder, topMargin(dp(8)));
        }
        page.addView(storageCard, cardMargins());

        LinearLayout appearanceCard = createCard();
        appearanceCard.addView(createSectionTitle("Appearance"));
        LinearLayout appearanceRow = new LinearLayout(this);
        appearanceRow.setOrientation(LinearLayout.HORIZONTAL);
        appearanceRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout appearanceText = new LinearLayout(this);
        appearanceText.setOrientation(LinearLayout.VERTICAL);
        appearanceText.addView(createBodyText("Theme"));
        String appearanceLabel = preferences.getThemeMode() == AppPreferences.ThemeMode.SYSTEM
                ? "System" : preferences.getThemeMode().label();
        appearanceText.addView(createCaption(appearanceLabel), topMargin(dp(2)));
        appearanceRow.addView(appearanceText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button chooseAppearance = createSecondaryButton("Change");
        chooseAppearance.setOnClickListener(view -> showThemeDialog());
        appearanceRow.addView(chooseAppearance);
        appearanceCard.addView(appearanceRow, topMargin(dp(10)));
        page.addView(appearanceCard, cardMargins());

        LinearLayout power = createCard();
        power.addView(createSectionTitle("While running"));
        LinearLayout awakeRow = new LinearLayout(this);
        awakeRow.setOrientation(LinearLayout.HORIZONTAL);
        awakeRow.setGravity(Gravity.CENTER_VERTICAL);
        awakeRow.addView(createBodyText("Keep phone awake"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        awakeRow.addView(createText("On", 15f, R.color.success, MEDIUM));
        power.addView(awakeRow, topMargin(dp(10)));
        page.addView(power, cardMargins());

        LinearLayout commands = createCard();
        commands.addView(createSectionTitle("Commands"));
        commands.addView(createCaption(
                "Full Toybox suite, BusyBox, and rsync. Run toybox to list commands."),
                topMargin(dp(6)));
        TextView commandList = createText(
                "Files: ls  find  cp  mv  rm  mkdir  touch  ln  chmod  stat  file\n"
                        + "Text: cat  less  more  grep  sed  awk  head  tail  sort  uniq  wc\n"
                        + "Archives: tar  gzip  gunzip  bzip2  bunzip2  unzip\n"
                        + "Transfer: rsync\n"
                        + "Tools: vi  vim  df  du  base64  xxd  md5sum  sha256sum\n"
                        + "Shell: sh  cd  pwd  echo  printf  env  tty  stty  whoami  exit",
                UiTypeScale.CAPTION,
                R.color.text_primary,
                MONOSPACE);
        commandList.setTextIsSelectable(true);
        commandList.setBackground(createRoundedBackground(color(R.color.surface_soft), dp(10)));
        commandList.setPadding(dp(12), dp(12), dp(12), dp(12));
        commands.addView(commandList, topMargin(dp(12)));
        page.addView(commands, cardMargins());

        LinearLayout about = createCard();
        about.addView(createSectionTitle("About"));
        LinearLayout versionRow = new LinearLayout(this);
        versionRow.setOrientation(LinearLayout.HORIZONTAL);
        versionRow.setGravity(Gravity.CENTER_VERTICAL);
        versionRow.addView(createBodyText("App version"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView version = createText(
                "v" + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")",
                15f,
                R.color.text_primary,
                MEDIUM);
        version.setContentDescription(
                "App version " + BuildConfig.VERSION_NAME
                        + ", build " + BuildConfig.VERSION_CODE);
        versionRow.addView(version);
        about.addView(versionRow, topMargin(dp(10)));
        page.addView(about, cardMargins());
        return wrapPage(page);
    }

    private void showThemeDialog() {
        AppPreferences.ThemeMode[] modes = AppPreferences.ThemeMode.values();
        String[] labels = new String[modes.length];
        int selected = 0;
        AppPreferences.ThemeMode current = preferences.getThemeMode();
        for (int index = 0; index < modes.length; index++) {
            labels[index] = modes[index].label();
            if (modes[index] == current) {
                selected = index;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("Appearance")
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    try {
                        preferences.setThemeMode(modes[which]);
                        dialog.dismiss();
                        recreate();
                    } catch (RuntimeException exception) {
                        dialog.dismiss();
                        showMessage(
                                "Could not change appearance",
                                errorMessage(exception, "Try again."));
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showPortDialog() {
        if (!isServerSettingsEditable()) {
            showServerSettingsLockedDialog();
            return;
        }
        EditText input = createInput("Port", false);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(preferences.getPort()));
        input.selectAll();
        LinearLayout fields = createDialogFields();
        fields.addView(input);
        fields.addView(createCaption("Enter a port from 1024 through 65535."), topMargin(dp(8)));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Server port")
                .setView(fields)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(DialogInterface.BUTTON_POSITIVE)
                .setOnClickListener(view -> {
                    if (!isServerSettingsEditable()) {
                        dialog.dismiss();
                        showServerSettingsLockedDialog();
                        return;
                    }
                    final int value;
                    try {
                        value = Integer.parseInt(input.getText().toString().trim());
                    } catch (NumberFormatException exception) {
                        input.setError("Enter a number from 1024 to 65535");
                        return;
                    }
                    if (!AppPreferences.isValidPort(value)) {
                        input.setError("Port must be from 1024 to 65535");
                        return;
                    }
                    try {
                        preferences.setPort(value);
                        dialog.dismiss();
                        toast(ServerState.get().status() == ServerSnapshot.Status.RUNNING
                                ? "Port saved for next server start"
                                : "Port saved");
                        renderSelectedTab();
                    } catch (RuntimeException exception) {
                        input.setError(errorMessage(exception, "Could not save port"));
                    }
                }));
        dialog.show();
    }

    private LinearLayout createPage(String title, String subtitle) {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(16), dp(20), dp(16), dp(24));
        TextView app = createText(
                getString(R.string.app_name),
                UiTypeScale.EYEBROW,
                R.color.primary,
                MEDIUM);
        app.setLetterSpacing(0.08f);
        page.addView(app);
        page.addView(createText(
                title, UiTypeScale.PAGE_TITLE, R.color.text_primary, MEDIUM), topMargin(dp(4)));
        page.addView(createText(
                subtitle, UiTypeScale.PAGE_SUBTITLE, R.color.text_secondary, Typeface.DEFAULT),
                topMargin(dp(6)));
        View spacer = new View(this);
        page.addView(spacer, new LinearLayout.LayoutParams(1, dp(20)));
        return page;
    }

    private ScrollView wrapPage(LinearLayout page) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setBackgroundColor(color(R.color.app_background));
        scroll.addView(page, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private LinearLayout createCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        card.setBackground(createRoundedBackground(color(R.color.surface), dp(18)));
        card.setElevation(dp(1));
        card.setClipToOutline(true);
        return card;
    }

    private TextView createSectionTitle(String value) {
        return createText(value, UiTypeScale.SECTION, R.color.text_primary, MEDIUM);
    }

    private TextView createBodyText(String value) {
        TextView text = createText(
                value, UiTypeScale.BODY, R.color.text_secondary, Typeface.DEFAULT);
        text.setLineSpacing(0f, 1.12f);
        return text;
    }

    private TextView createCaption(String value) {
        TextView text = createText(
                value, UiTypeScale.CAPTION, R.color.text_secondary, Typeface.DEFAULT);
        text.setLineSpacing(0f, 1.08f);
        return text;
    }

    private TextView createText(String value, float sizeSp, int colorResource, Typeface typeface) {
        TextView text = new TextView(this);
        text.setText(value);
        text.setTextSize(sizeSp);
        text.setTextColor(color(colorResource));
        text.setTypeface(typeface);
        text.setIncludeFontPadding(false);
        return text;
    }

    private TextView createCommandText() {
        TextView command = createText(
                "", UiTypeScale.MONOSPACE, R.color.text_primary, MONOSPACE);
        command.setTextIsSelectable(true);
        command.setPadding(dp(12), dp(12), dp(12), dp(12));
        command.setBackground(createRoundedBackground(color(R.color.surface_soft), dp(10)));
        command.setLineSpacing(0f, 1.08f);
        command.setClickable(true);
        command.setFocusable(true);
        command.setMinHeight(dp(48));
        return command;
    }

    private TextView createPill(String value, int backgroundResource, int textResource) {
        TextView pill = createText(value, UiTypeScale.PILL, textResource, MEDIUM);
        pill.setGravity(Gravity.CENTER);
        pill.setPadding(dp(12), dp(6), dp(12), dp(6));
        pill.setBackground(createRoundedBackground(color(backgroundResource), dp(20)));
        return pill;
    }

    private TextView createMetricCard(
            LinearLayout parent, String label, int valueColorResource) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setPadding(dp(14), dp(14), dp(14), dp(14));
        cell.setBackground(createRoundedBackground(color(R.color.surface), dp(14)));
        cell.setElevation(dp(1));
        TextView value = createText("—", UiTypeScale.METRIC, valueColorResource, MEDIUM);
        cell.addView(value);
        cell.addView(createCaption(label), topMargin(dp(5)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        params.setMarginStart(dp(4));
        params.setMarginEnd(dp(4));
        parent.addView(cell, params);
        return value;
    }

    private View createLockedNotice(String message) {
        LinearLayout notice = createCard();
        notice.setBackground(createRoundedBackground(color(R.color.receive_soft), dp(18)));
        TextView title = createText(
                "Please wait", UiTypeScale.BODY, R.color.receive, MEDIUM);
        notice.addView(title);
        notice.addView(createBodyText(message), topMargin(dp(6)));
        return notice;
    }

    private View createLiveChangesNotice(String message) {
        LinearLayout notice = createCard();
        notice.setBackground(createRoundedBackground(color(R.color.primary_soft), dp(18)));
        TextView title = createText(
                "Server running", UiTypeScale.BODY, R.color.primary, MEDIUM);
        notice.addView(title);
        notice.addView(createBodyText(message), topMargin(dp(6)));
        return notice;
    }

    private Button createActionButton(String label, boolean primary) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setTextSize(UiTypeScale.ACTION);
        button.setTypeface(MEDIUM);
        button.setMinHeight(dp(54));
        styleActionButton(button, label, primary);
        return button;
    }

    private void styleActionButton(Button button, String label, boolean primary) {
        int background = color(primary ? R.color.primary : R.color.danger);
        button.setText(label);
        button.setTextColor(contrastText(background));
        button.setBackgroundTintList(ColorStateList.valueOf(background));
    }

    private Button createSecondaryButton(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(UiTypeScale.SECONDARY_ACTION);
        button.setTypeface(MEDIUM);
        button.setMinHeight(dp(48));
        button.setTextColor(color(R.color.primary));
        button.setBackgroundTintList(ColorStateList.valueOf(color(R.color.surface_soft)));
        return button;
    }

    private EditText createInput(String hint, boolean password) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setSingleLine(true);
        input.setTextColor(color(R.color.text_primary));
        input.setHintTextColor(color(R.color.text_secondary));
        input.setTextSize(UiTypeScale.INPUT);
        input.setPadding(dp(4), dp(8), dp(4), dp(8));
        if (password) {
            input.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        return input;
    }

    private LinearLayout createDialogFields() {
        LinearLayout fields = new LinearLayout(this);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(dp(24), dp(8), dp(24), 0);
        return fields;
    }

    private void setPrerequisite(TextView view, boolean ready, String message) {
        view.setText(getString(
                R.string.prerequisite_state,
                ready ? "✓" : "!",
                message));
        view.setTextColor(color(ready ? R.color.primary : R.color.danger));
        view.setContentDescription((ready ? "Ready. " : "Needs action. ") + message);
    }

    private String firstEnabledUsername() {
        for (UserAccount account : userStore.list()) {
            if (account.enabled() && account.hasAuthenticationMethod()) {
                return account.username();
            }
        }
        return "<user>";
    }

    private boolean isConfigurationEditable() {
        return ServerEditPolicy.canEditUsersAndFolders(ServerState.get().status());
    }

    private boolean isServerSettingsEditable() {
        return ServerEditPolicy.canEditPortAndTunneling(ServerState.get().status());
    }

    private void updateKeepScreenOn(ServerSnapshot snapshot) {
        ServerSnapshot.Status status = snapshot.status();
        boolean active = status == ServerSnapshot.Status.STARTING
                || status == ServerSnapshot.Status.RUNNING
                || status == ServerSnapshot.Status.STOPPING;
        if (active) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void showStoppedRequiredDialog() {
        showMessage(
                "Please wait",
                "User and folder changes are briefly unavailable while the server is starting "
                        + "or stopping.");
    }

    private void showServerSettingsLockedDialog() {
        showMessage(
                "Please wait",
                "Port and tunneling changes are briefly unavailable while the server is starting "
                        + "or stopping.");
    }

    private void showMessage(String title, String message) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("OK", null)
                .show();
    }

    private void copyCommand(String label, TextView source) {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            return;
        }
        clipboard.setPrimaryClip(ClipData.newPlainText(label, source.getText()));
        toast(label + " copied");
    }

    private String formatRate(long bytesPerSecond) {
        return formatBytes(bytesPerSecond) + "/s";
    }

    private String formatBytes(long bytes) {
        return Formatter.formatShortFileSize(this, Math.max(0L, bytes));
    }

    private static String formatUptime(long uptimeMillis) {
        return UiCopy.compactUptime(uptimeMillis);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private static String errorMessage(Throwable throwable, String fallback) {
        String value = throwable.getMessage();
        return value == null || value.trim().isEmpty() ? fallback : value;
    }

    private static char[] copyCharacters(Editable editable) {
        char[] result = new char[editable.length()];
        editable.getChars(0, editable.length(), result, 0);
        return result;
    }

    private void clearPageReferences() {
        homeStatusCard = null;
        homeStatusTitle = null;
        homeStatusMessage = null;
        homeAddress = null;
        homeSshCommand = null;
        homeSftpCommand = null;
        homeWifiPrerequisite = null;
        homeUserPrerequisite = null;
        homeFolderPrerequisite = null;
        homeServerButton = null;
        monitorGraph = null;
        monitorLiveState = null;
        monitorReceiveRate = null;
        monitorSendRate = null;
        monitorTotalReceived = null;
        monitorTotalSent = null;
        monitorActiveSessions = null;
        monitorUptime = null;
    }

    private GradientDrawable createRoundedBackground(int fillColor, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fillColor);
        background.setCornerRadius(radius);
        return background;
    }

    private LinearLayout.LayoutParams cardMargins() {
        return fullWidthMargins(dp(12));
    }

    private LinearLayout.LayoutParams fullWidthMargins(int bottomMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = bottomMargin;
        return params;
    }

    private LinearLayout.LayoutParams topMargin(int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = margin;
        return params;
    }

    private LinearLayout.LayoutParams weightedButtonParams(int startMargin, int endMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        params.setMarginStart(startMargin);
        params.setMarginEnd(endMargin);
        return params;
    }

    private int color(int resource) {
        return getColor(resource);
    }

    private int contrastText(int backgroundColor) {
        return Color.luminance(backgroundColor) > 0.48 ? Color.rgb(18, 24, 22) : Color.WHITE;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
