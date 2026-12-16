package de.robv.android.xposed;

/**
 * Legacy Xposed convenience callback: replace the hooked method entirely.
 * Commonly used by legacy modules (e.g. TikTok modules) via
 * XposedHelpers.findAndHookMethod(..., new XC_MethodReplacement() { ... })
 * or XC_MethodReplacement.DO_NOTHING.
 */
public abstract class XC_MethodReplacement extends XC_MethodHook {

    public static final XC_MethodReplacement DO_NOTHING = new XC_MethodReplacement() {
        @Override
        protected Object replaceHookedMethod(MethodHookParam param) {
            return null;
        }
    };

    protected XC_MethodReplacement() {
        super();
    }

    protected XC_MethodReplacement(int priority) {
        super(priority);
    }

    protected abstract Object replaceHookedMethod(MethodHookParam param) throws Throwable;

    @Override
    protected final void beforeHookedMethod(MethodHookParam param) throws Throwable {
        param.setResult(replaceHookedMethod(param));
    }
}
