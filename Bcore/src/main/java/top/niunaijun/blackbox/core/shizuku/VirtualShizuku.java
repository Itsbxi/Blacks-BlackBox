package top.niunaijun.blackbox.core.shizuku;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.RemoteException;
import android.util.Log;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.xposed.VirtualRootManager;

/**
 * Virtual Shizuku simulator.
 *
 * Guests that the user explicitly opted in (long-press menu "Enable Virtual
 * Shizuku") receive a local binder implementing the Shizuku server protocol
 * (descriptor moe.shizuku.server.IShizukuService, server version 13) inside
 * their own process. Permission is auto-granted for opted-in guests: the
 * opt-in toggle is the consent.
 *
 * Honest limits: the guest still runs as the BlackBox host UID. There is no
 * real shell (uid 2000) or root identity; getUid() reports 2000 so client
 * libraries take the shell path, but system services see the host app and
 * will reject calls that require shell/root privileges. newProcess and
 * UserService code execute with host-app privileges.
 */
public final class VirtualShizuku {
    private static final String TAG = "VirtualShizuku";

    public static final String MANAGER_PACKAGE = "moe.shizuku.privileged.api";
    public static final String PERMISSION_API_V23 = "moe.shizuku.manager.permission.API_V23";

    private static volatile VirtualShizukuService service;

    private VirtualShizuku() {}

    public static boolean isEnabledForCurrentGuest() {
        try {
            if (!BActivityThread.isThreadInit()) return false;
            return VirtualRootManager.isShizukuEnabledSafe(
                    BActivityThread.getUserId(), BActivityThread.getAppPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Deliver the virtual service binder to the guest's Shizuku API library.
     * Called before Application.onCreate, only for opted-in guests. Guests
     * without the Shizuku API classes are left untouched.
     */
    public static void installIfEnabled(Application application, String packageName, int userId) {
        try {
            if (application == null || packageName == null) return;
            if (!VirtualRootManager.isShizukuEnabledSafe(userId, packageName)) return;
            ClassLoader cl = application.getClassLoader();
            Class<?> shizukuClass;
            try {
                shizukuClass = Class.forName("rikka.shizuku.Shizuku", false, cl);
            } catch (ClassNotFoundException e) {
                Log.d(TAG, packageName + " has Virtual Shizuku enabled but no Shizuku API classes");
                return;
            }
            VirtualShizukuService svc = service;
            if (svc == null) {
                svc = new VirtualShizukuService(application, packageName);
                service = svc;
            }
            Method onBinderReceived = shizukuClass.getMethod(
                    "onBinderReceived", IBinder.class, String.class);
            onBinderReceived.invoke(null, svc, packageName);
            Log.i(TAG, "Virtual Shizuku binder delivered to " + packageName);
        } catch (Throwable t) {
            Log.w(TAG, "Virtual Shizuku install failed for " + packageName, t);
        }
    }

    public static PackageInfo fakeManagerPackageInfo() {
        PackageInfo info = new PackageInfo();
        info.packageName = MANAGER_PACKAGE;
        info.versionName = "13.6.0";
        info.versionCode = 1086;
        info.applicationInfo = fakeManagerApplicationInfo();
        return info;
    }

    public static ApplicationInfo fakeManagerApplicationInfo() {
        ApplicationInfo appInfo = new ApplicationInfo();
        appInfo.packageName = MANAGER_PACKAGE;
        appInfo.name = "Shizuku";
        appInfo.nonLocalizedLabel = "Shizuku";
        appInfo.flags = ApplicationInfo.FLAG_INSTALLED;
        appInfo.uid = 2000;
        appInfo.enabled = true;
        return appInfo;
    }

    /** IShizukuService implementation. Wire codes = AIDL id + 1. */
    static final class VirtualShizukuService extends Binder {
        private static final String DESCRIPTOR = "moe.shizuku.server.IShizukuService";
        private static final String APP_DESCRIPTOR = "moe.shizuku.server.IShizukuApplication";
        private static final String CONN_DESCRIPTOR = "moe.shizuku.server.IShizukuServiceConnection";
        private static final int SERVER_VERSION = 13;
        private static final int SERVER_PATCH_VERSION = 6;
        private static final int SERVER_UID = 2000; // claim shell; see class doc

        private final Application application;
        private final String packageName;
        private volatile IBinder clientCallback;
        private final Map<String, UserServiceRecord> userServices = new ConcurrentHashMap<>();

        private static final class UserServiceRecord {
            IBinder binder;
            int version;
        }

        VirtualShizukuService(Application application, String packageName) {
            this.application = application;
            this.packageName = packageName;
            attachInterface(null, DESCRIPTOR);
        }

        @Override
        public String getInterfaceDescriptor() {
            return DESCRIPTOR;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            try {
                switch (code) {
                    case 1: // transactRemote
                        data.enforceInterface(DESCRIPTOR);
                        return transactRemote(data, reply, flags);
                    case 3: // getVersion
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeInt(SERVER_VERSION);
                        return true;
                    case 4: // getUid
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeInt(SERVER_UID);
                        return true;
                    case 5: { // checkPermission(String)
                        data.enforceInterface(DESCRIPTOR);
                        String permission = data.readString();
                        reply.writeNoException();
                        reply.writeInt(checkHostPermission(permission));
                        return true;
                    }
                    case 8: { // newProcess(String[], String[], String)
                        data.enforceInterface(DESCRIPTOR);
                        String[] cmd = data.createStringArray();
                        String[] env = data.createStringArray();
                        String dir = data.readString();
                        reply.writeNoException();
                        reply.writeStrongBinder(new RemoteProcessBinder(cmd, env, dir));
                        return true;
                    }
                    case 9: // getSELinuxContext
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeString("u:r:shell:s0");
                        return true;
                    case 10: { // getSystemProperty(name, default)
                        data.enforceInterface(DESCRIPTOR);
                        String name = data.readString();
                        String def = data.readString();
                        reply.writeNoException();
                        reply.writeString(getSystemProperty(name, def));
                        return true;
                    }
                    case 11: { // setSystemProperty(name, value) - best effort
                        data.enforceInterface(DESCRIPTOR);
                        setSystemProperty(data.readString(), data.readString());
                        reply.writeNoException();
                        return true;
                    }
                    case 12: { // addUserService(conn, args)
                        data.enforceInterface(DESCRIPTOR);
                        IBinder conn = data.readStrongBinder();
                        Bundle args = readBundle(data);
                        int result = addUserService(conn, args);
                        reply.writeNoException();
                        reply.writeInt(result);
                        return true;
                    }
                    case 13: { // removeUserService(conn, args)
                        data.enforceInterface(DESCRIPTOR);
                        IBinder conn = data.readStrongBinder();
                        Bundle args = readBundle(data);
                        int result = removeUserService(conn, args);
                        reply.writeNoException();
                        reply.writeInt(result);
                        return true;
                    }
                    case 15: { // requestPermission(requestCode): opt-in == consent
                        data.enforceInterface(DESCRIPTOR);
                        int requestCode = data.readInt();
                        reply.writeNoException();
                        dispatchPermissionResult(requestCode, true);
                        return true;
                    }
                    case 16: // checkSelfPermission
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeInt(1);
                        return true;
                    case 17: // shouldShowRequestPermissionRationale
                        data.enforceInterface(DESCRIPTOR);
                        reply.writeNoException();
                        reply.writeInt(0);
                        return true;
                    case 18: { // attachApplication v13
                        data.enforceInterface(DESCRIPTOR);
                        IBinder callback = data.readStrongBinder();
                        readBundle(data); // attach args, not needed
                        reply.writeNoException();
                        attach(callback, SERVER_VERSION);
                        return true;
                    }
                    case 14: { // legacy attach (<= v12): callback + package name
                        data.enforceInterface(DESCRIPTOR);
                        IBinder callback = data.readStrongBinder();
                        data.readString();
                        reply.writeNoException();
                        attach(callback, 12);
                        return true;
                    }
                    case 101: // exit: never kill the guest/host
                    case 102: // attachUserService (manager-only in real Shizuku)
                    case 103: // dispatchPackageChanged (oneway)
                    case 105: // dispatchPermissionConfirmationResult (oneway)
                    case 107: // updateFlagsForUid
                        reply.writeNoException();
                        return true;
                    case 104: // isHidden
                        reply.writeNoException();
                        reply.writeInt(0);
                        return true;
                    case 106: // getFlagsForUid
                        reply.writeNoException();
                        reply.writeInt(0);
                        return true;
                    default:
                        return super.onTransact(code, data, reply, flags);
                }
            } catch (SecurityException e) {
                throw e;
            } catch (Throwable t) {
                Log.w(TAG, "Virtual Shizuku transact " + code + " failed", t);
                if (reply != null && (flags & IBinder.FLAG_ONEWAY) == 0) {
                    reply.setDataPosition(0);
                    reply.writeException(t instanceof Exception ? (Exception) t
                            : new RuntimeException(t));
                }
                return true;
            }
        }

        private Bundle readBundle(Parcel data) {
            if (data.readInt() == 0) return null;
            Bundle bundle = Bundle.CREATOR.createFromParcel(data);
            bundle.setClassLoader(getClass().getClassLoader());
            return bundle;
        }

        private void attach(IBinder callback, int version) {
            clientCallback = callback;
            if (callback == null) return;
            Bundle replyBundle = new Bundle();
            replyBundle.putInt("shizuku:attach-reply-uid", SERVER_UID);
            replyBundle.putInt("shizuku:attach-reply-version", version);
            replyBundle.putInt("shizuku:attach-reply-patch-version", SERVER_PATCH_VERSION);
            replyBundle.putString("shizuku:attach-reply-secontext", "u:r:shell:s0");
            replyBundle.putBoolean("shizuku:attach-reply-permission-granted", true);
            replyBundle.putBoolean(
                    "shizuku:attach-reply-should-show-request-permission-rationale", false);
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(APP_DESCRIPTOR);
                data.writeInt(1);
                replyBundle.writeToParcel(data, 0);
                callback.transact(2 /* bindApplication */, data, null, IBinder.FLAG_ONEWAY);
            } catch (Throwable t) {
                Log.w(TAG, "bindApplication callback failed", t);
            } finally {
                data.recycle();
            }
        }

        private void dispatchPermissionResult(int requestCode, boolean allowed) {
            IBinder callback = clientCallback;
            if (callback == null) return;
            Bundle bundle = new Bundle();
            bundle.putBoolean("shizuku:request-permission-reply-allowed", allowed);
            bundle.putBoolean("shizuku:request-permission-reply-is-onetime", false);
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(APP_DESCRIPTOR);
                data.writeInt(requestCode);
                data.writeInt(1);
                bundle.writeToParcel(data, 0);
                callback.transact(3 /* dispatchRequestPermissionResult */, data, null,
                        IBinder.FLAG_ONEWAY);
            } catch (Throwable t) {
                Log.w(TAG, "dispatchRequestPermissionResult failed", t);
            } finally {
                data.recycle();
            }
        }

        private boolean transactRemote(Parcel data, Parcel reply, int flags) throws RemoteException {
            IBinder target = data.readStrongBinder();
            int targetCode = data.readInt();
            int targetFlags = data.readInt(); // v13 wrapper embeds flags
            if (target == null) return false;
            Parcel newData = Parcel.obtain();
            try {
                int remaining = data.dataAvail();
                if (remaining > 0) {
                    newData.appendFrom(data, data.dataPosition(), remaining);
                }
                // Forwarded as the host app identity: system services will
                // reject calls that truly require shell/root. See class doc.
                return target.transact(targetCode, newData, reply, targetFlags);
            } finally {
                newData.recycle();
            }
        }

        private int checkHostPermission(String permission) {
            if (permission == null) return PackageManager.PERMISSION_DENIED;
            try {
                Context context = BlackBoxCore.getContext();
                if (context == null) context = application;
                return context.checkSelfPermission(permission);
            } catch (Throwable t) {
                return PackageManager.PERMISSION_DENIED;
            }
        }

        private String getSystemProperty(String name, String def) {
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                Method get = sp.getMethod("get", String.class, String.class);
                Object value = get.invoke(null, name, def);
                return value != null ? value.toString() : def;
            } catch (Throwable t) {
                return def;
            }
        }

        private void setSystemProperty(String name, String value) {
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                Method set = sp.getMethod("set", String.class, String.class);
                set.invoke(null, name, value);
            } catch (Throwable t) {
                Log.d(TAG, "setSystemProperty ignored (host identity): " + name);
            }
        }

        private String userServiceKey(Bundle args) {
            if (args == null) return null;
            ComponentName component = args.getParcelable("shizuku:user-service-arg-component");
            if (component == null) return null;
            String tag = args.getString("shizuku:user-service-arg-tag");
            return component.flattenToString() + "#" + (tag != null ? tag : component.getClassName());
        }

        private int addUserService(IBinder conn, Bundle args) {
            String key = userServiceKey(args);
            if (key == null) return -1;
            boolean noCreate = args.getBoolean("shizuku:user-service-arg-no-create", false);
            int version = args.getInt("shizuku:user-service-arg-version-code", 1);
            UserServiceRecord existing = userServices.get(key);
            if (noCreate) {
                return existing != null ? existing.version : -1;
            }
            if (existing != null && existing.version == version && existing.binder != null
                    && existing.binder.isBinderAlive()) {
                notifyConnected(conn, existing.binder);
                return version;
            }
            if (existing != null) destroyUserService(key, existing);
            try {
                ComponentName component = args.getParcelable("shizuku:user-service-arg-component");
                Class<?> clazz = Class.forName(
                        component.getClassName(), true, application.getClassLoader());
                Object instance;
                try {
                    Constructor<?> ctor = clazz.getConstructor(Context.class);
                    instance = ctor.newInstance(application);
                } catch (NoSuchMethodException e) {
                    instance = clazz.getDeclaredConstructor().newInstance();
                }
                if (!(instance instanceof IBinder)) {
                    Log.w(TAG, "UserService " + component + " does not implement IBinder");
                    return -1;
                }
                UserServiceRecord record = new UserServiceRecord();
                record.binder = (IBinder) instance;
                record.version = version;
                userServices.put(key, record);
                notifyConnected(conn, record.binder);
                Log.i(TAG, "Virtual Shizuku UserService started in-process: " + component);
                return version;
            } catch (Throwable t) {
                Log.w(TAG, "Virtual Shizuku UserService failed to start", t);
                return -1;
            }
        }

        private int removeUserService(IBinder conn, Bundle args) {
            String key = userServiceKey(args);
            if (key == null) return -1;
            boolean remove = args != null && args.getBoolean("shizuku:user-service-remove", false);
            UserServiceRecord existing = userServices.get(key);
            if (existing == null) return -1;
            if (remove) {
                destroyUserService(key, existing);
                notifyDied(conn);
            }
            return existing.version;
        }

        private void destroyUserService(String key, UserServiceRecord record) {
            userServices.remove(key);
            if (record.binder == null) return;
            Parcel data = Parcel.obtain();
            try {
                record.binder.transact(16777115 /* USER_SERVICE_TRANSACTION_destroy */,
                        data, null, IBinder.FLAG_ONEWAY);
            } catch (Throwable ignored) {
            } finally {
                data.recycle();
            }
        }

        private void notifyConnected(IBinder conn, IBinder serviceBinder) {
            if (conn == null) return;
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CONN_DESCRIPTOR);
                data.writeStrongBinder(serviceBinder);
                conn.transact(1 /* connected */, data, null, IBinder.FLAG_ONEWAY);
            } catch (Throwable t) {
                Log.w(TAG, "UserService connected callback failed", t);
            } finally {
                data.recycle();
            }
        }

        private void notifyDied(IBinder conn) {
            if (conn == null) return;
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CONN_DESCRIPTOR);
                conn.transact(2 /* died */, data, null, IBinder.FLAG_ONEWAY);
            } catch (Throwable ignored) {
            } finally {
                data.recycle();
            }
        }
    }

    /** IRemoteProcess implementation backed by a host-identity process. */
    static final class RemoteProcessBinder extends Binder {
        private static final String DESCRIPTOR = "moe.shizuku.server.IRemoteProcess";
        private final java.lang.Process process;
        private ParcelFileDescriptor stdinWrite;
        private ParcelFileDescriptor stdoutRead;
        private ParcelFileDescriptor stderrRead;

        RemoteProcessBinder(String[] cmd, String[] env, String dir) throws Exception {
            attachInterface(null, DESCRIPTOR);
            process = Runtime.getRuntime().exec(cmd, env, dir != null ? new File(dir) : null);
            stdinWrite = pumpTo(process.getOutputStream(), true);
            stdoutRead = pumpFrom(process.getInputStream());
            stderrRead = pumpFrom(process.getErrorStream());
        }

        private ParcelFileDescriptor pumpTo(OutputStream out, boolean input) throws Exception {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            ParcelFileDescriptor readEnd = pipe[0];
            Thread thread = new Thread(() -> {
                try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(readEnd)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        out.flush();
                    }
                } catch (Throwable ignored) {
                } finally {
                    try { out.close(); } catch (Throwable ignored) {}
                }
            }, "VirtualShizuku-stdin");
            thread.setDaemon(true);
            thread.start();
            return pipe[1];
        }

        private ParcelFileDescriptor pumpFrom(InputStream in) throws Exception {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            ParcelFileDescriptor writeEnd = pipe[1];
            Thread thread = new Thread(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        out.flush();
                    }
                } catch (Throwable ignored) {
                }
            }, "VirtualShizuku-stdout");
            thread.setDaemon(true);
            thread.start();
            return pipe[0];
        }

        @Override
        public String getInterfaceDescriptor() {
            return DESCRIPTOR;
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            data.enforceInterface(DESCRIPTOR);
            switch (code) {
                case 1: // getOutputStream (process stdin)
                    reply.writeNoException();
                    reply.writeParcelable(stdinWrite, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                    return true;
                case 2: // getInputStream (stdout)
                    reply.writeNoException();
                    reply.writeParcelable(stdoutRead, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                    return true;
                case 3: // getErrorStream
                    reply.writeNoException();
                    reply.writeParcelable(stderrRead, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
                    return true;
                case 4: // waitFor
                    reply.writeNoException();
                    try {
                        reply.writeInt(process.waitFor());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        reply.writeInt(-1);
                    }
                    return true;
                case 5: // exitValue
                    reply.writeNoException();
                    try {
                        reply.writeInt(process.exitValue());
                    } catch (IllegalThreadStateException e) {
                        reply.setDataPosition(0);
                        reply.writeException(e);
                    }
                    return true;
                case 6: // destroy
                    process.destroy();
                    reply.writeNoException();
                    return true;
                case 7: // alive
                    reply.writeNoException();
                    reply.writeInt(process.isAlive() ? 1 : 0);
                    return true;
                case 8: { // waitForTimeout(long, String unit)
                    long timeout = data.readLong();
                    String unit = data.readString();
                    reply.writeNoException();
                    boolean done;
                    try {
                        TimeUnit timeUnit = unit != null ? TimeUnit.valueOf(unit) : TimeUnit.MILLISECONDS;
                        done = process.waitFor(timeout, timeUnit);
                    } catch (Throwable t) {
                        done = !process.isAlive();
                    }
                    reply.writeInt(done ? 1 : 0);
                    return true;
                }
                default:
                    return super.onTransact(code, data, reply, flags);
            }
        }
    }
}
