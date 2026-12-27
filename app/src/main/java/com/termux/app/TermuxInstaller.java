package com.termux.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.system.Os;
import android.util.Pair;
import android.view.WindowManager;

import com.termux.R;
import com.termux.shared.file.FileUtils;
import com.termux.shared.termux.crash.TermuxCrashUtils;
import com.termux.shared.termux.file.TermuxFileUtils;
import com.termux.shared.interact.MessageDialogUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.markdown.MarkdownUtils;
import com.termux.shared.errors.Error;
import com.termux.shared.android.PackageUtils;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.TermuxUtils;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_PREFIX_DIR_PATH;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR;
import static com.termux.shared.termux.TermuxConstants.TERMUX_STAGING_PREFIX_DIR_PATH;

/**
 * Install the Termux bootstrap packages if necessary by following the below steps:
 * <p/>
 * (1) If $PREFIX already exist, assume that it is correct and be done. Note that this relies on that we do not create a
 * broken $PREFIX directory below.
 * <p/>
 * (2) A progress dialog is shown with "Installing..." message and a spinner.
 * <p/>
 * (3) A staging directory, $STAGING_PREFIX, is cleared if left over from broken installation below.
 * <p/>
 * (4) The zip file is loaded from a shared library.
 * <p/>
 * (5) The zip, containing entries relative to the $PREFIX, is is downloaded and extracted by a zip input stream
 * continuously encountering zip file entries:
 * <p/>
 * (5.1) If the zip entry encountered is SYMLINKS.txt, go through it and remember all symlinks to setup.
 * <p/>
 * (5.2) For every other zip entry, extract it into $STAGING_PREFIX and set execute permissions if necessary.
 */
final class TermuxInstaller {

    private static final String LOG_TAG = "TermuxInstaller";

    /** Performs bootstrap setup if necessary. */
    static void setupBootstrapIfNeeded(final Activity activity, final Runnable whenDone) {
        String bootstrapErrorMessage;
        Error filesDirectoryAccessibleError;

        // This will also call Context.getFilesDir(), which should ensure that termux files directory
        // is created if it does not already exist
        filesDirectoryAccessibleError = TermuxFileUtils.isTermuxFilesDirectoryAccessible(activity, true, true);
        boolean isFilesDirectoryAccessible = filesDirectoryAccessibleError == null;

        // Termux can only be run as the primary user (device owner) since only that
        // account has the expected file system paths. Verify that:
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !PackageUtils.isCurrentUserThePrimaryUser(activity)) {
            bootstrapErrorMessage = activity.getString(R.string.bootstrap_error_not_primary_user_message,
                MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            Logger.logError(LOG_TAG, "isFilesDirectoryAccessible: " + isFilesDirectoryAccessible);
            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.exitAppWithErrorMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage);
            return;
        }

        if (!isFilesDirectoryAccessible) {
            bootstrapErrorMessage = Error.getMinimalErrorString(filesDirectoryAccessibleError);
            //noinspection SdCardPath
            if (PackageUtils.isAppInstalledOnExternalStorage(activity) &&
                !TermuxConstants.TERMUX_FILES_DIR_PATH.equals(activity.getFilesDir().getAbsolutePath().replaceAll("^/data/user/0/", "/data/data/"))) {
                bootstrapErrorMessage += "\n\n" + activity.getString(R.string.bootstrap_error_installed_on_portable_sd,
                    MarkdownUtils.getMarkdownCodeForString(TERMUX_PREFIX_DIR_PATH, false));
            }

            Logger.logError(LOG_TAG, bootstrapErrorMessage);
            sendBootstrapCrashReportNotification(activity, bootstrapErrorMessage);
            MessageDialogUtils.showMessage(activity,
                activity.getString(R.string.bootstrap_error_title),
                bootstrapErrorMessage, null);
            return;
        }

        // If prefix directory exists, even if its a symlink to a valid directory and symlink is not broken/dangling
        if (FileUtils.directoryFileExists(TERMUX_PREFIX_DIR_PATH, true)) {
            if (TermuxFileUtils.isTermuxPrefixDirectoryEmpty()) {
                Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" exists but is empty or only contains specific unimportant files.");
            } else {
                whenDone.run();
                return;
            }
        } else if (FileUtils.fileExists(TERMUX_PREFIX_DIR_PATH, false)) {
            Logger.logInfo(LOG_TAG, "The termux prefix directory \"" + TERMUX_PREFIX_DIR_PATH + "\" does not exist but another file exists at its destination.");
        }

        final ProgressDialog progress = ProgressDialog.show(activity, null, activity.getString(R.string.bootstrap_installer_body), true, false);
        new Thread() {
            @Override
            public void run() {
                try {
                    Logger.logInfo(LOG_TAG, "Installing " + TermuxConstants.TERMUX_APP_NAME + " bootstrap packages.");
                    long bootstrapStartTime = System.currentTimeMillis();

                    Error error;

                    // Delete prefix staging directory or any file at its destination
                    error = FileUtils.deleteFile("termux prefix staging directory", TERMUX_STAGING_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Delete prefix directory or any file at its destination
                    error = FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Create prefix staging directory if it does not already exist and set required permissions
                    error = TermuxFileUtils.isTermuxPrefixStagingDirectoryAccessible(true, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    // Create prefix directory if it does not already exist and set required permissions
                    error = TermuxFileUtils.isTermuxPrefixDirectoryAccessible(true, true);
                    if (error != null) {
                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                        return;
                    }

                    Logger.logInfo(LOG_TAG, "Extracting bootstrap zip to prefix staging directory \"" + TERMUX_STAGING_PREFIX_DIR_PATH + "\".");

                    final byte[] buffer = new byte[8096];
                    final List<Pair<String, String>> symlinks = new ArrayList<>(50);

                    final byte[] zipBytes = loadZipBytes();
                    try (ZipInputStream zipInput = new ZipInputStream(new ByteArrayInputStream(zipBytes))) {
                        ZipEntry zipEntry;
                        while ((zipEntry = zipInput.getNextEntry()) != null) {
                            if (zipEntry.getName().equals("SYMLINKS.txt")) {
                                BufferedReader symlinksReader = new BufferedReader(new InputStreamReader(zipInput));
                                String line;
                                while ((line = symlinksReader.readLine()) != null) {
                                    String[] parts = line.split("←");
                                    if (parts.length != 2)
                                        throw new RuntimeException("Malformed symlink line: " + line);
                                    String oldPath = parts[0];
                                    String newPath = TERMUX_STAGING_PREFIX_DIR_PATH + "/" + parts[1];
                                    symlinks.add(Pair.create(oldPath, newPath));

                                    error = ensureDirectoryExists(new File(newPath).getParentFile());
                                    if (error != null) {
                                        showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                                        return;
                                    }
                                }
                            } else {
                                String zipEntryName = zipEntry.getName();
                                File targetFile = new File(TERMUX_STAGING_PREFIX_DIR_PATH, zipEntryName);
                                boolean isDirectory = zipEntry.isDirectory();

                                error = ensureDirectoryExists(isDirectory ? targetFile : targetFile.getParentFile());
                                if (error != null) {
                                    showBootstrapErrorDialog(activity, whenDone, Error.getErrorMarkdownString(error));
                                    return;
                                }

                                if (!isDirectory) {
                                    try (FileOutputStream outStream = new FileOutputStream(targetFile)) {
                                        int readBytes;
                                        while ((readBytes = zipInput.read(buffer)) != -1)
                                            outStream.write(buffer, 0, readBytes);
                                    }
                                    if (zipEntryName.startsWith("bin/") || zipEntryName.startsWith("libexec") ||
                                        zipEntryName.startsWith("lib/apt/apt-helper") || zipEntryName.startsWith("lib/apt/methods")) {
                                        //noinspection OctalInteger
                                        Os.chmod(targetFile.getAbsolutePath(), 0700);
                                    }
                                }
                            }
                        }
                    }

                    if (symlinks.isEmpty())
                        throw new RuntimeException("No SYMLINKS.txt encountered");
                    for (Pair<String, String> symlink : symlinks) {
                        Os.symlink(symlink.first, symlink.second);
                    }

                    Logger.logInfo(LOG_TAG, "Moving termux prefix staging to prefix directory.");

                    if (!TERMUX_STAGING_PREFIX_DIR.renameTo(TERMUX_PREFIX_DIR)) {
                        throw new RuntimeException("Moving termux prefix staging to prefix directory failed");
                    }

                    Logger.logInfo(LOG_TAG, "Bootstrap packages installed successfully.");

                    // Recreate env file since termux prefix was wiped earlier
                    TermuxShellEnvironment.writeEnvironmentToFile(activity);

                    // Unity: hold apt/gpgv at bootstrap versions to prevent keyring breakage.
                    // The bootstrap's apt can read its own keyring, but upgraded apt 2.8.1+
                    // with gpgv 2.5.17 (libgcrypt 1.11.2) reports "unsupported filetype" on
                    // the same keyring files. Holding prevents the breaking upgrade.
                    holdAptVersions();

                    // Unity: must be in place before the first package install below.
                    keepExistingConfigFiles();

                    // Unity: inject .bashrc one-shot SSH setup + authorized_keys
                    injectSshBootstrap();

                    // Unity auto-provisioning: if DPC set application restrictions, fetch and run the bootstrap script
                    runUnityProvisioning(activity);

                    // Signal DPC that bootstrap is complete (bash + base packages available).
                    // Enables sharing pipeline to advance to profiling immediately instead
                    // of waiting the full 300s bootstrap window.
                    try {
                        long bootstrapDurationMs = System.currentTimeMillis() - bootstrapStartTime;
                        android.content.Intent signal = new android.content.Intent(
                            "work.unityoperator.unityapp.ACTION_TERMUX_BOOTSTRAP_COMPLETE");
                        signal.setPackage("work.unityoperator.unityapp");
                        signal.putExtra("bootstrapDurationMs", bootstrapDurationMs);
                        activity.sendBroadcast(signal);
                        Logger.logInfo(LOG_TAG, "Bootstrap completion broadcast sent to DPC (" + bootstrapDurationMs + "ms)");
                    } catch (Exception signalEx) {
                        // Non-fatal — DPC may not be installed or may be an older version.
                        // The 300s fallback window handles this case.
                        Logger.logWarn(LOG_TAG, "Failed to send bootstrap completion broadcast: " + signalEx.getMessage());
                    }

                    activity.runOnUiThread(whenDone);

                } catch (final Exception e) {
                    showBootstrapErrorDialog(activity, whenDone, Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)));

                } finally {
                    activity.runOnUiThread(() -> {
                        try {
                            progress.dismiss();
                        } catch (RuntimeException e) {
                            // Activity already dismissed - ignore.
                        }
                    });
                }
            }
        }.start();
    }

    public static void showBootstrapErrorDialog(Activity activity, Runnable whenDone, String message) {
        Logger.logErrorExtended(LOG_TAG, "Bootstrap Error:\n" + message);

        // Send a notification with the exception so that the user knows why bootstrap setup failed
        sendBootstrapCrashReportNotification(activity, message);

        activity.runOnUiThread(() -> {
            try {
                new AlertDialog.Builder(activity).setTitle(R.string.bootstrap_error_title).setMessage(R.string.bootstrap_error_body)
                    .setNegativeButton(R.string.bootstrap_error_abort, (dialog, which) -> {
                        dialog.dismiss();
                        activity.finish();
                    })
                    .setPositiveButton(R.string.bootstrap_error_try_again, (dialog, which) -> {
                        dialog.dismiss();
                        FileUtils.deleteFile("termux prefix directory", TERMUX_PREFIX_DIR_PATH, true);
                        TermuxInstaller.setupBootstrapIfNeeded(activity, whenDone);
                    }).show();
            } catch (WindowManager.BadTokenException e1) {
                // Activity already dismissed - ignore.
            }
        });
    }

    private static void sendBootstrapCrashReportNotification(Activity activity, String message) {
        final String title = TermuxConstants.TERMUX_APP_NAME + " Bootstrap Error";

        // Add info of all install Termux plugin apps as well since their target sdk or installation
        // on external/portable sd card can affect Termux app files directory access or exec.
        TermuxCrashUtils.sendCrashReportNotification(activity, LOG_TAG,
            title, null, "## " + title + "\n\n" + message + "\n\n" +
                TermuxUtils.getTermuxDebugMarkdownString(activity),
            true, false, TermuxUtils.AppInfoMode.TERMUX_AND_PLUGIN_PACKAGES, true);
    }

    static void setupStorageSymlinks(final Context context) {
        final String LOG_TAG = "termux-storage";
        final String title = TermuxConstants.TERMUX_APP_NAME + " Setup Storage Error";

        Logger.logInfo(LOG_TAG, "Setting up storage symlinks.");

        new Thread() {
            public void run() {
                try {
                    Error error;
                    File storageDir = TermuxConstants.TERMUX_STORAGE_HOME_DIR;

                    error = FileUtils.clearDirectory("~/storage", storageDir.getAbsolutePath());
                    if (error != null) {
                        Logger.logErrorAndShowToast(context, LOG_TAG, error.getMessage());
                        Logger.logErrorExtended(LOG_TAG, "Setup Storage Error\n" + error.toString());
                        TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG, title, null,
                            "## " + title + "\n\n" + Error.getErrorMarkdownString(error),
                            true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                        return;
                    }

                    Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/shared, ~/storage/downloads, ~/storage/dcim, ~/storage/pictures, ~/storage/music and ~/storage/movies for directories in \"" + Environment.getExternalStorageDirectory().getAbsolutePath() + "\".");

                    // Get primary storage root "/storage/emulated/0" symlink
                    File sharedDir = Environment.getExternalStorageDirectory();
                    Os.symlink(sharedDir.getAbsolutePath(), new File(storageDir, "shared").getAbsolutePath());

                    File documentsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
                    Os.symlink(documentsDir.getAbsolutePath(), new File(storageDir, "documents").getAbsolutePath());

                    File downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    Os.symlink(downloadsDir.getAbsolutePath(), new File(storageDir, "downloads").getAbsolutePath());

                    File dcimDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
                    Os.symlink(dcimDir.getAbsolutePath(), new File(storageDir, "dcim").getAbsolutePath());

                    File picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
                    Os.symlink(picturesDir.getAbsolutePath(), new File(storageDir, "pictures").getAbsolutePath());

                    File musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC);
                    Os.symlink(musicDir.getAbsolutePath(), new File(storageDir, "music").getAbsolutePath());

                    File moviesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES);
                    Os.symlink(moviesDir.getAbsolutePath(), new File(storageDir, "movies").getAbsolutePath());

                    File podcastsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PODCASTS);
                    Os.symlink(podcastsDir.getAbsolutePath(), new File(storageDir, "podcasts").getAbsolutePath());

                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        File audiobooksDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_AUDIOBOOKS);
                        Os.symlink(audiobooksDir.getAbsolutePath(), new File(storageDir, "audiobooks").getAbsolutePath());
                    }

                    // Dir 0 should ideally be for primary storage
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/app/ContextImpl.java;l=818
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/os/Environment.java;l=219
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/core/java/android/os/Environment.java;l=181
                    // https://cs.android.com/android/platform/superproject/+/android-12.0.0_r32:frameworks/base/services/core/java/com/android/server/StorageManagerService.java;l=3796
                    // https://cs.android.com/android/platform/superproject/+/android-7.0.0_r36:frameworks/base/services/core/java/com/android/server/MountService.java;l=3053

                    // Create "Android/data/com.termux" symlinks
                    File[] dirs = context.getExternalFilesDirs(null);
                    if (dirs != null && dirs.length > 0) {
                        for (int i = 0; i < dirs.length; i++) {
                            File dir = dirs[i];
                            if (dir == null) continue;
                            String symlinkName = "external-" + i;
                            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                            Os.symlink(dir.getAbsolutePath(), new File(storageDir, symlinkName).getAbsolutePath());
                        }
                    }

                    // Create "Android/media/com.termux" symlinks
                    dirs = context.getExternalMediaDirs();
                    if (dirs != null && dirs.length > 0) {
                        for (int i = 0; i < dirs.length; i++) {
                            File dir = dirs[i];
                            if (dir == null) continue;
                            String symlinkName = "media-" + i;
                            Logger.logInfo(LOG_TAG, "Setting up storage symlinks at ~/storage/" + symlinkName + " for \"" + dir.getAbsolutePath() + "\".");
                            Os.symlink(dir.getAbsolutePath(), new File(storageDir, symlinkName).getAbsolutePath());
                        }
                    }

                    Logger.logInfo(LOG_TAG, "Storage symlinks created successfully.");
                } catch (Exception e) {
                    Logger.logErrorAndShowToast(context, LOG_TAG, e.getMessage());
                    Logger.logStackTraceWithMessage(LOG_TAG, "Setup Storage Error: Error setting up link", e);
                    TermuxCrashUtils.sendCrashReportNotification(context, LOG_TAG, title, null,
                        "## " + title + "\n\n" + Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)),
                        true, false, TermuxUtils.AppInfoMode.TERMUX_PACKAGE, true);
                }
            }
        }.start();
    }

    /**
     * Unity: hold apt and gpgv at their bootstrap versions to prevent keyring breakage.
     *
     * The bootstrap ships apt + gpgv + keyring files that are self-consistent.
     * When pkg install upgrades apt to 2.8.1+ with gpgv 2.5.17 (libgcrypt 1.11.2),
     * the new versions report "unsupported filetype" on the same keyring files,
     * breaking all subsequent pkg operations. Holding prevents this upgrade.
     */
    private static void holdAptVersions() {
        try {
            String holdCmd = TERMUX_PREFIX_DIR_PATH + "/bin/apt-mark hold apt gpgv libgcrypt libgpg-error 2>/dev/null";
            Process holdProcess = Runtime.getRuntime().exec(
                new String[]{TERMUX_PREFIX_DIR_PATH + "/bin/sh", "-c", holdCmd});
            int exitCode = holdProcess.waitFor();
            Logger.logInfo(LOG_TAG, "apt-mark hold completed (exit " + exitCode + ")");
        } catch (Exception e) {
            // Non-fatal — if hold fails, the --allow-unauthenticated fallback in
            // termux-bootstrap-v2.sh and sharing-provision.sh will handle it.
            Logger.logWarn(LOG_TAG, "apt-mark hold failed: " + e.getMessage());
        }
    }

    /**
     * Unity: make dpkg keep the existing config file when a package ships a changed one.
     *
     * Otherwise dpkg asks which one to use. Nobody can answer in the background installs, so it
     * waits for ever and holds the apt lock. "-y" does not answer this question. It happens as soon as
     * a package is newer than the bundled bootstrap and its config file changed (openssl.cnf, 2026-12).
     */
    private static void keepExistingConfigFiles() {
        File directory = new File(TERMUX_PREFIX_DIR_PATH + "/etc/dpkg/dpkg.cfg.d");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            Logger.logError(LOG_TAG, "Unity: failed to create " + directory);
            return;
        }
        try (java.io.FileWriter fw = new java.io.FileWriter(new File(directory, "unity-noninteractive"))) {
            fw.write("force-confdef\nforce-confold\n");
        } catch (java.io.IOException e) {
            Logger.logError(LOG_TAG, "Unity: failed to write the dpkg config: " + e.getMessage());
        }
    }

    /**
     * Unity: inject SSH bootstrap files after Termux extraction and install openssh directly.
     *
     * 1. Writes ~/.ssh/authorized_keys with the fleet management SSH key
     * 2. Writes ~/.bashrc with a sshd-restart safety net (ensures sshd on every terminal open)
     * 3. Runs openssh install + sshd start directly via Runtime.exec() — no terminal tap needed
     *
     * The Runtime.exec() call is the primary path. The .bashrc safety net handles edge cases
     * where sshd dies or the device reboots and Termux is opened manually.
     */
    private static void injectSshBootstrap() {
        try {
            String homePath = TermuxConstants.TERMUX_HOME_DIR_PATH;
            File sshDir = new File(homePath, ".ssh");

            // Create ~/.ssh/ (mode 700)
            if (!sshDir.exists() && !sshDir.mkdirs()) {
                Logger.logError(LOG_TAG, "Unity SSH: failed to create .ssh directory");
                return;
            }
            Os.chmod(sshDir.getAbsolutePath(), 0700);

            // Write authorized_keys (mode 600)
            String sshPubKey = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIC8m2s7V4l90N/ceFQYawRB7Sn8x6wpvLQU1R+nWHMNU stigm@devserver";
            File authKeys = new File(sshDir, "authorized_keys");
            try (java.io.FileWriter fw = new java.io.FileWriter(authKeys)) {
                fw.write(sshPubKey + "\n");
            }
            Os.chmod(authKeys.getAbsolutePath(), 0600);

            // Write .bashrc — safety net only (restart sshd if not running)
            File bashrc = new File(homePath, ".bashrc");
            String bashrcContent =
                "# Unity — ensure sshd is running on every terminal open\n" +
                "if command -v sshd > /dev/null 2>&1; then\n" +
                "    pgrep -x sshd > /dev/null || sshd\n" +
                "fi\n";
            try (java.io.FileWriter fw = new java.io.FileWriter(bashrc)) {
                fw.write(bashrcContent);
            }
            Os.chmod(bashrc.getAbsolutePath(), 0644);

            Logger.logInfo(LOG_TAG, "Unity SSH bootstrap files injected (.bashrc + authorized_keys)");

            // Install openssh and start sshd directly — no terminal interaction needed.
            // This runs in the background; logs to ~/unity-ssh-setup.log for debugging.
            // Waits up to 120s for any concurrent apt lock (runUnityProvisioning may race us).
            // If openssh was already installed by the server-side script, just starts sshd.
            String bash = TERMUX_PREFIX_DIR_PATH + "/bin/bash";
            String logFile = homePath + "/unity-ssh-setup.log";
            String script =
                "{"
                + " echo '[unity-ssh] Starting SSH setup...';"
                // Re-assert apt hold — the Java-side holdAptVersions() ran before us,
                // but if it failed silently or the provisioning script races us,
                // this ensures the hold is in place before any pkg operation.
                + " apt-mark hold apt gpgv libgcrypt libgpg-error 2>/dev/null || true;"
                // Wait for apt lock (server-side provisioning may run concurrently).
                // fuser isn't in base Termux, so check the lock file with lsof or just
                // wait for sshd to appear (the server-side script installs it too).
                + " for i in $(seq 1 30); do"
                + "   if command -v sshd > /dev/null 2>&1; then"
                + "     echo '[unity-ssh] openssh already installed (by server-side script)';"
                + "     break;"
                + "   fi;"
                // Try apt — if lock is held, it fails fast and we retry
                + "   if pkg install -y openssh > /dev/null 2>&1; then"
                + "     echo '[unity-ssh] openssh installed successfully';"
                + "     break;"
                + "   fi;"
                + "   echo \"[unity-ssh] apt busy or failed, retrying ($i/30)...\";"
                + "   sleep 5;"
                + " done;"
                + " if command -v sshd > /dev/null 2>&1; then"
                + "   chmod 700 ~/.ssh; chmod 600 ~/.ssh/authorized_keys;"
                + "   pgrep -x sshd > /dev/null || sshd;"
                + "   touch ~/.ssh/.provisioned;"
                + "   echo '[unity-ssh] SSH ready on port 8022';"
                + " else"
                + "   echo '[unity-ssh] openssh install failed after 30 attempts';"
                + " fi;"
                + "} > " + logFile + " 2>&1";
            String[] cmd = {bash, "-c", script};
            String[] env = {
                "HOME=" + homePath,
                "PREFIX=" + TERMUX_PREFIX_DIR_PATH,
                "TMPDIR=" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH,
                "PATH=" + TERMUX_PREFIX_DIR_PATH + "/bin",
                "LANG=en_US.UTF-8",
            };
            Runtime.getRuntime().exec(cmd, env, new File(TERMUX_PREFIX_DIR_PATH));
            Logger.logInfo(LOG_TAG, "Unity SSH setup launched via Runtime.exec(). Log: " + logFile);

        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Unity SSH bootstrap injection failed: " + e.getMessage());
        }
    }

    /**
     * Unity auto-provisioning: reads DPC-provided config via Application Restrictions
     * and fetches the bootstrap script from the server. The script is executed in the
     * background using the freshly-bootstrapped Termux bash.
     *
     * The DPC (Device Owner) sets restrictions via DevicePolicyManager.setApplicationRestrictions().
     * Termux reads them via RestrictionsManager — no filesystem access needed, works on all
     * Android versions including 11+ with scoped storage.
     *
     * Expected restriction keys: deviceId, deviceSecret, baseUrl
     */
    private static void runUnityProvisioning(android.content.Context context) {
        try {
            android.content.RestrictionsManager rm = (android.content.RestrictionsManager)
                context.getSystemService(android.content.Context.RESTRICTIONS_SERVICE);

            // Retry reading restrictions — the DPC may set them after install but before
            // bootstrap completes, or slightly after. Poll up to 30 seconds (6 x 5s).
            android.os.Bundle restrictions = null;
            for (int attempt = 1; attempt <= 6; attempt++) {
                restrictions = rm != null ? rm.getApplicationRestrictions() : null;
                if (restrictions != null && !restrictions.isEmpty()) {
                    Logger.logInfo(LOG_TAG, "Unity application restrictions found on attempt " + attempt);
                    break;
                }
                if (attempt < 6) {
                    Logger.logInfo(LOG_TAG, "No Unity application restrictions (attempt " + attempt + "/6) — waiting 5s...");
                    try { Thread.sleep(5000); } catch (InterruptedException ignored) {}
                }
            }

            if (restrictions == null || restrictions.isEmpty()) {
                Logger.logInfo(LOG_TAG, "No Unity application restrictions after 6 attempts — skipping auto-provisioning.");
                return;
            }

            String deviceId = restrictions.getString("deviceId");
            String deviceSecret = restrictions.getString("deviceSecret");
            String baseUrl = restrictions.getString("baseUrl");

            if (deviceId == null || deviceSecret == null || baseUrl == null) {
                Logger.logError(LOG_TAG, "Unity application restrictions missing required fields (deviceId/deviceSecret/baseUrl).");
                return;
            }

            Logger.logInfo(LOG_TAG, "Unity config received via Application Restrictions. Starting provisioning...");

            String url = baseUrl.replaceAll("/+$", "") + "/api/provisioning/termux/bootstrap";
            UnityBootstrapFetcher fetcher = new UnityBootstrapFetcher(url, deviceId, deviceSecret, Thread::sleep,
                message -> Logger.logWarn(LOG_TAG, message));
            File cacheDir = context.getCacheDir();

            // The retries can take minutes; the caller still has to signal the DPC and open the terminal.
            new Thread(() -> {
                try {
                    runUnityBootstrapScript(fetcher.fetch(), cacheDir);
                } catch (Exception e) {
                    Logger.logError(LOG_TAG, "Unity auto-provisioning failed: " + e.getMessage());
                }
            }, "unity-provisioning").start();

        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Unity auto-provisioning failed: " + e.getMessage());
        }
    }

    /** Runs a completely downloaded bootstrap script in the background. Output goes to ~/unity-provisioning.log. */
    private static void runUnityBootstrapScript(byte[] script, File directory) throws Exception {
        // The script contains the device secret: keep it in app-private storage and delete it after the run.
        File scriptFile = File.createTempFile("unity-bootstrap", ".sh", directory);
        try {
            Os.chmod(scriptFile.getAbsolutePath(), 0600);
            try (FileOutputStream out = new FileOutputStream(scriptFile)) {
                out.write(script);
            }

            // The values are passed as positional parameters, so the shell never parses them as code.
            String logFile = TermuxConstants.TERMUX_HOME_DIR_PATH + "/unity-provisioning.log";
            String[] cmd = {TERMUX_PREFIX_DIR_PATH + "/bin/bash", "-c",
                "\"$BASH\" \"$1\" < /dev/null > \"$2\" 2>&1; rm -f \"$1\"",
                "unity-provisioning", scriptFile.getAbsolutePath(), logFile};

            String[] env = {
                "HOME=" + TermuxConstants.TERMUX_HOME_DIR_PATH,
                "PREFIX=" + TERMUX_PREFIX_DIR_PATH,
                "TMPDIR=" + TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH,
                "PATH=" + TERMUX_PREFIX_DIR_PATH + "/bin",
                "LANG=en_US.UTF-8",
            };

            Runtime.getRuntime().exec(cmd, env, TERMUX_PREFIX_DIR);
            Logger.logInfo(LOG_TAG, "Unity provisioning script launched. Log: " + logFile);
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            scriptFile.delete();
            throw e;
        }
    }

    private static Error ensureDirectoryExists(File directory) {
        return FileUtils.createDirectoryFile(directory.getAbsolutePath());
    }

    public static byte[] loadZipBytes() {
        // Only load the shared library when necessary to save memory usage.
        System.loadLibrary("termux-bootstrap");
        return getZip();
    }

    public static native byte[] getZip();

}
