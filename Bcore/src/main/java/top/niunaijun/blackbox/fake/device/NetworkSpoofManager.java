package top.niunaijun.blackbox.fake.device;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import java.io.IOException;
import java.net.Authenticator;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.tor.TorManager;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Per-profile (per virtual user) network identity spoofing + proxy routing.
 *
 * Two independent layers:
 * 1. Fake local IP: what guest apps read locally (WifiInfo, DhcpInfo,
 *    LinkProperties, DNS list, network type). This does NOT change the
 *    public IP servers see.
 * 2. Proxy routing: Java system proxy properties (+ Authenticator, and a
 *    fail-closed ProxySelector for HTTP/HTTPS when requested) set in the
 *    guest process before Application.onCreate. Covers HttpURLConnection,
 *    OkHttp's default ProxySelector and java.net.Socket (SOCKS5, remote
 *    DNS). Native code, raw UDP and QUIC/HTTP3 bypass it — see UI text.
 *    The proxy's location determines the public IP / country servers see;
 *    the user must supply a proxy in the desired country.
 *
 * Settings live in the same prefs file as device/SIM spoofing. The proxy
 * password is stored in plaintext in that private prefs file.
 */
public final class NetworkSpoofManager {
    private static final String TAG = "NetworkSpoofManager";
    private static final String PREFS_NAME = "DeviceSpoofProfiles";

    public static final int NETWORK_TYPE_REAL = 0;
    public static final int NETWORK_TYPE_WIFI = 1;
    public static final int NETWORK_TYPE_MOBILE = 2;
    public static final int NETWORK_TYPE_NONE = 3;

    public static final String PROXY_HTTP = "http";
    public static final String PROXY_SOCKS5 = "socks5";

    private static final String KEY_IP_ENABLED = "net_ip_enabled_";
    private static final String KEY_FAKE_IP = "net_fake_ip_";
    private static final String KEY_GATEWAY = "net_gateway_";
    private static final String KEY_DNS = "net_dns_";
    private static final String KEY_NETWORK_TYPE = "net_network_type_";
    private static final String KEY_PROXY_ENABLED = "net_proxy_enabled_";
    private static final String KEY_PROXY_TYPE = "net_proxy_type_";
    private static final String KEY_PROXY_HOST = "net_proxy_host_";
    private static final String KEY_PROXY_PORT = "net_proxy_port_";
    private static final String KEY_PROXY_USER = "net_proxy_user_";
    private static final String KEY_PROXY_PASS = "net_proxy_pass_";
    private static final String KEY_PROXY_BYPASS_LOCAL = "net_proxy_bypass_local_";
    private static final String KEY_PROXY_FAIL_CLOSED = "net_proxy_fail_closed_";
    private static final String KEY_TIMEZONE = "net_timezone_";
    private static final String KEY_LOCALE = "net_locale_";

    /** Profile applied to this process; null in host/non-guest processes. */
    private static volatile Profile current;

    private NetworkSpoofManager() {
    }

    public static final class Profile {
        public final boolean ipSpoofEnabled;
        public final String fakeIp;
        public final String gateway;
        public final String dns;
        public final int networkType;
        public final boolean proxyEnabled;
        public final String proxyType;
        public final String proxyHost;
        public final int proxyPort;
        public final String proxyUser;
        public final String proxyPass;
        public final boolean proxyBypassLocal;
        public final boolean proxyFailClosed;
        public final String timezone;
        public final String locale;
        /** Global built-in Tor toggle (not per profile); read-only here. */
        public final boolean torEnabled;
        public final String torExitCountry;

        Profile(boolean ipSpoofEnabled, String fakeIp, String gateway, String dns, int networkType,
                boolean proxyEnabled, String proxyType, String proxyHost, int proxyPort,
                String proxyUser, String proxyPass, boolean proxyBypassLocal, boolean proxyFailClosed,
                String timezone, String locale, boolean torEnabled, String torExitCountry) {
            this.ipSpoofEnabled = ipSpoofEnabled;
            this.fakeIp = fakeIp;
            this.gateway = gateway;
            this.dns = dns;
            this.networkType = networkType;
            this.proxyEnabled = proxyEnabled;
            this.proxyType = proxyType;
            this.proxyHost = proxyHost;
            this.proxyPort = proxyPort;
            this.proxyUser = proxyUser;
            this.proxyPass = proxyPass;
            this.proxyBypassLocal = proxyBypassLocal;
            this.proxyFailClosed = proxyFailClosed;
            this.timezone = timezone;
            this.locale = locale;
            this.torEnabled = torEnabled;
            this.torExitCountry = torExitCountry;
        }

        public boolean hasUsableProxy() {
            return proxyEnabled && !TextUtils.isEmpty(proxyHost) && proxyPort > 0 && proxyPort <= 65535;
        }
    }

    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs() {
        return BlackBoxCore.getContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static Profile getProfile(int userId) {
        SharedPreferences prefs = prefs();
        return new Profile(
                prefs.getBoolean(KEY_IP_ENABLED + userId, false),
                valueOrDefault(prefs.getString(KEY_FAKE_IP + userId, null), "192.168.1.50"),
                valueOrDefault(prefs.getString(KEY_GATEWAY + userId, null), "192.168.1.1"),
                valueOrDefault(prefs.getString(KEY_DNS + userId, null), "1.1.1.1"),
                prefs.getInt(KEY_NETWORK_TYPE + userId, NETWORK_TYPE_REAL),
                prefs.getBoolean(KEY_PROXY_ENABLED + userId, false),
                valueOrDefault(prefs.getString(KEY_PROXY_TYPE + userId, null), PROXY_SOCKS5),
                valueOrDefault(prefs.getString(KEY_PROXY_HOST + userId, null), ""),
                prefs.getInt(KEY_PROXY_PORT + userId, 1080),
                valueOrDefault(prefs.getString(KEY_PROXY_USER + userId, null), ""),
                valueOrDefault(prefs.getString(KEY_PROXY_PASS + userId, null), ""),
                prefs.getBoolean(KEY_PROXY_BYPASS_LOCAL + userId, true),
                prefs.getBoolean(KEY_PROXY_FAIL_CLOSED + userId, true),
                valueOrDefault(prefs.getString(KEY_TIMEZONE + userId, null), ""),
                valueOrDefault(prefs.getString(KEY_LOCALE + userId, null), ""),
                TorManager.isEnabled(),
                TorManager.getExitCountry()
        );
    }

    public static boolean saveProfile(int userId, Profile p) {
        return prefs().edit()
                .putBoolean(KEY_IP_ENABLED + userId, p.ipSpoofEnabled)
                .putString(KEY_FAKE_IP + userId, p.fakeIp)
                .putString(KEY_GATEWAY + userId, p.gateway)
                .putString(KEY_DNS + userId, p.dns)
                .putInt(KEY_NETWORK_TYPE + userId, p.networkType)
                .putBoolean(KEY_PROXY_ENABLED + userId, p.proxyEnabled)
                .putString(KEY_PROXY_TYPE + userId, p.proxyType)
                .putString(KEY_PROXY_HOST + userId, p.proxyHost)
                .putInt(KEY_PROXY_PORT + userId, p.proxyPort)
                .putString(KEY_PROXY_USER + userId, p.proxyUser)
                .putString(KEY_PROXY_PASS + userId, p.proxyPass)
                .putBoolean(KEY_PROXY_BYPASS_LOCAL + userId, p.proxyBypassLocal)
                .putBoolean(KEY_PROXY_FAIL_CLOSED + userId, p.proxyFailClosed)
                .putString(KEY_TIMEZONE + userId, p.timezone)
                .putString(KEY_LOCALE + userId, p.locale)
                .commit();
    }

    public static Profile newProfile(boolean ipSpoofEnabled, String fakeIp, String gateway, String dns,
                                     int networkType, boolean proxyEnabled, String proxyType,
                                     String proxyHost, int proxyPort, String proxyUser, String proxyPass,
                                     boolean proxyBypassLocal, boolean proxyFailClosed,
                                     String timezone, String locale) {
        return new Profile(ipSpoofEnabled, fakeIp, gateway, dns, networkType, proxyEnabled, proxyType,
                proxyHost, proxyPort, proxyUser, proxyPass, proxyBypassLocal, proxyFailClosed,
                timezone, locale, TorManager.isEnabled(), TorManager.getExitCountry());
    }

    public static void resetToDefaults(int userId) {
        prefs().edit()
                .remove(KEY_IP_ENABLED + userId).remove(KEY_FAKE_IP + userId)
                .remove(KEY_GATEWAY + userId).remove(KEY_DNS + userId)
                .remove(KEY_NETWORK_TYPE + userId).remove(KEY_PROXY_ENABLED + userId)
                .remove(KEY_PROXY_TYPE + userId).remove(KEY_PROXY_HOST + userId)
                .remove(KEY_PROXY_PORT + userId).remove(KEY_PROXY_USER + userId)
                .remove(KEY_PROXY_PASS + userId).remove(KEY_PROXY_BYPASS_LOCAL + userId)
                .remove(KEY_PROXY_FAIL_CLOSED + userId).remove(KEY_TIMEZONE + userId)
                .remove(KEY_LOCALE + userId)
                .commit();
    }

    /** Profile for the guest process this code runs in, or null if none applied. */
    public static Profile current() {
        return current;
    }

    public static Profile currentOrLoad() {
        Profile p = current;
        if (p != null) {
            return p;
        }
        try {
            return getProfile(BActivityThread.getUserId());
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * Apply to a guest process. Called from
     * {@link DeviceSpoofManager#applyToCurrentProcess} before the guest
     * Application is created. Everything is opt-in: with all toggles off
     * this only caches the profile and leaves the process at baseline.
     */
    public static void applyToCurrentProcess(int userId) {
        try {
            Profile p = getProfile(userId);
            current = p;
            applyTimezoneLocale(p);
            if (p.torEnabled) {
                // Built-in Tor takes precedence over the manual proxy and
                // is always fail-closed: fixed localhost SOCKS port, so
                // connections fail while Tor is down/bootstrapping instead
                // of leaking the real IP.
                applyProxy(PROXY_SOCKS5, "127.0.0.1", TorManager.SOCKS_PORT,
                        "", "", true, true);
            } else if (p.hasUsableProxy()) {
                applyProxy(p.proxyType, p.proxyHost, p.proxyPort,
                        p.proxyUser, p.proxyPass, p.proxyBypassLocal, p.proxyFailClosed);
            }
            Slog.d(TAG, "Network spoof user " + userId + ": ip=" + p.ipSpoofEnabled
                    + " tor=" + p.torEnabled + " proxy=" + p.hasUsableProxy()
                    + " tz=" + p.timezone);
        } catch (Throwable e) {
            Slog.w(TAG, "Failed to apply network spoof for user " + userId + ": " + e);
        }
    }

    private static void applyTimezoneLocale(Profile p) {
        if (!TextUtils.isEmpty(p.timezone)) {
            try {
                TimeZone tz = TimeZone.getTimeZone(p.timezone);
                if (tz != null && p.timezone.equals(tz.getID())) {
                    TimeZone.setDefault(tz);
                    System.setProperty("user.timezone", p.timezone);
                }
            } catch (Throwable ignored) {
            }
        }
        if (!TextUtils.isEmpty(p.locale)) {
            try {
                Locale locale = Locale.forLanguageTag(p.locale.replace('_', '-'));
                if (locale != null && !TextUtils.isEmpty(locale.getLanguage())) {
                    Locale.setDefault(locale);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void applyProxy(final String proxyType, final String proxyHost,
                                   final int proxyPort, final String proxyUser,
                                   final String proxyPass, final boolean proxyBypassLocal,
                                   final boolean proxyFailClosed) {
        String port = String.valueOf(proxyPort);
        if (PROXY_HTTP.equals(proxyType)) {
            System.setProperty("http.proxyHost", proxyHost);
            System.setProperty("http.proxyPort", port);
            System.setProperty("https.proxyHost", proxyHost);
            System.setProperty("https.proxyPort", port);
            if (proxyBypassLocal) {
                System.setProperty("http.nonProxyHosts", "localhost|127.*|[::1]|10.*|192.168.*|172.16.*");
            }
        } else {
            // SOCKS5: java.net.Socket + HttpURLConnection. Hostnames are
            // sent to the proxy unresolved (remote DNS) by the SOCKS impl.
            System.setProperty("socksProxyHost", proxyHost);
            System.setProperty("socksProxyPort", port);
            System.setProperty("socksProxyVersion", "5");
            if (!TextUtils.isEmpty(proxyUser)) {
                System.setProperty("java.net.socks.username", proxyUser);
                System.setProperty("java.net.socks.password", proxyPass);
            }
        }
        if (!TextUtils.isEmpty(proxyUser)) {
            Authenticator.setDefault(new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(proxyUser, proxyPass.toCharArray());
                }
            });
        }
        if (proxyFailClosed) {
            // Return only the proxy for http/https: if it is unreachable the
            // connection fails instead of falling back to a direct route
            // that would leak the real public IP.
            final Proxy proxy = new Proxy(
                    PROXY_HTTP.equals(proxyType) ? Proxy.Type.HTTP : Proxy.Type.SOCKS,
                    new InetSocketAddress(proxyHost, proxyPort));
            final ProxySelector fallback = ProxySelector.getDefault();
            ProxySelector.setDefault(new ProxySelector() {
                @Override
                public List<Proxy> select(URI uri) {
                    String scheme = uri == null ? "" : uri.getScheme();
                    if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                        String host = uri.getHost();
                        if (proxyBypassLocal && host != null
                                && (host.equals("localhost") || host.startsWith("127.")
                                || host.startsWith("10.") || host.startsWith("192.168."))) {
                            return Collections.singletonList(Proxy.NO_PROXY);
                        }
                        return Collections.singletonList(proxy);
                    }
                    return fallback != null ? fallback.select(uri)
                            : Collections.singletonList(Proxy.NO_PROXY);
                }

                @Override
                public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {
                    // Fail closed: never drop the proxy from the list.
                    Slog.w(TAG, "Proxy connect failed for " + uri + ": " + ioe);
                }
            });
        }
    }

    // ---- helpers shared by UI validation and guest proxies ----

    public static boolean isValidIpv4(String value) {
        if (TextUtils.isEmpty(value)) {
            return false;
        }
        String[] parts = value.trim().split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (!Character.isDigit(part.charAt(i))) {
                    return false;
                }
            }
            int n;
            try {
                n = Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return false;
            }
            if (n < 0 || n > 255) {
                return false;
            }
        }
        return true;
    }

    public static InetAddress parseIpv4(String value) {
        if (!isValidIpv4(value)) {
            return null;
        }
        try {
            String[] parts = value.trim().split("\\.");
            byte[] bytes = new byte[4];
            for (int i = 0; i < 4; i++) {
                bytes[i] = (byte) Integer.parseInt(parts[i]);
            }
            return InetAddress.getByAddress(bytes);
        } catch (Throwable e) {
            return null;
        }
    }

    /** Little-endian int form used by WifiInfo/DhcpInfo. */
    public static int ipv4ToInt(String value) {
        InetAddress addr = parseIpv4(value);
        if (addr == null) {
            return 0;
        }
        byte[] b = addr.getAddress();
        return (b[0] & 0xff) | ((b[1] & 0xff) << 8) | ((b[2] & 0xff) << 16) | ((b[3] & 0xff) << 24);
    }

    private static String valueOrDefault(String value, String fallback) {
        return value == null ? fallback : value;
    }
}
