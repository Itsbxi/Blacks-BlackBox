package top.niunaijun.blackbox.core.patch;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * STABLE host-side bridge to the embedded Morphe Patcher engine
 * (io.github.morpheapp:morphe-patcher, GPL-3.0 — see
 * THIRD_PARTY_NOTICES.md), which lives in the app module.
 *
 * Like {@link PatchEngine}, this type is excluded from the
 * hot-updatable engine dex and from child-first loading, so the
 * engine (bundled or downloaded) and the app-side runner share
 * one class identity. Changing it needs a new APK.
 *
 * The engine calls the runner reflectively by class name
 * (com.onebitmonochrome.blacksbbox.view.patch.MorphePatcherRunner)
 * so Bcore has no compile dependency on the app module or on
 * Morphe itself.
 */
public final class MorpheBridge {

    private MorpheBridge() {
    }

    /** Progress/log/cancel callbacks from the runner. */
    public interface Listener {
        void log(String line);

        /** task is a PatcherTask name; done/total may be 0/1. */
        void progress(String task, long done, long total);

        boolean cancelled();
    }

    /** One compiled patch declared in a bundle. */
    public static final class PatchInfo {
        public String name = "";
        public String description = "";
        public boolean defaultEnabled;
        /**
         * Packages this patch is compatible with. Empty =
         * universal (applies to any guest). Multi-app bundles
         * declare patches for many apps; the Patch screen and
         * the runner show/select only patches whose list is
         * empty or contains the guest being patched.
         */
        public final List<String> compatiblePackages =
                new ArrayList<>();
    }

    /** Outputs of a patcher run, already written to disk. */
    public static final class Result {
        /** Patched dex files (full replacements, by guest name). */
        public final List<File> dexFiles = new ArrayList<>();
        /** Directory of overlay entries (resources.arsc, res/, assets/, ...). */
        public File entriesDir;
        /** Binary AndroidManifest.xml from patched resources, or null. */
        public File manifestFile;
        /** Entries the patcher deleted (overlay can only shadow). */
        public final List<String> deletedEntries = new ArrayList<>();
        public int patchesSucceeded;
        public int patchesFailed;
        public final List<String> failures = new ArrayList<>();
    }

    /**
     * Implemented by the app-side MorphePatcherRunner (invoked
     * reflectively; this interface documents the contract).
     */
    public interface Runner {
        List<PatchInfo> listPatches(File bundle) throws Exception;

        /**
         * Run selected patches (null/empty = bundle defaults)
         * against guestApk, writing patched dex + resource
         * entries under outputDir. Never modifies guestApk and
         * never signs/rebuilds an APK.
         */
        Result run(File bundle, File guestApk, File outputDir,
                   Set<String> selectedPatches, Listener listener)
                throws Exception;
    }
}
