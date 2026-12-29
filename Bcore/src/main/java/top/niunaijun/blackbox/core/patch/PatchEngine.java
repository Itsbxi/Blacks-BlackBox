package top.niunaijun.blackbox.core.patch;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;

import java.io.File;
import java.util.List;

/**
 * STABLE host-side interface to the LainPatch engine.
 *
 * This interface (and {@link PatchEngineUpdater}) is the only patch
 * code that must ship in the APK. Everything behind it —
 * DexOverlayBuilder, RuntimePatchEngine, LainPatch parser,
 * PatchNeeds, ManifestPatch generation, UniversalPatch execution,
 * PatchStore — is packaged by CI into a standalone
 * {@code lainpatch-engine-v<N>.dex} release asset and can be
 * hot-updated from GitHub without reinstalling the APK.
 *
 * Compatibility rule: never change existing method signatures here.
 * Adding a method requires a new APK (old hosts cannot call it);
 * engine-only fixes behind these methods update hot.
 */
public interface PatchEngine {

    /** Live overlay-build progress (stable copy of builder state). */
    final class Progress {
        public final int percent;
        public final String phase;
        public final String state;

        public Progress(int percent, String phase, String state) {
            this.percent = percent;
            this.phase = phase == null ? "" : phase;
            this.state = state == null ? "idle" : state;
        }
    }

    /** Engine version (DexOverlayBuilder.ENGINE_VERSION). */
    int version();

    /** Overlay build + apply into the guest classloader. */
    void installOverlay(ApplicationInfo info, String packageName,
                        int userId, ClassLoader guestClassLoader,
                        Context context);

    /** Build/rebuild the overlay without launching the guest. */
    void buildOverlay(ApplicationInfo info, String packageName,
                      int userId, Context context);

    /** Guest Application.onCreate finished: clear crash guards. */
    void markGuestStarted(int userId, String packageName);

    /** Cooperative cancel of an in-flight overlay build. */
    void requestCancelBuild();

    Progress progress();

    /**
     * Launch gate: ready | building | needed | failed. With
     * startBuild, a cache miss starts the host build (and a
     * completion popup/notification watcher) and returns
     * building. Default keeps old downloaded engines launching
     * as before; bundled v42+ overrides.
     */
    default String overlayGateState(ApplicationInfo info,
                                    String packageName, int userId,
                                    Context context,
                                    boolean startBuild) {
        return "ready";
    }

    default Progress overlayGateProgress(int userId,
                                         String packageName) {
        return progress();
    }

    /** Runtime hooks (universal patches + patch-file rules). */
    void installRuntime(Application application, String packageName,
                        int userId);

    /** Early universal-patch install, before providers/Application. */
    void installUniversalEarly(Context context, String packageName,
                               int userId);

    /**
     * Patch-file preview lines (rules, unsupported, errors, needs)
     * for the Patch UI. Takes the patch directory so no engine
     * types cross the host/engine boundary.
     */
    List<String> previewLines(File patchDir);

    /** Validate engine-script text; lines start with ✓ or ✗. */
    List<String> validateScript(String text);

    /** Default engine-script template for the editor / reset. */
    String defaultScript();
}
