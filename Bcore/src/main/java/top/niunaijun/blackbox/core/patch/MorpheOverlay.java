package top.niunaijun.blackbox.core.patch;

import android.content.pm.ApplicationInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Runs a Morphe/ReVanced bundle's compiled patches through the
 * embedded Morphe Patcher engine (app module, reached reflectively
 * via the stable {@link MorpheBridge} contract) and folds the
 * outputs into the LainPatch overlay being built:
 *
 *   patched dex      -> cacheDir/morphe-dex/*.dex (injected ahead
 *                       of the guest classloader, before overlay.dex)
 *   patched resources-> overlay entries (resources.arsc + res/ +
 *                       assets/, registered via addAssetPath)
 *   patched manifest -> decoded and diffed into the virtual
 *                       package manager like a manifest patch
 *
 * The guest APK is only read; nothing is rebuilt or re-signed.
 * Any failure (engine missing, heap, patch exception, OOM) is
 * reported and returns false so the caller can fall back to the
 * bundle's declarative steps instead of faking success.
 */
final class MorpheOverlay {

    private static final String RUNNER_CLASS =
            "com.onebitmonochrome.blacksbbox.view.patch"
                    + ".MorphePatcherRunner";

    interface Host {
        void log(String line);

        void progress(String phase, int percent);

        boolean cancelled();

        long deadlineMs();
    }

    private MorpheOverlay() {
    }

    static boolean isBundle(PatchStore.PatchInfo info) {
        return PatchStore.bundleFile(info) != null;
    }

    /**
     * @param overlayEntries mutated with patched resource entries
     * @param manifestOut    [original, patched] decoded manifest
     *                       texts, set when Morphe changed it
     * @return true when the engine ran (even if some patches
     *         failed individually; those are logged)
     */
    static boolean run(ApplicationInfo info,
                       PatchStore.PatchInfo patch,
                       File cacheDir,
                       Map<String, byte[]> overlayEntries,
                       String[] manifestOut,
                       Host host) {
        File bundle = PatchStore.bundleFile(patch);
        if (bundle == null) return false;
        File guestApk = info.sourceDir == null
                ? null : new File(info.sourceDir);
        if (guestApk == null || !guestApk.isFile()) {
            host.log("  Morphe: guest APK not found ("
                    + info.sourceDir + "); declarative fallback");
            return false;
        }
        // Split guests (TikTok: 22 splits): hand the runner a
        // directory of base+split modules; it merges them with
        // Morphe's ApkMerger before patching, falling back to
        // base-only if the merge fails. Symlinks avoid copying
        // hundreds of MB; copy only if symlinking is refused.
        if (info.splitSourceDirs != null
                && info.splitSourceDirs.length > 0) {
            File modules = new File(cacheDir, "morphe-modules-"
                    + patch.id.replaceAll("[^A-Za-z0-9._-]", "_"));
            try {
                deleteTree(modules);
                modules.mkdirs();
                linkOrCopy(guestApk, new File(modules, "base.apk"));
                int linked = 0;
                for (String split : info.splitSourceDirs) {
                    if (split == null) continue;
                    File splitFile = new File(split);
                    if (!splitFile.isFile()) continue;
                    linkOrCopy(splitFile,
                            new File(modules, splitFile.getName()));
                    linked++;
                }
                if (linked > 0) {
                    host.log("  Morphe: guest has " + linked
                            + " split APK(s); merging base+splits "
                            + "before patching");
                    guestApk = modules;
                }
            } catch (Throwable t) {
                host.log("  Morphe: split staging failed ("
                        + t.getClass().getSimpleName() + ": "
                        + t.getMessage() + "); base APK only");
            }
        }
        MorpheBridge.Runner runner;
        try {
            Class<?> clazz = Class.forName(RUNNER_CLASS);
            Object instance = clazz.getField("INSTANCE").get(null);
            runner = (MorpheBridge.Runner) instance;
        } catch (Throwable t) {
            host.log("  Morphe: embedded patcher unavailable ("
                    + t.getClass().getSimpleName() + ": "
                    + t.getMessage() + "); declarative fallback. "
                    + "Install the current APK once for the engine.");
            return false;
        }
        Set<String> selected = patch.selectedPatches.isEmpty()
                ? null : new LinkedHashSet<>(patch.selectedPatches);
        host.log("  Morphe: running bundle " + bundle.getName()
                + " on " + guestApk.getName()
                + (selected == null
                        ? " (bundle default patches)"
                        : " (selected: " + selected + ")"));
        File outputDir = new File(cacheDir,
                "morphe-" + patch.id.replaceAll("[^A-Za-z0-9._-]", "_"));
        MorpheBridge.Result result;
        try {
            result = runner.run(bundle, guestApk, outputDir, selected,
                    new MorpheBridge.Listener() {
                        @Override
                        public void log(String line) {
                            host.log("  " + line);
                        }

                        @Override
                        public void progress(String task, long done,
                                             long total) {
                            int percent = total > 0
                                    ? (int) Math.min(95,
                                            10 + 80 * done / total)
                                    : 10;
                            host.progress("Morphe: " + task, percent);
                        }

                        @Override
                        public boolean cancelled() {
                            return host.cancelled()
                                    || System.currentTimeMillis()
                                            > host.deadlineMs();
                        }
                    });
        } catch (Throwable t) {
            Throwable cause = t instanceof InvocationTargetException
                    && ((InvocationTargetException) t).getCause() != null
                    ? ((InvocationTargetException) t).getCause() : t;
            host.log("  Morphe FAILED: "
                    + cause.getClass().getSimpleName() + ": "
                    + cause.getMessage()
                    + (cause instanceof OutOfMemoryError
                            ? " (heap exhausted; try Build overlay now "
                                    + "from Patch screen, fewer patches)"
                            : "")
                    + "; declarative fallback");
            return false;
        }
        try {
            // Patched dex: full replacements, injected first.
            File morpheDexDir = new File(cacheDir, "morphe-dex");
            morpheDexDir.mkdirs();
            for (File dex : result.dexFiles) {
                File out = new File(morpheDexDir,
                        patch.id.replaceAll("[^A-Za-z0-9._-]", "_")
                                + "-" + dex.getName());
                copyFile(dex, out);
                host.log("  Morphe overlay dex: " + out.getName()
                        + " (" + out.length() + " bytes)");
            }
            // Patched resource entries into the overlay zip.
            int entryCount = 0;
            if (result.entriesDir != null
                    && result.entriesDir.isDirectory()) {
                List<File> files = new ArrayList<>();
                collect(result.entriesDir, files);
                for (File file : files) {
                    String relative = result.entriesDir.toURI()
                            .relativize(file.toURI()).getPath();
                    if ("AndroidManifest.xml".equals(relative)) {
                        continue; // handled as manifest diff below
                    }
                    overlayEntries.put(relative, readBytes(file));
                    entryCount++;
                }
            }
            if (entryCount > 0) {
                host.log("  Morphe overlay resource entries: "
                        + entryCount);
            }
            for (String deleted : result.deletedEntries) {
                host.log("  Morphe deleted entry (overlay can only "
                        + "shadow, not delete): " + deleted);
            }
            // Patched manifest: decode both, diff like a manifest
            // MATCH_REPLACE so added/removed activities apply in
            // the virtual package manager.
            if (result.manifestFile != null
                    && result.manifestFile.isFile()) {
                byte[] guestManifest = readGuestEntry(guestApk,
                        "AndroidManifest.xml");
                if (guestManifest != null) {
                    String original = ManifestPatch.decodeAxml(
                            guestManifest);
                    String patched = ManifestPatch.decodeAxml(
                            readBytes(result.manifestFile));
                    if (original != null && patched != null
                            && !original.equals(patched)) {
                        manifestOut[0] = original;
                        manifestOut[1] = patched;
                        host.log("  Morphe manifest changed; "
                                + "diff will apply to virtual "
                                + "package manager");
                    }
                }
            }
            host.log("  Morphe overlay ready: "
                    + result.patchesSucceeded + " patch(es) ok, "
                    + result.patchesFailed + " failed"
                    + (result.failures.isEmpty() ? ""
                            : " " + result.failures));
            return true;
        } catch (Throwable t) {
            host.log("  Morphe output extraction FAILED: "
                    + t.getClass().getSimpleName() + ": "
                    + t.getMessage() + "; declarative fallback");
            return false;
        }
    }

    private static void collect(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) collect(child, out);
            else out.add(child);
        }
    }

    private static byte[] readGuestEntry(File apk, String name)
            throws Exception {
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry(name);
            if (entry == null) return null;
            try (InputStream in = zip.getInputStream(entry)) {
                return readAll(in);
            }
        }
    }

    private static byte[] readBytes(File file) throws Exception {
        try (InputStream in = new FileInputStream(file)) {
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static void copyFile(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from);
             FileOutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        }
    }

    private static void linkOrCopy(File from, File to)
            throws Exception {
        try {
            android.system.Os.symlink(from.getAbsolutePath(),
                    to.getAbsolutePath());
            return;
        } catch (Throwable ignored) {
            // Fall through to a plain copy.
        }
        try (FileInputStream in = new FileInputStream(from);
             FileOutputStream out = new FileOutputStream(to)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
    }

    private static void deleteTree(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        file.delete();
    }
}
