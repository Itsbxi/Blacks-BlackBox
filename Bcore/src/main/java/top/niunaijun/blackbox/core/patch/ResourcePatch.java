package top.niunaijun.blackbox.core.patch;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Binary resource editing for LainPatch (engine v17).
 *
 * Compiled {@code res/**\/*.xml} (layouts, drawables, menus, ...)
 * is binary AXML in the guest APK, and {@code res/values} is
 * compiled into resources.arsc, so a plain text overlay entry can
 * never be seen by guest Resources. Instead:
 *
 *   1. Binary AXML is decoded to apktool-style text XML, the
 *      patch's MATCH/REPLACE runs on that text, and the edited
 *      text is re-encoded to binary AXML. Unchanged attributes
 *      keep their original typed values (resource references,
 *      dimensions, enums) verbatim; changed/new values are typed
 *      from their text (@type/name resolved through the guest
 *      arsc, dimensions/colors/booleans/enums encoded like aapt).
 *   2. A minimal overlay resources.arsc is generated redefining
 *      exactly the edited entries (same package/type/entry IDs
 *      and config as the guest) pointing at the edited files.
 *      The overlay zip (arsc stored first + edited res files) is
 *      registered with addAssetPath after the guest APK, so
 *      AssetManager resource resolution serves the edited layout
 *      for the guest's own R.layout IDs. No APK rebuild.
 *   3. res/values simple entries (string/color/dimen/bool/
 *      integer/fraction/id) are decoded from the guest arsc to
 *      values XML, edited, and redefined the same way. Complex
 *      entries (styles, arrays, plurals, attr formats) are
 *      reported and left untouched.
 *
 * Pure Java (android.R is reached reflectively) so it is
 * unit-testable and ships in the hot-update engine dex.
 */
public final class ResourcePatch {

    public static final String ANDROID_NS =
            "http://schemas.android.com/apk/res/android";
    public static final String AUTO_NS =
            "http://schemas.android.com/apk/res-auto";

    // Res_value data types.
    static final int TYPE_NULL = 0x00;
    static final int TYPE_REFERENCE = 0x01;
    static final int TYPE_ATTRIBUTE = 0x02;
    static final int TYPE_STRING = 0x03;
    static final int TYPE_FLOAT = 0x04;
    static final int TYPE_DIMENSION = 0x05;
    static final int TYPE_FRACTION = 0x06;
    static final int TYPE_INT_DEC = 0x10;
    static final int TYPE_INT_HEX = 0x11;
    static final int TYPE_INT_BOOLEAN = 0x12;
    static final int TYPE_INT_COLOR_ARGB8 = 0x1c;
    static final int TYPE_INT_COLOR_RGB8 = 0x1d;
    static final int TYPE_INT_COLOR_ARGB4 = 0x1e;
    static final int TYPE_INT_COLOR_RGB4 = 0x1f;

    private ResourcePatch() {
    }

    /** Resolves @type/name and ?attr/name to resource IDs. */
    public interface Resolver {
        /** ID for @type/name (guest package), or 0. */
        int resourceId(String type, String name);

        /** Display name for an ID, e.g. "@layout/main", or null. */
        String resourceName(int id);
    }

    public static final Resolver NO_RESOLVER = new Resolver() {
        @Override
        public int resourceId(String type, String name) {
            return 0;
        }

        @Override
        public String resourceName(int id) {
            return null;
        }
    };

    // ---- Glob ------------------------------------------------------------

    /** APK Editor target glob: * stays in one path segment. */
    public static boolean globMatches(String pattern, String path) {
        if (pattern == null || path == null) return false;
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                if (i + 1 < pattern.length()
                        && pattern.charAt(i + 1) == '*') {
                    regex.append(".*");
                    i++;
                } else {
                    regex.append("[^/]*");
                }
            } else if (c == '?') {
                regex.append("[^/]");
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.matches(regex.toString(), path);
    }

    public static boolean isValuesTarget(String target) {
        String path = target == null ? ""
                : target.replace('\\', '/');
        return path.startsWith("res/values")
                && path.endsWith(".xml");
    }

    /** res/**.xml that is compiled AXML (not res/raw, not values). */
    public static boolean isCompiledXmlTarget(String target) {
        String path = target == null ? ""
                : target.replace('\\', '/');
        return path.startsWith("res/")
                && !path.startsWith("res/raw/")
                && !isValuesTarget(path)
                && path.endsWith(".xml");
    }

    // ---- AXML model --------------------------------------------------------

    public static final class Attr {
        public String nsUri = "";
        public String name = "";
        /** Text form as decoded (raw value or formatted typed). */
        public String text = "";
        public String rawValue;
        public int dataType = TYPE_STRING;
        public int data;
        public int resId;
    }

    public static final class Element {
        public String nsUri = "";
        public String name = "";
        public final List<Attr> attrs = new ArrayList<>();
        /** Element or String (text) children, in order. */
        public final List<Object> children = new ArrayList<>();

        public Attr attr(String attrName) {
            for (Attr attr : attrs) {
                if (attr.name.equals(attrName)) return attr;
            }
            return null;
        }
    }

    public static final class Doc {
        public Element root;
        /** prefix -> uri, in declaration order. */
        public final Map<String, String> namespaces =
                new LinkedHashMap<>();
    }

    public static boolean isBinaryXml(byte[] data) {
        return data != null && data.length >= 8
                && (data[0] & 0xff) == 0x03 && data[1] == 0;
    }

    // ---- String pools --------------------------------------------------------

    static List<String> readStringPool(ByteBuffer buf, int offset) {
        List<String> result = new ArrayList<>();
        if (offset + 28 > buf.capacity()) return result;
        int stringCount = buf.getInt(offset + 8);
        int flags = buf.getInt(offset + 16);
        int stringsStart = buf.getInt(offset + 20);
        boolean utf8 = (flags & 0x100) != 0;
        for (int i = 0; i < stringCount; i++) {
            int rel = buf.getInt(offset + 28 + i * 4);
            int pos = offset + stringsStart + rel;
            try {
                result.add(utf8 ? readUtf8(buf, pos)
                        : readUtf16(buf, pos));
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

    /** UTF-8 string pool chunk (type 0x0001). */
    static byte[] writeStringPool(List<String> strings) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int[] offsets = new int[strings.size()];
        for (int i = 0; i < strings.size(); i++) {
            offsets[i] = data.size();
            String value = strings.get(i) == null ? "" : strings.get(i);
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            writeUtf8Length(data, value.length());
            writeUtf8Length(data, utf8.length);
            data.write(utf8, 0, utf8.length);
            data.write(0);
        }
        while (data.size() % 4 != 0) data.write(0);
        int headerSize = 28;
        int stringsStart = headerSize + strings.size() * 4;
        int size = stringsStart + data.size();
        ByteBuffer buf = ByteBuffer.allocate(size)
                .order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort((short) 0x0001);
        buf.putShort((short) headerSize);
        buf.putInt(size);
        buf.putInt(strings.size());
        buf.putInt(0); // styleCount
        buf.putInt(0x100); // UTF-8 flag
        buf.putInt(stringsStart);
        buf.putInt(0); // stylesStart
        for (int offset : offsets) buf.putInt(offset);
        buf.put(data.toByteArray());
        return buf.array();
    }

    private static void writeUtf8Length(ByteArrayOutputStream out,
                                        int length) {
        if (length > 0x7f) {
            out.write(0x80 | (length >> 8));
            out.write(length & 0xff);
        } else {
            out.write(length);
        }
    }

    private static String stringAt(List<String> strings, int index) {
        return index >= 0 && index < strings.size()
                ? strings.get(index) : "";
    }

    // ---- AXML parse ----------------------------------------------------------

    /** Parse binary AXML (or text XML) into the model. */
    public static Doc parse(byte[] data, Resolver resolver) {
        if (!isBinaryXml(data)) {
            return parseText(new String(data, StandardCharsets.UTF_8));
        }
        ByteBuffer buf = ByteBuffer.wrap(data)
                .order(ByteOrder.LITTLE_ENDIAN);
        Doc doc = new Doc();
        List<String> strings = new ArrayList<>();
        List<Integer> resourceIds = new ArrayList<>();
        List<Element> stack = new ArrayList<>();
        int offset = 8;
        while (offset + 8 <= data.length) {
            int type = buf.getShort(offset) & 0xffff;
            int headerSize = buf.getShort(offset + 2) & 0xffff;
            int size = buf.getInt(offset + 4);
            if (size < 8 || offset + size > data.length) break;
            switch (type) {
                case 0x0001:
                    strings = readStringPool(buf, offset);
                    break;
                case 0x0180:
                    resourceIds = new ArrayList<>();
                    for (int i = offset + headerSize;
                         i + 4 <= offset + size; i += 4) {
                        resourceIds.add(buf.getInt(i));
                    }
                    break;
                case 0x0100: { // start namespace
                    String prefix = stringAt(strings,
                            buf.getInt(offset + 16));
                    String uri = stringAt(strings,
                            buf.getInt(offset + 20));
                    if (!prefix.isEmpty() && !uri.isEmpty()) {
                        doc.namespaces.put(prefix, uri);
                    }
                    break;
                }
                case 0x0102: { // start element
                    Element element = new Element();
                    element.nsUri = stringAt(strings,
                            buf.getInt(offset + 16));
                    element.name = stringAt(strings,
                            buf.getInt(offset + 20));
                    int attrStart = buf.getShort(offset + 24) & 0xffff;
                    int attrSize = buf.getShort(offset + 26) & 0xffff;
                    int attrCount = buf.getShort(offset + 28) & 0xffff;
                    for (int i = 0; i < attrCount; i++) {
                        int a = offset + 16 + attrStart + i * attrSize;
                        if (a + 20 > offset + size) break;
                        Attr attr = new Attr();
                        attr.nsUri = stringAt(strings, buf.getInt(a));
                        int nameIdx = buf.getInt(a + 4);
                        attr.name = stringAt(strings, nameIdx);
                        int rawIdx = buf.getInt(a + 8);
                        attr.rawValue = rawIdx >= 0
                                ? stringAt(strings, rawIdx) : null;
                        attr.dataType = buf.get(a + 15) & 0xff;
                        attr.data = buf.getInt(a + 16);
                        if (nameIdx >= 0
                                && nameIdx < resourceIds.size()) {
                            attr.resId = resourceIds.get(nameIdx);
                        }
                        if (attr.name.isEmpty() && attr.resId != 0) {
                            attr.name = androidAttrName(attr.resId);
                        }
                        attr.text = attr.rawValue != null
                                ? attr.rawValue
                                : formatTyped(attr.dataType, attr.data,
                                        strings, resolver);
                        element.attrs.add(attr);
                    }
                    if (stack.isEmpty()) {
                        if (doc.root == null) doc.root = element;
                    } else {
                        stack.get(stack.size() - 1).children
                                .add(element);
                    }
                    stack.add(element);
                    break;
                }
                case 0x0104: { // CDATA text
                    String text = stringAt(strings,
                            buf.getInt(offset + 16));
                    if (!stack.isEmpty() && !text.isEmpty()) {
                        stack.get(stack.size() - 1).children.add(text);
                    }
                    break;
                }
                case 0x0103: // end element
                    if (!stack.isEmpty()) {
                        stack.remove(stack.size() - 1);
                    }
                    break;
                default:
                    break;
            }
            offset += size;
        }
        return doc;
    }

    // ---- Typed value formatting ----------------------------------------------

    private static final String[] DIMENSION_UNITS =
            {"px", "dp", "sp", "pt", "in", "mm"};
    private static final float[] RADIX_MULTS =
            {1.0f / (1 << 8), 1.0f / (1 << 15), 1.0f / (1 << 23),
                    1.0f / (1 << 31)};

    static String formatTyped(int dataType, int data,
                              List<String> strings,
                              Resolver resolver) {
        switch (dataType) {
            case TYPE_NULL:
                return "";
            case TYPE_REFERENCE: {
                String name = resolver == null ? null
                        : resolver.resourceName(data);
                if (name != null) return name;
                String android = androidResourceName(data);
                return android != null ? android
                        : String.format("@%08x", data);
            }
            case TYPE_ATTRIBUTE: {
                String name = resolver == null ? null
                        : resolver.resourceName(data);
                if (name != null) {
                    return "?" + name.substring(1);
                }
                String android = androidResourceName(data);
                return android != null
                        ? "?" + android.substring(1)
                        : String.format("?%08x", data);
            }
            case TYPE_STRING:
                return stringAt(strings, data);
            case TYPE_FLOAT:
                return trimFloat(Float.intBitsToFloat(data));
            case TYPE_DIMENSION: {
                float value = complexToFloat(data);
                int unit = data & 0xf;
                return trimFloat(value)
                        + (unit < DIMENSION_UNITS.length
                                ? DIMENSION_UNITS[unit] : "px");
            }
            case TYPE_FRACTION: {
                float value = complexToFloat(data) * 100f;
                return trimFloat(value)
                        + ((data & 0xf) == 1 ? "%p" : "%");
            }
            case TYPE_INT_BOOLEAN:
                return data != 0 ? "true" : "false";
            case TYPE_INT_COLOR_ARGB8:
                return String.format("#%08x", data);
            case TYPE_INT_COLOR_RGB8:
                return String.format("#%06x", data & 0xffffff);
            case TYPE_INT_COLOR_ARGB4:
                return String.format("#%04x", data & 0xffff);
            case TYPE_INT_COLOR_RGB4:
                return String.format("#%03x", data & 0xfff);
            default:
                return Integer.toString(data);
        }
    }

    private static float complexToFloat(int complex) {
        return (complex & 0xffffff00)
                * RADIX_MULTS[(complex >> 4) & 0x3];
    }

    private static String trimFloat(float value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e7) {
            return Integer.toString((int) value);
        }
        String text = String.format(Locale.US, "%.4f", value);
        while (text.contains(".") && text.endsWith("0")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.endsWith(".")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    // ---- Text decode -----------------------------------------------------------

    /** Decode to apktool-style text XML for MATCH/REPLACE. */
    public static String decodeToText(Doc doc) {
        StringBuilder out = new StringBuilder();
        out.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
        if (doc.root != null) {
            writeElementText(out, doc, doc.root, 0, true);
        }
        return out.toString();
    }

    private static String prefixFor(Doc doc, String nsUri) {
        if (nsUri == null || nsUri.isEmpty()) return "";
        if (ANDROID_NS.equals(nsUri)) return "android:";
        for (Map.Entry<String, String> entry
                : doc.namespaces.entrySet()) {
            if (entry.getValue().equals(nsUri)) {
                return entry.getKey() + ":";
            }
        }
        if (AUTO_NS.equals(nsUri)) return "app:";
        return "";
    }

    private static void writeElementText(StringBuilder out, Doc doc,
                                         Element element, int depth,
                                         boolean root) {
        for (int i = 0; i < depth; i++) out.append("    ");
        out.append('<').append(prefixFor(doc, element.nsUri))
                .append(element.name);
        if (root) {
            Map<String, String> declared = new LinkedHashMap<>(
                    doc.namespaces);
            if (!declared.containsValue(ANDROID_NS)) {
                declared.put("android", ANDROID_NS);
            }
            for (Map.Entry<String, String> entry
                    : declared.entrySet()) {
                out.append(" xmlns:").append(entry.getKey())
                        .append("=\"").append(escape(entry.getValue()))
                        .append('"');
            }
        }
        for (Attr attr : element.attrs) {
            out.append(' ').append(prefixFor(doc, attr.nsUri))
                    .append(attr.name).append("=\"")
                    .append(escape(attr.text)).append('"');
        }
        boolean hasChildren = false;
        for (Object child : element.children) {
            if (child instanceof Element
                    || !child.toString().trim().isEmpty()) {
                hasChildren = true;
                break;
            }
        }
        if (!hasChildren) {
            out.append(" />\n");
            return;
        }
        out.append(">\n");
        for (Object child : element.children) {
            if (child instanceof Element) {
                writeElementText(out, doc, (Element) child,
                        depth + 1, false);
            } else {
                String text = child.toString().trim();
                if (!text.isEmpty()) {
                    for (int i = 0; i <= depth; i++) {
                        out.append("    ");
                    }
                    out.append(escape(text)).append('\n');
                }
            }
        }
        for (int i = 0; i < depth; i++) out.append("    ");
        out.append("</").append(prefixFor(doc, element.nsUri))
                .append(element.name).append(">\n");
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("&", "&amp;")
                .replace("\"", "&quot;").replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private static String unescape(String value) {
        return value.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&#10;", "\n").replace("&#9;", "\t")
                .replace("&amp;", "&");
    }

    // ---- Text XML parse ---------------------------------------------------------

    /** Minimal XML parser for edited layout/values text. */
    public static Doc parseText(String xml) {
        Doc doc = new Doc();
        doc.namespaces.put("android", ANDROID_NS);
        List<Element> stack = new ArrayList<>();
        Map<String, String> prefixes = new HashMap<>();
        prefixes.put("android", ANDROID_NS);
        prefixes.put("app", AUTO_NS);
        int i = 0;
        int length = xml == null ? 0 : xml.length();
        while (i < length) {
            int lt = xml.indexOf('<', i);
            if (lt < 0) {
                addText(stack, xml.substring(i));
                break;
            }
            if (lt > i) addText(stack, xml.substring(i, lt));
            if (xml.startsWith("<!--", lt)) {
                int end = xml.indexOf("-->", lt);
                i = end < 0 ? length : end + 3;
                continue;
            }
            if (xml.startsWith("<?", lt) || xml.startsWith("<!", lt)) {
                int end = xml.indexOf('>', lt);
                i = end < 0 ? length : end + 1;
                continue;
            }
            int gt = findTagEnd(xml, lt);
            if (gt < 0) break;
            String tag = xml.substring(lt + 1, gt).trim();
            i = gt + 1;
            if (tag.startsWith("/")) {
                if (!stack.isEmpty()) {
                    stack.remove(stack.size() - 1);
                }
                continue;
            }
            boolean selfClosing = tag.endsWith("/");
            if (selfClosing) {
                tag = tag.substring(0, tag.length() - 1).trim();
            }
            Element element = new Element();
            int split = firstWhitespace(tag);
            String qname = split < 0 ? tag : tag.substring(0, split);
            String attrText = split < 0 ? "" : tag.substring(split);
            // Namespace declarations first: they scope this element.
            Matcher nsMatcher = ATTR_PATTERN.matcher(attrText);
            while (nsMatcher.find()) {
                String name = nsMatcher.group(1);
                if (name.startsWith("xmlns:")) {
                    String prefix = name.substring(6);
                    String uri = unescape(nsMatcher.group(3));
                    prefixes.put(prefix, uri);
                    doc.namespaces.put(prefix, uri);
                }
            }
            String[] parts = splitQName(qname);
            element.name = parts[1];
            element.nsUri = parts[0].isEmpty() ? ""
                    : prefixes.getOrDefault(parts[0], "");
            Matcher attrMatcher = ATTR_PATTERN.matcher(attrText);
            while (attrMatcher.find()) {
                String name = attrMatcher.group(1);
                if (name.startsWith("xmlns")) continue;
                String[] attrParts = splitQName(name);
                if ("tools".equals(attrParts[0])) continue;
                Attr attr = new Attr();
                attr.name = attrParts[1];
                attr.nsUri = attrParts[0].isEmpty() ? ""
                        : prefixes.getOrDefault(attrParts[0],
                                AUTO_NS);
                attr.text = unescape(attrMatcher.group(3));
                attr.rawValue = attr.text;
                element.attrs.add(attr);
            }
            if (stack.isEmpty()) {
                if (doc.root == null) doc.root = element;
            } else {
                stack.get(stack.size() - 1).children.add(element);
            }
            if (!selfClosing) stack.add(element);
        }
        return doc;
    }

    private static final Pattern ATTR_PATTERN = Pattern.compile(
            "([A-Za-z_][\\w:.-]*)\\s*=\\s*([\"'])(.*?)\\2");

    private static void addText(List<Element> stack, String text) {
        if (stack.isEmpty() || text == null) return;
        String value = unescape(text);
        if (!value.trim().isEmpty()) {
            stack.get(stack.size() - 1).children.add(value.trim());
        }
    }

    private static int findTagEnd(String xml, int lt) {
        boolean inQuote = false;
        char quote = 0;
        for (int i = lt + 1; i < xml.length(); i++) {
            char c = xml.charAt(i);
            if (inQuote) {
                if (c == quote) inQuote = false;
            } else if (c == '"' || c == '\'') {
                inQuote = true;
                quote = c;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static int firstWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) return i;
        }
        return -1;
    }

    private static String[] splitQName(String qname) {
        int colon = qname.indexOf(':');
        if (colon < 0) return new String[]{"", qname};
        return new String[]{qname.substring(0, colon),
                qname.substring(colon + 1)};
    }

    // ---- AXML encode --------------------------------------------------------------

    /**
     * Encode an edited doc to binary AXML. Attributes whose text
     * is unchanged from {@code original} reuse the original typed
     * value; changed/new attributes are typed from text.
     * Warnings (unresolvable references etc.) go to {@code log}.
     */
    public static byte[] encode(Doc doc, Doc original,
                                Resolver resolver, List<String> log) {
        if (doc == null || doc.root == null) return new byte[0];
        // Original typed values by element|attr|text, so an
        // unchanged attribute keeps its exact typed form even if
        // siblings were inserted/removed around it.
        Map<String, List<Attr>> originalAttrs = new HashMap<>();
        if (original != null && original.root != null) {
            collectAttrs(original.root, originalAttrs);
        }
        // Resolve typed values + collect strings.
        List<String> strings = new ArrayList<>();
        Map<String, Integer> stringIndex = new HashMap<>();
        Map<Attr, Integer> attrResIds = new HashMap<>();
        prepareElement(doc.root, originalAttrs, resolver, log,
                strings, stringIndex, attrResIds);
        for (Map.Entry<String, String> ns
                : doc.namespaces.entrySet()) {
            intern(strings, stringIndex, ns.getKey());
            intern(strings, stringIndex, ns.getValue());
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        byte[] pool = writeStringPool(strings);
        body.write(pool, 0, pool.length);
        // Resource map: string index -> attr resource ID.
        int mapSize = 0;
        for (Map.Entry<Attr, Integer> entry : attrResIds.entrySet()) {
            if (entry.getValue() != 0) {
                mapSize = Math.max(mapSize,
                        stringIndex.get(entry.getKey().name) + 1);
            }
        }
        if (mapSize > 0) {
            int[] map = new int[mapSize];
            for (Map.Entry<Attr, Integer> entry
                    : attrResIds.entrySet()) {
                if (entry.getValue() != 0) {
                    map[stringIndex.get(entry.getKey().name)]
                            = entry.getValue();
                }
            }
            ByteBuffer chunk = ByteBuffer.allocate(8 + mapSize * 4)
                    .order(ByteOrder.LITTLE_ENDIAN);
            chunk.putShort((short) 0x0180);
            chunk.putShort((short) 8);
            chunk.putInt(8 + mapSize * 4);
            for (int id : map) chunk.putInt(id);
            body.write(chunk.array(), 0, chunk.array().length);
        }
        for (Map.Entry<String, String> ns
                : doc.namespaces.entrySet()) {
            writeNamespaceChunk(body, 0x0100,
                    stringIndex.get(ns.getKey()),
                    stringIndex.get(ns.getValue()));
        }
        writeElement(body, doc.root, stringIndex);
        List<Map.Entry<String, String>> reversed =
                new ArrayList<>(doc.namespaces.entrySet());
        for (int i = reversed.size() - 1; i >= 0; i--) {
            writeNamespaceChunk(body, 0x0101,
                    stringIndex.get(reversed.get(i).getKey()),
                    stringIndex.get(reversed.get(i).getValue()));
        }
        ByteBuffer header = ByteBuffer.allocate(8)
                .order(ByteOrder.LITTLE_ENDIAN);
        header.putShort((short) 0x0003);
        header.putShort((short) 8);
        header.putInt(8 + body.size());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(header.array(), 0, 8);
        byte[] bodyBytes = body.toByteArray();
        out.write(bodyBytes, 0, bodyBytes.length);
        return out.toByteArray();
    }

    private static void collectAttrs(Element element,
                                     Map<String, List<Attr>> out) {
        for (Attr attr : element.attrs) {
            String key = element.name + "|" + attr.nsUri + "|"
                    + attr.name + "|" + attr.text;
            out.computeIfAbsent(key, k -> new ArrayList<>())
                    .add(attr);
        }
        for (Object child : element.children) {
            if (child instanceof Element) {
                collectAttrs((Element) child, out);
            }
        }
    }

    private static int intern(List<String> strings,
                              Map<String, Integer> index,
                              String value) {
        String key = value == null ? "" : value;
        Integer existing = index.get(key);
        if (existing != null) return existing;
        int id = strings.size();
        strings.add(key);
        index.put(key, id);
        return id;
    }

    private static void prepareElement(Element element,
                                       Map<String, List<Attr>> original,
                                       Resolver resolver,
                                       List<String> log,
                                       List<String> strings,
                                       Map<String, Integer> index,
                                       Map<Attr, Integer> resIds) {
        intern(strings, index, element.name);
        if (!element.nsUri.isEmpty()) {
            intern(strings, index, element.nsUri);
        }
        for (Attr attr : element.attrs) {
            intern(strings, index, attr.name);
            if (!attr.nsUri.isEmpty()) {
                intern(strings, index, attr.nsUri);
            }
            String key = element.name + "|" + attr.nsUri + "|"
                    + attr.name + "|" + attr.text;
            List<Attr> candidates = original.get(key);
            if (candidates != null && !candidates.isEmpty()) {
                Attr before = candidates.remove(0);
                attr.dataType = before.dataType;
                attr.data = before.data;
                attr.rawValue = before.rawValue;
                attr.resId = before.resId;
            } else {
                typeFromText(attr, resolver, log);
            }
            if (attr.resId == 0) {
                attr.resId = attrResourceId(attr, resolver);
            }
            resIds.put(attr, attr.resId);
            if (attr.rawValue != null) {
                intern(strings, index, attr.rawValue);
            }
            if (attr.dataType == TYPE_STRING) {
                // data becomes the string pool index at write time
                // via rawValue/text; keep text interned.
                intern(strings, index, attr.text);
            }
        }
        for (Object child : element.children) {
            if (child instanceof Element) {
                prepareElement((Element) child, original, resolver,
                        log, strings, index, resIds);
            } else {
                intern(strings, index, child.toString());
            }
        }
    }

    private static void writeNamespaceChunk(ByteArrayOutputStream out,
                                            int type, int prefixIdx,
                                            int uriIdx) {
        ByteBuffer chunk = ByteBuffer.allocate(24)
                .order(ByteOrder.LITTLE_ENDIAN);
        chunk.putShort((short) type);
        chunk.putShort((short) 16);
        chunk.putInt(24);
        chunk.putInt(0); // line
        chunk.putInt(-1); // comment
        chunk.putInt(prefixIdx);
        chunk.putInt(uriIdx);
        out.write(chunk.array(), 0, 24);
    }

    private static void writeElement(ByteArrayOutputStream out,
                                     Element element,
                                     Map<String, Integer> index) {
        int attrCount = element.attrs.size();
        int size = 36 + attrCount * 20;
        ByteBuffer chunk = ByteBuffer.allocate(size)
                .order(ByteOrder.LITTLE_ENDIAN);
        chunk.putShort((short) 0x0102);
        chunk.putShort((short) 16);
        chunk.putInt(size);
        chunk.putInt(0); // line
        chunk.putInt(-1); // comment
        chunk.putInt(element.nsUri.isEmpty() ? -1
                : index.get(element.nsUri));
        chunk.putInt(index.get(element.name));
        chunk.putShort((short) 20); // attributeStart
        chunk.putShort((short) 20); // attributeSize
        chunk.putShort((short) attrCount);
        chunk.putShort((short) attrIndexOf(element, "id",
                ANDROID_NS));
        chunk.putShort((short) attrIndexOf(element, "class", ""));
        chunk.putShort((short) attrIndexOf(element, "style", ""));
        for (Attr attr : element.attrs) {
            chunk.putInt(attr.nsUri.isEmpty() ? -1
                    : index.get(attr.nsUri));
            chunk.putInt(index.get(attr.name));
            chunk.putInt(attr.rawValue == null ? -1
                    : index.getOrDefault(attr.rawValue, -1));
            chunk.putShort((short) 8);
            chunk.put((byte) 0);
            chunk.put((byte) attr.dataType);
            int data = attr.dataType == TYPE_STRING
                    ? index.getOrDefault(attr.text, 0) : attr.data;
            chunk.putInt(data);
        }
        out.write(chunk.array(), 0, size);
        for (Object child : element.children) {
            if (child instanceof Element) {
                writeElement(out, (Element) child, index);
            } else {
                String text = child.toString();
                ByteBuffer cdata = ByteBuffer.allocate(28)
                        .order(ByteOrder.LITTLE_ENDIAN);
                cdata.putShort((short) 0x0104);
                cdata.putShort((short) 16);
                cdata.putInt(28);
                cdata.putInt(0);
                cdata.putInt(-1);
                cdata.putInt(index.getOrDefault(text, 0));
                cdata.putShort((short) 8);
                cdata.put((byte) 0);
                cdata.put((byte) TYPE_STRING);
                cdata.putInt(index.getOrDefault(text, 0));
                out.write(cdata.array(), 0, 28);
            }
        }
        ByteBuffer end = ByteBuffer.allocate(24)
                .order(ByteOrder.LITTLE_ENDIAN);
        end.putShort((short) 0x0103);
        end.putShort((short) 16);
        end.putInt(24);
        end.putInt(0);
        end.putInt(-1);
        end.putInt(element.nsUri.isEmpty() ? -1
                : index.get(element.nsUri));
        end.putInt(index.get(element.name));
        out.write(end.array(), 0, 24);
    }

    private static int attrIndexOf(Element element, String name,
                                   String nsUri) {
        for (int i = 0; i < element.attrs.size(); i++) {
            Attr attr = element.attrs.get(i);
            if (attr.name.equals(name)
                    && attr.nsUri.equals(nsUri)) {
                return i + 1;
            }
        }
        return 0;
    }

    private static int attrResourceId(Attr attr, Resolver resolver) {
        if (ANDROID_NS.equals(attr.nsUri)) {
            return androidId("attr", attr.name);
        }
        if (!attr.nsUri.isEmpty() && resolver != null) {
            return resolver.resourceId("attr", attr.name);
        }
        return 0;
    }

    // ---- Typing edited values ------------------------------------------------------

    private static final Pattern DIMENSION = Pattern.compile(
            "^(-?\\d+(?:\\.\\d+)?)(px|dp|dip|sp|pt|in|mm)$");
    private static final Pattern FRACTION = Pattern.compile(
            "^(-?\\d+(?:\\.\\d+)?)(%p|%)$");
    private static final Pattern REFERENCE = Pattern.compile(
            "^@(?:\\+)?(?:(android):)?([a-z_]+)/([A-Za-z0-9_.]+)$");
    private static final Pattern ATTR_REFERENCE = Pattern.compile(
            "^\\?(?:(android):)?(?:attr/)?([A-Za-z0-9_.]+)$");
    private static final Pattern HEX_ID = Pattern.compile(
            "^([@?])(?:0x)?([0-9a-fA-F]{8})$");

    /** Type a changed/new attribute value from its text form. */
    static void typeFromText(Attr attr, Resolver resolver,
                             List<String> log) {
        String text = attr.text == null ? "" : attr.text.trim();
        attr.rawValue = attr.text;
        Matcher hex = HEX_ID.matcher(text);
        if (hex.matches()) {
            attr.dataType = "@".equals(hex.group(1))
                    ? TYPE_REFERENCE : TYPE_ATTRIBUTE;
            attr.data = (int) Long.parseLong(hex.group(2), 16);
            attr.rawValue = null;
            return;
        }
        Matcher reference = REFERENCE.matcher(text);
        if (reference.matches()) {
            int id = "android".equals(reference.group(1))
                    ? androidId(reference.group(2),
                            reference.group(3))
                    : resolver == null ? 0
                    : resolver.resourceId(reference.group(2),
                            reference.group(3));
            if (id != 0) {
                attr.dataType = TYPE_REFERENCE;
                attr.data = id;
                attr.rawValue = null;
                return;
            }
            if (log != null) {
                log.add("resource reference " + text
                        + " does not resolve in guest; kept as string"
                        + " (new resources cannot be created)");
            }
            attr.dataType = TYPE_STRING;
            return;
        }
        Matcher attrReference = ATTR_REFERENCE.matcher(text);
        if (attrReference.matches()
                && text.startsWith("?")) {
            int id = "android".equals(attrReference.group(1))
                    ? androidId("attr", attrReference.group(2))
                    : resolver == null ? 0
                    : resolver.resourceId("attr",
                            attrReference.group(2));
            if (id == 0) {
                id = androidId("attr", attrReference.group(2));
            }
            if (id != 0) {
                attr.dataType = TYPE_ATTRIBUTE;
                attr.data = id;
                attr.rawValue = null;
                return;
            }
        }
        if ("true".equals(text) || "false".equals(text)) {
            attr.dataType = TYPE_INT_BOOLEAN;
            attr.data = "true".equals(text) ? -1 : 0;
            return;
        }
        Integer enumValue = enumValue(attr.name, text);
        if (enumValue != null) {
            attr.dataType = TYPE_INT_DEC;
            attr.data = enumValue;
            return;
        }
        Matcher dimension = DIMENSION.matcher(text);
        if (dimension.matches()) {
            attr.dataType = TYPE_DIMENSION;
            attr.data = floatToComplex(
                    Float.parseFloat(dimension.group(1)),
                    dimensionUnit(dimension.group(2)));
            return;
        }
        Matcher fraction = FRACTION.matcher(text);
        if (fraction.matches()) {
            attr.dataType = TYPE_FRACTION;
            attr.data = floatToComplex(
                    Float.parseFloat(fraction.group(1)) / 100f,
                    "%p".equals(fraction.group(2)) ? 1 : 0);
            return;
        }
        if (text.startsWith("#")) {
            Integer color = parseColor(text);
            if (color != null) {
                attr.dataType = text.length() <= 5
                        ? TYPE_INT_COLOR_ARGB4
                        : TYPE_INT_COLOR_ARGB8;
                attr.data = color;
                return;
            }
        }
        try {
            attr.data = Integer.decode(text);
            attr.dataType = text.startsWith("0x")
                    || text.startsWith("-0x")
                    ? TYPE_INT_HEX : TYPE_INT_DEC;
            return;
        } catch (NumberFormatException ignored) {
        }
        try {
            float value = Float.parseFloat(text);
            attr.dataType = TYPE_FLOAT;
            attr.data = Float.floatToIntBits(value);
            return;
        } catch (NumberFormatException ignored) {
        }
        attr.dataType = TYPE_STRING;
    }

    private static int dimensionUnit(String unit) {
        switch (unit) {
            case "px": return 0;
            case "dp":
            case "dip": return 1;
            case "sp": return 2;
            case "pt": return 3;
            case "in": return 4;
            case "mm": return 5;
            default: return 1;
        }
    }

    /** aapt complex value encoding (dimension/fraction). */
    static int floatToComplex(float value, int unit) {
        // float = (mantissa << 8) * RADIX_MULTS[radix], so the
        // mantissa is value * {1, 128, 32768, 8388608}[radix].
        // Pick the finest radix whose mantissa fits in 24 bits.
        float[] factors = {1f, 128f, 32768f, 8388608f};
        int radix = 0;
        for (int i = 3; i >= 0; i--) {
            if (Math.abs(value * factors[i]) <= 0x7fffff) {
                radix = i;
                break;
            }
        }
        long mantissa = Math.round(value * factors[radix]);
        mantissa = Math.max(-0x800000L,
                Math.min(0x7fffffL, mantissa));
        return (int) ((mantissa << 8) | (radix << 4) | unit);
    }

    static Integer parseColor(String text) {
        try {
            String hex = text.substring(1);
            long value = Long.parseLong(hex, 16);
            switch (hex.length()) {
                case 3: // #rgb -> argb4 nibbles expanded by ART
                    return (int) (0xf000 | value);
                case 4: // #argb
                    return (int) value;
                case 6: // #rrggbb
                    return (int) (0xff000000L | value);
                case 8: // #aarrggbb
                    return (int) value;
                default:
                    return null;
            }
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final Map<String, Map<String, Integer>> ENUMS =
            new HashMap<>();

    private static void enumTable(String attr, Object... pairs) {
        Map<String, Integer> table = new HashMap<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            table.put((String) pairs[i], (Integer) pairs[i + 1]);
        }
        ENUMS.put(attr, table);
    }

    static {
        enumTable("visibility", "visible", 0, "invisible", 4,
                "gone", 8);
        enumTable("layout_width", "match_parent", -1,
                "fill_parent", -1, "wrap_content", -2);
        enumTable("layout_height", "match_parent", -1,
                "fill_parent", -1, "wrap_content", -2);
        enumTable("orientation", "horizontal", 0, "vertical", 1);
        enumTable("gravity", "top", 0x30, "bottom", 0x50,
                "left", 0x03, "right", 0x05, "center_vertical", 0x10,
                "fill_vertical", 0x70, "center_horizontal", 0x01,
                "fill_horizontal", 0x07, "center", 0x11, "fill", 0x77,
                "clip_vertical", 0x80, "clip_horizontal", 0x08,
                "start", 0x00800003, "end", 0x00800005);
        enumTable("layout_gravity", "top", 0x30, "bottom", 0x50,
                "left", 0x03, "right", 0x05, "center_vertical", 0x10,
                "fill_vertical", 0x70, "center_horizontal", 0x01,
                "fill_horizontal", 0x07, "center", 0x11, "fill", 0x77,
                "start", 0x00800003, "end", 0x00800005);
        enumTable("textAlignment", "inherit", 0, "gravity", 1,
                "textStart", 2, "textEnd", 3, "center", 4,
                "viewStart", 5, "viewEnd", 6);
        enumTable("ellipsize", "none", 0, "start", 1, "middle", 2,
                "end", 3, "marquee", 4);
        enumTable("scaleType", "matrix", 0, "fitXY", 1,
                "fitStart", 2, "fitCenter", 3, "fitEnd", 4,
                "center", 5, "centerCrop", 6, "centerInside", 7);
        enumTable("importantForAccessibility", "auto", 0, "yes", 1,
                "no", 2, "noHideDescendants", 4);
        enumTable("layoutDirection", "ltr", 0, "rtl", 1,
                "inherit", 2, "locale", 3);
        enumTable("textDirection", "inherit", 0, "firstStrong", 1,
                "anyRtl", 2, "ltr", 3, "rtl", 4, "locale", 5,
                "firstStrongLtr", 6, "firstStrongRtl", 7);
        enumTable("scrollbars", "none", 0, "horizontal", 0x100,
                "vertical", 0x200);
        enumTable("overScrollMode", "always", 0,
                "ifContentScrolls", 1, "never", 2);
        enumTable("descendantFocusability", "beforeDescendants", 0,
                "afterDescendants", 1, "blocksDescendants", 2);
        enumTable("windowSoftInputMode", "stateUnspecified", 0,
                "stateUnchanged", 1, "stateHidden", 2,
                "stateAlwaysHidden", 3, "stateVisible", 4,
                "stateAlwaysVisible", 5, "adjustUnspecified", 0x00,
                "adjustResize", 0x10, "adjustPan", 0x20,
                "adjustNothing", 0x30);
    }

    private static Integer enumValue(String attrName, String text) {
        Map<String, Integer> table = ENUMS.get(attrName);
        if (table == null) return null;
        // Flag combinations: gravity="bottom|center_horizontal".
        if (text.contains("|")) {
            int combined = 0;
            for (String part : text.split("\\|")) {
                Integer value = table.get(part.trim());
                if (value == null) return null;
                combined |= value;
            }
            return combined;
        }
        return table.get(text);
    }

    // ---- android.R via reflection (absent in unit tests) ---------------------

    private static final Map<String, Integer> ANDROID_IDS =
            new HashMap<>();
    private static final Map<Integer, String> ANDROID_NAMES =
            new HashMap<>();

    static int androidId(String type, String name) {
        String key = type + "/" + name;
        Integer cached = ANDROID_IDS.get(key);
        if (cached != null) return cached;
        int id = 0;
        try {
            Class<?> clazz = Class.forName("android.R$" + type);
            Field field = clazz.getField(name);
            id = field.getInt(null);
        } catch (Throwable ignored) {
        }
        ANDROID_IDS.put(key, id);
        return id;
    }

    private static String androidAttrName(int resId) {
        String name = androidResourceName(resId);
        if (name != null && name.startsWith("@android:attr/")) {
            return name.substring("@android:attr/".length());
        }
        return "";
    }

    private static String androidResourceName(int id) {
        if ((id >>> 24) != 0x01) return null;
        String cached = ANDROID_NAMES.get(id);
        if (cached != null) return cached;
        String result = null;
        String[] types = {"attr", "layout", "id", "string", "color",
                "dimen", "drawable", "style", "bool", "integer",
                "array", "menu", "xml", "raw", "anim", "animator",
                "transition", "interpolator", "mipmap", "fraction",
                "plurals", "font"};
        for (String type : types) {
            try {
                Class<?> clazz = Class.forName("android.R$" + type);
                for (Field field : clazz.getFields()) {
                    if (field.getType() == int.class
                            && field.getInt(null) == id) {
                        result = "@android:" + type + "/"
                                + field.getName();
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (result != null) break;
        }
        ANDROID_NAMES.put(id, result);
        return result;
    }

    // ---- resources.arsc -----------------------------------------------------------

    public static final class Entry {
        public int packageId;
        public String packageName = "";
        public int typeId;
        public String typeName = "";
        public int entryId;
        public String keyName = "";
        /** Raw ResTable_config bytes (copied verbatim). */
        public byte[] config = new byte[0];
        public boolean complex;
        public int dataType;
        public int data;
        /** String value (file path or string resource), or null. */
        public String stringValue;

        public int resourceId() {
            return (packageId << 24) | (typeId << 16) | entryId;
        }

        public String configKey() {
            return Arrays.toString(config);
        }
    }

    public static final class Arsc implements Resolver {
        public final List<Entry> entries = new ArrayList<>();
        /** File path (res/layout/x.xml) -> entry defining it. */
        public final Map<String, Entry> byPath = new LinkedHashMap<>();
        /** "type/name" -> ID (first/default config wins). */
        public final Map<String, Integer> idByTypeName =
                new LinkedHashMap<>();
        public final Map<Integer, String> nameById =
                new LinkedHashMap<>();
        /** packageId -> (typeId -> type name). */
        public final Map<Integer, Map<Integer, String>> typeNames =
                new LinkedHashMap<>();
        public String packageName = "";
        public int packageId = 0x7f;

        @Override
        public int resourceId(String type, String name) {
            Integer id = idByTypeName.get(type + "/" + name);
            return id == null ? 0 : id;
        }

        @Override
        public String resourceName(int id) {
            return nameById.get(id);
        }

        public void merge(Arsc other) {
            if (other == null) return;
            entries.addAll(other.entries);
            for (Map.Entry<String, Entry> e
                    : other.byPath.entrySet()) {
                byPath.putIfAbsent(e.getKey(), e.getValue());
            }
            for (Map.Entry<String, Integer> e
                    : other.idByTypeName.entrySet()) {
                idByTypeName.putIfAbsent(e.getKey(), e.getValue());
            }
            for (Map.Entry<Integer, String> e
                    : other.nameById.entrySet()) {
                nameById.putIfAbsent(e.getKey(), e.getValue());
            }
            for (Map.Entry<Integer, Map<Integer, String>> e
                    : other.typeNames.entrySet()) {
                Map<Integer, String> mine = typeNames
                        .computeIfAbsent(e.getKey(),
                                k -> new LinkedHashMap<>());
                for (Map.Entry<Integer, String> t
                        : e.getValue().entrySet()) {
                    mine.putIfAbsent(t.getKey(), t.getValue());
                }
            }
            if (packageName.isEmpty()) {
                packageName = other.packageName;
                packageId = other.packageId;
            }
        }
    }

    /** Parse a guest resources.arsc. Returns empty Arsc on failure. */
    public static Arsc parseArsc(byte[] data) {
        Arsc arsc = new Arsc();
        if (data == null || data.length < 12) return arsc;
        ByteBuffer buf = ByteBuffer.wrap(data)
                .order(ByteOrder.LITTLE_ENDIAN);
        if ((buf.getShort(0) & 0xffff) != 0x0002) return arsc;
        int headerSize = buf.getShort(2) & 0xffff;
        List<String> globalStrings = new ArrayList<>();
        int offset = headerSize;
        while (offset + 8 <= data.length) {
            int type = buf.getShort(offset) & 0xffff;
            int size = buf.getInt(offset + 4);
            if (size < 8 || offset + size > data.length) break;
            if (type == 0x0001) {
                globalStrings = readStringPool(buf, offset);
            } else if (type == 0x0200) {
                parsePackage(buf, offset, size, globalStrings, arsc);
            }
            offset += size;
        }
        return arsc;
    }

    private static void parsePackage(ByteBuffer buf, int offset,
                                     int size,
                                     List<String> globalStrings,
                                     Arsc arsc) {
        int headerSize = buf.getShort(offset + 2) & 0xffff;
        int packageId = buf.getInt(offset + 8);
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 128; i++) {
            char c = buf.getChar(offset + 12 + i * 2);
            if (c == 0) break;
            name.append(c);
        }
        String packageName = name.toString();
        if (arsc.packageName.isEmpty() && packageId == 0x7f) {
            arsc.packageName = packageName;
            arsc.packageId = packageId;
        }
        int typeStringsOffset = buf.getInt(offset + 268);
        int keyStringsOffset = buf.getInt(offset + 276);
        List<String> typeStrings = typeStringsOffset > 0
                ? readStringPool(buf, offset + typeStringsOffset)
                : new ArrayList<>();
        List<String> keyStrings = keyStringsOffset > 0
                ? readStringPool(buf, offset + keyStringsOffset)
                : new ArrayList<>();
        Map<Integer, String> types = arsc.typeNames
                .computeIfAbsent(packageId,
                        k -> new LinkedHashMap<>());
        for (int i = 0; i < typeStrings.size(); i++) {
            types.putIfAbsent(i + 1, typeStrings.get(i));
        }
        int sub = offset + headerSize;
        int end = offset + size;
        while (sub + 8 <= end) {
            int type = buf.getShort(sub) & 0xffff;
            int subHeader = buf.getShort(sub + 2) & 0xffff;
            int subSize = buf.getInt(sub + 4);
            if (subSize < 8 || sub + subSize > end) break;
            if (type == 0x0201) { // ResTable_type
                parseTypeChunk(buf, sub, subHeader, packageId,
                        packageName, typeStrings, keyStrings,
                        globalStrings, arsc);
            }
            sub += subSize;
        }
    }

    private static void parseTypeChunk(ByteBuffer buf, int offset,
                                       int headerSize, int packageId,
                                       String packageName,
                                       List<String> typeStrings,
                                       List<String> keyStrings,
                                       List<String> globalStrings,
                                       Arsc arsc) {
        int typeId = buf.get(offset + 8) & 0xff;
        int flags = buf.get(offset + 9) & 0xff;
        int entryCount = buf.getInt(offset + 12);
        int entriesStart = buf.getInt(offset + 16);
        int configSize = offset + 24 <= buf.capacity()
                ? buf.getInt(offset + 20) : 0;
        configSize = Math.max(0,
                Math.min(configSize, headerSize - 20));
        byte[] config = new byte[configSize];
        for (int i = 0; i < configSize; i++) {
            config[i] = buf.get(offset + 20 + i);
        }
        String typeName = typeId - 1 < typeStrings.size()
                ? typeStrings.get(typeId - 1) : "type" + typeId;
        boolean sparse = (flags & 0x01) != 0;
        boolean offset16 = (flags & 0x02) != 0;
        for (int i = 0; i < entryCount; i++) {
            int entryId;
            int entryOffset;
            if (sparse) {
                int at = offset + headerSize + i * 4;
                if (at + 4 > buf.capacity()) break;
                entryId = buf.getShort(at) & 0xffff;
                entryOffset = (buf.getShort(at + 2) & 0xffff) * 4;
            } else if (offset16) {
                int at = offset + headerSize + i * 2;
                if (at + 2 > buf.capacity()) break;
                int raw = buf.getShort(at) & 0xffff;
                if (raw == 0xffff) continue;
                entryId = i;
                entryOffset = raw * 4;
            } else {
                int at = offset + headerSize + i * 4;
                if (at + 4 > buf.capacity()) break;
                int raw = buf.getInt(at);
                if (raw == -1) continue;
                entryId = i;
                entryOffset = raw;
            }
            int at = offset + entriesStart + entryOffset;
            if (at + 8 > buf.capacity()) continue;
            int entryFlags = buf.getShort(at + 2) & 0xffff;
            int keyIndex = buf.getInt(at + 4);
            Entry entry = new Entry();
            entry.packageId = packageId;
            entry.packageName = packageName;
            entry.typeId = typeId;
            entry.typeName = typeName;
            entry.entryId = entryId;
            entry.keyName = stringAt(keyStrings, keyIndex);
            entry.config = config;
            entry.complex = (entryFlags & 0x0001) != 0;
            if (!entry.complex && at + 16 <= buf.capacity()) {
                entry.dataType = buf.get(at + 11) & 0xff;
                entry.data = buf.getInt(at + 12);
                if (entry.dataType == TYPE_STRING) {
                    entry.stringValue = stringAt(globalStrings,
                            entry.data);
                }
            }
            arsc.entries.add(entry);
            if (entry.stringValue != null
                    && entry.stringValue.startsWith("res/")) {
                arsc.byPath.putIfAbsent(entry.stringValue, entry);
            }
            String typeAndName = typeName + "/" + entry.keyName;
            // Prefer the default-config entry for name resolution.
            if (isDefaultConfig(config)
                    || !arsc.idByTypeName.containsKey(typeAndName)) {
                arsc.idByTypeName.put(typeAndName,
                        entry.resourceId());
                arsc.nameById.put(entry.resourceId(),
                        "@" + typeAndName);
            }
        }
    }

    static boolean isDefaultConfig(byte[] config) {
        // mcc/mnc/language/country/orientation/... all zero after
        // the size field means the default configuration.
        for (int i = 4; i < config.length; i++) {
            if (config[i] != 0) return false;
        }
        return true;
    }

    /** One entry to redefine in the overlay arsc. */
    public static final class OverlayEntry {
        public final Entry guest;
        public int dataType;
        public int data;
        public String stringValue;

        public OverlayEntry(Entry guest) {
            this.guest = guest;
            this.dataType = guest.dataType;
            this.data = guest.data;
            this.stringValue = guest.stringValue;
        }
    }

    /**
     * Generate a minimal resources.arsc redefining only the given
     * entries (same IDs/configs as the guest). Registered after
     * the guest APK via addAssetPath, these win resource
     * resolution for their IDs; everything else falls through.
     */
    public static byte[] buildOverlayArsc(
            List<OverlayEntry> overlayEntries, Arsc guest) {
        // Global string pool: string values only.
        List<String> globalStrings = new ArrayList<>();
        Map<String, Integer> globalIndex = new HashMap<>();
        for (OverlayEntry entry : overlayEntries) {
            if (entry.dataType == TYPE_STRING
                    && entry.stringValue != null) {
                intern(globalStrings, globalIndex,
                        entry.stringValue);
            }
        }
        // Group by package, then (typeId, config).
        Map<Integer, List<OverlayEntry>> byPackage =
                new LinkedHashMap<>();
        for (OverlayEntry entry : overlayEntries) {
            byPackage.computeIfAbsent(entry.guest.packageId,
                    k -> new ArrayList<>()).add(entry);
        }
        ByteArrayOutputStream packages = new ByteArrayOutputStream();
        for (Map.Entry<Integer, List<OverlayEntry>> pkg
                : byPackage.entrySet()) {
            byte[] chunk = buildPackageChunk(pkg.getKey(),
                    pkg.getValue(), guest, globalIndex);
            packages.write(chunk, 0, chunk.length);
        }
        byte[] pool = writeStringPool(globalStrings);
        int size = 12 + pool.length + packages.size();
        ByteBuffer header = ByteBuffer.allocate(12)
                .order(ByteOrder.LITTLE_ENDIAN);
        header.putShort((short) 0x0002);
        header.putShort((short) 12);
        header.putInt(size);
        header.putInt(byPackage.size());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(header.array(), 0, 12);
        out.write(pool, 0, pool.length);
        byte[] packageBytes = packages.toByteArray();
        out.write(packageBytes, 0, packageBytes.length);
        return out.toByteArray();
    }

    private static byte[] buildPackageChunk(
            int packageId, List<OverlayEntry> entries, Arsc guest,
            Map<String, Integer> globalIndex) {
        int maxTypeId = 0;
        for (OverlayEntry entry : entries) {
            maxTypeId = Math.max(maxTypeId, entry.guest.typeId);
        }
        Map<Integer, String> guestTypes = guest == null
                ? new HashMap<>()
                : guest.typeNames.getOrDefault(packageId,
                        new HashMap<>());
        List<String> typeStrings = new ArrayList<>();
        for (int typeId = 1; typeId <= maxTypeId; typeId++) {
            String typeName = guestTypes.get(typeId);
            if (typeName == null) {
                for (OverlayEntry entry : entries) {
                    if (entry.guest.typeId == typeId) {
                        typeName = entry.guest.typeName;
                        break;
                    }
                }
            }
            typeStrings.add(typeName == null
                    ? "type" + typeId : typeName);
        }
        List<String> keyStrings = new ArrayList<>();
        Map<String, Integer> keyIndex = new HashMap<>();
        for (OverlayEntry entry : entries) {
            intern(keyStrings, keyIndex, entry.guest.keyName);
        }
        byte[] typePool = writeStringPool(typeStrings);
        byte[] keyPool = writeStringPool(keyStrings);
        // Type spec + type chunks grouped by (typeId, config).
        Map<String, List<OverlayEntry>> byTypeConfig =
                new LinkedHashMap<>();
        for (OverlayEntry entry : entries) {
            String key = entry.guest.typeId + "|"
                    + entry.guest.configKey();
            byTypeConfig.computeIfAbsent(key,
                    k -> new ArrayList<>()).add(entry);
        }
        Set<Integer> specTypes = new LinkedHashSet<>();
        ByteArrayOutputStream chunks = new ByteArrayOutputStream();
        for (List<OverlayEntry> group : byTypeConfig.values()) {
            int typeId = group.get(0).guest.typeId;
            if (specTypes.add(typeId)) {
                int entryCount = 0;
                for (OverlayEntry entry : entries) {
                    if (entry.guest.typeId == typeId) {
                        entryCount = Math.max(entryCount,
                                entry.guest.entryId + 1);
                    }
                }
                byte[] spec = buildTypeSpec(typeId, entryCount);
                chunks.write(spec, 0, spec.length);
            }
            int typeEntryCount = 0;
            for (OverlayEntry entry : entries) {
                if (entry.guest.typeId == typeId) {
                    typeEntryCount = Math.max(typeEntryCount,
                            entry.guest.entryId + 1);
                }
            }
            byte[] typeChunk = buildTypeChunk(group, typeEntryCount,
                    keyIndex, globalIndex);
            chunks.write(typeChunk, 0, typeChunk.length);
        }
        int headerSize = 288;
        int typeStringsOffset = headerSize;
        int keyStringsOffset = typeStringsOffset + typePool.length;
        int chunksOffset = keyStringsOffset + keyPool.length;
        int size = chunksOffset + chunks.size();
        String packageName = entries.isEmpty() ? ""
                : entries.get(0).guest.packageName;
        ByteBuffer header = ByteBuffer.allocate(headerSize)
                .order(ByteOrder.LITTLE_ENDIAN);
        header.putShort((short) 0x0200);
        header.putShort((short) headerSize);
        header.putInt(size);
        header.putInt(packageId);
        for (int i = 0; i < 128; i++) {
            header.putChar(i < packageName.length()
                    ? packageName.charAt(i) : 0);
        }
        header.putInt(typeStringsOffset);
        header.putInt(typeStrings.size()); // lastPublicType
        header.putInt(keyStringsOffset);
        header.putInt(keyStrings.size()); // lastPublicKey
        header.putInt(0); // typeIdOffset
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(header.array(), 0, headerSize);
        out.write(typePool, 0, typePool.length);
        out.write(keyPool, 0, keyPool.length);
        byte[] chunkBytes = chunks.toByteArray();
        out.write(chunkBytes, 0, chunkBytes.length);
        return out.toByteArray();
    }

    private static byte[] buildTypeSpec(int typeId, int entryCount) {
        int size = 16 + entryCount * 4;
        ByteBuffer chunk = ByteBuffer.allocate(size)
                .order(ByteOrder.LITTLE_ENDIAN);
        chunk.putShort((short) 0x0202);
        chunk.putShort((short) 16);
        chunk.putInt(size);
        chunk.put((byte) typeId);
        chunk.put((byte) 0);
        chunk.putShort((short) 0);
        chunk.putInt(entryCount);
        for (int i = 0; i < entryCount; i++) chunk.putInt(0);
        return chunk.array();
    }

    private static byte[] buildTypeChunk(
            List<OverlayEntry> group, int entryCount,
            Map<String, Integer> keyIndex,
            Map<String, Integer> globalIndex) {
        int typeId = group.get(0).guest.typeId;
        byte[] config = group.get(0).guest.config;
        if (config.length == 0) {
            config = new byte[64];
            ByteBuffer.wrap(config).order(ByteOrder.LITTLE_ENDIAN)
                    .putInt(64);
        }
        int headerSize = 20 + config.length;
        int entriesStart = headerSize + entryCount * 4;
        Map<Integer, OverlayEntry> byEntryId = new HashMap<>();
        for (OverlayEntry entry : group) {
            byEntryId.put(entry.guest.entryId, entry);
        }
        ByteArrayOutputStream entriesData =
                new ByteArrayOutputStream();
        int[] offsets = new int[entryCount];
        Arrays.fill(offsets, -1);
        for (int i = 0; i < entryCount; i++) {
            OverlayEntry entry = byEntryId.get(i);
            if (entry == null) continue;
            offsets[i] = entriesData.size();
            ByteBuffer value = ByteBuffer.allocate(16)
                    .order(ByteOrder.LITTLE_ENDIAN);
            value.putShort((short) 8); // entry size
            value.putShort((short) 0); // flags: simple, not public
            value.putInt(keyIndex.get(entry.guest.keyName));
            value.putShort((short) 8); // Res_value size
            value.put((byte) 0);
            value.put((byte) entry.dataType);
            int data = entry.dataType == TYPE_STRING
                    && entry.stringValue != null
                    ? globalIndex.getOrDefault(entry.stringValue, 0)
                    : entry.data;
            value.putInt(data);
            entriesData.write(value.array(), 0, 16);
        }
        int size = entriesStart + entriesData.size();
        ByteBuffer chunk = ByteBuffer.allocate(size)
                .order(ByteOrder.LITTLE_ENDIAN);
        chunk.putShort((short) 0x0201);
        chunk.putShort((short) headerSize);
        chunk.putInt(size);
        chunk.put((byte) typeId);
        chunk.put((byte) 0); // flags: dense offsets
        chunk.putShort((short) 0);
        chunk.putInt(entryCount);
        chunk.putInt(entriesStart);
        chunk.put(config);
        for (int offset : offsets) chunk.putInt(offset);
        chunk.put(entriesData.toByteArray());
        return chunk.array();
    }

    // ---- res/values ---------------------------------------------------------------

    private static final Set<String> SIMPLE_VALUE_TYPES =
            new LinkedHashSet<>(Arrays.asList("string", "color",
                    "dimen", "bool", "integer", "fraction", "id"));

    /** Which value types a values file name conventionally holds. */
    static Set<String> valueTypesForFile(String target) {
        String base = target.substring(target.lastIndexOf('/') + 1)
                .toLowerCase(Locale.ROOT);
        Set<String> types = new LinkedHashSet<>();
        if (base.contains("string")) types.add("string");
        else if (base.contains("color")) types.add("color");
        else if (base.contains("dimen")) types.add("dimen");
        else if (base.contains("bool")) types.add("bool");
        else if (base.contains("integer")) types.add("integer");
        else if (base.contains("fraction")) types.add("fraction");
        else if (base.contains("id")) types.add("id");
        else types.addAll(SIMPLE_VALUE_TYPES);
        return types;
    }

    /**
     * Decode simple values entries to values XML text. Only
     * entries whose config matches the target directory qualifier
     * (res/values = default config) are included. Complex entries
     * (styles/arrays/plurals) are listed as comments and cannot be
     * edited yet.
     */
    public static String decodeValues(Arsc arsc, String target) {
        Set<String> types = valueTypesForFile(target);
        String qualifier = valuesQualifier(target);
        StringBuilder out = new StringBuilder();
        out.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
        out.append("<resources>\n");
        for (Entry entry : arsc.entries) {
            if (!types.contains(entry.typeName)) continue;
            if (!configMatchesQualifier(entry.config, qualifier)) {
                continue;
            }
            if (entry.complex) {
                out.append("    <!-- complex ")
                        .append(entry.typeName).append('/')
                        .append(entry.keyName)
                        .append(" (style/array/plural) not editable"
                                + " yet -->\n");
                continue;
            }
            String value = entry.dataType == TYPE_STRING
                    ? entry.stringValue == null ? ""
                            : entry.stringValue
                    : formatTyped(entry.dataType, entry.data,
                            new ArrayList<>(), arsc);
            if ("id".equals(entry.typeName)) {
                out.append("    <item type=\"id\" name=\"")
                        .append(escape(entry.keyName))
                        .append("\" />\n");
            } else {
                out.append("    <").append(entry.typeName)
                        .append(" name=\"")
                        .append(escape(entry.keyName))
                        .append("\">").append(escape(value))
                        .append("</").append(entry.typeName)
                        .append(">\n");
            }
        }
        out.append("</resources>\n");
        return out.toString();
    }

    private static String valuesQualifier(String target) {
        String path = target.replace('\\', '/');
        int start = path.indexOf("res/values");
        if (start < 0) return "";
        int slash = path.indexOf('/', start + 4);
        String dir = slash < 0 ? path.substring(start + 4)
                : path.substring(start + 4, slash);
        return dir.startsWith("values")
                ? dir.substring("values".length()) : "";
    }

    /**
     * Basic ResTable_config qualifier matching for values dirs:
     * default, night/notnight, land/port, vNN, sw/w/hNNdp,
     * density buckets and language. Unknown qualifiers do not
     * match (entry left untouched, logged by caller as no match).
     */
    static boolean configMatchesQualifier(byte[] config,
                                          String qualifier) {
        if (qualifier == null || qualifier.isEmpty()
                || "-".equals(qualifier)) {
            return isDefaultConfig(config);
        }
        ByteBuffer buf = ByteBuffer.wrap(config)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (String part : qualifier.split("-")) {
            if (part.isEmpty()) continue;
            boolean ok;
            switch (part) {
                case "night":
                    ok = config.length > 29
                            && (buf.get(29) & 0x30) == 0x20;
                    break;
                case "notnight":
                    ok = config.length > 29
                            && (buf.get(29) & 0x30) == 0x10;
                    break;
                case "land":
                    ok = config.length > 12 && buf.get(12) == 2;
                    break;
                case "port":
                    ok = config.length > 12 && buf.get(12) == 1;
                    break;
                case "ldpi":
                    ok = density(config) == 120;
                    break;
                case "mdpi":
                    ok = density(config) == 160;
                    break;
                case "hdpi":
                    ok = density(config) == 240;
                    break;
                case "xhdpi":
                    ok = density(config) == 320;
                    break;
                case "xxhdpi":
                    ok = density(config) == 480;
                    break;
                case "xxxhdpi":
                    ok = density(config) == 640;
                    break;
                default:
                    if (part.matches("v\\d+")) {
                        int sdk = Integer.parseInt(
                                part.substring(1));
                        ok = config.length > 25
                                && (buf.getShort(24) & 0xffff) == sdk;
                    } else if (part.matches("sw\\d+dp")) {
                        ok = config.length > 31
                                && (buf.getShort(30) & 0xffff)
                                        == Integer.parseInt(part
                                                .substring(2,
                                                        part.length()
                                                                - 2));
                    } else if (part.matches("w\\d+dp")) {
                        ok = config.length > 33
                                && (buf.getShort(32) & 0xffff)
                                        == Integer.parseInt(part
                                                .substring(1,
                                                        part.length()
                                                                - 2));
                    } else if (part.matches("h\\d+dp")) {
                        ok = config.length > 35
                                && (buf.getShort(34) & 0xffff)
                                        == Integer.parseInt(part
                                                .substring(1,
                                                        part.length()
                                                                - 2));
                    } else if (part.matches("[a-z]{2,3}")) {
                        ok = part.equals(configLanguage(config));
                    } else {
                        ok = false;
                    }
                    break;
            }
            if (!ok) return false;
        }
        return true;
    }

    private static int density(byte[] config) {
        if (config.length <= 15) return 0;
        return ByteBuffer.wrap(config)
                .order(ByteOrder.LITTLE_ENDIAN)
                .getShort(14) & 0xffff;
    }

    private static String configLanguage(byte[] config) {
        if (config.length <= 9) return "";
        StringBuilder language = new StringBuilder();
        for (int i = 8; i < 10; i++) {
            if (config[i] != 0) language.append((char) config[i]);
        }
        return language.toString();
    }

    /**
     * Turn edited values XML into overlay entries. Only entries
     * that exist in the guest (same type/name/config) and whose
     * value changed are returned; new names are logged and
     * skipped (no resource ID can be allocated for them).
     */
    public static List<OverlayEntry> encodeValues(
            Arsc arsc, String target, String editedXml,
            List<String> log) {
        List<OverlayEntry> result = new ArrayList<>();
        String qualifier = valuesQualifier(target);
        Doc doc = parseText(editedXml);
        if (doc.root == null) return result;
        Set<String> seen = new LinkedHashSet<>();
        for (Object child : doc.root.children) {
            if (!(child instanceof Element)) continue;
            Element element = (Element) child;
            String type = element.name;
            Attr nameAttr = element.attr("name");
            if (nameAttr == null) continue;
            if ("item".equals(type)) {
                Attr typeAttr = element.attr("type");
                if (typeAttr != null) type = typeAttr.text;
            }
            if (!SIMPLE_VALUE_TYPES.contains(type)) {
                if (log != null) {
                    log.add("values <" + element.name + " name=\""
                            + nameAttr.text + "\"> is complex; "
                            + "not editable yet, left untouched");
                }
                continue;
            }
            StringBuilder value = new StringBuilder();
            boolean nested = false;
            for (Object part : element.children) {
                if (part instanceof String) value.append(part);
                else nested = true;
            }
            if (nested) {
                if (log != null) {
                    log.add("values " + type + "/" + nameAttr.text
                            + " has nested markup (xliff/style); "
                            + "left untouched");
                }
                continue;
            }
            String text = value.toString().trim();
            seen.add(type + "/" + nameAttr.text);
            Entry guest = null;
            for (Entry entry : arsc.entries) {
                if (entry.typeName.equals(type)
                        && entry.keyName.equals(nameAttr.text)
                        && !entry.complex
                        && configMatchesQualifier(entry.config,
                                qualifier)) {
                    guest = entry;
                    break;
                }
            }
            if (guest == null) {
                if (log != null) {
                    log.add("values " + type + "/" + nameAttr.text
                            + " not in guest; new resources cannot "
                            + "be created, skipped");
                }
                continue;
            }
            Attr probe = new Attr();
            probe.name = type;
            probe.text = text;
            if ("string".equals(type) && !text.startsWith("@")
                    && !text.startsWith("?")) {
                probe.dataType = TYPE_STRING;
                probe.rawValue = text;
            } else if ("id".equals(type)) {
                continue; // id entries carry no value
            } else {
                typeFromText(probe, arsc, log);
            }
            boolean changed = probe.dataType != guest.dataType
                    || (probe.dataType == TYPE_STRING
                            ? !text.equals(guest.stringValue)
                            : probe.data != guest.data);
            if (!changed) continue;
            OverlayEntry overlay = new OverlayEntry(guest);
            overlay.dataType = probe.dataType;
            overlay.data = probe.data;
            overlay.stringValue = probe.dataType == TYPE_STRING
                    ? text : null;
            result.add(overlay);
        }
        return result;
    }
}
