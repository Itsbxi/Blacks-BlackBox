package top.niunaijun.blackbox.utils;

import android.content.pm.ApplicationInfo;
import android.os.Build;

import java.io.File;

import top.niunaijun.blackbox.app.BActivityThread;

/**
 * Registry of large, split-APK social apps that are known to be fragile
 * under virtualization, plus pre-launch diagnostics for them.
 *
 * <p>History: this class used to claim "crash prevention" while doing
 * nothing -- {@code applyCrashPrevention()} was never called, its strategy
 * map was never populated, and the install* methods only logged (one set
 * {@code webview.*} system properties that Android does not read). Dead
 * code that looks like a fix is worse than no code: it sends debugging in
 * the wrong direction. It now does the one genuinely useful thing at this
 * stage: before {@code makeApplication()}, verify that the guest's code
 * paths (base, splits, native library dir) actually exist on disk and log
 * precisely what is missing. A cloned TikTok whose host install was
 * updated, or whose splits were never hydrated, then fails with a clear
 * log line instead of an unexplained stuck loading screen.
 */
public class SocialMediaAppCrashPrevention {
    private static final String TAG = "SocialMediaCrashPrevention";

    private static final String[] SOCIAL_MEDIA_PACKAGES = {
        "com.facebook.katana",
        "com.facebook.orca",
        "com.instagram.android",
        "com.whatsapp",
        "org.telegram.messenger",
        "com.twitter.android",
        // TikTok: global, plus regional variants.
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.ss.android.ugc.aweme",
        "com.snapchat.android",
        "com.google.android.youtube",
        "com.linkedin.android",
        "com.discord",
        "com.reddit.frontpage",
        "com.spotify.music",
        "com.netflix.mediaclient",
        "com.amazon.avod.thirdpartyclient"
    };

    public static boolean isSocialMediaApp(String packageName) {
        if (packageName == null) {
            return false;
        }
        for (String socialMediaPackage : SOCIAL_MEDIA_PACKAGES) {
            if (socialMediaPackage.equals(packageName)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isSocialMediaApp() {
        return isSocialMediaApp(BActivityThread.getAppPackageName());
    }

    /**
     * Pre-{@code makeApplication()} diagnostics for known-fragile guests.
     * Logs (does not alter) missing code paths so a stuck-loading report
     * can be matched to a concrete cause in logcat.
     */
    public static void applyCrashPrevention(String packageName, ApplicationInfo applicationInfo) {
        if (!isSocialMediaApp(packageName)) {
            return;
        }
        Slog.i(TAG, "Launching known-fragile guest " + packageName
                + " on Android " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + ")");
        if (applicationInfo == null) {
            Slog.e(TAG, packageName + ": ApplicationInfo is null before makeApplication");
            return;
        }
        logIfMissing(packageName, "sourceDir", applicationInfo.sourceDir);
        if (applicationInfo.splitSourceDirs == null
                || applicationInfo.splitSourceDirs.length == 0) {
            // Not automatically fatal (some guests are single-APK), but for
            // Play-delivered TikTok/Instagram this means the native-lib and
            // resource splits were never hydrated from the host install.
            Slog.w(TAG, packageName + ": no splitSourceDirs; if this guest was "
                    + "cloned from a Play split install, its splits are missing");
        } else {
            for (String split : applicationInfo.splitSourceDirs) {
                logIfMissing(packageName, "splitSourceDir", split);
            }
        }
        logIfMissing(packageName, "nativeLibraryDir", applicationInfo.nativeLibraryDir);
    }

    private static void logIfMissing(String packageName, String label, String path) {
        if (path == null || path.isEmpty()) {
            Slog.e(TAG, packageName + ": " + label + " is empty");
        } else if (!new File(path).exists()) {
            Slog.e(TAG, packageName + ": " + label + " does not exist: " + path
                    + " (stale clone paths after a host app update?)");
        }
    }

    public static String getCrashPreventionStatus() {
        return "Social Media Guest Diagnostics:\n"
                + "Current App: " + BActivityThread.getAppPackageName() + "\n"
                + "Is Social Media App: " + isSocialMediaApp() + "\n"
                + "Android Version: " + Build.VERSION.RELEASE
                + " (API " + Build.VERSION.SDK_INT + ")\n";
    }
}
