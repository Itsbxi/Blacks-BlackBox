package top.niunaijun.blackbox.core.patch;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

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
            if (!needs.isEmpty()) {
                lines.add(PatchNeeds.summary(needs));
                for (PatchNeeds.Need need : needs) {
                    lines.add(need.line());
                }
            }
        } catch (Throwable t) {
            lines.add("✗ " + t.getMessage());
        }
        return lines;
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
