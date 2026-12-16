/*
 * Adapted from libxposed/service (Apache License 2.0):
 * https://github.com/libxposed/service
 * BlackBox ships these client classes because modern modules compile
 * against them compileOnly and expect the framework to inject them into
 * the module app process (e.g. Toki references XposedServiceHelper but
 * does not define it). Signatures mirror upstream API 102.
 */
package io.github.libxposed.service;

import android.os.IBinder;
import android.util.Log;

import androidx.annotation.NonNull;

import java.util.HashSet;
import java.util.Set;

@SuppressWarnings("unused")
public final class XposedServiceHelper {

    /**
     * Callback interface for Xposed service.
     */
    public interface OnServiceListener {
        /**
         * Callback when the service is connected.<br/>
         * This method could be called multiple times if multiple Xposed frameworks exist.
         *
         * @param service Service instance
         */
        void onServiceBind(@NonNull XposedService service);

        /**
         * Callback when the service is dead.
         */
        void onServiceDied(@NonNull XposedService service);
    }

    private static final String TAG = "XposedServiceHelper";
    private static final Set<XposedService> mCache = new HashSet<>();
    private static OnServiceListener mListener = null;
    // BlackBox addition: remember the last delivered service so a
    // listener registered after an earlier registration (e.g. first
    // in Application, again in the settings Activity) still gets
    // onServiceBind immediately instead of waiting forever and
    // showing "Inactive". Upstream clears its cache after the first
    // registration; replaying the same service is harmless.
    private static XposedService mLastService = null;

    static void onBinderReceived(IBinder binder) {
        if (binder == null) return;
        synchronized (mCache) {
            try {
                var service = new XposedService(IXposedService.Stub.asInterface(binder));
                mLastService = service;
                Log.i(TAG, "onBinderReceived: listener="
                        + (mListener == null ? "none (cached)" : mListener.getClass().getName()));
                if (mListener == null) {
                    mCache.add(service);
                } else {
                    binder.linkToDeath(() -> mListener.onServiceDied(service), 0);
                    mListener.onServiceBind(service);
                }
            } catch (Throwable t) {
                Log.e(TAG, "onBinderReceived", t);
            }
        }
    }

    /**
     * Register a ServiceListener to receive service binders from Xposed frameworks.<br/>
     * This method should only be called once.
     *
     * @param listener Listener to register
     */
    public static void registerListener(OnServiceListener listener) {
        synchronized (mCache) {
            mListener = listener;
            Log.i(TAG, "registerListener: " + listener.getClass().getName()
                    + " cached=" + mCache.size()
                    + " lastService=" + (mLastService != null));
            if (mCache.isEmpty() && mLastService != null) {
                try {
                    mLastService.asInterface().asBinder()
                            .linkToDeath(() -> mListener.onServiceDied(mLastService), 0);
                    mListener.onServiceBind(mLastService);
                } catch (Throwable t) {
                    Log.e(TAG, "registerListener replay", t);
                }
            }
            if (!mCache.isEmpty()) {
                for (var it = mCache.iterator(); it.hasNext(); ) {
                    try {
                        var service = it.next();
                        service.asInterface().asBinder().linkToDeath(() -> mListener.onServiceDied(service), 0);
                        mListener.onServiceBind(service);
                    } catch (Throwable t) {
                        Log.e(TAG, "registerListener", t);
                        it.remove();
                    }
                }
                mCache.clear();
            }
        }
    }
}
