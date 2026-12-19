package top.niunaijun.blackbox.core.patch;

import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import top.niunaijun.blackbox.core.system.pm.BPackage;

/**
 * Binary AndroidManifest.xml editing for LainPatch.
 *
 * The guest APK is never rebuilt. Instead the binary manifest is
 * decoded to text XML, the patch's MATCH/REPLACE rules run on that
 * text (exactly like APK Editor does after decompiling), and the
 * resulting activity declarations are diffed against the original.
 * Added/changed activities are stored in manifest-patch.properties
 * and merged into BlackBox's virtual package manager at query time,
 * so e.g. an added SplashActivity becomes the launcher activity.
 */
public final class ManifestPatch {
    public static final String FILE_NAME = "manifest-patch.properties";

    private ManifestPatch() {
    }

    public static final class ParsedActivity {
        public String name = "";
        public boolean exported;
        public boolean hasExported;
        public String label = "";
        public String theme = "";
        public final List<String> actions = new ArrayList<>();
        public final List<String> categories = new ArrayList<>();

        boolean isLauncher() {
            return actions.contains(Intent.ACTION_MAIN)
                    && categories.contains(Intent.CATEGORY_LAUNCHER);
        }
    }

    // ---- AXML decoding ---------------------------------------------------

    private static final Map<Integer, String> ATTR_NAMES = new LinkedHashMap<>();
    static {
        ATTR_NAMES.put(0x01010001, "theme");
        ATTR_NAMES.put(0x01010002, "label");
        ATTR_NAMES.put(0x01010003, "icon");
        ATTR_NAMES.put(0x0101000c, "name");
        ATTR_NAMES.put(0x0101000d, "permission");
        ATTR_NAMES.put(0x0101000e, "readPermission");
        ATTR_NAMES.put(0x0101000f, "writePermission");
        ATTR_NAMES.put(0x01010010, "exported");
        ATTR_NAMES.put(0x01010011, "process");
        ATTR_NAMES.put(0x01010012, "taskAffinity");
        ATTR_NAMES.put(0x01010013, "multiprocess");
        ATTR_NAMES.put(0x01010014, "excludeFromRecents");
        ATTR_NAMES.put(0x01010015, "authorities");
        ATTR_NAMES.put(0x01010016, "launchMode");
        ATTR_NAMES.put(0x01010017, "screenOrientation");
        ATTR_NAMES.put(0x01010018, "configChanges");
        ATTR_NAMES.put(0x0101001d, "value");
        ATTR_NAMES.put(0x0101001e, "resource");
        ATTR_NAMES.put(0x0101001f, "mimeType");
        ATTR_NAMES.put(0x01010020, "scheme");
        ATTR_NAMES.put(0x01010021, "host");
        ATTR_NAMES.put(0x01010022, "port");
        ATTR_NAMES.put(0x01010023, "path");
        ATTR_NAMES.put(0x01010024, "pathPattern");
        ATTR_NAMES.put(0x01010025, "pathPrefix");
        ATTR_NAMES.put(0x01010026, "grantUriPermissions");
        ATTR_NAMES.put(0x01010027, "priority");
        ATTR_NAMES.put(0x01010028, "enabled");
        ATTR_NAMES.put(0x01010029, "debuggable");
        ATTR_NAMES.put(0x0101002a, "persistent");
        ATTR_NAMES.put(0x0101002c, "allowClearUserData");
        ATTR_NAMES.put(0x0101002e, "stateNotNeeded");
        ATTR_NAMES.put(0x0101002f, "excludeFromRecents");
        ATTR_NAMES.put(0x01010030, "autoRemoveFromRecents");
        ATTR_NAMES.put(0x01010031, "documentLaunchMode");
        ATTR_NAMES.put(0x01010032, "maxRecents");
        ATTR_NAMES.put(0x0101021b, "versionCode");
        ATTR_NAMES.put(0x0101021c, "versionName");
        ATTR_NAMES.put(0x01010270, "targetActivity");
        ATTR_NAMES.put(0x0101027a, "minSdkVersion");
        ATTR_NAMES.put(0x0101027c, "targetSdkVersion");
        ATTR_NAMES.put(0x01010410, "allowBackup");
        ATTR_NAMES.put(0x0101041f, "resizeableActivity");
        ATTR_NAMES.put(0x010104ea, "networkSecurityConfig");
        ATTR_NAMES.put(0x01010579, "usesCleartextTraffic");
        ATTR_NAMES.put(0x0101057a, "roundIcon");
        ATTR_NAMES.put(0x0101057b, "appCategory");
        ATTR_NAMES.put(0x01010627, "compileSdkVersion");
    }

    /** Decode binary AndroidManifest.xml bytes to text XML. */
    public static String decodeAxml(byte[] data) {
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (data.length < 8 || (buf.getShort(0) & 0xffff) != 0x0003) {
            // Already text XML.
            return new String(data, StandardCharsets.UTF_8);
        }
        List<String> strings = new ArrayList<>();
        List<Integer> resourceIds = new ArrayList<>();
        StringBuilder out = new StringBuilder();
        int offset = 8;
        int depth = 0;
        while (offset + 8 <= data.length) {
            int type = buf.getShort(offset) & 0xffff;
            int headerSize = buf.getShort(offset + 2) & 0xffff;
            int size = buf.getInt(offset + 4);
            if (size < 8 || offset + size > data.length) break;
            switch (type) {
                case 0x0001: // string pool
                    strings = readStringPool(buf, offset);
                    break;
                case 0x0180: // resource map
                    resourceIds = new ArrayList<>();
                    for (int i = offset + headerSize; i + 4 <= offset + size; i += 4) {
                        resourceIds.add(buf.getInt(i));
                    }
                    break;
                case 0x0102: { // start element
                    int nameIdx = buf.getInt(offset + 20);
                    String name = stringAt(strings, nameIdx);
                    int attrStart = buf.getShort(offset + 24) & 0xffff;
                    int attrSize = buf.getShort(offset + 26) & 0xffff;
                    int attrCount = buf.getShort(offset + 28) & 0xffff;
                    indent(out, depth);
                    out.append('<').append(name);
                    for (int i = 0; i < attrCount; i++) {
                        int a = offset + 16 + attrStart + i * attrSize;
                        if (a + 20 > offset + size) break;
                        int nsIdx = buf.getInt(a);
                        int aNameIdx = buf.getInt(a + 4);
                        int rawIdx = buf.getInt(a + 8);
                        int dataType = buf.get(a + 15) & 0xff;
                        int aData = buf.getInt(a + 16);
                        String aName = stringAt(strings, aNameIdx);
                        if ((aName == null || aName.isEmpty())
                                && aNameIdx >= 0
                                && aNameIdx < resourceIds.size()) {
                            aName = ATTR_NAMES.get(resourceIds.get(aNameIdx));
                        }
                        if (aName == null || aName.isEmpty()) {
                            aName = "attr" + aNameIdx;
                        }
                        String prefix = nsIdx >= 0 ? "android:" : "";
                        out.append(' ').append(prefix).append(aName)
                                .append("=\"")
                                .append(escape(typedValue(strings, rawIdx,
                                        dataType, aData)))
                                .append('"');
                    }
                    out.append(">\n");
                    depth++;
                    break;
                }
                case 0x0103: { // end element
                    int nameIdx = buf.getInt(offset + 20);
                    depth = Math.max(0, depth - 1);
                    indent(out, depth);
                    out.append("</").append(stringAt(strings, nameIdx))
                            .append(">\n");
                    break;
                }
                default:
                    break;
            }
            offset += size;
        }
        return out.toString();
    }

    private static void indent(StringBuilder out, int depth) {
        for (int i = 0; i < depth; i++) out.append("    ");
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("&", "&amp;")
                .replace("\"", "&quot;").replace("<", "&lt;");
    }

    private static String stringAt(List<String> strings, int index) {
        return index >= 0 && index < strings.size() ? strings.get(index) : "";
    }

    private static String typedValue(List<String> strings, int rawIdx,
                                     int dataType, int data) {
        if (rawIdx >= 0) return stringAt(strings, rawIdx);
        switch (dataType) {
            case 0x03: return stringAt(strings, data);
            case 0x12: return data != 0 ? "true" : "false";
            case 0x01: return String.format("@%08x", data);
            case 0x02: return String.format("?%08x", data);
            case 0x10: return Integer.toString(data);
            case 0x11: return "0x" + Integer.toHexString(data);
            default: return Integer.toString(data);
        }
    }

    private static List<String> readStringPool(ByteBuffer buf, int offset) {
        int stringCount = buf.getInt(offset + 8);
        int flags = buf.getInt(offset + 16);
        int stringsStart = buf.getInt(offset + 20);
        boolean utf8 = (flags & 0x100) != 0;
        List<String> result = new ArrayList<>(stringCount);
        for (int i = 0; i < stringCount; i++) {
            int rel = buf.getInt(offset + 28 + i * 4);
            int pos = offset + stringsStart + rel;
            try {
                result.add(utf8 ? readUtf8(buf, pos) : readUtf16(buf, pos));
            } catch (Exception e) {
                result.add("");
            }
        }
        return result;
    }

    private static String readUtf8(ByteBuffer buf, int pos) {
        int p = pos;
        int len = buf.get(p++) & 0xff;
        if ((len & 0x80) != 0) p++;
        int byteLen = buf.get(p++) & 0xff;
        if ((byteLen & 0x80) != 0) {
            byteLen = ((byteLen & 0x7f) << 8) | (buf.get(p++) & 0xff);
        }
        byte[] bytes = new byte[byteLen];
        for (int i = 0; i < byteLen; i++) bytes[i] = buf.get(p + i);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String readUtf16(ByteBuffer buf, int pos) {
        int p = pos;
        int len = buf.getShort(p) & 0xffff;
        p += 2;
        if ((len & 0x8000) != 0) {
            len = ((len & 0x7fff) << 16) | (buf.getShort(p) & 0xffff);
            p += 2;
        }
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) sb.append(buf.getChar(p + i * 2));
        return sb.toString();
    }

    // ---- Activity extraction from text XML -------------------------------

    private static final Pattern ACTIVITY = Pattern.compile(
            "<activity(?:-alias)?\\b([^>]*?)(/>|>(.*?)</activity(?:-alias)?>)",
            Pattern.DOTALL);
    private static final Pattern ATTR = Pattern.compile(
            "(?:android:)?(name|exported|label|theme|targetActivity)"
                    + "\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern ACTION = Pattern.compile(
            "<action\\b[^>]*?(?:android:)?name\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern CATEGORY = Pattern.compile(
            "<category\\b[^>]*?(?:android:)?name\\s*=\\s*\"([^\"]*)\"");

    public static List<ParsedActivity> parseActivities(String xml,
                                                       String packageName) {
        List<ParsedActivity> result = new ArrayList<>();
        Matcher m = ACTIVITY.matcher(xml);
        while (m.find()) {
            ParsedActivity activity = new ParsedActivity();
            String attrs = m.group(1);
            String body = m.group(3) == null ? "" : m.group(3);
            Matcher a = ATTR.matcher(attrs);
            while (a.find()) {
                String key = a.group(1);
                String value = a.group(2);
                switch (key) {
                    case "name":
                    case "targetActivity":
                        if (activity.name.isEmpty()) activity.name = value;
                        break;
                    case "exported":
                        activity.exported = "true".equals(value);
                        activity.hasExported = true;
                        break;
                    case "label": activity.label = value; break;
                    case "theme": activity.theme = value; break;
                    default: break;
                }
            }
            if (activity.name.isEmpty()) continue;
            activity.name = qualify(activity.name, packageName);
            Matcher actions = ACTION.matcher(body);
            while (actions.find()) activity.actions.add(actions.group(1));
            Matcher categories = CATEGORY.matcher(body);
            while (categories.find()) {
                activity.categories.add(categories.group(1));
            }
            result.add(activity);
        }
        return result;
    }

    static String qualify(String name, String packageName) {
        if (name.startsWith(".")) return packageName + name;
        if (!name.contains(".")) return packageName + "." + name;
        return name;
    }

    // ---- Persist + apply --------------------------------------------------

    /**
     * Diff original vs patched manifest text; store added/changed
     * activities. Returns a human-readable summary for the log.
     */
    public static String storeDiff(File appDir, String packageName,
                                   String originalXml, String patchedXml) {
        Map<String, ParsedActivity> original = new LinkedHashMap<>();
        for (ParsedActivity a : parseActivities(originalXml, packageName)) {
            original.put(a.name, a);
        }
        List<ParsedActivity> changed = new ArrayList<>();
        String launcher = "";
        for (ParsedActivity a : parseActivities(patchedXml, packageName)) {
            ParsedActivity before = original.get(a.name);
            boolean isNew = before == null;
            boolean launcherChanged = a.isLauncher()
                    && (before == null || !before.isLauncher());
            if (isNew || launcherChanged) changed.add(a);
            if (a.isLauncher()) launcher = a.name;
        }
        File file = new File(appDir, FILE_NAME);
        if (changed.isEmpty()) {
            file.delete();
            return "manifest: no activity changes";
        }
        Properties props = new Properties();
        props.setProperty("launcher", launcher);
        props.setProperty("count", Integer.toString(changed.size()));
        for (int i = 0; i < changed.size(); i++) {
            ParsedActivity a = changed.get(i);
            String prefix = "activity." + i + ".";
            props.setProperty(prefix + "name", a.name);
            props.setProperty(prefix + "exported",
                    Boolean.toString(a.hasExported ? a.exported
                            : a.isLauncher()));
            props.setProperty(prefix + "label", a.label);
            props.setProperty(prefix + "actions",
                    String.join(",", a.actions));
            props.setProperty(prefix + "categories",
                    String.join(",", a.categories));
        }
        try {
            appDir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(file)) {
                props.store(out, "LainPatch manifest activities");
            }
        } catch (Exception e) {
            return "manifest: failed to store " + e.getMessage();
        }
        StringBuilder summary = new StringBuilder("manifest: ");
        for (ParsedActivity a : changed) {
            summary.append(a.name)
                    .append(a.isLauncher() ? " (LAUNCHER) " : " ");
        }
        return summary.toString().trim();
    }

    public static Properties load(File appDir) {
        File file = new File(appDir, FILE_NAME);
        if (!file.isFile()) return null;
        Properties props = new Properties();
        try (FileInputStream in = new FileInputStream(file)) {
            props.load(in);
            return props;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Merge stored activities into a virtual package. Returns true if
     * the package changed and components should be re-registered.
     */
    public static boolean applyToPackage(BPackage pkg, Properties props) {
        if (props == null) return false;
        int count = 0;
        try {
            count = Integer.parseInt(props.getProperty("count", "0"));
        } catch (NumberFormatException ignored) {
        }
        String launcher = props.getProperty("launcher", "");
        boolean changed = false;
        for (int i = 0; i < count; i++) {
            String prefix = "activity." + i + ".";
            String name = props.getProperty(prefix + "name", "");
            if (name.isEmpty()) continue;
            BPackage.Activity existing = null;
            for (BPackage.Activity a : pkg.activities) {
                if (name.equals(a.className)) { existing = a; break; }
            }
            List<String> actions = split(props.getProperty(
                    prefix + "actions", ""));
            List<String> categories = split(props.getProperty(
                    prefix + "categories", ""));
            if (existing == null) {
                ActivityInfo info = new ActivityInfo();
                info.name = name;
                info.packageName = pkg.packageName;
                info.exported = Boolean.parseBoolean(props.getProperty(
                        prefix + "exported", "true"));
                info.enabled = true;
                info.applicationInfo = pkg.applicationInfo;
                info.processName = pkg.applicationInfo != null
                        ? pkg.applicationInfo.processName : pkg.packageName;
                String label = props.getProperty(prefix + "label", "");
                if (!label.isEmpty() && !label.startsWith("@")) {
                    info.nonLocalizedLabel = label;
                }
                BPackage.Activity activity =
                        new BPackage.Activity(name, info);
                activity.owner = pkg;
                activity.intents = new ArrayList<>();
                if (!actions.isEmpty() || !categories.isEmpty()) {
                    IntentFilter filter = new IntentFilter();
                    for (String action : actions) filter.addAction(action);
                    for (String category : categories) {
                        filter.addCategory(category);
                    }
                    if (name.equals(launcher)) filter.setPriority(1000);
                    BPackage.ActivityIntentInfo intentInfo =
                            new BPackage.ActivityIntentInfo(filter);
                    intentInfo.activity = activity;
                    activity.intents.add(intentInfo);
                }
                pkg.activities.add(0, activity);
                changed = true;
            } else if (name.equals(launcher)
                    && !hasLauncherIntent(existing)) {
                IntentFilter filter = new IntentFilter(
                        Intent.ACTION_MAIN);
                filter.addCategory(Intent.CATEGORY_LAUNCHER);
                filter.setPriority(1000);
                BPackage.ActivityIntentInfo intentInfo =
                        new BPackage.ActivityIntentInfo(filter);
                intentInfo.activity = existing;
                if (existing.intents == null) {
                    existing.intents = new ArrayList<>();
                }
                existing.intents.add(intentInfo);
                changed = true;
            }
        }
        // Strip MAIN/LAUNCHER from other activities so the patched
        // launcher wins, like a repacked APK would.
        if (!launcher.isEmpty()) {
            for (BPackage.Activity a : pkg.activities) {
                if (launcher.equals(a.className) || a.intents == null) {
                    continue;
                }
                for (BPackage.ActivityIntentInfo intent : a.intents) {
                    IntentFilter filter = intent.intentFilter;
                    if (filter != null
                            && filter.hasAction(Intent.ACTION_MAIN)
                            && filter.hasCategory(
                                    Intent.CATEGORY_LAUNCHER)) {
                        removeCategory(filter,
                                Intent.CATEGORY_LAUNCHER);
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    private static void removeCategory(IntentFilter filter,
                                       String category) {
        try {
            java.lang.reflect.Field field = IntentFilter.class
                    .getDeclaredField("mCategories");
            field.setAccessible(true);
            Object categories = field.get(filter);
            if (categories instanceof java.util.Collection) {
                ((java.util.Collection<?>) categories).remove(category);
            }
        } catch (Exception ignored) {
            // Launcher priority on the patched activity still wins.
        }
    }

    private static boolean hasLauncherIntent(BPackage.Activity activity) {
        if (activity.intents == null) return false;
        for (BPackage.ActivityIntentInfo intent : activity.intents) {
            IntentFilter filter = intent.intentFilter;
            if (filter != null && filter.hasAction(Intent.ACTION_MAIN)
                    && filter.hasCategory(Intent.CATEGORY_LAUNCHER)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> split(String value) {
        List<String> result = new ArrayList<>();
        if (value == null || value.isEmpty()) return result;
        for (String part : value.split(",")) {
            if (!part.trim().isEmpty()) result.add(part.trim());
        }
        return result;
    }

    /** ApplicationInfo helper kept for callers building overlays. */
    public static String guestManifestEntry(ApplicationInfo info) {
        return info.sourceDir;
    }
}
