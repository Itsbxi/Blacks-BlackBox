package top.niunaijun.blackbox.proxy;

import android.content.Intent;
import android.net.VpnService;

import top.niunaijun.blackbox.utils.Slog;

/**
 * Host identity for a cloned VPN app. The guest VPN app itself establishes
 * the real TUN (see VpnCommonProxy) and forwards packets; this service must
 * never establish its own interface, because it has no packet forwarding
 * and a default route here would black-hole the phone's traffic. If the
 * system starts it directly (always-on restart), stop instead: the user
 * should open the cloned VPN app and connect from there.
 */
public class ProxyVpnService extends VpnService {
    private static final String TAG = "ProxyVpnService";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Slog.w(TAG, "ProxyVpnService started by system; not establishing a stub TUN. "
                + "Open the cloned VPN app inside LainBox and connect there.");
        stopSelf();
        return START_NOT_STICKY;
    }

    @Override
    public void onRevoke() {
        super.onRevoke();
        Slog.w(TAG, "VPN revoked (user disconnected or another VPN took over)");
        stopSelf();
    }
}
