package top.niunaijun.blackbox.fake.service;

import android.content.pm.PackageManager;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import black.com.android.internal.net.BRVpnConfig;
import black.com.android.internal.net.VpnConfigContext;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.proxy.ProxyVpnService;
import top.niunaijun.blackbox.utils.MethodParameterUtils;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Wires a cloned VPN app to the real phone.
 *
 * The guest VPN app runs in a guest process but shares the host UID, so the
 * system sees LainBox as the VPN owner. When the guest calls
 * VpnService.Builder.establish(), Android creates a real TUN interface and
 * returns its fd to the guest, which does its own packet forwarding to its
 * VPN server. Routes/DNS/allowed-apps from the guest config are applied by
 * the system to the real device: with no allowed-apps list the whole phone
 * is routed through the cloned VPN; with allowed-apps=[guest] we map it to
 * the host package, so only LainBox (all clones, shared UID) is routed.
 * Only one VPN can be active on Android at a time, and the consent dialog
 * names LainBox Virtual, not the clone.
 */
public class VpnCommonProxy {
    private static final String TAG = "VpnCommonProxy";

    /**
     * Menu/Settings toggle "Cloned VPN apps (real TUN)" (pref
     * mUseVpnNetwork, default ON when never set so on-demand connect inside
     * a clone keeps working). Read the pref file fresh on every call:
     * guest processes cache SharedPreferences, so a toggle in the main
     * process would otherwise not apply until the clone restarts. When OFF,
     * establishVpn is blocked (null fd) and no real TUN is created; an
     * already-connected VPN stays up until the clone disconnects.
     */
    static boolean isVpnWiringEnabled() {
        try {
            File prefs = new File(BlackBoxCore.getContext().getFilesDir().getParentFile(),
                    "shared_prefs/AppSharedPreferenceDelegate.xml");
            if (prefs.isFile()) {
                String xml = new String(Files.readAllBytes(prefs.toPath()), StandardCharsets.UTF_8);
                Matcher m = Pattern.compile(
                        "name=\"mUseVpnNetwork\"\\s+value=\"(true|false)\"").matcher(xml);
                if (m.find()) return Boolean.parseBoolean(m.group(1));
            }
        } catch (Throwable t) {
            Slog.w(TAG, "reading VPN toggle failed, defaulting enabled: " + t);
        }
        return true;
    }

    @ProxyMethod("setVpnPackageAuthorization")
    public static class setVpnPackageAuthorization extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            MethodParameterUtils.replaceFirstAppPkg(args);
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("prepareVpn")
    public static class PrepareVpn extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            String guest = MethodParameterUtils.replaceFirstAppPkg(args);
            Slog.d(TAG, "prepareVpn guest=" + guest + " -> host=" + BlackBoxCore.getHostPkg());
            return method.invoke(who, args);
        }
    }

    @ProxyMethod("establishVpn")
    public static class establishVpn extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            if (!isVpnWiringEnabled()) {
                Slog.w(TAG, "establishVpn BLOCKED: cloned VPN wiring disabled in menu/Settings"
                        + " guest=" + BActivityThread.getAppPackageName());
                return null;
            }
            VpnConfigContext config = BRVpnConfig.get(args[0]);
            // System identifies the VPN service class by this name; it must be a
            // real host class. The TUN fd is still returned to the guest caller.
            config._set_user(ProxyVpnService.class.getName());
            sanitize(config.allowedApplications(), "allowed");
            sanitize(config.disallowedApplications(), "disallowed");
            Slog.d(TAG, "establishVpn guest=" + BActivityThread.getAppPackageName()
                    + " allowed=" + config.allowedApplications()
                    + " disallowed=" + config.disallowedApplications()
                    + " (null allowed = whole phone routed through cloned VPN)");
            Object fd = method.invoke(who, args);
            Slog.d(TAG, "establishVpn result fd=" + fd);
            return fd;
        }

        /**
         * The system rejects the whole establish() if an allowed/disallowed
         * package is not really installed. Map the guest (and any other clone)
         * to the host package (shared UID) and drop packages that do not exist
         * on the real phone.
         */
        private void sanitize(List<String> applications, String kind) {
            if (applications == null || applications.isEmpty()) return;
            String host = BlackBoxCore.getHostPkg();
            PackageManager pm = BlackBoxCore.getContext().getPackageManager();
            LinkedHashSet<String> out = new LinkedHashSet<>();
            for (String pkg : new ArrayList<>(applications)) {
                if (pkg == null) continue;
                if (pkg.equals(host) || BlackBoxCore.get().isInstalled(pkg, BlackBoxCore.getUserId())) {
                    out.add(host);
                } else {
                    try {
                        pm.getPackageInfo(pkg, 0);
                        out.add(pkg);
                    } catch (Throwable notReal) {
                        Slog.w(TAG, "dropping " + kind + " package not on real phone: " + pkg);
                    }
                }
            }
            applications.clear();
            applications.addAll(out);
        }
    }
}
