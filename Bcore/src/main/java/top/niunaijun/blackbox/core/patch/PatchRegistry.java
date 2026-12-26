package top.niunaijun.blackbox.core.patch;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Patch Bundle Registry client
 * (https://github.com/Jman-Github/Patch-Bundle-Registry).
 *
 * The registry (Unlicense) is a read-only catalog of community
 * Morphe / ReVanced / Reseam patch bundles: it stores metadata,
 * bundle binaries stay hosted by their publishers. LainPatch uses
 * its public REST API to list bundles compatible with the guest
 * package, then downloads the selected .mpp/.rvp from the
 * publisher URL the registry records and imports it through the
 * existing {@link RevancedBundle} importer (via
 * {@link PatchStore#importPatch}). Source repo, release page and
 * registry credit are shown in the UI and written next to the
 * imported patch; bundle licenses remain the publishers'.
 *
 * API: GET https://patch-bundles.api.jmancentral.com/bundles
 *      ?package=<guest>&limit=50[&q=<search>]
 * Returns {data:[{version, ecosystem, bundle_type, download_url,
 * file_hash, patch_count, metadata_status, is_prerelease,
 * release_url, packages[], source:{url, namespace, repo,
 * source_metadatum:{owner_name, repo_name, repo_description}}}],
 * total, limit, offset}.
 */
public final class PatchRegistry {

    public static final String REGISTRY_URL =
            "https://github.com/Jman-Github/Patch-Bundle-Registry";
    public static final String CATALOG_URL =
            "https://patch-bundles.jmancentral.com";
    private static final String API_BASE =
            "https://patch-bundles.api.jmancentral.com";
    private static final long MAX_BUNDLE_BYTES = 64L * 1024 * 1024;
    private static final int MAX_INDEX_BYTES = 8 * 1024 * 1024;

    /** One registry bundle release. */
    public static final class Bundle {
        public String version = "";
        public String ecosystem = "";
        public String bundleType = "";
        public String downloadUrl = "";
        public String releaseUrl = "";
        public String fileHash = "";
        public String metadataStatus = "";
        public boolean prerelease;
        public int patchCount = -1;
        public final List<String> packages = new ArrayList<>();
        public String sourceUrl = "";
        public String sourceName = "";
        public String sourceDescription = "";

        /** "owner/repo v1.2.3 · Morphe · 42 patches · verified" */
        public String title() {
            StringBuilder out = new StringBuilder();
            out.append(sourceName.isEmpty() ? "bundle" : sourceName);
            if (!version.isEmpty()) out.append(' ').append(version);
            return out.toString();
        }

        public String subtitle() {
            StringBuilder out = new StringBuilder();
            out.append(ecosystemLabel());
            if (patchCount >= 0) {
                out.append(" · ").append(patchCount).append(" patch(es)");
            }
            if (!metadataStatus.isEmpty()) {
                out.append(" · metadata ").append(metadataStatus);
            }
            if (prerelease) out.append(" · prerelease");
            if (!packages.isEmpty()) {
                out.append("\nFor: ")
                        .append(String.join(", ", packages));
            }
            if (!sourceDescription.isEmpty()) {
                out.append('\n').append(sourceDescription);
            }
            out.append("\nSource: ")
                    .append(sourceUrl.isEmpty() ? downloadUrl : sourceUrl);
            return out.toString();
        }

        private String ecosystemLabel() {
            if ("morphe".equalsIgnoreCase(ecosystem)) return "Morphe";
            if ("revanced".equalsIgnoreCase(ecosystem)) {
                return bundleType.isEmpty() ? "ReVanced" : bundleType;
            }
            return ecosystem.isEmpty() ? "Bundle" : ecosystem;
        }

        /** File name for the importer, from the download URL. */
        public String fileName() {
            String path = downloadUrl;
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);
            int slash = path.lastIndexOf('/');
            String name = slash >= 0 ? path.substring(slash + 1) : path;
            if (name.isEmpty()) {
                name = "patches" + ("morphe".equalsIgnoreCase(ecosystem)
                        ? ".mpp" : ".rvp");
            }
            return name;
        }
    }

    /** Download progress: bytes so far, total (-1 unknown). */
    public interface ProgressListener {
        void onProgress(long downloaded, long total);
    }

    private PatchRegistry() {
    }

    /**
     * List Morphe/ReVanced bundles the registry records as
     * compatible with {@code guestPackage}. {@code query} (may be
     * empty) is passed as the registry search term. Network call:
     * run off the main thread.
     */
    public static List<Bundle> fetchBundles(String guestPackage,
                                            String query)
            throws IOException {
        StringBuilder url = new StringBuilder(API_BASE)
                .append("/bundles?limit=50&package=")
                .append(URLEncoder.encode(
                        guestPackage == null ? "" : guestPackage,
                        "UTF-8"));
        if (query != null && !query.trim().isEmpty()) {
            url.append("&q=").append(
                    URLEncoder.encode(query.trim(), "UTF-8"));
        }
        byte[] body = httpGet(url.toString(), MAX_INDEX_BYTES);
        return parseBundles(new String(body, StandardCharsets.UTF_8));
    }

    /**
     * Discovery fetch: broad registry listing for client-side
     * filtering (source / type / version / channel / package and
     * bundle search). No per-source dedupe: channel filters in
     * the UI decide Latest vs all releases. Network: off main.
     */
    public static List<Bundle> fetchDiscovery(String bundleQuery)
            throws IOException {
        return fetchDiscovery(bundleQuery, null, null);
    }

    public static List<Bundle> fetchDiscovery(
            String bundleQuery, ProgressListener progress,
            AtomicBoolean cancelled) throws IOException {
        StringBuilder url = new StringBuilder(API_BASE)
                .append("/bundles?limit=100");
        if (bundleQuery != null && !bundleQuery.trim().isEmpty()) {
            url.append("&q=").append(
                    URLEncoder.encode(bundleQuery.trim(), "UTF-8"));
        }
        byte[] body = httpGet(url.toString(), MAX_INDEX_BYTES,
                progress, cancelled);
        return parseBundles(
                new String(body, StandardCharsets.UTF_8), false);
    }

    /** Parse a /bundles response; Morphe/ReVanced .mpp/.rvp only. */
    public static List<Bundle> parseBundles(String json) {
        return parseBundles(json, true);
    }

    public static List<Bundle> parseBundles(String json,
                                            boolean dedupePerSource) {
        List<Bundle> out = new ArrayList<>();
        Object root = new Json(json).parse();
        List<Object> data = asList(asMap(root).get("data"));
        for (Object item : data) {
            Map<String, Object> record = asMap(item);
            Bundle bundle = new Bundle();
            bundle.version = asString(record.get("version"));
            bundle.ecosystem = asString(record.get("ecosystem"));
            bundle.bundleType = asString(record.get("bundle_type"));
            bundle.downloadUrl = asString(record.get("download_url"));
            bundle.releaseUrl = asString(record.get("release_url"));
            bundle.fileHash = asString(record.get("file_hash"));
            bundle.metadataStatus =
                    asString(record.get("metadata_status"));
            bundle.prerelease =
                    Boolean.TRUE.equals(record.get("is_prerelease"));
            Object count = record.get("patch_count");
            if (count instanceof Number) {
                bundle.patchCount = ((Number) count).intValue();
            }
            for (Object pkg : asList(record.get("packages"))) {
                String name = asString(pkg);
                if (!name.isEmpty()) bundle.packages.add(name);
            }
            Map<String, Object> source = asMap(record.get("source"));
            bundle.sourceUrl = asString(source.get("url"));
            String namespace = asString(source.get("namespace"));
            String repo = asString(source.get("repo"));
            Map<String, Object> meta =
                    asMap(source.get("source_metadatum"));
            if (namespace.isEmpty()) {
                namespace = asString(meta.get("owner_name"));
            }
            if (repo.isEmpty()) repo = asString(meta.get("repo_name"));
            bundle.sourceName = namespace.isEmpty() ? repo
                    : repo.isEmpty() ? namespace
                            : namespace + "/" + repo;
            bundle.sourceDescription =
                    asString(meta.get("repo_description"));
            String lower = bundle.downloadUrl.toLowerCase(Locale.ROOT);
            boolean supported = ("morphe".equalsIgnoreCase(
                    bundle.ecosystem)
                    || "revanced".equalsIgnoreCase(bundle.ecosystem))
                    && (lower.contains(".mpp") || lower.contains(".rvp"))
                    && lower.startsWith("https://");
            // One entry per source: the API returns history too,
            // newest first; keep the first (newest) per source.
            boolean duplicate = false;
            for (Bundle seen : out) {
                if (!bundle.sourceUrl.isEmpty()
                        && bundle.sourceUrl.equals(seen.sourceUrl)) {
                    duplicate = true;
                    break;
                }
            }
            if (supported && (!dedupePerSource || !duplicate)) out.add(bundle);
        }
        return out;
    }

    /**
     * Download the bundle from its publisher URL (https only,
     * 64 MB cap, sha256 checked against the registry file_hash
     * when present) and import it for the guest through the
     * Morphe/ReVanced importer. Network call: off the main thread.
     */
    public static PatchStore.PatchInfo downloadAndImport(
            Bundle bundle, int userId, String packageName)
            throws IOException {
        return downloadAndImport(bundle, userId, packageName,
                null, null);
    }

    /** Download straight into the central library (Patches Manager). */
    public static PatchStore.PatchInfo downloadToLibrary(
            Bundle bundle, ProgressListener progress,
            AtomicBoolean cancelled) throws IOException {
        if (!bundle.downloadUrl.startsWith("https://")) {
            throw new IOException("Refusing non-https bundle URL: "
                    + bundle.downloadUrl);
        }
        byte[] bytes = httpGet(bundle.downloadUrl, MAX_BUNDLE_BYTES,
                progress, cancelled);
        if (!bundle.fileHash.isEmpty()) {
            String actual = sha256Hex(bytes);
            if (!actual.equalsIgnoreCase(bundle.fileHash.trim())) {
                throw new IOException("Bundle sha256 mismatch: registry "
                        + "records " + bundle.fileHash + " but the "
                        + "download is " + actual);
            }
        }
        PatchStore.PatchInfo info = PatchStore.importToLibrary(
                new ByteArrayInputStream(bytes), bundle.fileName());
        try {
            File note = new File(info.dir, "registry-source.txt");
            String text = "Imported via Patch Bundle Registry\n"
                    + "Registry: " + REGISTRY_URL + "\n"
                    + "Catalog: " + CATALOG_URL + "\n"
                    + "Source: " + bundle.sourceUrl + "\n"
                    + "Release: " + bundle.releaseUrl + "\n"
                    + "Download: " + bundle.downloadUrl + "\n"
                    + "Version: " + bundle.version + " ("
                    + bundle.ecosystem + ")\n"
                    + "sha256: " + sha256Hex(bytes) + "\n"
                    + "Bundle license remains its publisher's; "
                    + "the registry catalog is Unlicense.\n";
            try (FileOutputStream out = new FileOutputStream(note)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
        }
        return info;
    }

    public static PatchStore.PatchInfo downloadAndImport(
            Bundle bundle, int userId, String packageName,
            ProgressListener progress, AtomicBoolean cancelled)
            throws IOException {
        if (!bundle.downloadUrl.startsWith("https://")) {
            throw new IOException("Refusing non-https bundle URL: "
                    + bundle.downloadUrl);
        }
        byte[] bytes = httpGet(bundle.downloadUrl, MAX_BUNDLE_BYTES,
                progress, cancelled);
        if (!bundle.fileHash.isEmpty()) {
            String actual = sha256Hex(bytes);
            if (!actual.equalsIgnoreCase(bundle.fileHash.trim())) {
                throw new IOException("Bundle sha256 mismatch: registry "
                        + "records " + bundle.fileHash + " but the "
                        + "download is " + actual);
            }
        }
        PatchStore.PatchInfo info = PatchStore.importPatch(
                new ByteArrayInputStream(bytes), bundle.fileName(),
                userId, packageName);
        // Keep provenance with the patch: where it came from and
        // under whose license it remains.
        try {
            File note = new File(info.dir, "registry-source.txt");
            String text = "Imported via Patch Bundle Registry\n"
                    + "Registry: " + REGISTRY_URL + "\n"
                    + "Catalog: " + CATALOG_URL + "\n"
                    + "Source: " + bundle.sourceUrl + "\n"
                    + "Release: " + bundle.releaseUrl + "\n"
                    + "Download: " + bundle.downloadUrl + "\n"
                    + "Version: " + bundle.version + " ("
                    + bundle.ecosystem + ")\n"
                    + "sha256: " + sha256Hex(bytes) + "\n"
                    + "Bundle license remains its publisher's; "
                    + "the registry catalog is Unlicense.\n";
            try (FileOutputStream out = new FileOutputStream(note)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            // Provenance travels with the central library copy too.
            if (info.libraryId != null && !info.libraryId.isEmpty()) {
                File libNote = new File(new File(
                        PatchStore.libraryDir(), info.libraryId),
                        "registry-source.txt");
                try (FileOutputStream out = new FileOutputStream(libNote)) {
                    out.write(text.getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (IOException ignored) {
            // Provenance note is best-effort; import already done.
        }
        return info;
    }

    private static byte[] httpGet(String url, long maxBytes)
            throws IOException {
        return httpGet(url, maxBytes, null, null);
    }

    private static byte[] httpGet(String url, long maxBytes,
                                  ProgressListener progress,
                                  AtomicBoolean cancelled)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection)
                new URL(url).openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(60000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent",
                "LainBoxVirtual-LainPatch (Patch Bundle Registry client)");
        connection.setRequestProperty("Accept", "application/json, */*");
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + " from " + url);
            }
            long total = connection.getContentLengthLong();
            if (progress != null) progress.onProgress(0, total);
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (cancelled != null && cancelled.get()) {
                        throw new IOException("Download cancelled");
                    }
                    out.write(buffer, 0, read);
                    if (progress != null) {
                        progress.onProgress(out.size(), total);
                    }
                    if (out.size() > maxBytes) {
                        throw new IOException("Download too large (> "
                                + (maxBytes / 1024 / 1024) + " MB): "
                                + url);
                    }
                }
                return out.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    static String sha256Hex(byte[] bytes) throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(bytes);
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                out.append(Character.forDigit((b >> 4) & 0xF, 16));
                out.append(Character.forDigit(b & 0xF, 16));
            }
            return out.toString();
        } catch (Exception e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    // ---- Tolerant JSON (no dependency; unit tests run on JVM) ---

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map
                ? (Map<String, Object>) value
                : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object value) {
        return value instanceof List
                ? (List<Object>) value : new ArrayList<>();
    }

    private static String asString(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    /** Minimal JSON parser: objects, arrays, strings, numbers. */
    private static final class Json {
        private final String text;
        private int pos;

        Json(String text) {
            this.text = text == null ? "" : text;
        }

        Object parse() {
            Object value = value();
            return value == null ? new LinkedHashMap<>() : value;
        }

        private Object value() {
            skipWhitespace();
            if (pos >= text.length()) return null;
            char c = text.charAt(pos);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (text.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (text.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (text.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            int start = pos;
            while (pos < text.length()
                    && "-+0123456789.eE".indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            try {
                return Double.parseDouble(text.substring(start, pos));
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private Map<String, Object> object() {
            Map<String, Object> out = new LinkedHashMap<>();
            pos++; // {
            skipWhitespace();
            if (peek('}')) {
                pos++;
                return out;
            }
            while (pos < text.length()) {
                skipWhitespace();
                String key = string();
                skipWhitespace();
                if (peek(':')) pos++;
                out.put(key, value());
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else {
                    if (peek('}')) pos++;
                    break;
                }
            }
            return out;
        }

        private List<Object> array() {
            List<Object> out = new ArrayList<>();
            pos++; // [
            skipWhitespace();
            if (peek(']')) {
                pos++;
                return out;
            }
            while (pos < text.length()) {
                out.add(value());
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else {
                    if (peek(']')) pos++;
                    break;
                }
            }
            return out;
        }

        private String string() {
            StringBuilder out = new StringBuilder();
            if (peek('"')) pos++;
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') break;
                if (c == '\\' && pos < text.length()) {
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case 'n': out.append('\n'); break;
                        case 't': out.append('\t'); break;
                        case 'r': out.append('\r'); break;
                        case 'b': out.append('\b'); break;
                        case 'f': out.append('\f'); break;
                        case 'u':
                            if (pos + 4 <= text.length()) {
                                try {
                                    out.append((char) Integer.parseInt(
                                            text.substring(pos, pos + 4),
                                            16));
                                } catch (NumberFormatException ignored) {
                                }
                                pos += 4;
                            }
                            break;
                        default: out.append(esc); break;
                    }
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }

        private boolean peek(char c) {
            return pos < text.length() && text.charAt(pos) == c;
        }

        private void skipWhitespace() {
            while (pos < text.length()
                    && Character.isWhitespace(text.charAt(pos))) {
                pos++;
            }
        }
    }
}
