package top.niunaijun.blackbox.core.patch;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.ModuleXposedInterface;

/**
 * Built-in "Patch" tool: a catalog of universal, per-app patches that
 * need no patch file. Each patch hooks well-known SDK entry points by
 * class + method name (all overloads) inside the guest process, the
 * same LSPlant mechanism as LainPatch rules. Classes the guest does
 * not ship are skipped silently, so one catalog works for every app;
 * the apply log reports how many hooks actually landed.
 *
 * Safety rules (learned from guest freeze/boot-loop reports):
 * - Only void/boolean/numeric-returning methods are nopped, so a hook
 *   can never hand the guest a null object it would dereference.
 * - SDK init/initialize/start/configure/connect methods are NEVER
 *   nopped: guests commonly gate their splash/startup on the init
 *   callback, so swallowing it hangs the app forever, and ad-view
 *   constructors may throw when their SDK was never initialized.
 *   Let SDKs initialize; block only load/show/log entry points.
 * - Remove Ads callback overloads (e.g. AdMob InterstitialAd.load
 *   with an InterstitialAdLoadCallback) are intercepted and failed
 *   through the guest's own callback, asynchronously on the main
 *   thread, exactly like a no-fill response: the app continues its
 *   flow and no ad ever loads. Simply skipping those overloads let
 *   real ads through; simply nopping them froze splash flows.
 *   Show calls likewise report dismissal/failure to the stored
 *   FullScreenContentCallback instead of displaying anything.
 *   Other patches still never touch callback overloads.
 * - Abstract/interface methods are never hooked (e.g. Vibrator's
 *   abstract vibrate, AppUpdateManager interface): LSPlant hooks on
 *   them are unreliable and can disturb dispatch for every impl.
 * - A method is hooked at most once per process (HOOKED_IDS), so the
 *   late-SDK retry only adds newly appeared classes instead of
 *   re-registering every hook while the guest is running.
 * - Every target installs in isolation; a failure is logged, never
 *   thrown into guest startup. RuntimePatchEngine additionally
 *   auto-disables universal patches after repeated launches that
 *   never finish Application.onCreate (crash/freeze loop guard).
 * - Patches are opt-in per cloned app and gated on Virtual Root by
 *   RuntimePatchEngine, exactly like patch files. Turning a patch off
 *   and restarting the clone fully reverts it.
 */
public final class UniversalPatch {
    private static final String TAG = "LainPatch";

    /**
     * One thing a universal patch needs from / provides to a guest.
     * A definition declares its needs once; the engine checks what
     * the guest actually has (classes in its dexes, text in its
     * decoded manifest) and applies only the parts that fit, logging
     * each applied/skipped need. This is how a universal patch can
     * carry the same payloads a patch file would (smali, added
     * files/assets, manifest edits, an extra dex) without assuming
     * every guest ships the target SDK.
     */
    public static final class Need {
        public enum Kind {
            /** Runtime LSPlant hooks (installed by install()). */
            HOOKS,
            /** MATCH_REPLACE on guest smali via the dex overlay. */
            SMALI_OVERLAY,
            /** A new .smali class assembled into the overlay dex. */
            ADDED_SMALI,
            /** A new file/asset in the overlay assets zip. */
            ADDED_FILE,
            /** MATCH_REPLACE on the decoded AndroidManifest.xml. */
            MANIFEST,
            /** An extra dex injected into the guest classloader. */
            DEX
        }

        public final Kind kind;
        public final String description;
        /** All must exist in the guest dexes (empty = no gate). */
        public final String[] requiredClasses;
        /** At least one must exist (empty = no gate). */
        public final String[] anyOfClasses;
        /** For MANIFEST: text that must appear in decoded manifest. */
        public final String requiredManifestText;
        public final String target;
        public final String match;
        public final String replace;
        public final boolean regex;
        public final String sourceName;
        /** Inline payload for ADDED_SMALI / ADDED_FILE / DEX. */
        public final byte[] content;

        private Need(Kind kind, String description,
                     String[] requiredClasses, String[] anyOfClasses,
                     String requiredManifestText, String target,
                     String match, String replace, boolean regex,
                     String sourceName, byte[] content) {
            this.kind = kind;
            this.description = description;
            this.requiredClasses = requiredClasses == null
                    ? new String[0] : requiredClasses;
            this.anyOfClasses = anyOfClasses == null
                    ? new String[0] : anyOfClasses;
            this.requiredManifestText = requiredManifestText;
            this.target = target == null ? "" : target;
            this.match = match == null ? "" : match;
            this.replace = replace == null ? "" : replace;
            this.regex = regex;
            this.sourceName = sourceName == null ? "" : sourceName;
            this.content = content;
        }

        public boolean isOverlay() {
            return kind != Kind.HOOKS;
        }

        public static Need hooks(String description,
                                 String... anyOfClasses) {
            return new Need(Kind.HOOKS, description, null, anyOfClasses,
                    null, "", "", "", false, "", null);
        }

        public static Need smaliOverlay(String description, String target,
                                        String match, String replace,
                                        boolean regex,
                                        String... requiredClasses) {
            return new Need(Kind.SMALI_OVERLAY, description,
                    requiredClasses, null, null, target, match, replace,
                    regex, "", null);
        }

        public static Need addedSmali(String description, String target,
                                      String smaliContent,
                                      String... anyOfClasses) {
            return new Need(Kind.ADDED_SMALI, description, null,
                    anyOfClasses, null, target, "", "", false,
                    target, utf8(smaliContent));
        }

        public static Need addedFile(String description, String target,
                                     String textContent,
                                     String... anyOfClasses) {
            return new Need(Kind.ADDED_FILE, description, null,
                    anyOfClasses, null, target, "", "", false,
                    target, utf8(textContent));
        }

        public static Need manifest(String description,
                                    String requiredManifestText,
                                    String match, String replace,
                                    boolean regex) {
            return new Need(Kind.MANIFEST, description, null, null,
                    requiredManifestText, "AndroidManifest.xml", match,
                    replace, regex, "", null);
        }

        public static Need dex(String description, String sourceName,
                               byte[] dexBytes, String... anyOfClasses) {
            return new Need(Kind.DEX, description, null, anyOfClasses,
                    null, "", "", "", false, sourceName, dexBytes);
        }

        private static byte[] utf8(String text) {
            return text == null ? new byte[0]
                    : text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    public static final class Definition {
        public final String id;
        public final String title;
        public final String description;
        /** Bump when needs/payload change; part of overlay cache key. */
        public final int version;
        public final List<Need> needs;
        /** Script-defined hooks: [class, method, mode, value]. */
        public final List<String[]> customHooks;

        public Definition(String id, String title, String description) {
            this(id, title, description, 1, Collections.<Need>emptyList());
        }

        public Definition(String id, String title, String description,
                   int version, List<Need> needs) {
            this(id, title, description, version, needs, null);
        }

        public Definition(String id, String title, String description,
                   int version, List<Need> needs,
                   List<String[]> customHooks) {
            this.id = id;
            this.title = title;
            this.description = description;
            this.version = version;
            this.needs = needs == null
                    ? Collections.<Need>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(needs));
            this.customHooks = customHooks == null
                    ? Collections.<String[]>emptyList()
                    : Collections.unmodifiableList(
                            new ArrayList<>(customHooks));
        }

        public boolean hasOverlayNeeds() {
            for (Need need : needs) {
                if (need.isOverlay()) return true;
            }
            return false;
        }

        /** Short "needs: hooks, manifest, added smali" line for UI/log. */
        public String needsSummary() {
            if (needs.isEmpty()) return "";
            List<String> kinds = new ArrayList<>();
            for (Need need : needs) {
                String label = need.kind.name().toLowerCase(
                        java.util.Locale.ROOT).replace('_', ' ');
                if (!kinds.contains(label)) kinds.add(label);
            }
            return "Needs: " + String.join(", ", kinds)
                    + " (applied only if this app has the target)";
        }

        /**
         * Overlay needs as ordinary LainPatch steps, so the existing
         * DexOverlayBuilder (cache, lock, timeout, manifest diff,
         * asset/dex injection) runs them exactly like a patch file.
         * Detection/gating happens in DexOverlayBuilder per guest.
         */
        public List<LainPatch.Step> overlaySteps() {
            List<LainPatch.Step> steps = new ArrayList<>();
            for (Need need : needs) {
                if (!need.isOverlay()) continue;
                LainPatch.Step step = new LainPatch.Step();
                step.name = id + ": " + need.description;
                step.target = need.target;
                step.match = need.match;
                step.replace = need.replace;
                step.regex = need.regex;
                step.source = need.sourceName;
                step.universalNeed = need;
                step.type = (need.kind == Need.Kind.SMALI_OVERLAY
                        || need.kind == Need.Kind.MANIFEST)
                        ? "MATCH_REPLACE" : "ADD_FILES";
                steps.add(step);
            }
            return steps;
        }

        /** Stable material for the overlay cache key. */
        public String cacheMaterial() {
            StringBuilder sb = new StringBuilder();
            sb.append("universal:").append(id).append(":v").append(version);
            for (Need need : needs) {
                sb.append('|').append(need.kind).append(':')
                        .append(need.description).append(':')
                        .append(need.target).append(':')
                        .append(need.match).append(':')
                        .append(need.replace).append(':')
                        .append(need.regex).append(':')
                        .append(need.sourceName).append(':')
                        .append(need.content == null ? 0
                                : need.content.length).append(':')
                        .append(need.content == null ? 0
                                : Arrays.hashCode(need.content));
            }
            for (String[] hook : customHooks) {
                sb.append("|hook:").append(Arrays.toString(hook));
            }
            return sb.toString();
        }
    }

    // Proof of the needs model: Remove Ads declares hooks plus the
    // overlay payloads it can use. The engine checks the guest:
    // manifest need applies only if the decoded manifest really
    // declares AdActivity; added smali/asset only if an ad SDK
    // class is in the guest dexes. Guests without ads get none of
    // the overlay parts and no overlay build cost beyond detection.
    public static final Definition REMOVE_ADS = new Definition(
            "remove_ads", "Remove Ads",
            "Block AdMob, Unity Ads, AppLovin, IronSource, Facebook, "
                    + "Vungle, Chartboost, InMobi, Pangle and other ad "
                    + "SDKs from loading or showing ads.",
            2, Arrays.asList(
                    Need.hooks("ad SDK load/show hooks",
                            "com.google.android.gms.ads.AdView",
                            "com.unity3d.ads.UnityAds",
                            "com.facebook.ads.InterstitialAd"),
                    Need.manifest("remove AdMob AdActivity from manifest",
                            "com.google.android.gms.ads.AdActivity",
                            "\\s*<activity[^>]*android:name=\""
                                    + "com\\.google\\.android\\.gms"
                                    + "\\.ads\\.AdActivity\"[^>]*"
                                    + "(/>|>[\\s\\S]*?</activity>)",
                            "", true),
                    Need.addedSmali("LainBox ad no-op helper class",
                            "smali/com/lainbox/universal/AdNoop.smali",
                            ".class public final Lcom/lainbox/universal/AdNoop;\n"
                                    + ".super Ljava/lang/Object;\n\n"
                                    + ".method public constructor <init>()V\n"
                                    + "    .locals 0\n"
                                    + "    invoke-direct {p0}, "
                                    + "Ljava/lang/Object;-><init>()V\n"
                                    + "    return-void\n"
                                    + ".end method\n\n"
                                    + ".method public static nothing()V\n"
                                    + "    .locals 0\n"
                                    + "    return-void\n"
                                    + ".end method\n",
                            "com.google.android.gms.ads.AdView",
                            "com.unity3d.ads.UnityAds",
                            "com.facebook.ads.InterstitialAd"),
                    Need.addedFile("Remove Ads marker asset",
                            "assets/lainbox/remove_ads.txt",
                            "LainBox Remove Ads universal patch active\n",
                            "com.google.android.gms.ads.AdView",
                            "com.unity3d.ads.UnityAds",
                            "com.facebook.ads.InterstitialAd")));
    public static final Definition REMOVE_TRACKING = new Definition(
            "remove_tracking", "Remove Tracking",
            "Stop Firebase Analytics, AppsFlyer, Adjust, Amplitude, "
                    + "Mixpanel, Segment and Facebook event logging.");
    public static final Definition ALLOW_SCREENSHOTS = new Definition(
            "allow_screenshots", "Allow Screenshots",
            "Strip FLAG_SECURE so screenshots and screen recording "
                    + "work in apps that block them.");
    public static final Definition BLOCK_VIBRATION = new Definition(
            "block_vibration", "Block Vibration",
            "Silence vibrator calls from this app.");
    public static final Definition BLOCK_UPDATE_PROMPTS = new Definition(
            "block_update_prompts", "Block Update Prompts",
            "Stop Play in-app update flows and common update-checker "
                    + "libraries from nagging you to update this app.");
    public static final Definition DISABLE_HAPTIC = new Definition(
            "disable_haptic_feedback", "Disable Haptic Feedback",
            "Stop taps and long-presses in this app from buzzing. "
                    + "Use Block Vibration for the motor itself.");
    public static final Definition KEEP_SCREEN_ON = new Definition(
            "keep_screen_on", "Keep Screen On",
            "Keep the display awake while this app is in front.");

    // Lucky Patcher-style generic patterns, reimplemented from
    // the well-known public SDK surfaces (no LP code): license
    // policies answer "allowed", root/emulator probes answer
    // "clean", signature verifiers answer "valid", billing flow
    // answers OK locally. All opt-in per clone, Virtual Root
    // gated, revert by toggling off + restart. Classes a guest
    // does not ship are skipped; the log counts what landed.
    public static final Definition REMOVE_LICENSE_CHECK = new Definition(
            "remove_license_check", "Remove License Check",
            "Play LVL / Pairip license policies always allow access "
                    + "(ServerManagedPolicy, APKExpansionPolicy, "
                    + "StrictPolicy allowAccess, Pairip LicenseClient).",
            1, Arrays.asList(Need.hooks("license policy hooks",
                    "com.google.android.vending.licensing.ServerManagedPolicy",
                    "com.pairip.licensecheck.LicenseClient")));
    public static final Definition REMOVE_SIGNATURE_CHECK = new Definition(
            "remove_signature_check", "Remove Signature Check",
            "Signature.verify / MessageDigest.isEqual / Signature "
                    + "equals always report valid. Opt-in: this also "
                    + "weakens in-app crypto comparisons while on.",
            1, Arrays.asList(Need.hooks("signature verifier hooks",
                    "java.security.Signature")));
    public static final Definition HIDE_ROOT = new Definition(
            "hide_root", "Hide Root / Emulator",
            "RootBeer and common root/emulator probes report a clean "
                    + "physical device.",
            1, Arrays.asList(Need.hooks("root probe hooks",
                    "com.scottyab.rootbeer.RootBeer")));
    public static final Definition EMULATE_PURCHASES = new Definition(
            "emulate_purchases", "Emulate Purchases (test)",
            "Play Billing launchBillingFlow answers OK locally and "
                    + "acknowledge/consume are no-ops, for testing "
                    + "purchase flows in your own clones. No real "
                    + "purchase or entitlement is created server-side.",
            1, Arrays.asList(Need.hooks("billing flow hooks",
                    "com.android.billingclient.api.BillingClientImpl",
                    "com.android.billingclient.api.BillingClient")));
    public static final Definition DISABLE_CERT_PINNING = new Definition(
            "disable_cert_pinning", "Disable Certificate Pinning",
            "OkHttp CertificatePinner and TrustManagerImpl chain "
                    + "checks become no-ops (debugging your own apps).",
            1, Arrays.asList(Need.hooks("pinning hooks",
                    "okhttp3.CertificatePinner")));
    public static final Definition ALLOW_BACKUP = new Definition(
            "allow_backup", "Allow Backup",
            "Manifest android:allowBackup=false becomes true.",
            1, Arrays.asList(Need.manifest("allowBackup=true",
                    "android:allowBackup=\"false\"",
                    "android:allowBackup=\"false\"",
                    "android:allowBackup=\"true\"", false)));
    public static final Definition DEBUGGABLE = new Definition(
            "debuggable", "Debuggable",
            "Manifest android:debuggable=false becomes true.",
            1, Arrays.asList(Need.manifest("debuggable=true",
                    "android:debuggable=\"false\"",
                    "android:debuggable=\"false\"",
                    "android:debuggable=\"true\"", false)));
    public static final Definition REMOVE_INTEGRITY_CHECK = new Definition(
            "remove_integrity_check", "Remove Integrity Check",
            "Play Integrity / SafetyNet attestation entry points "
                    + "are nopped where they return nothing the guest "
                    + "must dereference.",
            1, Arrays.asList(Need.hooks("integrity hooks",
                    "com.google.android.play.core.integrity.IntegrityManager",
                    "com.google.android.gms.safetynet.SafetyNetClient")));

    public static final List<Definition> CATALOG = Arrays.asList(
            REMOVE_ADS, REMOVE_TRACKING, REMOVE_LICENSE_CHECK,
            REMOVE_SIGNATURE_CHECK, HIDE_ROOT, EMULATE_PURCHASES,
            DISABLE_CERT_PINNING, ALLOW_BACKUP, DEBUGGABLE,
            REMOVE_INTEGRITY_CHECK, ALLOW_SCREENSHOTS,
            BLOCK_VIBRATION, BLOCK_UPDATE_PROMPTS, DISABLE_HAPTIC,
            KEEP_SCREEN_ON);

    private UniversalPatch() {
    }

    public static Definition byId(String id) {
        for (Definition definition : CATALOG) {
            if (definition.id.equals(id)) return definition;
        }
        return null;
    }

    /** Result of one install attempt, for logging + retry decisions. */
    public static final class InstallResult {
        public final String summary;
        /** Target classes present in the guest / total in catalog. */
        public final int classesFound;
        public final int classesTotal;
        /** Hooks newly installed by this call (retries add only new). */
        public final int hooksInstalled;

        InstallResult(String summary, int classesFound, int classesTotal,
                      int hooksInstalled) {
            this.summary = summary;
            this.classesFound = classesFound;
            this.classesTotal = classesTotal;
            this.hooksInstalled = hooksInstalled;
        }
    }

    /** Hook ids already installed in this process; never re-register. */
    private static final Set<String> HOOKED_IDS =
            ConcurrentHashMap.newKeySet();

    /**
     * Install one universal patch. Never throws. Safe to call again
     * later (late-loaded SDK dexes): already-hooked methods are
     * skipped, only newly appeared classes get hooks.
     */
    public static InstallResult install(Definition definition,
                                        Context context,
                                        ModuleXposedInterface xposed) {
        try {
            if (definition == REMOVE_ADS) {
                InstallResult result = hookTargets(xposed,
                        context.getClassLoader(), AD_TARGETS, true);
                int extra = installAdActivityBlock(xposed);
                if (context instanceof Application) {
                    registerAdViewGuard((Application) context);
                }
                return new InstallResult(result.summary
                        + ", ad-activity block x" + extra,
                        result.classesFound, result.classesTotal,
                        result.hooksInstalled + extra);
            }
            if (definition == REMOVE_TRACKING) {
                return hookTargets(xposed, context.getClassLoader(),
                        TRACKING_TARGETS, false);
            }
            if (definition == ALLOW_SCREENSHOTS) {
                return installAllowScreenshots(xposed);
            }
            if (definition == BLOCK_VIBRATION) {
                return hookTargets(xposed, context.getClassLoader(),
                        VIBRATION_TARGETS, false);
            }
            if (definition == BLOCK_UPDATE_PROMPTS) {
                return hookTargets(xposed, context.getClassLoader(),
                        UPDATE_PROMPT_TARGETS, false);
            }
            if (definition == DISABLE_HAPTIC) {
                return hookTargets(xposed, context.getClassLoader(),
                        HAPTIC_TARGETS, false);
            }
            if (definition == REMOVE_LICENSE_CHECK) {
                return hookTargets(xposed, context.getClassLoader(),
                        LICENSE_TARGETS, false);
            }
            if (definition == REMOVE_SIGNATURE_CHECK) {
                return hookTargets(xposed, context.getClassLoader(),
                        SIGNATURE_TARGETS, false);
            }
            if (definition == HIDE_ROOT) {
                return hookTargets(xposed, context.getClassLoader(),
                        ROOT_TARGETS, false);
            }
            if (definition == EMULATE_PURCHASES) {
                return hookTargets(xposed, context.getClassLoader(),
                        BILLING_TARGETS, false);
            }
            if (definition == DISABLE_CERT_PINNING) {
                return hookTargets(xposed, context.getClassLoader(),
                        PINNING_TARGETS, false);
            }
            if (definition == REMOVE_INTEGRITY_CHECK) {
                return hookTargets(xposed, context.getClassLoader(),
                        INTEGRITY_TARGETS, false);
            }
            if (definition == ALLOW_BACKUP
                    || definition == DEBUGGABLE) {
                return new InstallResult(
                        "manifest need only (overlay log)", 1, 1, 0);
            }
            if (!definition.customHooks.isEmpty()) {
                return hookTargets(xposed, context.getClassLoader(),
                        customTargets(definition), false);
            }
            if (definition == KEEP_SCREEN_ON) {
                if (!(context instanceof Application)) {
                    return new InstallResult(
                            "deferred until Application exists", 0, 1, 0);
                }
                return installKeepScreenOn((Application) context);
            }
            return new InstallResult("unknown universal patch", 0, 0, 0);
        } catch (Throwable t) {
            Log.w(TAG, "Universal patch " + definition.id + " failed", t);
            return new InstallResult("FAILED: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage(),
                    0, 0, 0);
        }
    }

    /** One hook target: a class plus the method names to nop. */
    private static final class Target {
        static final int NOP = 0;
        static final int RETURN_TRUE = 1;
        static final int RETURN_FALSE = 2;
        static final int FAKE_BILLING_OK = 3;
        static final int RETURN_VALUE = 4;
        final String className;
        final String[] methods;
        final int mode;
        final String value;

        Target(String className, String... methods) {
            this(className, NOP, "", methods);
        }

        Target(String className, int mode, String... methods) {
            this(className, mode, "", methods);
        }

        Target(String className, int mode, String value,
               String[] methods) {
            this.className = className;
            this.mode = mode;
            this.value = value == null ? "" : value;
            this.methods = methods;
        }
    }

    private static Target[] customTargets(Definition definition) {
        List<Target> out = new ArrayList<>();
        for (String[] hook : definition.customHooks) {
            if (hook.length < 3) continue;
            int mode = Target.NOP;
            String value = hook.length > 3 ? hook[3] : "";
            if (hook[2].equals("returnTrue")) mode = Target.RETURN_TRUE;
            else if (hook[2].equals("returnFalse")) {
                mode = Target.RETURN_FALSE;
            } else if (hook[2].equals("returnValue")) {
                mode = Target.RETURN_VALUE;
            }
            out.add(new Target(hook[0], mode, value, new String[]{hook[1]}));
        }
        return out.toArray(new Target[0]);
    }

    private static final Target[] LICENSE_TARGETS = {
            new Target("com.google.android.vending.licensing.ServerManagedPolicy",
                    Target.RETURN_TRUE, "allowAccess"),
            new Target("com.google.android.vending.licensing.APKExpansionPolicy",
                    Target.RETURN_TRUE, "allowAccess"),
            new Target("com.google.android.vending.licensing.StrictPolicy",
                    Target.RETURN_TRUE, "allowAccess"),
            new Target("com.google.android.vending.licensing.DeviceLimiter",
                    Target.RETURN_TRUE, "allowDeviceAccess"),
            new Target("com.pairip.licensecheck.LicenseClient",
                    "checkLicense", "initializeLicenseCheck",
                    "processResponse"),
            new Target("com.pairip.licensecheck.LicenseActivity",
                    "showPaywall"),
            new Target("com.amazon.drm.AmazonLicenseVerificationCallback",
                    Target.RETURN_TRUE, "isLicenseVerified"),
    };

    private static final Target[] SIGNATURE_TARGETS = {
            new Target("java.security.Signature",
                    Target.RETURN_TRUE, "verify"),
            new Target("java.security.MessageDigest",
                    Target.RETURN_TRUE, "isEqual"),
            new Target("android.content.pm.Signature",
                    Target.RETURN_TRUE, "equals"),
    };

    private static final Target[] ROOT_TARGETS = {
            new Target("com.scottyab.rootbeer.RootBeer",
                    Target.RETURN_FALSE,
                    "isRooted", "isRootedWithoutBusyBoxCheck",
                    "detectRootManagementApps", "detectPotentiallyDangerousApps",
                    "checkForBinary", "checkForDangerousProps",
                    "checkForRWPaths", "detectTestKeys",
                    "checkSuExists", "checkForRootNative",
                    "checkForMagiskBinary", "checkForMagiskNative"),
            new Target("com.scottyab.rootbeer.util.Utils",
                    Target.RETURN_FALSE, "isRooted"),
            new Target("eu.chainfire.libsuperuser.Shell",
                    Target.RETURN_FALSE, "SU", "available"),
            new Target("com.topjohnwu.superuser.Shell",
                    Target.RETURN_FALSE, "isAppGrantedRoot"),
    };

    private static final Target[] BILLING_TARGETS = {
            new Target("com.android.billingclient.api.BillingClientImpl",
                    Target.FAKE_BILLING_OK, "launchBillingFlow"),
            new Target("com.android.billingclient.api.BillingClientImpl",
                    "acknowledgePurchase", "consumeAsync"),
    };

    private static final Target[] PINNING_TARGETS = {
            new Target("okhttp3.CertificatePinner", "check"),
            new Target("com.android.org.conscrypt.TrustManagerImpl",
                    "checkServerTrusted", "checkClientTrusted",
                    "verifyChain"),
            new Target("org.conscrypt.TrustManagerImpl",
                    "checkServerTrusted", "checkClientTrusted"),
    };

    private static final Target[] INTEGRITY_TARGETS = {
            new Target("com.google.android.gms.safetynet.SafetyNetClient",
                    "attest"),
            new Target("com.google.android.play.core.integrity.IntegrityManager",
                    "requestIntegrityToken"),
            new Target("com.google.android.play.core.integrity.IntegrityManagerFactory",
                    "create"),
    };

    private static final Target[] AD_TARGETS = {
            // Google AdMob (load/show failed via guest callbacks;
            // listener setters only record the callback, then proceed)
            new Target("com.google.android.gms.ads.AdView",
                    "loadAd", "setAdListener"),
            new Target("com.google.android.gms.ads.BaseAdView",
                    "loadAd", "setAdListener"),
            new Target("com.google.android.gms.ads.AdLoader",
                    "loadAd", "loadAds"),
            new Target("com.google.android.gms.ads.interstitial.InterstitialAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.rewarded.RewardedAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.appopen.AppOpenAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.admanager.AdManagerInterstitialAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.admanager.AdManagerAdView",
                    "loadAd", "setAdListener"),
            new Target("com.google.android.gms.ads.nativead.NativeAdView",
                    "setNativeAd"),
            new Target("com.google.android.gms.ads.formats.UnifiedNativeAdView",
                    "setNativeAd"),
            new Target("com.facebook.ads.NativeAd",
                    "loadAd", "setAdListener"),
            new Target("com.facebook.ads.NativeAdLayout", "loadAd"),
            new Target("com.applovin.mediation.nativeAds.MaxNativeAdLoader",
                    "loadAd", "setNativeAdListener"),
            new Target("com.unity3d.mediation.BannerAdView",
                    "load", "destroy"),
            // Unity Ads / Unity Mediation
            new Target("com.unity3d.ads.UnityAds", "load", "show", "isReady"),
            new Target("com.unity3d.mediation.InterstitialAd", "load", "show"),
            new Target("com.unity3d.mediation.RewardedAd", "load", "show"),
            new Target("com.unity3d.mediation.BannerAd", "load"),
            // AppLovin MAX
            new Target("com.applovin.mediation.ads.MaxInterstitialAd",
                    "loadAd", "showAd", "setListener"),
            new Target("com.applovin.mediation.ads.MaxRewardedAd",
                    "loadAd", "showAd", "setListener"),
            new Target("com.applovin.mediation.ads.MaxAdView",
                    "loadAd", "startAutoRefresh"),
            new Target("com.applovin.mediation.ads.MaxAppOpenAd",
                    "loadAd", "showAd"),
            // IronSource / LevelPlay
            new Target("com.ironsource.mediationsdk.IronSource",
                    "loadInterstitial", "showInterstitial",
                    "loadRewardedVideo", "showRewardedVideo",
                    "isInterstitialReady", "isRewardedVideoAvailable",
                    "loadBanner", "displayBanner"),
            // Meta Audience Network
            new Target("com.facebook.ads.AdView", "loadAd", "setAdListener"),
            new Target("com.facebook.ads.InterstitialAd",
                    "loadAd", "show", "setAdListener"),
            new Target("com.facebook.ads.RewardedVideoAd",
                    "loadAd", "show", "setAdListener"),
            new Target("com.facebook.ads.RewardedInterstitialAd",
                    "loadAd", "show"),
            // Vungle (old + new SDK)
            new Target("com.vungle.warren.Vungle", "loadAd", "playAd", "canPlayAd"),
            new Target("com.vungle.ads.InterstitialAd", "load", "play"),
            new Target("com.vungle.ads.RewardedAd", "load", "play"),
            new Target("com.vungle.ads.BannerAd", "load"),
            // Chartboost
            new Target("com.chartboost.sdk.Chartboost",
                    "cacheInterstitial", "showInterstitial",
                    "cacheRewardedVideo", "showRewardedVideo", "hasInterstitial",
                    "hasRewardedVideo"),
            // InMobi
            new Target("com.inmobi.ads.InMobiInterstitial", "load", "show"),
            new Target("com.inmobi.ads.InMobiBanner", "load"),
            // Pangle / TikTok ads SDK
            new Target("com.bytedance.sdk.openadsdk.TTAdNative",
                    "loadInterstitialAd", "loadRewardVideoAd", "loadBannerAd",
                    "loadSplashAd", "loadFeedAd"),
            // StartApp (AdColony/Tapjoy/Mintegral expose only init/
            // configure/connect entry points, which are never nopped;
            // their ad loads go through mediation load/show above)
            new Target("com.startapp.sdk.adsbase.StartAppAd",
                    "loadAd", "showAd"),
            // Amazon Ads
            new Target("com.amazon.device.ads.AdLayout", "loadAd"),
    };

    private static final Target[] TRACKING_TARGETS = {
            new Target("com.google.firebase.analytics.FirebaseAnalytics",
                    "logEvent", "setUserProperty", "setUserId",
                    "setAnalyticsCollectionEnabled", "setSessionTimeoutDuration"),
            new Target("com.appsflyer.AppsFlyerLib",
                    "logEvent", "setUserEmails", "setCustomerUserId"),
            new Target("com.adjust.sdk.Adjust", "trackEvent", "trackAdRevenue"),
            new Target("com.amplitude.api.AmplitudeClient",
                    "logEvent", "logRevenue", "setUserId", "setUserProperties"),
            new Target("com.amplitude.android.Amplitude", "track"),
            new Target("com.mixpanel.android.mpmetrics.MixpanelAPI",
                    "track", "identify", "alias"),
            new Target("com.segment.analytics.Analytics",
                    "track", "screen", "identify", "group", "alias"),
            new Target("com.facebook.appevents.AppEventsLogger",
                    "logEvent", "logPurchase"),
            new Target("com.google.firebase.crashlytics.FirebaseCrashlytics",
                    "log", "recordException", "setUserId", "setCustomKey"),
    };

    private static final Target[] VIBRATION_TARGETS = {
            new Target("android.os.Vibrator", "vibrate"),
            new Target("android.os.VibratorManager", "vibrate"),
    };

    // Only the flow-starting calls are nopped. The info/task calls
    // (getAppUpdateInfo etc.) return objects, so the safe-return
    // filter in hookTargets skips them and the guest never gets a
    // null Task to dereference; an app that checks first simply
    // never gets to show the prompt. Listener registration is left
    // alone for the same reason.
    private static final Target[] UPDATE_PROMPT_TARGETS = {
            // Google Play in-app updates (interface + known impl name;
            // absent classes are skipped silently)
            new Target("com.google.android.play.core.appupdate.AppUpdateManager",
                    "startUpdateFlow", "startUpdateFlowForResult",
                    "completeUpdate"),
            new Target("com.google.android.play.core.appupdate.internal.AppUpdateManagerImpl",
                    "startUpdateFlow", "startUpdateFlowForResult",
                    "completeUpdate"),
            // AppUpdater (javiersantos)
            new Target("com.github.javiersantos.appupdater.AppUpdater",
                    "start"),
            new Target("com.github.javiersantos.appupdater.AppUpdaterUtils",
                    "start"),
            // Siren
            new Target("com.github.jknair.siren.Siren",
                    "checkVersion", "checkVersionByType"),
            // React Native CodePush (checkForUpdate returns a Promise
            // and is filtered out; sync() is the prompt entry point)
            new Target("com.microsoft.codepush.react.CodePush",
                    "sync", "checkForUpdate"),
    };

    // View.performHapticFeedback(int[, int]) returns boolean; nopping
    // it reports "no haptic performed", which callers already handle
    // (devices without a vibrator behave the same way).
    private static final Target[] HAPTIC_TARGETS = {
            new Target("android.view.View", "performHapticFeedback"),
    };

    /** Method names that must never be nopped (see class doc). */
    private static final Set<String> NEVER_NOP = new HashSet<>(Arrays.asList(
            "init", "initialize", "initializeSdk", "start", "configure",
            "connect", "onCreate", "activateApp", "setAppKey",
            "startWithAppId"));

    private static InstallResult hookTargets(ModuleXposedInterface xposed,
                                             ClassLoader loader,
                                             Target[] targets,
                                             boolean failCallbacks) {
        if (xposed == null) {
            return new InstallResult("FAILED: LSPlant unavailable",
                    0, targets.length, 0);
        }
        int hooked = 0;
        int callbackHooks = 0;
        int classesFound = 0;
        List<String> hookedClasses = new ArrayList<>();
        for (Target target : targets) {
            Class<?> clazz;
            try {
                clazz = Class.forName(target.className, false, loader);
            } catch (Throwable missing) {
                continue; // Guest does not ship this SDK; normal.
            }
            classesFound++;
            Set<String> names = new HashSet<>(Arrays.asList(target.methods));
            Method[] methods;
            try {
                methods = clazz.getDeclaredMethods();
            } catch (Throwable t) {
                // Signature types missing from this guest (partial SDK):
                // skip this class, never fail the whole patch/startup.
                Log.w(TAG, "Universal patch: cannot inspect "
                        + target.className, t);
                continue;
            }
            int hookedHere = 0;
            for (Method method : methods) {
                if (!names.contains(method.getName())) continue;
                if (NEVER_NOP.contains(method.getName())) continue;
                if (Modifier.isAbstract(method.getModifiers())) continue;
                if (!isSafeReturn(method.getReturnType())
                        && target.mode != Target.FAKE_BILLING_OK
                        && !(target.mode == Target.RETURN_VALUE
                                && method.getReturnType() == String.class)) {
                    continue;
                }
                if ((target.mode == Target.RETURN_TRUE
                        || target.mode == Target.RETURN_FALSE)
                        && method.getReturnType() != boolean.class
                        && method.getReturnType() != Boolean.class) {
                    continue;
                }
                boolean callback = hasCallbackParam(method);
                // Only Remove Ads may touch callback overloads, and
                // only by failing them through the guest callback.
                if (callback && !failCallbacks) continue;
                String hookId = "lainbox_universal_"
                        + target.className + "#" + method.getName()
                        + Arrays.toString(method.getParameterTypes());
                if (!HOOKED_IDS.add(hookId)) continue; // already hooked
                try {
                    method.setAccessible(true);
                    final Method hookedMethod = method;
                    final String targetClass = target.className;
                    final boolean callbackHook = callback;
                    xposed.hook(method)
                            .setId(hookId)
                            .intercept(chain -> {
                                // Collection toggles must be forced
                                // off, not merely nopped (nopping keeps
                                // the SDK default, which is on).
                                if (hookedMethod.getName()
                                        .equals("setAnalyticsCollectionEnabled")
                                        && chain.getArgs().size() > 0) {
                                    Object[] args = chain.getArgs().toArray();
                                    args[0] = Boolean.FALSE;
                                    return chain.proceed(args);
                                }
                                if (target.mode == Target.RETURN_TRUE) {
                                    return Boolean.TRUE;
                                }
                                if (target.mode == Target.RETURN_FALSE) {
                                    return Boolean.FALSE;
                                }
                                if (target.mode == Target.RETURN_VALUE) {
                                    return parseReturnValue(
                                            hookedMethod.getReturnType(),
                                            target.value);
                                }
                                if (target.mode
                                        == Target.FAKE_BILLING_OK) {
                                    Object fake = fakeBillingResult(
                                            hookedMethod.getReturnType());
                                    if (fake != null) return fake;
                                    return chain.proceed();
                                }
                                if (failCallbacks) {
                                    Object handled = interceptAdCall(
                                            targetClass, hookedMethod,
                                            chain.getThisObject(),
                                            chain.getArgs());
                                    if (handled != NOT_HANDLED) {
                                        return handled;
                                    }
                                    // Listener setter: recorded above,
                                    // let the real setter run.
                                    return chain.proceed();
                                }
                                return RuntimePatchEngine
                                        .defaultValue(hookedMethod.getReturnType());
                            });
                    hooked++;
                    if (callbackHook) callbackHooks++;
                    hookedHere++;
                } catch (Throwable failure) {
                    HOOKED_IDS.remove(hookId);
                    Log.w(TAG, "Universal hook failed: " + target.className
                            + "#" + method.getName(), failure);
                }
            }
            if (hookedHere > 0) {
                String simple = target.className.substring(
                        target.className.lastIndexOf('.') + 1);
                hookedClasses.add(simple + " x" + hookedHere);
                Log.i(TAG, "Universal hooks: " + target.className
                        + " (" + hookedHere + " method(s))");
            }
        }
        String summary = hooked + " new hook(s)"
                + (callbackHooks > 0
                        ? " (" + callbackHooks + " callback-fail)" : "")
                + ", " + classesFound + "/"
                + targets.length + " SDK class(es) present"
                + (hookedClasses.isEmpty() ? ""
                        : " [" + String.join(", ", hookedClasses) + "]");
        return new InstallResult(summary, classesFound, targets.length,
                hooked);
    }

    // ---- Remove Ads callback failure --------------------------------
    // Ad loads are failed through the guest's own callback (like a
    // no-fill response) instead of being skipped (ads showed) or
    // nopped silently (splash flows waiting on the callback froze).

    private static final Object NOT_HANDLED = new Object();
    private static final String BLOCKED_MSG =
            "Ad blocked by LainBox Remove Ads";

    /** Listener/callback recorded per ad instance by its setter. */
    private static final java.util.Map<Object, Object> AD_CALLBACKS =
            Collections.synchronizedMap(new WeakHashMap<>());

    // ---- Block-event logging (apply.log proof) -------------------
    private static volatile int blockLogUserId = -1;
    private static volatile String blockLogPackage;
    private static final java.util.concurrent.atomic.AtomicInteger
            BLOCK_EVENTS = new java.util.concurrent.atomic.AtomicInteger();

    /** Where blocked ad events are appended (set by the engine). */
    public static void setBlockLogTarget(int userId, String packageName) {
        blockLogUserId = userId;
        blockLogPackage = packageName;
    }

    static void logBlock(String event) {
        Log.i(TAG, "Remove Ads: " + event);
        String pkg = blockLogPackage;
        if (pkg == null || BLOCK_EVENTS.incrementAndGet() > 60) return;
        PatchStore.appendApplyLog(blockLogUserId, pkg,
                "[" + new java.util.Date() + "] Remove Ads: " + event);
    }

    private static volatile Handler mainHandler;

    private static Handler mainHandler() {
        Handler handler = mainHandler;
        if (handler == null) {
            handler = new Handler(Looper.getMainLooper());
            mainHandler = handler;
        }
        return handler;
    }

    /**
     * Handle one intercepted ad-SDK call. Returns the value to hand
     * back to the guest, or NOT_HANDLED for listener setters (the
     * real setter should still run after recording the callback).
     */
    private static Object interceptAdCall(String className, Method method,
                                          Object thisObject,
                                          List<Object> args) {
        String name = method.getName();
        try {
            if (isListenerSetter(name)) {
                logBlock("recorded listener " + className + "#" + name);
                Object callback = findCallbackArg(method, args);
                if (thisObject != null && callback != null) {
                    AD_CALLBACKS.put(thisObject, callback);
                }
                return NOT_HANDLED;
            }
            boolean show = name.contains("show") || name.contains("Show")
                    || name.contains("play") || name.contains("Play")
                    || name.contains("display") || name.contains("Display");
            logBlock("BLOCKED " + (show ? "show" : "load") + " "
                    + className + "#" + name);
            // Banner/native views: hide so no empty ad slot remains.
            if (thisObject instanceof View) {
                final View view = (View) thisObject;
                mainHandler().post(() -> {
                    try {
                        view.setVisibility(View.GONE);
                    } catch (Throwable ignored) {
                    }
                });
            }
            Object callback = findCallbackArg(method, args);
            // e.g. RewardedAd.show(activity, earnedRewardListener):
            // that listener has no failure method, so fall through
            // to the stored FullScreenContentCallback dismissal.
            if ((callback == null || !hasFailureMethod(callback, show))
                    && thisObject != null) {
                Object stored = AD_CALLBACKS.get(thisObject);
                if (stored != null) callback = stored;
            }
            if (callback != null) {
                scheduleFailure(callback, show, args);
            }
            // No callback to fail: plain nop is safe (nothing waits).
            return RuntimePatchEngine.defaultValue(method.getReturnType());
        } catch (Throwable t) {
            Log.w(TAG, "Remove Ads intercept " + className + "#" + name, t);
            return RuntimePatchEngine.defaultValue(method.getReturnType());
        }
    }

    private static boolean isListenerSetter(String name) {
        return name.startsWith("set")
                && (name.contains("Listener") || name.contains("Callback"));
    }

    /** The listener/callback argument of a call, or null. */
    private static Object findCallbackArg(Method method, List<Object> args) {
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length && i < args.size(); i++) {
            Object arg = args.get(i);
            if (arg == null) continue;
            String paramName = params[i].getName();
            if (paramName.contains("Listener")
                    || paramName.contains("Callback")
                    || (params[i].isInterface()
                            && !paramName.startsWith("java.")
                            && !paramName.startsWith("android."))) {
                return arg;
            }
        }
        return null;
    }

    private static final String[] LOAD_FAILURE_METHODS = {
            "onAdFailedToLoad", "onUnityAdsFailedToLoad",
            "onAdLoadFailed", "onLoadFailed", "onFailedToLoad",
            "onAdFailed", "onError", "onFailure", "onFailed"};
    private static final String[] SHOW_FAILURE_METHODS = {
            // Dismissal first: it is the signal every guest flow
            // continues on; failed-to-show is only logged by some.
            "onAdDismissedFullScreenContent", "onUnityAdsShowFailure",
            "onAdFailedToShowFullScreenContent", "onAdShowFailed",
            "onShowFailed", "onAdDismissed", "onDismissed",
            "onError", "onFailure", "onFailed"};

    /**
     * Invoke the guest callback's failure method on the main thread,
     * asynchronously: ad SDKs deliver callbacks on main, and posting
     * (instead of calling inline) avoids re-entering guest code
     * before its load/show call has even returned.
     */
    private static void scheduleFailure(final Object callback,
                                        final boolean show,
                                        final List<Object> originalArgs) {
        final List<Object> snapshot = new ArrayList<>(originalArgs);
        mainHandler().post(() -> {
            try {
                if (!invokeFailure(callback, show, snapshot)) {
                    logBlock("callback-fail: NO failure method on "
                            + callback.getClass().getName());
                } else {
                    logBlock("callback-fail delivered to "
                            + callback.getClass().getName()
                            + (show ? " (dismissal)" : " (load failed)"));
                }
            } catch (Throwable t) {
                Log.w(TAG, "Remove Ads failure callback", t);
            }
        });
    }


    private static boolean hasFailureMethod(Object callback, boolean show) {
        String[] wanted = show ? SHOW_FAILURE_METHODS : LOAD_FAILURE_METHODS;
        for (Class<?> c = callback.getClass(); c != null;
             c = c.getSuperclass()) {
            Method[] methods;
            try {
                methods = c.getDeclaredMethods();
            } catch (Throwable ignored) {
                continue;
            }
            for (Method method : methods) {
                for (String name : wanted) {
                    if (method.getName().equals(name)
                            && !Modifier.isAbstract(method.getModifiers())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean invokeFailure(Object callback, boolean show,
                                         List<Object> originalArgs) {
        String[] wanted = show ? SHOW_FAILURE_METHODS : LOAD_FAILURE_METHODS;
        List<Method> candidates = new ArrayList<>();
        for (Class<?> c = callback.getClass(); c != null;
             c = c.getSuperclass()) {
            try {
                Collections.addAll(candidates, c.getDeclaredMethods());
            } catch (Throwable ignored) {
            }
        }
        try {
            Collections.addAll(candidates,
                    callback.getClass().getMethods());
        } catch (Throwable ignored) {
        }
        for (String name : wanted) {
            for (Method candidate : candidates) {
                if (!candidate.getName().equals(name)) continue;
                if (Modifier.isAbstract(candidate.getModifiers())) continue;
                if (Modifier.isStatic(candidate.getModifiers())) continue;
                try {
                    Object[] callArgs = buildCallbackArgs(
                            candidate.getParameterTypes(), originalArgs);
                    candidate.setAccessible(true);
                    candidate.invoke(callback, callArgs);
                    return true;
                } catch (Throwable t) {
                    Log.w(TAG, "Remove Ads callback " + name + " failed", t);
                    // Try the next overload/name rather than giving up:
                    // a delivered failure is what unblocks the guest.
                }
            }
        }
        return false;
    }

    private static Object[] buildCallbackArgs(Class<?>[] params,
                                              List<Object> originalArgs) {
        Object[] out = new Object[params.length];
        boolean usedOriginalString = false;
        for (int i = 0; i < params.length; i++) {
            Class<?> param = params[i];
            if (param == String.class && !usedOriginalString) {
                // e.g. Unity placementId: echo the guest's own id.
                for (Object original : originalArgs) {
                    if (original instanceof String) {
                        out[i] = original;
                        usedOriginalString = true;
                        break;
                    }
                }
                if (out[i] != null) continue;
            }
            out[i] = fillArg(param);
        }
        return out;
    }

    /** A plausible value for one callback parameter. */
    private static Object fillArg(Class<?> param) {
        if (param == String.class) return BLOCKED_MSG;
        if (param == int.class || param == Integer.class) return 3;
        if (param == long.class || param == Long.class) return 0L;
        if (param == boolean.class || param == Boolean.class) {
            return Boolean.FALSE;
        }
        if (param == float.class || param == Float.class) return 0f;
        if (param == double.class || param == Double.class) return 0d;
        if (param.isEnum()) {
            Object[] constants = param.getEnumConstants();
            if (constants == null || constants.length == 0) return null;
            for (Object constant : constants) {
                String name = ((Enum<?>) constant).name();
                if (name.contains("UNKNOWN") || name.contains("INTERNAL")
                        || name.contains("NO_FILL")
                        || name.contains("ERROR")) {
                    return constant;
                }
            }
            return constants[0];
        }
        if (param.getName().contains("AdError")
                || param.getName().endsWith("LoadAdError")) {
            return makeAdError(param);
        }
        return null;
    }

    /**
     * Construct an SDK error object (AdMob LoadAdError/AdError and
     * lookalikes) reflectively: widest constructor, code 3 (no-fill),
     * blocked message, null cause/response info. Guests routinely
     * dereference the error, so null is only a last resort.
     */
    private static Object makeAdError(Class<?> type) {
        if (type.isInterface()
                || Modifier.isAbstract(type.getModifiers())) {
            return null;
        }
        Constructor<?>[] constructors;
        try {
            constructors = type.getDeclaredConstructors();
        } catch (Throwable t) {
            return null;
        }
        // Widest constructor first (newer SDKs add cause/responseInfo).
        java.util.Arrays.sort(constructors, (a, b) ->
                Integer.compare(b.getParameterCount(),
                        a.getParameterCount()));
        for (Constructor<?> constructor : constructors) {
            try {
                Class<?>[] params = constructor.getParameterTypes();
                Object[] args = new Object[params.length];
                boolean firstString = true;
                for (int i = 0; i < params.length; i++) {
                    if (params[i] == String.class) {
                        args[i] = firstString ? BLOCKED_MSG
                                : "com.google.android.gms.ads";
                        firstString = false;
                    } else {
                        args[i] = fillArg(params[i]);
                    }
                }
                constructor.setAccessible(true);
                return constructor.newInstance(args);
            } catch (Throwable ignored) {
                // Try the next constructor shape.
            }
        }
        return null;
    }

    private static Object parseReturnValue(Class<?> type, String value) {
        try {
            if (type == boolean.class || type == Boolean.class) {
                return Boolean.parseBoolean(value);
            }
            if (type == int.class || type == Integer.class) {
                return Integer.decode(value);
            }
            if (type == long.class || type == Long.class) {
                return Long.decode(value);
            }
            if (type == float.class || type == Float.class) {
                return Float.parseFloat(value);
            }
            if (type == double.class || type == Double.class) {
                return Double.parseDouble(value);
            }
            if (type == String.class) return value;
        } catch (Throwable ignored) {
        }
        return RuntimePatchEngine.defaultValue(type);
    }

    /** BillingResult.newBuilder().setResponseCode(0).build() reflectively. */
    private static Object fakeBillingResult(Class<?> resultType) {
        try {
            if (!resultType.getName().endsWith("BillingResult")) {
                return null;
            }
            Object builder = resultType.getMethod("newBuilder")
                    .invoke(null);
            builder.getClass().getMethod("setResponseCode", int.class)
                    .invoke(builder, 0);
            try {
                builder.getClass().getMethod("setDebugMessage",
                        String.class).invoke(builder,
                        "LainBox emulated purchase (test)");
            } catch (Throwable ignored) {
            }
            return builder.getClass().getMethod("build").invoke(builder);
        } catch (Throwable t) {
            Log.w(TAG, "fake BillingResult failed", t);
            return null;
        }
    }

    /**
     * True if any parameter looks like a listener/callback. Nopping
     * such an overload swallows the callback the guest may be waiting
     * on (init/load completion), which freezes startup/splash flows;
     * Remove Ads instead fails it via interceptAdCall.
     * Interface parameters are treated as callbacks: universal targets
     * have no legitimate interface-typed non-callback parameters.
     */
    private static boolean hasCallbackParam(Method method) {
        for (Class<?> param : method.getParameterTypes()) {
            String name = param.getName();
            if (name.contains("Listener") || name.contains("Callback")) {
                return true;
            }
            // SDK-defined interfaces are callbacks in practice; platform
            // interfaces (java.util.Map in AppsFlyer.logEvent, etc.) are
            // plain data parameters and must not block the hook.
            if (param.isInterface()
                    && !name.startsWith("java.")
                    && !name.startsWith("android.")) {
                return true;
            }
        }
        return false;
    }

    /** Nopping must never return a null object to the guest. */
    private static boolean isSafeReturn(Class<?> type) {
        return type == void.class || type.isPrimitive();
    }

    /** Reentrancy guard for the Window flag hooks (hot framework path). */
    private static final ThreadLocal<Boolean> IN_FLAG_HOOK =
            new ThreadLocal<>();

    private static InstallResult installAllowScreenshots(
            ModuleXposedInterface xposed) throws Exception {
        if (xposed == null) {
            return new InstallResult("FAILED: LSPlant unavailable", 0, 1, 0);
        }
        int hooked = 0;
        Method setFlags = Window.class.getDeclaredMethod(
                "setFlags", int.class, int.class);
        if (HOOKED_IDS.add("lainbox_universal_screenshot_setFlags")) {
            setFlags.setAccessible(true);
            xposed.hook(setFlags)
                    .setId("lainbox_universal_screenshot_setFlags")
                    .intercept(chain -> {
                        try {
                            if (Boolean.TRUE.equals(IN_FLAG_HOOK.get())) {
                                return chain.proceed();
                            }
                            List<Object> args = chain.getArgs();
                            if (args.size() < 2
                                    || !(args.get(0) instanceof Integer)
                                    || !(args.get(1) instanceof Integer)) {
                                return chain.proceed();
                            }
                            int flags = (Integer) args.get(0);
                            int mask = (Integer) args.get(1);
                            int secure = WindowManager.LayoutParams
                                    .FLAG_SECURE;
                            if ((flags & secure) == 0
                                    && (mask & secure) == 0) {
                                return chain.proceed(); // untouched hot path
                            }
                            IN_FLAG_HOOK.set(Boolean.TRUE);
                            try {
                                return chain.proceed(new Object[]{
                                        flags & ~secure, mask & ~secure});
                            } finally {
                                IN_FLAG_HOOK.remove();
                            }
                        } catch (Throwable t) {
                            // Never break window creation for a screenshot
                            // convenience patch. Note: if proceed() itself
                            // threw, the backend rethrows it; only our own
                            // arg handling is guarded here by construction.
                            Log.w(TAG, "AllowScreenshots setFlags hook", t);
                            throw t;
                        }
                    });
            hooked++;
        }
        Method addFlags = Window.class.getDeclaredMethod("addFlags", int.class);
        if (HOOKED_IDS.add("lainbox_universal_screenshot_addFlags")) {
            addFlags.setAccessible(true);
            xposed.hook(addFlags)
                    .setId("lainbox_universal_screenshot_addFlags")
                    .intercept(chain -> {
                        if (Boolean.TRUE.equals(IN_FLAG_HOOK.get())) {
                            return chain.proceed();
                        }
                        List<Object> args = chain.getArgs();
                        if (args.size() < 1
                                || !(args.get(0) instanceof Integer)) {
                            return chain.proceed();
                        }
                        int flags = (Integer) args.get(0);
                        int secure = WindowManager.LayoutParams.FLAG_SECURE;
                        if ((flags & secure) == 0) {
                            return chain.proceed();
                        }
                        IN_FLAG_HOOK.set(Boolean.TRUE);
                        try {
                            return chain.proceed(
                                    new Object[]{flags & ~secure});
                        } finally {
                            IN_FLAG_HOOK.remove();
                        }
                    });
            hooked++;
        }
        return new InstallResult(hooked
                + " new hook(s) (FLAG_SECURE stripped)", 1, 1, hooked);
    }

    private static final java.util.concurrent.atomic.AtomicBoolean
            KEEP_SCREEN_ON_REGISTERED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static InstallResult installKeepScreenOn(
            Application application) {
        if (!KEEP_SCREEN_ON_REGISTERED.compareAndSet(false, true)) {
            return new InstallResult(
                    "activity callback already registered", 1, 1, 0);
        }
        application.registerActivityLifecycleCallbacks(
                new Application.ActivityLifecycleCallbacks() {
                    @Override
                    public void onActivityCreated(Activity activity, Bundle state) {
                        try {
                            activity.getWindow().addFlags(
                                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override
                    public void onActivityStarted(Activity activity) {
                    }

                    @Override
                    public void onActivityResumed(Activity activity) {
                        try {
                            activity.getWindow().addFlags(
                                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override
                    public void onActivityPaused(Activity activity) {
                    }

                    @Override
                    public void onActivityStopped(Activity activity) {
                    }

                    @Override
                    public void onActivitySaveInstanceState(Activity activity,
                                                            Bundle state) {
                    }

                    @Override
                    public void onActivityDestroyed(Activity activity) {
                    }
                });
        return new InstallResult(
                "activity callback registered (FLAG_KEEP_SCREEN_ON)",
                1, 1, 1);
    }


    // ---- Ad-activity block + ad-view guard (multi-layer) ---------
    // Some ads bypass SDK load/show hooks entirely: mediation or a
    // dynamically loaded SDK (e.g. GMS dynamite) in another
    // classloader, a cached ad shown without a fresh load, or a
    // native template rendered in-app. These layers catch the
    // result regardless of which SDK produced it:
    //  1. startActivity to a known ad activity is swallowed and
    //     stored fullscreen callbacks are dismissed.
    //  2. If an ad activity still launches (virtual AMS path), it
    //     is finished on creation.
    //  3. Ad views found in the resumed activity's hierarchy are
    //     hidden (native/banner templates), with class names logged
    //     so the next apply.log shows exactly what rendered the ad.

    private static boolean isAdActivityClass(String className) {
        if (className == null) return false;
        String n = className.toLowerCase(java.util.Locale.ROOT);
        if (n.contains("com.google.android.gms.ads.adactivity")
                || n.contains("audiencenetworkactivity")
                || n.contains("adunitactivity")
                || n.contains("unityads") && n.contains("activity")) {
            return true;
        }
        boolean adSegment = n.contains(".ads.") || n.contains(".ad.")
                || n.contains("admob") || n.contains("applovin")
                || n.contains("vungle") || n.contains("chartboost")
                || n.contains("inmobi") || n.contains("ironsource")
                || n.contains("bytedance.sdk.openadsdk");
        boolean adActivityName = n.endsWith("adactivity")
                || n.endsWith("adsactivity")
                || n.endsWith("adplayeractivity")
                || n.endsWith("interstitialactivity")
                || n.endsWith("rewardedactivity")
                || n.endsWith("splashadactivity");
        return adSegment && (adActivityName || n.endsWith("activity"));
    }

    private static boolean isAdViewClass(String className) {
        String n = className.toLowerCase(java.util.Locale.ROOT);
        boolean sdk = n.startsWith("com.google.android.gms.ads.")
                || n.startsWith("com.facebook.ads.")
                || n.startsWith("com.applovin.mediation.ads.")
                || n.startsWith("com.applovin.adview")
                || n.startsWith("com.unity3d.ads.")
                || n.startsWith("com.unity3d.mediation.")
                || n.startsWith("com.vungle.ads.")
                || n.startsWith("com.inmobi.ads.")
                || n.startsWith("com.chartboost")
                || n.startsWith("com.ironsource")
                || n.startsWith("com.bytedance.sdk.openadsdk");
        return sdk && (n.contains("adview") || n.contains("nativead")
                || n.contains("banner") || n.contains("adlayout")
                || n.contains("mediaview") || n.contains("webview"));
    }

    /** Dismiss every stored fullscreen callback (ad never showed). */
    private static void dismissStoredCallbacks() {
        java.util.Set<Object> callbacks =
                Collections.newSetFromMap(new WeakHashMap<>());
        synchronized (AD_CALLBACKS) {
            callbacks.addAll(AD_CALLBACKS.values());
        }
        for (Object callback : callbacks) {
            if (callback != null && hasFailureMethod(callback, true)) {
                scheduleFailure(callback, true,
                        Collections.emptyList());
            }
        }
    }

    private static int installAdActivityBlock(
            ModuleXposedInterface xposed) {
        if (xposed == null) return 0;
        int hooked = 0;
        Class<?>[] owners = {Activity.class, ContextWrapper.class};
        String[] names = {"startActivity", "startActivityForResult"};
        for (Class<?> owner : owners) {
            for (Method method : owner.getDeclaredMethods()) {
                boolean wanted = false;
                for (String name : names) {
                    if (method.getName().equals(name)) wanted = true;
                }
                if (!wanted || Modifier.isAbstract(method.getModifiers())
                        || method.getReturnType() != void.class) {
                    continue;
                }
                boolean hasIntent = false;
                for (Class<?> param : method.getParameterTypes()) {
                    if (param == Intent.class) hasIntent = true;
                }
                if (!hasIntent) continue;
                String hookId = "lainbox_universal_adactivity_"
                        + owner.getName() + "#" + method.getName()
                        + Arrays.toString(method.getParameterTypes());
                if (!HOOKED_IDS.add(hookId)) continue;
                try {
                    method.setAccessible(true);
                    xposed.hook(method).setId(hookId)
                            .intercept(chain -> {
                                for (Object arg : chain.getArgs()) {
                                    if (arg instanceof Intent) {
                                        ComponentName component =
                                                ((Intent) arg)
                                                        .getComponent();
                                        String cls = component == null
                                                ? null
                                                : component.getClassName();
                                        if (isAdActivityClass(cls)) {
                                            logBlock("BLOCKED ad activity"
                                                    + " start: " + cls);
                                            dismissStoredCallbacks();
                                            return null;
                                        }
                                    }
                                }
                                return chain.proceed();
                            });
                    hooked++;
                } catch (Throwable t) {
                    HOOKED_IDS.remove(hookId);
                    Log.w(TAG, "Ad-activity hook failed " + hookId, t);
                }
            }
        }
        return hooked;
    }

    private static final java.util.concurrent.atomic.AtomicBoolean
            AD_VIEW_GUARD_REGISTERED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static void registerAdViewGuard(Application application) {
        if (!AD_VIEW_GUARD_REGISTERED.compareAndSet(false, true)) return;
        application.registerActivityLifecycleCallbacks(
                new Application.ActivityLifecycleCallbacks() {
                    @Override
                    public void onActivityCreated(Activity activity,
                                                  Bundle state) {
                        if (isAdActivityClass(
                                activity.getClass().getName())) {
                            logBlock("FINISHED ad activity: "
                                    + activity.getClass().getName());
                            dismissStoredCallbacks();
                            try {
                                activity.finish();
                            } catch (Throwable ignored) {
                            }
                            return;
                        }
                        scheduleAdViewScan(activity);
                    }

                    @Override
                    public void onActivityStarted(Activity activity) {
                    }

                    @Override
                    public void onActivityResumed(Activity activity) {
                        scheduleAdViewScan(activity);
                    }

                    @Override
                    public void onActivityPaused(Activity activity) {
                    }

                    @Override
                    public void onActivityStopped(Activity activity) {
                    }

                    @Override
                    public void onActivitySaveInstanceState(
                            Activity activity, Bundle state) {
                    }

                    @Override
                    public void onActivityDestroyed(Activity activity) {
                    }
                });
    }

    private static void scheduleAdViewScan(final Activity activity) {
        long[] delays = {0L, 800L, 2500L, 6000L};
        for (long delay : delays) {
            mainHandler().postDelayed(() -> {
                try {
                    if (activity.isFinishing()
                            || activity.isDestroyed()) {
                        return;
                    }
                    View decor = activity.getWindow() == null ? null
                            : activity.getWindow().getDecorView();
                    if (decor != null) {
                        hideAdViews(decor, activity, new int[]{0});
                    }
                } catch (Throwable ignored) {
                }
            }, delay);
        }
    }

    private static final Set<String> SEEN_AD_VIEWS =
            ConcurrentHashMap.newKeySet();

    private static void hideAdViews(View view, Activity activity,
                                    int[] budget) {
        if (view == null || budget[0]++ > 3000) return;
        String className = view.getClass().getName();
        if (isAdViewClass(className)
                && view.getVisibility() != View.GONE) {
            view.setVisibility(View.GONE);
            logBlock("HID ad view " + className + " in "
                    + activity.getClass().getName());
            return; // whole subtree is the ad; no need to descend
        }
        // Diagnostic: name any other ad-looking view once, so the
        // apply log shows what rendered an ad we did not hide.
        String lower = className.toLowerCase(java.util.Locale.ROOT);
        if ((lower.contains(".ads.") || lower.contains("adview")
                || lower.contains("nativead"))
                && SEEN_AD_VIEWS.add(className)
                && SEEN_AD_VIEWS.size() <= 20) {
            logBlock("saw ad-looking view (not hidden): " + className
                    + " in " + activity.getClass().getName());
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                hideAdViews(group.getChildAt(i), activity, budget);
            }
        }
    }

    /** Built-in catalog + script-defined custom universals. */
    public static List<Definition> catalog() {
        List<Definition> all = new ArrayList<>(CATALOG);
        try {
            for (EngineScript.CustomUniversal custom
                    : EngineScript.load().customUniversals) {
                if (byId(custom.id) == null) all.add(custom.definition());
            }
        } catch (Throwable ignored) {
        }
        return all;
    }

    public static Definition byIdAny(String id) {
        Definition found = byId(id);
        if (found != null) return found;
        try {
            for (EngineScript.CustomUniversal custom
                    : EngineScript.load().customUniversals) {
                if (custom.id.equals(id)) return custom.definition();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Ids of catalog patches, for persistence/UI iteration. */
    public static List<String> catalogIds() {
        List<String> ids = new ArrayList<>();
        for (Definition definition : CATALOG) ids.add(definition.id);
        return ids;
    }
}
