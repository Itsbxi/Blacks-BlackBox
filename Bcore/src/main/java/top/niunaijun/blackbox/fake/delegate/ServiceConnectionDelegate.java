package top.niunaijun.blackbox.fake.delegate;

import android.app.IServiceConnection;
import android.content.ComponentName;
import android.content.Intent;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import black.android.app.BRIServiceConnectionO;
import top.niunaijun.blackbox.utils.compat.BuildCompat;


public class ServiceConnectionDelegate extends IServiceConnection.Stub {
    private static final Map<IBinder, ServiceConnectionDelegate> sServiceConnectDelegate = new HashMap<>();
    private final IServiceConnection mConn;
    private final ComponentName mComponentName;
    private String mRewriteGuestPkg;
    private String mRewriteHostPkg;

    private ServiceConnectionDelegate(IServiceConnection mConn, ComponentName targetComponent) {
        this.mConn = mConn;
        this.mComponentName = targetComponent;
    }

    public static ServiceConnectionDelegate getDelegate(IBinder iBinder) {
        return sServiceConnectDelegate.get(iBinder);
    }

    public static IServiceConnection createProxy(IServiceConnection base, Intent intent) {
        final IBinder iBinder = base.asBinder();
        ServiceConnectionDelegate delegate = sServiceConnectDelegate.get(iBinder);
        if (delegate == null) {
            try {
                iBinder.linkToDeath(new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        sServiceConnectDelegate.remove(iBinder);
                        iBinder.unlinkToDeath(this, 0);
                    }
                }, 0);
            } catch (RemoteException e) {
                e.printStackTrace();
            }
            delegate = new ServiceConnectionDelegate(base, intent.getComponent());
            sServiceConnectDelegate.put(iBinder, delegate);
        }
        return delegate;
    }

    /**
     * Proxy for host Google (GMS) binds: wraps the returned broker binder
     * so guest package names inside request parcels (GetServiceRequest)
     * are rewritten to the host package, which is the only package the
     * real GMS can validate against this UID. Without this GMS throws
     * SecurityException "Unknown calling package name '<guest>'", fatal
     * on measurement/ads threads.
     */
    public static IServiceConnection createGoogleProxy(IServiceConnection base, Intent intent,
                                                       String guestPkg, String hostPkg) {
        IServiceConnection proxy = createProxy(base, intent);
        if (proxy instanceof ServiceConnectionDelegate) {
            ServiceConnectionDelegate d = (ServiceConnectionDelegate) proxy;
            d.mRewriteGuestPkg = guestPkg;
            d.mRewriteHostPkg = hostPkg;
        }
        return proxy;
    }

    private IBinder wrapService(IBinder service) {
        if (service == null || mRewriteGuestPkg == null || mRewriteHostPkg == null
                || mRewriteGuestPkg.equals(mRewriteHostPkg)) {
            return service;
        }
        return new GoogleBinderWrapper(service, mRewriteGuestPkg, mRewriteHostPkg);
    }

    @Override
    public void connected(ComponentName name, IBinder service) throws RemoteException {
        connected(name, service, false);
    }

    public void connected(ComponentName name, IBinder service, boolean dead) throws RemoteException {
        service = wrapService(service);
        if (BuildCompat.isOreo()) {
            BRIServiceConnectionO.get(mConn).connected(mComponentName, service, dead);
        } else {
            mConn.connected(name, service);
        }
    }

    // Android 16+ signature (added to framework after this project was originally compiled).
    // Intentionally NOT annotated with @Override to keep compatibility with older compile SDKs.
    public void connected(ComponentName name, IBinder service, android.app.IBinderSession session, boolean dead)
            throws RemoteException {
        try {
            Method method = mConn.getClass().getMethod(
                    "connected",
                    ComponentName.class,
                    IBinder.class,
                    android.app.IBinderSession.class,
                    boolean.class
            );
            method.invoke(mConn, mComponentName != null ? mComponentName : name, wrapService(service), session, dead);
            return;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RemoteException) {
                throw (RemoteException) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
        } catch (Throwable ignored) {
            // fall through
        }

        connected(name, service, dead);
    }

    static final class GoogleBinderWrapper implements IBinder {
        private final IBinder mBase;
        private final String mGuest;
        private final String mHost;

        GoogleBinderWrapper(IBinder base, String guest, String host) {
            mBase = base;
            mGuest = guest;
            mHost = host;
        }

        @Override public String getInterfaceDescriptor() throws RemoteException {
            return mBase.getInterfaceDescriptor();
        }
        @Override public boolean pingBinder() { return mBase.pingBinder(); }
        @Override public boolean isBinderAlive() { return mBase.isBinderAlive(); }
        // Return null so Stub.asInterface creates a Proxy that goes
        // through transact(), where the parcel can be rewritten.
        @Override public IInterface queryLocalInterface(String descriptor) { return null; }
        @Override public void dump(FileDescriptor fd, String[] args) throws RemoteException {
            mBase.dump(fd, args);
        }
        @Override public void dumpAsync(FileDescriptor fd, String[] args) throws RemoteException {
            mBase.dumpAsync(fd, args);
        }
        @Override public boolean transact(int code, Parcel data, Parcel reply, int flags)
                throws RemoteException {
            Parcel rewritten = rewriteParcel(data);
            if (rewritten == null) {
                return mBase.transact(code, data, reply, flags);
            }
            try {
                return mBase.transact(code, rewritten, reply, flags);
            } finally {
                rewritten.recycle();
            }
        }
        @Override public void linkToDeath(DeathRecipient recipient, int flags) throws RemoteException {
            mBase.linkToDeath(recipient, flags);
        }
        @Override public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
            return mBase.unlinkToDeath(recipient, flags);
        }

        private Parcel rewriteParcel(Parcel data) {
            if (data == null) return null;
            try {
                byte[] bytes = data.marshall();
                byte[] out = replaceParcelString(bytes, mGuest, mHost);
                if (out == null) return null;
                Parcel parcel = Parcel.obtain();
                parcel.unmarshall(out, 0, out.length);
                parcel.setDataPosition(0);
                return parcel;
            } catch (Throwable t) {
                return null;
            }
        }

        // Parcel.writeString layout: int32 char count, UTF-16LE chars,
        // NUL terminator, padding to 4-byte alignment.
        static byte[] replaceParcelString(byte[] in, String from, String to) {
            int fromLen = from.length();
            int segment = 4 + ((fromLen + 1) * 2 + 3) / 4 * 4;
            ByteArrayOutputStream out = null;
            int copied = 0;
            for (int i = 0; i + segment <= in.length; i += 4) {
                int len = (in[i] & 0xff) | ((in[i + 1] & 0xff) << 8)
                        | ((in[i + 2] & 0xff) << 16) | ((in[i + 3] & 0xff) << 24);
                if (len != fromLen) continue;
                boolean match = true;
                for (int c = 0; c < fromLen; c++) {
                    int off = i + 4 + c * 2;
                    if ((in[off] & 0xff) != (from.charAt(c) & 0xff)
                            || (in[off + 1] & 0xff) != ((from.charAt(c) >> 8) & 0xff)) {
                        match = false;
                        break;
                    }
                }
                int term = i + 4 + fromLen * 2;
                if (!match || in[term] != 0 || in[term + 1] != 0) continue;
                if (out == null) out = new ByteArrayOutputStream(in.length);
                out.write(in, copied, i - copied);
                int toLen = to.length();
                out.write(toLen & 0xff);
                out.write((toLen >> 8) & 0xff);
                out.write((toLen >> 16) & 0xff);
                out.write((toLen >> 24) & 0xff);
                for (int c = 0; c < toLen; c++) {
                    out.write(to.charAt(c) & 0xff);
                    out.write((to.charAt(c) >> 8) & 0xff);
                }
                out.write(0);
                out.write(0);
                int written = 4 + (toLen + 1) * 2;
                while (written % 4 != 0) {
                    out.write(0);
                    written++;
                }
                copied = i + segment;
                i = copied - 4;
            }
            if (out == null) return null;
            out.write(in, copied, in.length - copied);
            return out.toByteArray();
        }
    }
}
