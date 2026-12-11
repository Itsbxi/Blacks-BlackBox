package de.robv.android.xposed;

import java.lang.reflect.Member;

public abstract class XC_MethodHook {
    public static final int PRIORITY_DEFAULT = 50;
    public static final int PRIORITY_LOWEST = Integer.MIN_VALUE;
    public static final int PRIORITY_HIGHEST = Integer.MAX_VALUE;

    private final int priority;

    protected XC_MethodHook() {
        this(PRIORITY_DEFAULT);
    }

    protected XC_MethodHook(int priority) {
        this.priority = priority;
    }

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {}

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {}

    final int getPriority() {
        return priority;
    }

    public static class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;
        private Object result;
        private Throwable throwable;
        private boolean returnEarly;

        public Object getResult() {
            return result;
        }

        public void setResult(Object result) {
            this.result = result;
            throwable = null;
            returnEarly = true;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        public void setThrowable(Throwable throwable) {
            this.throwable = throwable;
            returnEarly = true;
        }

        public boolean hasThrowable() {
            return throwable != null;
        }

        public Object getResultOrThrowable() throws Throwable {
            if (throwable != null) throw throwable;
            return result;
        }

        void setResultFromOriginal(Object result) {
            this.result = result;
            throwable = null;
        }

        void setThrowableFromOriginal(Throwable throwable) {
            this.throwable = throwable;
        }

        boolean isReturnEarly() {
            return returnEarly;
        }
    }

    public final class Unhook {
        private final Member hookedMethod;
        private final Runnable unhook;

        Unhook(Member hookedMethod, Runnable unhook) {
            this.hookedMethod = hookedMethod;
            this.unhook = unhook;
        }

        public Member getHookedMethod() {
            return hookedMethod;
        }

        public XC_MethodHook getCallback() {
            return XC_MethodHook.this;
        }

        public void unhook() {
            unhook.run();
        }
    }
}
