package top.niunaijun.blackbox.core.patch;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import top.niunaijun.blackbox.BlackBoxCore;

/**
 * Engine entry point. This class ships BOTH bundled in the APK
 * (fallback) and inside the downloadable engine dex. When loaded
 * from the downloaded dex via the child-first loader in
 * {@link PatchEngineUpdater}, every patch-package class it touches
 * resolves to the downloaded copy, so engine fixes apply without
 * an APK reinstall. Only {@link PatchEngine} itself resolves to
 * the host copy, keeping the boundary type-stable.
 */
public final class PatchEngineImpl implements PatchEngine {

    public PatchEngineImpl() {
    }

    @Override
    public int version() {
        return DexOverlayBuilder.ENGINE_VERSION;
    }

    @Override
    public void installOverlay(ApplicationInfo info, String packageName,
                               int userId, ClassLoader guestClassLoader,
                               Context context) {
        DexOverlayBuilder.installIfEnabled(info, packageName, userId,
                guestClassLoader, context);
    }

    @Override
    public void buildOverlay(ApplicationInfo info, String packageName,
                             int userId, Context context) {
        DexOverlayBuilder.buildOnly(info, packageName, userId, context);
    }

    @Override
    public void markGuestStarted(int userId, String packageName) {
        DexOverlayBuilder.markGuestStarted(userId, packageName);
    }

    @Override
    public void requestCancelBuild() {
        DexOverlayBuilder.requestCancelBuild();
    }

    @Override
    public Progress progress() {
        DexOverlayBuilder.BuildProgress p =
                DexOverlayBuilder.currentProgress();
        return new Progress(p.percent, p.phase, p.state);
    }

    @Override
    public String overlayGateState(ApplicationInfo info,
                                   String packageName, int userId,
                                   Context context,
                                   boolean startBuild) {
        return DexOverlayBuilder.overlayGateState(info, packageName,
                userId, context, startBuild);
    }

    @Override
    public Progress overlayGateProgress(int userId,
                                        String packageName) {
        DexOverlayBuilder.BuildProgress p =
                DexOverlayBuilder.overlayGateProgress(userId,
                        packageName);
        return new Progress(p.percent, p.phase, p.state);
    }

    @Override
    public void installRuntime(Application application,
                               String packageName, int userId) {
        RuntimePatchEngine.installIfEnabled(application, packageName,
                userId);
    }

    @Override
    public void installUniversalEarly(Context context,
                                      String packageName, int userId) {
        RuntimePatchEngine.installUniversalEarly(context, packageName,
                userId);
    }

    @Override
    public List<String> previewLines(File patchDir) {
        List<String> lines = new ArrayList<>();
        try {
            PatchStore.PatchInfo info = new PatchStore.PatchInfo();
            info.id = patchDir == null ? "" : patchDir.getName();
            info.dir = patchDir;
            LainPatch parsed = PatchStore.loadPatch(info);
            if (info.repairStatus != null
                    && !info.repairStatus.isEmpty()) {
                lines.add(info.repairStatus);
            }
            if (info.needsReimport) {
                lines.add("⚠ This patch is skipped until you"
                        + " re-import it (button below).");
            }
            for (LainPatch.Rule rule : parsed.rules) {
                lines.add("✓ " + rule.describe());
            }
            for (String unsupported : parsed.unsupported) {
                lines.add("⚠ " + unsupported);
            }
            for (String error : parsed.errors) {
                lines.add("✗ " + error);
            }
            List<PatchNeeds.Need> needs = PatchNeeds.analyze(
                    parsed, PatchStore.listPackFiles(info));
            // Resolve guest-check needs against the real guest APK
            // when we can find it (patch dir is
            // lainpatch/<userId>/<package>/<patchId>), so a target
            // file/class the guest does not have shows as missing
            // in the preview — with an Add file option — instead
            // of only failing at overlay build time.
            checkPreviewGuest(patchDir, needs);
            if (!needs.isEmpty()) {
                lines.add(PatchNeeds.summary(needs));
                for (PatchNeeds.Need need : needs) {
                    lines.add(need.line());
                }
                lines.addAll(PatchNeeds.addFileOptions(needs));
            }
        } catch (Throwable t) {
            lines.add("✗ " + t.getMessage());
        }
        return lines;
    }

    /**
     * Best-effort guest check for the preview: APK entry names
     * from the zip directory, class presence by descriptor scan
     * of classes*.dex (the build-time dexlib check stays
     * authoritative). Any failure leaves needs guest-checked.
     */
    private static void checkPreviewGuest(File patchDir,
                                          List<PatchNeeds.Need> needs) {
        try {
            boolean wantsEntries = false;
            Set<String> wantedClasses = new LinkedHashSet<>();
            for (PatchNeeds.Need need : needs) {
                if (need.status != PatchNeeds.Status.GUEST_CHECK) {
                    continue;
                }
                if (need.guestEntry != null
                        || need.guestEntryPattern != null) {
                    wantsEntries = true;
                }
                if (need.guestClass != null) {
                    wantedClasses.add(need.guestClass);
                }
            }
            if (!wantsEntries && wantedClasses.isEmpty()) return;
            if (patchDir == null || patchDir.getParentFile() == null) {
                return;
            }
            String packageName = patchDir.getParentFile().getName();
            Context context = BlackBoxCore.getContext();
            if (context == null) return;
            ApplicationInfo guest = context.getPackageManager()
                    .getApplicationInfo(packageName, 0);
            List<String> apkPaths = new ArrayList<>();
            if (guest.sourceDir != null) apkPaths.add(guest.sourceDir);
            if (guest.splitSourceDirs != null) {
                for (String split : guest.splitSourceDirs) {
                    if (split != null) apkPaths.add(split);
                }
            }
            if (apkPaths.isEmpty()) return;
            Set<String> entries = wantsEntries
                    ? new LinkedHashSet<String>() : null;
            Set<String> foundClasses = wantedClasses.isEmpty()
                    ? null : new LinkedHashSet<String>();
            for (String apkPath : apkPaths) {
                File apk = new File(apkPath);
                if (!apk.isFile()) continue;
                try (ZipFile zip = new ZipFile(apk)) {
                    Enumeration<? extends ZipEntry> all = zip.entries();
                    while (all.hasMoreElements()) {
                        ZipEntry entry = all.nextElement();
                        if (entry.isDirectory()) continue;
                        String name = entry.getName();
                        if (entries != null) entries.add(name);
                        if (foundClasses != null
                                && foundClasses.size()
                                        < wantedClasses.size()
                                && isDexEntry(name)) {
                            scanDexForClasses(zip, entry,
                                    wantedClasses, foundClasses);
                        }
                    }
                }
            }
            PatchNeeds.checkGuest(needs, foundClasses, entries);
        } catch (Throwable ignored) {
            // Preview only: unknown guest, needs stay guest-checked.
        }
    }

    private static boolean isDexEntry(String name) {
        return name.startsWith("classes") && name.endsWith(".dex")
                && name.indexOf('/') < 0;
    }

    private static void scanDexForClasses(ZipFile zip, ZipEntry entry,
                                          Set<String> wanted,
                                          Set<String> found) {
        try (InputStream in = zip.getInputStream(entry)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            // Dex string table holds type descriptors verbatim;
            // ISO-8859-1 keeps a 1:1 byte/char mapping for search.
            String dexText = new String(out.toByteArray(),
                    StandardCharsets.ISO_8859_1);
            for (String className : wanted) {
                if (found.contains(className)) continue;
                String descriptor = "L"
                        + className.replace('.', '/') + ";";
                if (dexText.contains(descriptor)) {
                    found.add(className);
                }
            }
        } catch (Throwable ignored) {
            // Unreadable dex: class stays missing in preview only.
        }
    }

    @Override
    public List<String> validateScript(String text) {
        return EngineScript.validate(text);
    }

    @Override
    public String defaultScript() {
        return EngineScript.DEFAULT_SCRIPT;
    }
}
