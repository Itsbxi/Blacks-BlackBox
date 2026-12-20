package top.niunaijun.blackbox.core.patch;

import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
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
 * Added/changed/removed activities (including launcher removal and
 * {@code <meta-data>} changes) are stored in
 * manifest-patch.properties and merged into BlackBox's virtual
 * package manager at query time, so e.g. an added login activity
 * becomes the launcher and can find the original activity through
 * the meta-data the patch put on it.
 */
public final class ManifestPatch {
    public static final String FILE_NAME = "manifest-patch.properties";

    private ManifestPatch() {
    }

    public static final class ParsedActivity {
        public String name = "";
        /** {@code android:targetActivity} of an activity-alias. */
        public String targetActivity = "";
        /** True when declared as {@code <activity-alias>}. */
        public boolean alias;
        public boolean exported;
        public boolean hasExported;
        public boolean enabled = true;
        public boolean hasEnabled;
        public String label = "";
        public String theme = "";
        public final List<String> actions = new ArrayList<>();
        public final List<String> categories = new ArrayList<>();
        /** {@code <meta-data>} name -> value (or @resource reference). */
        public final Map<String, String> metaData = new LinkedHashMap<>();
        /** Meta-data keys declared with android:resource. */
        public final Set<String> metaResourceKeys = new LinkedHashSet<>();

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
                    StringBuilder element = new StringBuilder();
                    element.append('<').append(name);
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
                        element.append(' ').append(prefix).append(aName)
                                .append("=\"")
                                .append(escape(typedValue(strings, rawIdx,
                                        dataType, aData)))
                                .append('"');
                    }
                    // Emit empty elements self-closing, like apktool /
                    // APK Editor decompiled manifests do. Patch rules
                    // are written against that form (e.g. a literal
                    // <action ... /> or a regex deleting a one-line
                    // self-closing <activity ... />), so paired
                    // <action></action> output would never match.
                    int next = offset + size;
                    boolean selfClosing = false;
                    if (next + 24 <= data.length
                            && (buf.getShort(next) & 0xffff) == 0x0103
                            && buf.getInt(next + 20) == nameIdx) {
                        int nextSize = buf.getInt(next + 4);
                        if (nextSize >= 8
                                && next + nextSize <= data.length) {
                            selfClosing = true;
                            size += nextSize;
                        }
                    }
                    indent(out, depth);
                    out.append(element)
                            .append(selfClosing ? " />\n" : ">\n");
                    if (!selfClosing) depth++;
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
            "<(activity(?:-alias)?)\\b([^>]*?)(/>|>(.*?)</\\1>)",
            Pattern.DOTALL);
    private static final Pattern ATTR = Pattern.compile(
            "(?:android:)?(name|exported|enabled|label|theme"
                    + "|targetActivity)\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern ACTION = Pattern.compile(
            "<action\\b[^>]*?(?:android:)?name\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern CATEGORY = Pattern.compile(
            "<category\\b[^>]*?(?:android:)?name\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern META_DATA = Pattern.compile(
            "<meta-data\\b([^>]*?)(?:/>|>.*?</meta-data>)",
            Pattern.DOTALL);
    private static final Pattern META_ATTR = Pattern.compile(
            "(?:android:)?(name|value|resource)\\s*=\\s*\"([^\"]*)\"");

    public static List<ParsedActivity> parseActivities(String xml,
                                                       String packageName) {
        List<ParsedActivity> result = new ArrayList<>();
        Matcher m = ACTIVITY.matcher(xml);
        while (m.find()) {
            ParsedActivity activity = new ParsedActivity();
            activity.alias = "activity-alias".equals(m.group(1));
            String attrs = m.group(2);
            String body = m.group(4) == null ? "" : m.group(4);
            Matcher a = ATTR.matcher(attrs);
            while (a.find()) {
                String key = a.group(1);
                String value = a.group(2);
                switch (key) {
                    case "name":
                        activity.name = value;
                        break;
                    case "targetActivity":
                        // An alias's own name and the activity it
                        // points at are different components; keep
                        // them separate instead of conflating them.
                        activity.targetActivity = value;
                        break;
                    case "exported":
                        activity.exported = "true".equals(value);
                        activity.hasExported = true;
                        break;
                    case "enabled":
                        activity.enabled = "true".equals(value);
                        activity.hasEnabled = true;
                        break;
                    case "label": activity.label = value; break;
                    case "theme": activity.theme = value; break;
                    default: break;
                }
            }
            if (activity.name.isEmpty()) {
                // Invalid alias with no android:name; fall back to
                // the target so old patches keep working.
                if (activity.targetActivity.isEmpty()) continue;
                activity.name = activity.targetActivity;
            }
            activity.name = qualify(activity.name, packageName);
            if (!activity.targetActivity.isEmpty()) {
                activity.targetActivity = qualify(
                        activity.targetActivity, packageName);
            }
            Matcher actions = ACTION.matcher(body);
            while (actions.find()) activity.actions.add(actions.group(1));
            Matcher categories = CATEGORY.matcher(body);
            while (categories.find()) {
                activity.categories.add(categories.group(1));
            }
            Matcher meta = META_DATA.matcher(body);
            while (meta.find()) {
                String key = null;
                String value = null;
                boolean resource = false;
                Matcher metaAttr = META_ATTR.matcher(meta.group(1));
                while (metaAttr.find()) {
                    switch (metaAttr.group(1)) {
                        case "name": key = metaAttr.group(2); break;
                        case "value": value = metaAttr.group(2); break;
                        case "resource":
                            value = metaAttr.group(2);
                            resource = true;
                            break;
                        default: break;
                    }
                }
                if (key != null && !key.isEmpty()) {
                    activity.metaData.put(key, value == null ? "" : value);
                    if (resource) activity.metaResourceKeys.add(key);
                    else activity.metaResourceKeys.remove(key);
                }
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

    private static boolean exportedChanged(ParsedActivity before,
                                           ParsedActivity a) {
        return before != null && (before.hasExported != a.hasExported
                || (a.hasExported && before.exported != a.exported));
    }

    private static boolean enabledChanged(ParsedActivity before,
                                          ParsedActivity a) {
        return before != null && (before.hasEnabled != a.hasEnabled
                || (a.hasEnabled && before.enabled != a.enabled));
    }

    private static boolean labelChanged(ParsedActivity before,
                                        ParsedActivity a) {
        return before != null && !before.label.equals(a.label);
    }

    private static boolean filterChanged(ParsedActivity before,
                                         ParsedActivity a) {
        return before != null && (!before.actions.equals(a.actions)
                || !before.categories.equals(a.categories));
    }

    /**
     * Diff original vs patched manifest text; store added, changed
     * (meta-data incl. deletions / launcher / intent-filter /
     * exported / enabled / label / activity-alias) and removed
     * activities. Returns a human-readable summary for the log.
     */
    public static String storeDiff(File appDir, String packageName,
                                   String originalXml, String patchedXml) {
        Map<String, ParsedActivity> original = new LinkedHashMap<>();
        for (ParsedActivity a : parseActivities(originalXml, packageName)) {
            original.put(a.name, a);
        }
        List<ParsedActivity> patched =
                parseActivities(patchedXml, packageName);
        Set<String> patchedNames = new LinkedHashSet<>();
        for (ParsedActivity a : patched) patchedNames.add(a.name);

        List<ParsedActivity> changed = new ArrayList<>();
        List<ParsedActivity> removed = new ArrayList<>();
        // Only a newly added / newly promoted launcher is recorded as
        // THE launcher (and strips LAUNCHER from the others). An
        // unchanged original launcher must not do that, e.g. when a
        // patch only deletes ad activities.
        String launcher = "";
        for (ParsedActivity a : patched) {
            ParsedActivity before = original.get(a.name);
            boolean isNew = before == null;
            boolean launcherGained = a.isLauncher()
                    && (before == null || !before.isLauncher());
            boolean launcherLost = before != null && before.isLauncher()
                    && !a.isLauncher();
            boolean metaChanged = before != null
                    && (!before.metaData.equals(a.metaData)
                    || !before.metaResourceKeys.equals(
                            a.metaResourceKeys));
            boolean filterChanged = filterChanged(before, a);
            boolean exportedChanged = exportedChanged(before, a);
            boolean enabledChanged = enabledChanged(before, a);
            boolean labelChanged = labelChanged(before, a);
            boolean aliasChanged = before != null
                    && (before.alias != a.alias
                    || !before.targetActivity.equals(a.targetActivity));
            if (isNew || launcherGained || launcherLost || metaChanged
                    || filterChanged || exportedChanged || enabledChanged
                    || labelChanged || aliasChanged) {
                changed.add(a);
            }
            if (launcherGained) launcher = a.name;
        }
        for (ParsedActivity a : original.values()) {
            if (!patchedNames.contains(a.name)) removed.add(a);
        }

        File file = new File(appDir, FILE_NAME);
        if (changed.isEmpty() && removed.isEmpty()) {
            file.delete();
            return "manifest: no activity changes";
        }
        Properties props = new Properties();
        props.setProperty("launcher", launcher);
        props.setProperty("count", Integer.toString(changed.size()));
        for (int i = 0; i < changed.size(); i++) {
            ParsedActivity a = changed.get(i);
            ParsedActivity before = original.get(a.name);
            String prefix = "activity." + i + ".";
            props.setProperty(prefix + "name", a.name);
            // Alias identity: presence of "alias" also tells apply
            // this file knows about aliases (old files do not, and
            // must not have targetActivity touched).
            props.setProperty(prefix + "alias",
                    Boolean.toString(a.alias));
            props.setProperty(prefix + "targetActivity",
                    a.targetActivity);
            props.setProperty(prefix + "exported",
                    Boolean.toString(a.hasExported ? a.exported
                            : a.isLauncher()));
            // The *Changed flags gate applying to an existing
            // activity; absent in old files, where they default to
            // false and existing activities stay untouched.
            props.setProperty(prefix + "exportedChanged",
                    Boolean.toString(exportedChanged(before, a)));
            props.setProperty(prefix + "enabled",
                    Boolean.toString(!a.hasEnabled || a.enabled));
            props.setProperty(prefix + "enabledChanged",
                    Boolean.toString(enabledChanged(before, a)));
            props.setProperty(prefix + "label", a.label);
            props.setProperty(prefix + "labelChanged",
                    Boolean.toString(labelChanged(before, a)));
            props.setProperty(prefix + "filterChanged",
                    Boolean.toString(filterChanged(before, a)));
            props.setProperty(prefix + "actions",
                    String.join(",", a.actions));
            props.setProperty(prefix + "categories",
                    String.join(",", a.categories));
            props.setProperty(prefix + "launcherRemoved",
                    Boolean.toString(before != null && before.isLauncher()
                            && !a.isLauncher()));
            int metaIndex = 0;
            for (Map.Entry<String, String> entry
                    : a.metaData.entrySet()) {
                // Only persist meta-data the patch added/changed, so
                // applying merges over the guest's own values.
                if (before != null
                        && entry.getValue().equals(
                                before.metaData.get(entry.getKey()))
                        && a.metaResourceKeys.contains(entry.getKey())
                                == before.metaResourceKeys.contains(
                                        entry.getKey())) {
                    continue;
                }
                String metaPrefix = prefix + "meta." + metaIndex + ".";
                props.setProperty(metaPrefix + "name", entry.getKey());
                props.setProperty(metaPrefix + "value", entry.getValue());
                props.setProperty(metaPrefix + "resource",
                        Boolean.toString(a.metaResourceKeys.contains(
                                entry.getKey())));
                metaIndex++;
            }
            props.setProperty(prefix + "meta.count",
                    Integer.toString(metaIndex));
            // Tombstones: meta-data keys the patch deleted. Without
            // these, merging only added/changed values would leave
            // the guest's original value in place forever.
            int metaRemovedIndex = 0;
            if (before != null) {
                for (String key : before.metaData.keySet()) {
                    if (!a.metaData.containsKey(key)) {
                        props.setProperty(prefix + "metaRemoved."
                                + metaRemovedIndex + ".name", key);
                        metaRemovedIndex++;
                    }
                }
            }
            props.setProperty(prefix + "metaRemoved.count",
                    Integer.toString(metaRemovedIndex));
        }
        props.setProperty("removed.count",
                Integer.toString(removed.size()));
        for (int i = 0; i < removed.size(); i++) {
            props.setProperty("removed." + i + ".name",
                    removed.get(i).name);
        }
        try {
            appDir.mkdirs();
            try (FileOutputStream out = new FileOutputStream(file)) {
                props.store(out, "LainPatch manifest activities");
            }
        } catch (Exception e) {
            return "manifest: failed to store " + e.getMessage();
        }
        List<String> lines = new ArrayList<>();
        for (ParsedActivity a : changed) {
            ParsedActivity before = original.get(a.name);
            if (a.name.equals(launcher)) {
                lines.add("manifest: launcher activity registered: "
                        + a.name);
            } else if (before == null) {
                lines.add("manifest: activity added: " + a.name);
            } else if (before.isLauncher() && !a.isLauncher()) {
                lines.add("manifest: launcher removed from: " + a.name);
            }
            for (Map.Entry<String, String> entry
                    : a.metaData.entrySet()) {
                if (before == null || !entry.getValue().equals(
                        before.metaData.get(entry.getKey()))) {
                    lines.add("manifest: meta-data " + entry.getKey()
                            + "=" + entry.getValue() + " on " + a.name);
                }
            }
            if (before != null) {
                for (String key : before.metaData.keySet()) {
                    if (!a.metaData.containsKey(key)) {
                        lines.add("manifest: meta-data " + key
                                + " removed from " + a.name);
                    }
                }
                if (a.alias && !before.alias) {
                    lines.add("manifest: activity-alias " + a.name
                            + " -> " + a.targetActivity);
                }
                if (exportedChanged(before, a)) {
                    lines.add("manifest: exported="
                            + (a.hasExported ? a.exported
                                    : a.isLauncher())
                            + " on " + a.name);
                }
                if (enabledChanged(before, a)) {
                    lines.add("manifest: enabled="
                            + (!a.hasEnabled || a.enabled)
                            + " on " + a.name);
                }
                if (labelChanged(before, a)) {
                    lines.add("manifest: label=" + a.label
                            + " on " + a.name);
                }
                if (filterChanged(before, a)) {
                    lines.add("manifest: intent-filter changed on "
                            + a.name + " actions=" + a.actions
                            + " categories=" + a.categories);
                }
            } else if (a.alias) {
                lines.add("manifest: activity-alias added: " + a.name
                        + " -> " + a.targetActivity);
            }
        }
        for (ParsedActivity a : removed) {
            lines.add("manifest: activity removed: " + a.name);
        }
        if (lines.isEmpty()) {
            lines.add("manifest: " + changed.size()
                    + " activit(ies) changed");
        }
        return String.join("\n  ", lines);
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
        int count = parseIntProp(props, "count");
        int removedCount = parseIntProp(props, "removed.count");
        String launcher = props.getProperty("launcher", "");
        boolean changed = false;

        // Activities the patch deleted from the manifest.
        Set<String> removedNames = new LinkedHashSet<>();
        for (int i = 0; i < removedCount; i++) {
            String name = props.getProperty("removed." + i + ".name", "");
            if (!name.isEmpty()) removedNames.add(name);
        }
        if (!removedNames.isEmpty()) {
            Iterator<BPackage.Activity> it = pkg.activities.iterator();
            while (it.hasNext()) {
                BPackage.Activity a = it.next();
                if (matchesExactActivityName(a, removedNames,
                        pkg.packageName)) {
                    it.remove();
                    changed = true;
                }
            }
        }

        for (int i = 0; i < count; i++) {
            String prefix = "activity." + i + ".";
            String name = props.getProperty(prefix + "name", "");
            if (name.isEmpty()) continue;
            BPackage.Activity existing = null;
            for (BPackage.Activity a : pkg.activities) {
                // Exact component name only: an alias entry must
                // match the alias, never its targetActivity (and a
                // target entry must not match an alias pointing at
                // it), or the wrong component gets mutated/removed.
                if (matchesExactActivityName(a,
                        java.util.Collections.singleton(name),
                        pkg.packageName)) {
                    existing = a;
                    break;
                }
            }
            boolean aliasKnown = props.containsKey(prefix + "alias");
            boolean alias = Boolean.parseBoolean(props.getProperty(
                    prefix + "alias", "false"));
            String targetActivity = props.getProperty(
                    prefix + "targetActivity", "");
            List<String> actions = split(props.getProperty(
                    prefix + "actions", ""));
            List<String> categories = split(props.getProperty(
                    prefix + "categories", ""));
            BPackage.Activity activity = existing;
            if (activity == null) {
                ActivityInfo info = new ActivityInfo();
                info.name = name;
                if (alias && !targetActivity.isEmpty()) {
                    info.targetActivity = targetActivity;
                }
                info.packageName = pkg.packageName;
                info.exported = Boolean.parseBoolean(props.getProperty(
                        prefix + "exported", "true"));
                info.enabled = Boolean.parseBoolean(props.getProperty(
                        prefix + "enabled", "true"));
                info.applicationInfo = pkg.applicationInfo;
                info.processName = pkg.applicationInfo != null
                        ? pkg.applicationInfo.processName : pkg.packageName;
                applyLabel(info, props.getProperty(
                        prefix + "label", ""));
                activity = new BPackage.Activity(name, info);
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
            } else {
                // Existing activity: apply only what the patch
                // actually changed. The *Changed flags are absent
                // in old properties files and default to false, so
                // old diffs keep their previous behaviour exactly.
                if (existing.info != null) {
                    if (aliasKnown) {
                        String wantedTarget = alias
                                && !targetActivity.isEmpty()
                                ? targetActivity : null;
                        if (wantedTarget == null
                                ? existing.info.targetActivity != null
                                : !wantedTarget.equals(
                                        existing.info.targetActivity)) {
                            existing.info.targetActivity = wantedTarget;
                            changed = true;
                        }
                    }
                    if (Boolean.parseBoolean(props.getProperty(
                            prefix + "exportedChanged", "false"))) {
                        boolean exported = Boolean.parseBoolean(
                                props.getProperty(prefix + "exported",
                                        "true"));
                        if (existing.info.exported != exported) {
                            existing.info.exported = exported;
                            changed = true;
                        }
                    }
                    if (Boolean.parseBoolean(props.getProperty(
                            prefix + "enabledChanged", "false"))) {
                        boolean enabled = Boolean.parseBoolean(
                                props.getProperty(prefix + "enabled",
                                        "true"));
                        if (existing.info.enabled != enabled) {
                            existing.info.enabled = enabled;
                            changed = true;
                        }
                    }
                    if (Boolean.parseBoolean(props.getProperty(
                            prefix + "labelChanged", "false"))
                            && applyLabel(existing.info,
                                    props.getProperty(
                                            prefix + "label", ""))) {
                        changed = true;
                    }
                }
                if (Boolean.parseBoolean(props.getProperty(
                        prefix + "filterChanged", "false"))) {
                    // Rebuild from the stored actions/categories.
                    // (Parsing aggregates all of an activity's
                    // intent-filters into one list, so this is a
                    // single rebuilt filter; an empty list means
                    // the patch removed every filter.)
                    ArrayList<BPackage.ActivityIntentInfo> intents =
                            new ArrayList<>();
                    if (!actions.isEmpty() || !categories.isEmpty()) {
                        IntentFilter filter = new IntentFilter();
                        for (String action : actions) {
                            filter.addAction(action);
                        }
                        for (String category : categories) {
                            filter.addCategory(category);
                        }
                        if (name.equals(launcher)) {
                            filter.setPriority(1000);
                        }
                        BPackage.ActivityIntentInfo intentInfo =
                                new BPackage.ActivityIntentInfo(filter);
                        intentInfo.activity = existing;
                        intents.add(intentInfo);
                    }
                    existing.intents = intents;
                    changed = true;
                }
                if (name.equals(launcher)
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

            // Meta-data tombstones: keys the patch deleted must be
            // removed from the guest's Bundle, not just left at
            // their original values. Absent in old files (count 0).
            int metaRemovedCount = parseIntProp(props,
                    prefix + "metaRemoved.count");
            if (metaRemovedCount > 0) {
                if (activity.metaData == null && activity.info != null) {
                    activity.metaData = activity.info.metaData;
                }
                if (activity.metaData != null) {
                    for (int m = 0; m < metaRemovedCount; m++) {
                        String key = props.getProperty(prefix
                                + "metaRemoved." + m + ".name", "");
                        if (!key.isEmpty()
                                && activity.metaData.containsKey(key)) {
                            activity.metaData.remove(key);
                            changed = true;
                        }
                    }
                    if (activity.info != null) {
                        activity.info.metaData = activity.metaData;
                    }
                }
            }

            // Meta-data the patch added/changed on this activity.
            // PackageManagerCompat copies Component.metaData into
            // ActivityInfo.metaData, which is what a guest scanning
            // getPackageInfo(GET_ACTIVITIES|GET_META_DATA) reads.
            int metaCount = parseIntProp(props, prefix + "meta.count");
            if (metaCount > 0) {
                if (activity.metaData == null) {
                    activity.metaData = new Bundle();
                }
                for (int m = 0; m < metaCount; m++) {
                    String metaPrefix = prefix + "meta." + m + ".";
                    String key = props.getProperty(
                            metaPrefix + "name", "");
                    if (key.isEmpty()) continue;
                    String value = props.getProperty(
                            metaPrefix + "value", "");
                    boolean resource = Boolean.parseBoolean(
                            props.getProperty(metaPrefix + "resource",
                                    "false"));
                    Object before = activity.metaData.get(key);
                    putMetaData(activity.metaData, key, value, resource);
                    if (!value.equals(String.valueOf(before))) {
                        changed = true;
                    }
                }
                if (activity.info != null) {
                    activity.info.metaData = activity.metaData;
                }
            }

            // The patch took MAIN/LAUNCHER away from this activity.
            if (Boolean.parseBoolean(props.getProperty(
                    prefix + "launcherRemoved", "false"))
                    && activity.intents != null) {
                for (BPackage.ActivityIntentInfo intent
                        : activity.intents) {
                    IntentFilter filter = intent.intentFilter;
                    if (filter != null
                            && filter.hasCategory(
                                    Intent.CATEGORY_LAUNCHER)) {
                        removeCategory(filter,
                                Intent.CATEGORY_LAUNCHER);
                        changed = true;
                    }
                }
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

    private static int parseIntProp(Properties props, String key) {
        try {
            return Integer.parseInt(props.getProperty(key, "0"));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /**
     * Match a component by its own name only. Deliberately does NOT
     * match {@code info.targetActivity}: an activity-alias and its
     * target are distinct components, and matching through the
     * target would mutate/remove the wrong one.
     */
    private static boolean matchesExactActivityName(BPackage.Activity a,
                                                    Set<String> names,
                                                    String packageName) {
        if (a.className != null && names.contains(a.className)) {
            return true;
        }
        if (a.className != null && packageName != null
                && names.contains(qualify(a.className, packageName))) {
            return true;
        }
        if (a.info != null && a.info.name != null) {
            if (names.contains(a.info.name)) return true;
            if (packageName != null && names.contains(
                    qualify(a.info.name, packageName))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Apply a manifest label to ActivityInfo. Returns true if
     * anything changed. A {@code @7f...} reference from the decoded
     * manifest becomes labelRes; an unresolvable {@code @string/...}
     * reference leaves the existing label alone.
     */
    private static boolean applyLabel(ActivityInfo info, String label) {
        if (info == null) return false;
        String value = label == null ? "" : label;
        if (value.startsWith("@")) {
            Integer id = parseResourceId(value);
            if (id == null) return false;
            boolean changed = info.labelRes != id
                    || info.nonLocalizedLabel != null;
            info.labelRes = id;
            info.nonLocalizedLabel = null;
            return changed;
        }
        CharSequence wanted = value.isEmpty() ? null : value;
        boolean changed = info.labelRes != 0
                || (wanted == null
                        ? info.nonLocalizedLabel != null
                        : !value.equals(String.valueOf(
                                info.nonLocalizedLabel)));
        info.labelRes = 0;
        info.nonLocalizedLabel = wanted;
        return changed;
    }

    /**
     * Put a manifest meta-data value into a Bundle with the type
     * aapt would have given it: resource reference, boolean, integer,
     * float, else string.
     */
    private static void putMetaData(Bundle bundle, String key,
                                    String value, boolean resource) {
        if (resource) {
            Integer id = parseResourceId(value);
            if (id != null) {
                bundle.putInt(key, id);
                return;
            }
        }
        if ("true".equals(value) || "false".equals(value)) {
            bundle.putBoolean(key, Boolean.parseBoolean(value));
            return;
        }
        try {
            bundle.putInt(key, Integer.decode(value));
            return;
        } catch (NumberFormatException ignored) {
        }
        if (value.matches("-?\\d+\\.\\d+([eE][+-]?\\d+)?")) {
            try {
                bundle.putFloat(key, Float.parseFloat(value));
                return;
            } catch (NumberFormatException ignored) {
            }
        }
        bundle.putString(key, value);
    }

    private static Integer parseResourceId(String value) {
        if (value == null) return null;
        String hex = value.trim();
        if (hex.startsWith("@")) hex = hex.substring(1);
        if (hex.startsWith("0x") || hex.startsWith("0X")) {
            hex = hex.substring(2);
        }
        try {
            return (int) Long.parseLong(hex, 16);
        } catch (NumberFormatException e) {
            return null;
        }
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
