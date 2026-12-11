package digitalzhao.mybatis_sql_dbx_plugin;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 参数识别：静态扫描指定 statement 的 XML，提取其中引用的入参名，
 * 生成值为空（字符串 ""，集合为 [""]）的 JSON 骨架，供 UI 回填到入参框。
 * <p>
 * 识别来源：
 * <ul>
 *   <li>{@code #{...}} / {@code ${...}} 占位符（支持嵌套属性，如 {@code user.name}）</li>
 *   <li>{@code <foreach collection="...">} 集合及 item 字段（生成数组 / 数组元素对象）</li>
 *   <li>{@code <if test="...">} / {@code <when test="...">} 等 OGNL 表达式中的根变量</li>
 *   <li>{@code <include refid="...">} 引用的 {@code <sql>} 片段；
 *       片段内由 include property 替换的 {@code ${name}} 不视为入参</li>
 * </ul>
 * 无法静态求值的表达式（方法调用、静态引用等）会被跳过，不影响其余参数识别。
 */
public final class ParamExtractor {

    /** 占位符：#{...} / ${...} */
    private static final Pattern PLACEHOLDER = Pattern.compile("[#$]\\{([^}]*)\\}");

    /** 属性路径：a / a.b / a.b.c（用于 OGNL 表达式与占位符） */
    private static final Pattern PROPERTY_PATH =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    /** OGNL / Java 关键字与字面量，不作为入参 */
    private static final Set<String> KEYWORDS = new HashSet<String>(Arrays.asList(
            "and", "or", "not", "eq", "neq", "lt", "gt", "lte", "gte", "in",
            "true", "false", "null", "new", "instanceof",
            "mod", "empty", "div", "shl", "shr", "ushr", "band", "bor", "xor",
            "char", "byte", "short", "int", "long", "float", "double", "boolean", "class"));

    /** 常见包名前缀：形如 java.util.ArrayList 的类引用不作为入参 */
    private static final Set<String> PACKAGE_ROOTS = new HashSet<String>(Arrays.asList(
            "java", "javax", "jakarta", "org", "com", "net", "cn"));

    private ParamExtractor() {
    }

    /**
     * 识别 statement 的入参并返回 JSON 骨架（保持 XML 中出现顺序）。
     *
     * @param mapperXml    mapper 全文或片段
     * @param statementId 短 id 或 namespace.id
     */
    public static Map<String, Object> extract(String mapperXml, String statementId) {
        Document doc = parse(mapperXml);
        Element stmt = findStatement(doc, statementId == null ? "" : statementId.trim());
        if (stmt == null) {
            throw new IllegalArgumentException("未找到 statement: " + statementId);
        }
        State state = new State(collectFragments(doc));
        walkChildren(stmt, state, new LinkedHashMap<String, String>(), new HashSet<String>());
        return state.root;
    }

    // ---------------------------------------------------------------- XML

    private static Document parse(String mapperXml) {
        String t = mapperXml == null ? "" : mapperXml.trim();
        t = t.replaceAll("(?i)^<\\?xml[^>]*\\?>", "")
                .replaceAll("(?i)<!DOCTYPE[^>]*>", "")
                .trim();
        if (!t.matches("(?s).*<mapper[\\s>].*")) {
            // 片段：补根元素，与 SqlGenerator.normalizeMapperXml 行为一致
            t = "<mapper namespace=\"PASTED\">\n" + t + "\n</mapper>";
        }
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setValidating(false);
            dbf.setExpandEntityReferences(false);
            try {
                dbf.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            } catch (Exception ignore) {
                // 解析器不支持该 feature 时忽略
            }
            DocumentBuilder db = dbf.newDocumentBuilder();
            return db.parse(new InputSource(new StringReader(t)));
        } catch (Exception e) {
            throw new IllegalArgumentException("解析 mapper 失败: " + rootMessage(e));
        }
    }

    private static Element findStatement(Document doc, String statementId) {
        String ns = doc.getDocumentElement().getAttribute("namespace");
        NodeList all = doc.getElementsByTagName("*");
        for (int i = 0; i < all.getLength(); i++) {
            Element el = (Element) all.item(i);
            if (!isStatementTag(el.getTagName())) {
                continue;
            }
            String id = el.getAttribute("id");
            if (id == null || id.isEmpty()) {
                continue;
            }
            if (id.equals(statementId)
                    || (ns != null && !ns.isEmpty() && (ns + "." + id).equals(statementId))) {
                return el;
            }
        }
        return null;
    }

    private static boolean isStatementTag(String tag) {
        return "select".equals(tag) || "insert".equals(tag)
                || "update".equals(tag) || "delete".equals(tag);
    }

    /** 收集 {@code <sql id>} 片段，同时登记短 id 与 namespace.id 两种引用形式 */
    private static Map<String, Element> collectFragments(Document doc) {
        Map<String, Element> fragments = new LinkedHashMap<String, Element>();
        String ns = doc.getDocumentElement().getAttribute("namespace");
        NodeList list = doc.getElementsByTagName("sql");
        for (int i = 0; i < list.getLength(); i++) {
            Element el = (Element) list.item(i);
            String id = el.getAttribute("id");
            if (id == null || id.isEmpty()) {
                continue;
            }
            fragments.put(id, el);
            if (ns != null && !ns.isEmpty()) {
                fragments.put(ns + "." + id, el);
            }
        }
        return fragments;
    }

    // ---------------------------------------------------------------- 遍历

    private static void walkChildren(Element parent, State st,
                                     Map<String, String> props, Set<String> visiting) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE) {
                walkElement((Element) n, st, props, visiting);
            } else if (n.getNodeType() == Node.TEXT_NODE || n.getNodeType() == Node.CDATA_SECTION_NODE) {
                scanPlaceholders(n.getNodeValue(), st, props);
            }
        }
    }

    private static void walkElement(Element el, State st,
                                    Map<String, String> props, Set<String> visiting) {
        String tag = el.getTagName();
        if ("include".equals(tag)) {
            walkInclude(el, st, props, visiting);
            return;
        }
        if ("bind".equals(tag)) {
            // bind 定义的是派生变量，本身不是入参；其 value 中引用的才是入参
            String name = el.getAttribute("name");
            if (name != null && !name.isEmpty()) {
                st.bound.add(name);
            }
            scanIdentifiers(el.getAttribute("value"), st);
            return;
        }
        String test = el.getAttribute("test");
        if (test != null && !test.isEmpty()) {
            scanIdentifiers(test, st);
        }
        boolean foreach = "foreach".equals(tag);
        if (foreach) {
            String item = el.getAttribute("item");
            st.scopes.addLast(new Scope(
                    item == null || item.isEmpty() ? "item" : item.trim(),
                    el.getAttribute("collection"),
                    el.getAttribute("index")));
            st.addArray(el.getAttribute("collection"));
        }
        walkChildren(el, st, props, visiting);
        if (foreach) {
            st.scopes.removeLast();
        }
    }

    private static void walkInclude(Element include, State st,
                                    Map<String, String> props, Set<String> visiting) {
        String refid = include.getAttribute("refid");
        if (refid == null || refid.isEmpty()) {
            return;
        }
        Element fragment = st.fragments.get(refid.trim());
        if (fragment == null || !visiting.add(refid)) {
            return; // 外部片段（其他 mapper 文件）或循环引用：跳过
        }
        Map<String, String> merged = new LinkedHashMap<String, String>(props);
        NodeList children = include.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if (n.getNodeType() != Node.ELEMENT_NODE || !"property".equals(((Element) n).getTagName())) {
                continue;
            }
            Element p = (Element) n;
            merged.put(p.getAttribute("name"), p.getAttribute("value"));
        }
        try {
            walkChildren(fragment, st, merged, visiting);
        } finally {
            visiting.remove(refid);
        }
    }

    // ---------------------------------------------------------------- 识别规则

    /** 扫描文本节点中的 #{...} / ${...} */
    private static void scanPlaceholders(String text, State st, Map<String, String> props) {
        if (text == null || text.isEmpty()) {
            return;
        }
        Matcher m = PLACEHOLDER.matcher(text);
        while (m.find()) {
            boolean dollar = m.group().charAt(0) == '$';
            String expr = m.group(1).trim();
            int cut = firstIndexOf(expr, ',', ':');
            if (cut >= 0) {
                expr = expr.substring(0, cut).trim(); // #{id,jdbcType=VARCHAR}
            }
            if (expr.isEmpty() || expr.startsWith("_")) {
                continue; // _parameter / _databaseId 为 MyBatis 内置变量
            }
            String root = propertyRoot(expr);
            if (root == null) {
                continue; // 方法调用 / 静态引用等无法拆分
            }
            if (dollar && (props.containsKey(expr) || props.containsKey(root))) {
                continue; // include property 文本替换，不是入参
            }
            st.addPlaceholder(root, expr);
        }
    }

    /** 扫描 OGNL 表达式（test / bind value）中的变量 */
    private static void scanIdentifiers(String expr, State st) {
        if (expr == null || expr.isEmpty()) {
            return;
        }
        // 移除字符串字面量，避免把 'xxx' 里的词当作变量
        String s = expr.replaceAll("'([^']|'')*'", " ").replaceAll("\"([^\"]|\"\")*\"", " ");
        Matcher m = PROPERTY_PATH.matcher(s);
        while (m.find()) {
            int start = m.start();
            int end = m.end();
            if (start > 0) {
                char prev = s.charAt(start - 1);
                if (prev == '.' || prev == '@') {
                    continue; // 属性访问 / 静态引用的一部分
                }
                if (precededByNew(s, start)) {
                    continue;
                }
            }
            String path = m.group();
            if (end < s.length() && s.charAt(end) == '(') {
                // 方法调用：name.length() → 参数 name；size() → 跳过
                int dot = path.lastIndexOf('.');
                if (dot < 0) {
                    continue;
                }
                path = path.substring(0, dot);
            }
            String root = propertyRoot(path);
            if (root == null || st.bound.contains(root)) {
                continue;
            }
            String lower = root.toLowerCase(Locale.ROOT);
            if (KEYWORDS.contains(lower) || PACKAGE_ROOTS.contains(lower)) {
                continue;
            }
            if (st.findScope(root) != null) {
                continue; // foreach 的 item / index 变量不是外部入参
            }
            st.putPath(path);
        }
    }

    /** 判断标识符前是否为 new（类名引用） */
    private static boolean precededByNew(String s, int start) {
        int i = start - 1;
        while (i >= 0 && Character.isWhitespace(s.charAt(i))) {
            i--;
        }
        int end = i + 1;
        while (i >= 0 && Character.isJavaIdentifierPart(s.charAt(i))) {
            i--;
        }
        return end > i + 1 && "new".equalsIgnoreCase(s.substring(i + 1, end));
    }

    /** 取属性表达式根名；含方法调用 / 非属性字符时返回 null */
    private static String propertyRoot(String expr) {
        if (expr == null) {
            return null;
        }
        String e = expr.replaceAll("\\[[^\\]]*\\]", "").trim();
        if (!PROPERTY_PATH.matcher(e).matches()) {
            return null;
        }
        int dot = e.indexOf('.');
        return dot < 0 ? e : e.substring(0, dot);
    }

    private static int firstIndexOf(String s, char a, char b) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == a || c == b) {
                return i;
            }
        }
        return -1;
    }

    private static String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        String m = cur.getMessage();
        return m == null || m.isEmpty() ? cur.toString() : m;
    }

    // ---------------------------------------------------------------- 骨架构建

    /** foreach 作用域：collection 为集合路径，item/index 为循环变量名 */
    private static final class Scope {
        final String item;
        final String collection;
        final String index;

        Scope(String item, String collection, String index) {
            this.item = item == null ? "" : item.trim();
            this.collection = collection == null ? "" : collection.trim();
            this.index = index == null ? "" : index.trim();
        }
    }

    private static final class State {
        final Map<String, Element> fragments;
        final Map<String, Object> root = new LinkedHashMap<String, Object>();
        final Deque<Scope> scopes = new ArrayDeque<Scope>();
        final Set<String> bound = new HashSet<String>();

        State(Map<String, Element> fragments) {
            this.fragments = fragments;
        }

        /** 由内向外查找匹配的 foreach 作用域 */
        Scope findScope(String name) {
            if (name == null || name.isEmpty()) {
                return null;
            }
            for (Iterator<Scope> it = scopes.descendingIterator(); it.hasNext(); ) {
                Scope s = it.next();
                if (name.equals(s.item) || name.equals(s.index)) {
                    return s;
                }
            }
            return null;
        }

        void addArray(String collection) {
            arrayAt(root, collection);
        }

        /** item 变量在占位符中的写法：item → 集合元素本身；item.field → 元素字段 */
        void addPlaceholder(String rootName, String expr) {
            Scope scope = findScope(rootName);
            if (scope == null) {
                ParamExtractor.putPath(root, expr);
                return;
            }
            if (rootName.equals(scope.index)) {
                return; // #{index} 等循环下标不是入参
            }
            String rest = expr.substring(rootName.length());
            if (rest.startsWith(".")) {
                rest = rest.substring(1);
            } else {
                rest = "";
            }
            rest = rest.replaceAll("\\[[^\\]]*\\]", "");
            if (rest.isEmpty()) {
                addArray(scope.collection); // 元素为标量：集合值保持 [""]
                return;
            }
            List<Object> arr = arrayAt(root, scope.collection);
            if (arr == null) {
                return;
            }
            Object first = arr.get(0);
            if (!(first instanceof Map)) {
                Map<String, Object> obj = new LinkedHashMap<String, Object>();
                arr.set(0, obj);
                first = obj;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> obj = (Map<String, Object>) first;
            ParamExtractor.putPath(obj, rest);
        }

        void putPath(String path) {
            ParamExtractor.putPath(root, path);
        }
    }

    /** 按点分路径写入嵌套 Map，叶子默认空字符串 */
    private static void putPath(Map<String, Object> root, String path) {
        String[] segs = splitPath(path);
        if (segs == null) {
            return;
        }
        Map<String, Object> parent = mapAt(root, segs, segs.length - 1);
        String leaf = segs[segs.length - 1];
        if (!parent.containsKey(leaf)) {
            parent.put(leaf, "");
        }
    }

    /** 按点分路径写入数组，默认值为 [""]，已存在则复用 */
    @SuppressWarnings("unchecked")
    private static List<Object> arrayAt(Map<String, Object> root, String path) {
        String[] segs = splitPath(path);
        if (segs == null) {
            return null;
        }
        Map<String, Object> parent = mapAt(root, segs, segs.length - 1);
        String leaf = segs[segs.length - 1];
        Object v = parent.get(leaf);
        if (v instanceof List) {
            return (List<Object>) v;
        }
        List<Object> list = new ArrayList<Object>();
        list.add("");
        parent.put(leaf, list);
        return list;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapAt(Map<String, Object> root, String[] segs, int count) {
        Map<String, Object> cur = root;
        for (int i = 0; i < count; i++) {
            Object v = cur.get(segs[i]);
            if (!(v instanceof Map)) {
                Map<String, Object> child = new LinkedHashMap<String, Object>();
                cur.put(segs[i], child);
                v = child;
            }
            cur = (Map<String, Object>) v;
        }
        return cur;
    }

    private static String[] splitPath(String path) {
        String p = path == null ? "" : path.replaceAll("\\[[^\\]]*\\]", "").trim();
        if (!PROPERTY_PATH.matcher(p).matches()) {
            return null;
        }
        return p.split("\\.");
    }
}
