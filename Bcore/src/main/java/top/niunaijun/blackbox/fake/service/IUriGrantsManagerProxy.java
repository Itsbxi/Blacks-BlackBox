package top.niunaijun.blackbox.fake.service;

import android.os.IBinder;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import black.android.os.BRServiceManager;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.utils.MethodParameterUtils;
import top.niunaijun.blackbox.utils.Slog;

/**
 * ZArchiver (and other file managers) call
 * ContentResolver.getPersistedUriPermissions() in onCreate, which goes
 * to IUriGrantsManager.getUriPermissions(guestPackage, userId). The
 * real service validates the package against the calling UID, which is
 * LainBox's host UID, and throws
 * "SecurityException: Package ru.zdevs.zarchiver does not belong to
 * calling UID ..." -- the guest dies before showing any UI.
 * Rewrite the guest package argument to the host package (the identity
 * the system sees) for every uri_grants call, like other proxies.
 */
public class IUriGrantsManagerProxy extends BinderInvocationStub {
    private static final String SERVICE_NAME = "uri_grants";

    public IUriGrantsManagerProxy() {
        super(BRServiceManager.get().getService(SERVICE_NAME));
    }

    @Override
    protected Object getWho() {
        try {
            IBinder binder = BRServiceManager.get().getService(SERVICE_NAME);
            Class<?> stub = Class.forName("android.app.IUriGrantsManager$Stub");
            Method asInterface = stub.getMethod("asInterface", IBinder.class);
            return asInterface.invoke(null, binder);
        } catch (Throwable t) {
            Slog.w(TAG, "IUriGrantsManagerProxy getWho failed", t);
            return null;
        }
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(SERVICE_NAME);
        // ActivityThread caches the manager in a static field; if a
        // guest already resolved it, point the cache at our proxy.
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            for (Field field : activityThread.getDeclaredFields()) {
                if (field.getType() != null
                        && field.getType().getName().contains("UriGrants")) {
                    field.setAccessible(true);
                    field.set(null, proxyInvocation);
                    Slog.d(TAG, "IUriGrantsManagerProxy: replaced ActivityThread."
                            + field.getName());
                }
            }
        } catch (Throwable t) {
            Slog.w(TAG, "IUriGrantsManagerProxy cache replace failed", t);
        }
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        // getUriPermissions / takePersistableUriPermission /
        // releasePersistableUriPermission / grantUriPermission /
        // revokeUriPermission ... all carry a package name that the
        // system checks against the calling (host) UID.
        MethodParameterUtils.replaceAllAppPkg(args);
        try {
            return super.invoke(proxy, method, args);
        } catch (SecurityException e) {
            Slog.w(TAG, "uri_grants " + method.getName()
                    + " SecurityException, returning empty/default", e);
            Class<?> rt = method.getReturnType();
            if (rt == boolean.class) return false;
            if (rt == int.class) return 0;
            if (rt != null && rt.getName().contains("ParceledListSlice")) {
                try {
                    return top.niunaijun.blackbox.utils.compat.ParceledListSliceCompat
                            .create(new java.util.ArrayList<>());
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }
}
