package dev.originlang.markdown;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OriginLang Markdown Java backend: JSON IR 1.0.0 + 7 core AI tools.
 * `call(name, args)` returns a JSON object; errors use stable domain codes.
 */
public final class MarkdownKit {
    private MarkdownKit() {}

    static final ObjectMapper JSON = new ObjectMapper();
    static final String IR_VERSION = "1.0.0", BACKEND = "java:jackson", FLAVOR_VERSION = "0.31.2";
    static final SecureRandom RNG = new SecureRandom();

    static final Map<String, String[]> ERRORS = Map.ofEntries(
        Map.entry("INVALID_ARGUMENT", new String[]{"检查参数类型、必填项与 oneOf 约束后重试。", "false"}),
        Map.entry("SOURCE_TOO_LARGE", new String[]{"分段读取或调大 maxBytes（不得超过后端上限）。", "false"}),
        Map.entry("PATH_FORBIDDEN", new String[]{"改用工作区内的相对路径，不要传绝对路径或 ..。", "false"}),
        Map.entry("DOC_NOT_FOUND", new String[]{"句柄可能已过期，重新调用 md_parse 获取 docId。", "false"}),
        Map.entry("VERSION_CONFLICT", new String[]{"先 md_query 获取最新 version，再基于新版本重放 patch。", "false"}),
        Map.entry("INVALID_POINTER", new String[]{"指针格式错误，根节点写 /；用 md_query 确认路径。", "false"}),
        Map.entry("NODE_NOT_FOUND", new String[]{"目标节点不存在或已被前序 patch 删除，重新 query。", "false"}),
        Map.entry("PATCH_INVALID", new String[]{"patch 缺少该 op 必填字段，或 value 不是完整 IR 节点。", "false"}),
        Map.entry("PATCH_CONFLICT", new String[]{"patch 之间互相冲突，拆成更小批次重试。", "false"}),
        Map.entry("FLAVOR_UNSUPPORTED", new String[]{"调用 md_list_flavors 查看可用语法风格。", "false"}),
        Map.entry("MAX_NODES_EXCEEDED", new String[]{"IR 被截断，改用 md_query 分块读取。", "false"}),
        Map.entry("UNSAFE_CONTENT", new String[]{"源码含不安全 HTML/链接，先消毒或确认可信来源。", "false"}),
        Map.entry("RATE_LIMITED", new String[]{"稍后重试，并减少返回体积。", "true"}),
        Map.entry("BACKEND_ERROR", new String[]{"后端内部错误，可原样重试一次；仍失败则报告。", "true"})
    );

    public static final class ToolError extends RuntimeException {
        final String code; final String path;
        public ToolError(String code, String message) { this(code, message, null); }
        public ToolError(String code, String message, String path) { super(message); this.code = code; this.path = path; }
        public ObjectNode envelope() {
            String[] h = ERRORS.getOrDefault(code, new String[]{"后端内部错误。", "true"});
            ObjectNode sc = JSON.createObjectNode();
            sc.put("code", code); sc.put("message", getMessage()); sc.put("hint", h[0]);
            sc.put("retryable", Boolean.parseBoolean(h[1]));
            if (path != null) sc.put("path", path);
            ObjectNode e = JSON.createObjectNode(); e.put("isError", true);
            ArrayNode content = e.putArray("content");
            ObjectNode text = content.addObject(); text.put("type", "text"); text.put("text", code + ": " + getMessage());
            e.set("structuredContent", sc);
            return e;
        }
    }
    static void check(boolean cond, String code, String msg) { if (!cond) throw new ToolError(code, msg); }
    static ToolError err(String code, String msg) { return new ToolError(code, msg); }

    // ---------- JSON helpers ----------
    static ObjectNode obj() { return JSON.createObjectNode(); }
    static ObjectNode obj(String... kv) {
        ObjectNode n = JSON.createObjectNode();
        for (int i = 0; i + 1 < kv.length; i += 2) n.put(kv[i], kv[i + 1]);
        return n;
    }
    static ArrayNode arr() { return JSON.createArrayNode(); }
    static String str(JsonNode n) { return n != null && n.isTextual() ? n.asText() : ""; }
    static int lng(JsonNode n) { return n != null && n.isNumber() ? n.intValue() : 0; }
    static boolean bool(JsonNode n, boolean def) { return n != null && n.isBoolean() ? n.booleanValue() : def; }
    static int blen(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }
    static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { throw err("BACKEND_ERROR", e.getMessage()); }
    }
    static ObjectNode point(int line, int col, int off) { return obj().put("line", line).put("column", col).put("offset", off); }
    static ObjectNode pos(ObjectNode s, ObjectNode e) { ObjectNode p = obj(); p.set("start", s); p.set("end", e); return p; }

    static final class Line { final String text; final int offset, line;
        Line(String t, int o, int n) { text = t; offset = o; line = n; }
    }
    static List<Line> linesOf(String source) {
        List<Line> out = new ArrayList<>(); int off = 0;
        String[] parts = source.split("\n", -1);
        for (int i = 0; i < parts.length; i++) { out.add(new Line(parts[i], off, i + 1)); off += blen(parts[i]) + 1; }
        return out;
    }

    // ---------- inline parser ----------
    static final Pattern[] INLINE = {
        Pattern.compile("!\\[([^\\]]*)\\]\\(([^)]*)\\)"),
        Pattern.compile("\\[([^\\]]*)\\]\\(([^)]*)\\)"),
        Pattern.compile("`([^`]+)`"),
        Pattern.compile("\\*\\*([^*]+)\\*\\*"),
        Pattern.compile("~~([^~]+)~~"),
        Pattern.compile("\\*([^*]+)\\*"),
    };
    static final String[] INLINE_KIND = {"image", "link", "inlineCode", "strong", "strikethrough", "emphasis"};
    static final Pattern UNSAFE_SCHEME = Pattern.compile("(?i)^\\s*(?:javascript|vbscript|data|file):");

    static ArrayNode parseInline(String text, int base, int line, int startCol) {
        ArrayNode nodes = JSON.createArrayNode(); int i = 0, bufStart = 0;
        while (i < text.length()) {
            int matched = -1; Matcher m = null;
            for (int k = 0; k < INLINE.length; k++) {
                Matcher mm = INLINE[k].matcher(text); mm.region(i, text.length());
                if (mm.lookingAt()) { matched = k; m = mm; break; }
            }
            if (matched < 0) {
                int cp = text.codePointAt(i); i += Character.charCount(cp); continue;
            }
            int a = m.start(), b = m.end();
            if (i > bufStart) emitText(nodes, text, bufStart, i, base, line, startCol);
            String inner = m.group(1);
            int innerStart = a + m.group().indexOf(inner);
            ArrayNode children = inner.isEmpty() ? arr() : parseInline(inner, base + blen(text.substring(0, innerStart)), line, startCol + innerStart);
            ObjectNode node = obj().put("type", INLINE_KIND[matched]);
            node.set("sourcePos", pos(point(line, startCol + a, base + blen(text.substring(0, a))),
                                      point(line, startCol + b, base + blen(text.substring(0, b)))));
            if (matched == 2 || matched == 0) node.put("value", inner);
            if (matched == 1 || matched == 0) node.putObject("attrs").put("url", m.group(2));
            if (matched == 1 || matched == 3 || matched == 4 || matched == 5) node.set("children", children);
            nodes.add(node);
            i = b; bufStart = b;
        }
        if (bufStart < text.length()) emitText(nodes, text, bufStart, text.length(), base, line, startCol);
        return nodes;
    }
    static void emitText(ArrayNode nodes, String text, int a, int b, int base, int line, int col) {
        ObjectNode n = obj().put("type", "text").put("value", text.substring(a, b));
        n.set("sourcePos", pos(point(line, col + a, base + blen(text.substring(0, a))),
                              point(line, col + b, base + blen(text.substring(0, b)))));
        nodes.add(n);
    }

    // ---------- block parser ----------
    static final Pattern HEADING = Pattern.compile("^(#{1,6})[ \\t]*(.*)$");
    static final Pattern UL = Pattern.compile("^([-*+])[ \\t]+(.*)$");
    static final Pattern OL = Pattern.compile("^(\\d{1,9})[.)][ \\t]+(.*)$");
    static final Pattern TASK = Pattern.compile("^\\[([ xX])\\][ \\t]+(.*)$");
    static final Pattern FENCE = Pattern.compile("^(`{3,}|~{3,})(.*)$");
    static final Pattern THEMATIC = Pattern.compile("^(?:-{3,}|\\*{3,}|_{3,})[ \\t]*$");

    public static ObjectNode parseIR(String source, String flavor) { return parseIR(source, flavor, obj()); }
    public static ObjectNode parseIR(String source, String flavor, JsonNode opts) {
        check(Set.of("CommonMark", "GFM", "MDX").contains(flavor), "FLAVOR_UNSUPPORTED", "unsupported flavor: " + flavor);
        int maxBytes = opts != null && opts.has("maxBytes") ? (int) lng(opts.get("maxBytes")) : 2097152;
        int maxNodes = opts != null && opts.has("maxNodes") ? (int) lng(opts.get("maxNodes")) : 5000;
        check(blen(source) <= maxBytes, "SOURCE_TOO_LARGE", "source is " + blen(source) + " bytes");
        List<Line> lines = linesOf(source);
        ArrayNode nodes = arr();
        int[] idx = {0};

        if (!lines.isEmpty() && lines.get(0).text.trim().equals("---")) {
            int close = -1;
            for (int k = 1; k < lines.size(); k++) if (lines.get(k).text.trim().equals("---")) { close = k; break; }
            if (close > 0) {
                List<String> body = new ArrayList<>();
                for (int k = 1; k < close; k++) body.add(lines.get(k).text);
                ObjectNode n = obj().put("type", "yamlFrontmatter").put("value", String.join("\n", body));
                n.set("sourcePos", pos(point(1, 1, 0), point(close + 1, 4, lines.get(close).offset + 3)));
                nodes.add(n); idx[0] = close + 1;
            }
        }

        while (idx[0] < lines.size()) {
            Line cl = lines.get(idx[0]);
            String raw = cl.text; int off = cl.offset, ln = cl.line;
            if (raw.trim().isEmpty()) { idx[0]++; continue; }

            Matcher fm = FENCE.matcher(raw);
            if (fm.lookingAt()) {
                String fence = fm.group(1), info = fm.group(2).trim();
                List<String> body = new ArrayList<>(); int j = idx[0] + 1;
                String marker = fence.charAt(0) + "";
                marker = marker.repeat(fence.length());
                while (j < lines.size() && !lines.get(j).text.stripLeading().startsWith(marker)) { body.add(lines.get(j).text); j++; }
                String[] parts = info.split("\\s+");
                ObjectNode n = obj().put("type", "codeBlock").put("value", String.join("\n", body));
                ObjectNode a = obj().put("lang", parts[0].isEmpty() ? "" : parts[0])
                        .put("meta", parts.length > 1 ? String.join(" ", Arrays.copyOfRange(parts, 1, parts.length)) : "");
                n.set("attrs", a);
                Line end = lines.get(j - 1);
                n.set("sourcePos", pos(point(ln, 1, off), point(j, 1 + blen(end.text), end.offset + blen(end.text))));
                nodes.add(n); idx[0] = j + 1; continue;
            }

            Matcher hm = HEADING.matcher(raw);
            if (hm.lookingAt()) {
                int lead = hm.group(1).length(); int i = lead;
                while (i < raw.length() && (raw.charAt(i) == ' ' || raw.charAt(i) == '\t')) i++;
                ObjectNode n = obj().put("type", "heading");
                n.set("attrs", obj().put("depth", lead));
                ArrayNode ch = parseInline(raw.substring(i), off + blen(raw.substring(0, i)), ln, 1 + i);
                n.set("children", ch);
                n.set("sourcePos", pos(point(ln, 1, off), point(ln, 1 + blen(raw), off + blen(raw))));
                nodes.add(n); idx[0]++; continue;
            }

            if (THEMATIC.matcher(raw).matches()) {
                ObjectNode n = obj().put("type", "thematicBreak");
                n.set("sourcePos", pos(point(ln, 1, off), point(ln, 1 + blen(raw), off + blen(raw))));
                nodes.add(n); idx[0]++; continue;
            }

            if (raw.stripLeading().startsWith(">")) {
                List<String[]> quoted = new ArrayList<>(); int j = idx[0];
                while (j < lines.size() && lines.get(j).text.stripLeading().startsWith(">")) {
                    String t = lines.get(j).text; int gt = t.indexOf('>') + 1;
                    String content = t.substring(gt).startsWith(" ") ? t.substring(gt + 1) : t.substring(gt);
                    int col = t.length() - content.length();
                    quoted.add(new String[]{content, String.valueOf(lines.get(j).offset + blen(t.substring(0, col))),
                            String.valueOf(lines.get(j).line), String.valueOf(col)});
                    j++;
                }
                ObjectNode n = obj().put("type", "blockquote"); ArrayNode ch = arr();
                for (String[] q : quoted) {
                    if (q[0].trim().isEmpty()) continue;
                    int base = Integer.parseInt(q[1]), line = Integer.parseInt(q[2]), col = Integer.parseInt(q[3]);
                    ObjectNode p = obj().put("type", "paragraph");
                    p.set("sourcePos", pos(point(line, 1 + col, base), point(line, 1 + col + blen(q[0]), base + blen(q[0]))));
                    p.set("children", parseInline(q[0], base, line, 1 + col)); ch.add(p);
                }
                n.set("children", ch);
                Line end = lines.get(j - 1);
                n.set("sourcePos", pos(point(ln, 1, off), point(j, 1 + blen(end.text), end.offset + blen(end.text))));
                nodes.add(n); idx[0] = j; continue;
            }

            Matcher firstUL = UL.matcher(raw), firstOL = OL.matcher(raw);
            boolean ul = firstUL.lookingAt(), ol = firstOL.lookingAt();
            if (ul || ol) {
                ArrayNode items = arr(); ObjectNode lastEnd = null; int j = idx[0];
                while (j < lines.size()) {
                    String t = lines.get(j).text;
                    String content;
                    if (ol) { Matcher m = OL.matcher(t); if (!m.lookingAt()) break; content = m.group(2); }
                    else { Matcher m = UL.matcher(t); if (!m.lookingAt()) break; content = m.group(2); }
                    int cstart = t.length() - content.length();
                    Boolean checked = null;
                    Matcher tm = TASK.matcher(content);
                    if (tm.lookingAt()) {
                        checked = tm.group(1).equalsIgnoreCase("x");
                        cstart += tm.start(2); content = tm.group(2);
                    }
                    ArrayNode child = arr();
                    if (!content.trim().isEmpty()) {
                        ObjectNode p = obj().put("type", "paragraph");
                        p.set("sourcePos", pos(point(lines.get(j).line, 1 + cstart, lines.get(j).offset + blen(t.substring(0, cstart))),
                                               point(lines.get(j).line, 1 + blen(t), lines.get(j).offset + blen(t))));
                        p.set("children", parseInline(content, lines.get(j).offset + blen(t.substring(0, cstart)), lines.get(j).line, 1 + cstart));
                        child.add(p);
                    }
                    ObjectNode item = obj().put("type", "listItem");
                    item.set("sourcePos", pos(point(lines.get(j).line, 1, lines.get(j).offset),
                                              point(lines.get(j).line, 1 + blen(t), lines.get(j).offset + blen(t))));
                    item.set("children", child);
                    if (checked != null) item.putObject("attrs").put("checked", checked);
                    items.add(item);
                    lastEnd = point(lines.get(j).line, 1 + blen(t), lines.get(j).offset + blen(t));
                    j++;
                }
                ObjectNode list = obj().put("type", "list");
                list.putObject("attrs").put("ordered", ol).put("spread", false);
                if (ol) ((ObjectNode) list.get("attrs")).put("start", Integer.parseInt(firstOL.group(1)));
                list.set("sourcePos", pos(point(ln, 1, off), lastEnd == null ? point(ln, 1, off) : lastEnd));
                list.set("children", items);
                nodes.add(list); idx[0] = j; continue;
            }

            List<Line> para = new ArrayList<>(); int j = idx[0];
            while (j < lines.size()) {
                String t = lines.get(j).text;
                if (t.trim().isEmpty()) break;
                if (j > idx[0] && (HEADING.matcher(t).lookingAt() || UL.matcher(t).lookingAt() || OL.matcher(t).lookingAt()
                        || FENCE.matcher(t).lookingAt() || t.stripLeading().startsWith(">"))) break;
                para.add(lines.get(j)); j++;
            }
            Line last = para.get(para.size() - 1);
            ObjectNode p = obj().put("type", "paragraph"); ArrayNode ch = arr();
            for (Line l : para) ch.addAll(parseInline(l.text, l.offset, l.line, 1));
            p.set("children", ch);
            p.set("sourcePos", pos(point(idx[0] + 1, 1, lines.get(idx[0]).offset),
                                   point(last.line, 1 + blen(last.text), last.offset + blen(last.text))));
            nodes.add(p); idx[0] = j;
        }

        ObjectNode root = obj().put("type", "root").put("stableId", "root");
        root.set("children", nodes);
        JsonNode lastSourcePos = nodes.isEmpty() ? null : nodes.get(nodes.size() - 1).get("sourcePos");
        if (lastSourcePos != null) root.set("sourcePos", pos(point(1, 1, 0), (ObjectNode) lastSourcePos.get("end")));
        int[] sid = {0};
        assignIds(root, sid);
        int nodeCount = sid[0] + 1;
        boolean truncated = nodeCount > maxNodes;
        if (truncated) trimTree(root, maxNodes - 1);
        if (opts == null || bool(opts.get("includeSourcePositions"), true) == false) stripPos(root);
        ObjectNode meta = obj().put("flavor", flavor.equals("CommonMark") ? flavor : "GFM+frontmatter")
            .put("flavorVersion", FLAVOR_VERSION).put("backend", BACKEND).put("backendVersion", "1.0.0")
            .put("sourceSha256", sha256(source)).put("sourceBytes", blen(source))
            .put("lineCount", (long) source.split("\n", -1).length - 1).put("nodeCount", nodeCount)
            .put("truncated", truncated).put("hasUnsafeHtml", source.contains("<")).put("supportsRoundTrip", false);
        ObjectNode ir = obj(); ir.put("irVersion", IR_VERSION); ir.set("root", root); ir.set("meta", meta);
        return ir;
    }
    static void assignIds(ObjectNode n, int[] sid) {
        if (!"root".equals(str(n.get("type")))) n.put("stableId", "n" + (++sid[0]));
        JsonNode ch = n.get("children");
        if (ch != null && ch.isArray()) for (JsonNode c : ch) assignIds((ObjectNode) c, sid);
    }
    static void trimTree(ObjectNode n, int budget) {
        JsonNode ch = n.get("children");
        if (ch == null || !ch.isArray()) return;
        ArrayNode kept = arr();
        for (JsonNode c : ch) { if (budget-- > 0) { trimTree((ObjectNode) c, budget); kept.add(c); } }
        n.set("children", kept);
    }
    static void stripPos(ObjectNode n) {
        n.remove("sourcePos"); JsonNode ch = n.get("children");
        if (ch != null && ch.isArray()) for (JsonNode c : ch) stripPos((ObjectNode) c);
    }

    // ---------- navigation ----------
    static List<String> pointerTokens(String p) {
        check(p.isEmpty() || p.startsWith("/"), "INVALID_POINTER", "pointer must start with /: " + p);
        if (p.isEmpty() || p.equals("/")) return List.of();
        List<String> out = new ArrayList<>();
        for (String t : p.substring(1).split("/", -1)) out.add(t.replace("~1", "/").replace("~0", "~"));
        return out;
    }
    static void walkAll(JsonNode n, String ptr, List<Object[]> out) {
        String base = ptr.equals("/") ? "" : ptr;
        JsonNode ch = n.get("children");
        if (ch != null && ch.isArray()) for (int i = 0; i < ch.size(); i++) {
            String cp = base + "/children/" + i;
            out.add(new Object[]{cp, ch.get(i)}); walkAll(ch.get(i), cp, out);
        }
    }
    static List<Object[]> allNodes(JsonNode root) {
        List<Object[]> out = new ArrayList<>(); out.add(new Object[]{"/", root}); walkAll(root, "/", out); return out;
    }
    static JsonNode resolve(JsonNode root, List<String> tokens) {
        JsonNode node = root;
        for (String tok : tokens) {
            if (node instanceof ObjectNode && node.has(tok)) node = node.get(tok);
            else if (node.isArray() && tok.matches("\\d+")) {
                int i = Integer.parseInt(tok);
                check(i >= 0 && i < node.size(), "NODE_NOT_FOUND", "index out of range");
                node = node.get(i);
            } else throw err("NODE_NOT_FOUND", "no child " + tok);
        }
        return node;
    }
    static ObjectNode resolveMut(JsonNode root, List<String> tokens) {
        JsonNode node = root;
        for (String tok : tokens) {
            if (node instanceof ObjectNode && node.has(tok)) node = node.get(tok);
            else if (node.isArray() && tok.matches("\\d+")) {
                int i = Integer.parseInt(tok);
                check(i >= 0 && i < node.size(), "NODE_NOT_FOUND", "index out of range");
                node = node.get(i);
            } else throw err("NODE_NOT_FOUND", "no child " + tok);
        }
        return (ObjectNode) node;
    }
    static ObjectNode clip(JsonNode n, int depth) {
        ObjectNode out = (ObjectNode) n.deepCopy();
        if (depth <= 0) { out.remove("children"); return out; }
        JsonNode ch = out.get("children");
        if (ch != null && ch.isArray()) {
            ArrayNode clipped = arr();
            for (JsonNode c : ch) clipped.add(clip(c, depth - 1));
            out.set("children", clipped);
        }
        return out;
    }

    // ---------- rendering ----------
    static String inlineText(JsonNode n) {
        String t = str(n.get("type"));
        if (t.equals("text") || t.equals("inlineCode") || t.equals("htmlInline")) return str(n.get("value"));
        if (t.equals("break")) return "\n";
        if (t.equals("image")) return "![" + str(n.get("value")) + "](" + str(n.path("attrs").get("url")) + ")";
        StringBuilder sb = new StringBuilder();
        JsonNode ch = n.get("children");
        if (ch != null) for (JsonNode c : ch) sb.append(inlineText(c));
        switch (t) {
            case "link": return "[" + sb + "](" + str(n.path("attrs").get("url")) + ")";
            case "strong": return "**" + sb + "**";
            case "emphasis": return "*" + sb + "*";
            case "strikethrough": return "~~" + sb + "~~";
            default: return sb.toString();
        }
    }
    public static String renderMarkdown(JsonNode ir, boolean preserve, String original) {
        if (preserve && original != null) return original;
        StringBuilder out = new StringBuilder();
        JsonNode children = ir.path("root").path("children");
        if (!children.isArray()) return "";
        for (JsonNode n : children) {
            switch (str(n.get("type"))) {
                case "yamlFrontmatter" -> out.append("---\n").append(str(n.get("value"))).append("\n---\n\n");
                case "heading" -> {
                    int d = Math.max(1, (int) lng(n.path("attrs").get("depth")));
                    out.append("#".repeat(d)).append(' ').append(childText(n)).append("\n\n");
                }
                case "paragraph" -> out.append(childText(n)).append("\n\n");
                case "blockquote" -> {
                    JsonNode ch = n.get("children");
                    if (ch != null) for (JsonNode b : ch) out.append("> ").append(childText(b)).append('\n');
                    out.append('\n');
                }
                case "list" -> {
                    JsonNode items = n.get("children");
                    if (items != null) for (JsonNode it : items) {
                        String prefix = "- ";
                        JsonNode checked = it.path("attrs").get("checked");
                        if (checked != null && checked.isBoolean()) prefix += checked.booleanValue() ? "[x] " : "[ ] ";
                        out.append(prefix);
                        JsonNode ps = it.get("children");
                        if (ps != null) for (JsonNode p : ps) out.append(childText(p));
                        out.append('\n');
                    }
                    out.append('\n');
                }
                case "codeBlock" -> out.append("```").append(str(n.path("attrs").get("lang"))).append('\n')
                        .append(str(n.get("value"))).append("\n```\n\n");
                case "thematicBreak" -> out.append("---\n\n");
                default -> {}
            }
        }
        return out.toString();
    }
    static String childText(JsonNode n) {
        StringBuilder sb = new StringBuilder(); JsonNode ch = n.get("children");
        if (ch != null) for (JsonNode c : ch) sb.append(inlineText(c));
        return sb.toString();
    }
    static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
    static final Pattern UNSAFE_TAG = Pattern.compile("(?i)<\\s*/?\\s*(script|iframe|object|embed|style|link|meta)\\b");
    public static String renderHtml(JsonNode ir, boolean sanitize) {
        StringBuilder out = new StringBuilder();
        JsonNode children = ir.path("root").path("children");
        if (!children.isArray()) return "";
        for (JsonNode n : children) {
            String inner = htmlChildren(n, sanitize);
            switch (str(n.get("type"))) {
                case "yamlFrontmatter" -> {}
                case "heading" -> { int d = Math.max(1, (int) lng(n.path("attrs").get("depth")));
                    out.append("<h").append(d).append('>').append(inner).append("</h").append(d).append(">\n"); }
                case "paragraph" -> out.append("<p>").append(inner).append("</p>\n");
                case "blockquote" -> out.append("<blockquote>").append(inner).append("</blockquote>\n");
                case "list" -> {
                    String tag = bool(n.path("attrs").get("ordered"), false) ? "ol" : "ul";
                    out.append('<').append(tag).append('>');
                    JsonNode items = n.get("children");
                    if (items != null) for (JsonNode it : items) out.append("<li>").append(htmlChildren(it, sanitize)).append("</li>");
                    out.append("</").append(tag).append(">\n");
                }
                case "codeBlock" -> out.append("<pre><code>").append(escapeHtml(str(n.get("value")))).append("</code></pre>\n");
                case "thematicBreak" -> out.append("<hr />\n");
                default -> {}
            }
        }
        return out.toString();
    }
    static String htmlChildren(JsonNode n, boolean sanitize) {
        StringBuilder sb = new StringBuilder(); JsonNode ch = n.get("children");
        if (ch != null) for (JsonNode c : ch) sb.append(inlineHtml(c, sanitize));
        return sb.toString();
    }
    static String inlineHtml(JsonNode n, boolean sanitize) {
        String t = str(n.get("type"));
        if (t.equals("text")) return escapeHtml(str(n.get("value")));
        if (t.equals("inlineCode")) return "<code>" + escapeHtml(str(n.get("value"))) + "</code>";
        if (t.equals("htmlInline")) {
            String v = str(n.get("value"));
            return sanitize && UNSAFE_TAG.matcher(v).find() ? "" : v;
        }
        String inner = htmlChildren(n, sanitize);
        String url = str(n.path("attrs").get("url"));
        if (sanitize && UNSAFE_SCHEME.matcher(url).find()) url = "#";
        return switch (t) {
            case "link" -> "<a href=\"" + escapeHtml(url) + "\">" + inner + "</a>";
            case "image" -> "<img src=\"" + escapeHtml(url) + "\" alt=\"" + escapeHtml(str(n.get("value"))) + "\" />";
            case "strong" -> "<strong>" + inner + "</strong>";
            case "emphasis" -> "<em>" + inner + "</em>";
            case "strikethrough" -> "<del>" + inner + "</del>";
            default -> inner;
        };
    }

    public static String unifiedDiff(String oldText, String newText) {
        List<String> a = Arrays.asList(oldText.split("\n", -1)), b = Arrays.asList(newText.split("\n", -1));
        int n = a.size(), m = b.size();
        if (n * m > 4_000_000) return "--- a/document.md\n+++ b/document.md\n@@ -1 +1 @@\n-(large)\n+(large)\n";
        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) for (int j = m - 1; j >= 0; j--)
            dp[i][j] = a.get(i).equals(b.get(j)) ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
        List<String[]> ops = new ArrayList<>(); int i = 0, j = 0;
        while (i < n && j < m) {
            if (a.get(i).equals(b.get(j))) { ops.add(new String[]{" ", a.get(i++)}); j++; }
            else if (dp[i + 1][j] >= dp[i][j + 1]) ops.add(new String[]{"-", a.get(i++)});
            else ops.add(new String[]{"+", b.get(j++)});
        }
        while (i < n) ops.add(new String[]{"-", a.get(i++)});
        while (j < m) ops.add(new String[]{"+", b.get(j++)});
        boolean changed = ops.stream().anyMatch(o -> !o[0].equals(" "));
        if (!changed) return "";
        StringBuilder out = new StringBuilder("--- a/document.md\n+++ b/document.md\n");
        List<Integer> changes = new ArrayList<>();
        for (int k = 0; k < ops.size(); k++) if (!ops.get(k)[0].equals(" ")) changes.add(k);
        int start = changes.get(0), prev = start; List<int[]> groups = new ArrayList<>();
        for (int k : changes.subList(1, changes.size())) {
            if (k - prev > 7) { groups.add(new int[]{start, prev}); start = k; } prev = k;
        }
        groups.add(new int[]{start, prev});
        for (int[] g : groups) {
            int lo = Math.max(0, g[0] - 3), hi = Math.min(ops.size(), g[1] + 4);
            int os = 1, ns = 1;
            for (int k = 0; k < lo; k++) { if (!ops.get(k)[0].equals("+")) os++; if (!ops.get(k)[0].equals("-")) ns++; }
            int oc = 0, nc = 0;
            for (int k = lo; k < hi; k++) { if (!ops.get(k)[0].equals("+")) oc++; if (!ops.get(k)[0].equals("-")) nc++; }
            out.append("@@ -").append(os).append(',').append(oc).append(" +").append(ns).append(',').append(nc).append(" @@\n");
            for (int k = lo; k < hi; k++) out.append(ops.get(k)[0]).append(ops.get(k)[1]).append('\n');
        }
        return out.toString();
    }

    // ---------- document store ----------
    static final class Doc {
        String source, path; JsonNode ir; int version = 1; long created = System.currentTimeMillis();
        Map<String, long[]> idemAt = new ConcurrentHashMap<>(); Map<String, JsonNode> idemValue = new ConcurrentHashMap<>();
        Doc(String s, JsonNode ir, String p) { source = s; this.ir = ir; path = p; }
    }
    static final Map<String, Doc> STORE = new ConcurrentHashMap<>();
    static final Pattern DOCID = Pattern.compile("^doc_[A-Za-z0-9_-]{8,64}$");
    static final Pattern IDEM = Pattern.compile("^[A-Za-z0-9._-]{8,128}$");

    static Doc getDoc(String id) {
        check(id != null && DOCID.matcher(id).matches(), "DOC_NOT_FOUND", "unknown docId: " + id);
        Doc d = STORE.get(id);
        check(d != null, "DOC_NOT_FOUND", "docId not found: " + id);
        check(System.currentTimeMillis() - d.created < 1_800_000, "DOC_NOT_FOUND", "docId expired");
        return d;
    }
    static void checkVersion(Doc d, JsonNode v) {
        check(v != null && v.canConvertToLong() && v.asLong() >= 1, "INVALID_ARGUMENT", "version must be >= 1");
        check(v.asLong() == d.version, "VERSION_CONFLICT", "expected " + d.version + ", got " + v.asLong());
    }
    static String newDocId() {
        byte[] b = new byte[12]; RNG.nextBytes(b);
        return "doc_" + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
    static String docIdOf(Doc target) {
        for (Map.Entry<String, Doc> e : STORE.entrySet()) if (e.getValue() == target) return e.getKey();
        return "";
    }
    static boolean validPath(String p) {
        return !p.isEmpty() && !p.startsWith("/") && !p.contains("..") && !p.contains("\\")
                && Arrays.stream(p.split("/")).noneMatch(String::isEmpty);
    }
    static JsonNode idempotent(Doc d, String tool, String key, String variant, java.util.function.Supplier<JsonNode> produce) {
        check(key != null && IDEM.matcher(key).matches(), "INVALID_ARGUMENT", "invalid idempotencyKey");
        String ck = tool + ":" + variant + "\u0000" + key;
        long[] at = d.idemAt.get(ck);
        if (at != null && System.currentTimeMillis() - at[0] < 86_400_000) return d.idemValue.get(ck).deepCopy();
        JsonNode value = produce.get().deepCopy();
        d.idemAt.put(ck, new long[]{System.currentTimeMillis()}); d.idemValue.put(ck, value.deepCopy());
        return value;
    }

    // ---------- tools ----------
    public static ObjectNode mdParse(JsonNode args) {
        boolean hasSource = args.has("source"), hasPath = args.has("path");
        check(hasSource ^ hasPath, "INVALID_ARGUMENT", "exactly one of source/path is required");
        String source;
        if (hasPath) {
            String p = str(args.get("path"));
            check(validPath(p), "PATH_FORBIDDEN", "invalid path: " + p);
            try { source = Files.readString(Path.of(p)); }
            catch (Exception e) { throw err("BACKEND_ERROR", "cannot read path: " + e.getMessage()); }
        } else { source = str(args.get("source")); }
        String flavor = args.has("flavor") ? str(args.get("flavor")) : "GFM";
        check(Set.of("CommonMark", "GFM", "MDX").contains(flavor), "FLAVOR_UNSUPPORTED", "unsupported flavor");
        ObjectNode ir = parseIR(source, flavor, args);
        String id = newDocId();
        STORE.put(id, new Doc(source, ir, hasPath ? str(args.get("path")) : null));
        ArrayNode outline = arr();
        JsonNode children = ir.path("root").path("children");
        if (children.isArray()) for (int i = 0; i < children.size(); i++) {
            JsonNode c = children.get(i); String text;
            String ct = str(c.get("type"));
            if (ct.equals("yamlFrontmatter")) text = str(c.get("value"));
            else if (ct.equals("heading")) text = childText(c);
            else continue;
            outline.add(obj().put("pointer", "/children/" + i).put("type", str(c.get("type"))).put("text", text));
            if (outline.size() >= 20) break;
        }
        ObjectNode result = obj().put("docId", id).put("version", 1).put("flavor", flavor)
            .put("flavorVersion", FLAVOR_VERSION).put("backend", BACKEND)
            .put("nodeCount", lng(ir.path("meta").get("nodeCount")))
            .put("sourceBytes", lng(ir.path("meta").get("sourceBytes")))
            .put("truncated", bool(ir.path("meta").get("truncated"), false));
        result.set("outline", outline);
        if (bool(args.get("includeFullIr"), false)) result.set("root", ir.get("root").deepCopy());
        return result;
    }

    public static ObjectNode mdQuery(JsonNode args) {
        Doc d = getDoc(str(args.get("docId"))); checkVersion(d, args.get("version"));
        int modes = 0; for (String k : new String[]{"pointer", "stableId", "type"}) if (args.has(k)) modes++;
        check(modes == 1, "INVALID_ARGUMENT", "exactly one addressing mode");
        int depth = args.has("depth") ? (int) lng(args.get("depth")) : 1;
        int limit = args.has("limit") ? (int) lng(args.get("limit")) : 50;
        check(depth >= 0 && depth <= 10 && limit >= 1 && limit <= 200, "INVALID_ARGUMENT", "depth/limit out of range");
        List<Object[]> all = allNodes(d.ir.get("root"));
        List<Object[]> found = new ArrayList<>();
        if (args.has("pointer")) {
            JsonNode node = resolve(d.ir.get("root"), pointerTokens(str(args.get("pointer"))));
            check(node instanceof ObjectNode && node.has("type"), "INVALID_POINTER", "not an IR node");
            found.add(new Object[]{str(args.get("pointer")), node});
        } else if (args.has("stableId")) {
            for (Object[] nr : all) if (str(((JsonNode) nr[1]).get("stableId")).equals(str(args.get("stableId")))) found.add(nr);
            check(!found.isEmpty(), "NODE_NOT_FOUND", "stableId not found");
        } else {
            JsonNode filter = args.path("filter");
            for (Object[] nr : all) {
                JsonNode n = (JsonNode) nr[1];
                if (!str(n.get("type")).equals(str(args.get("type")))) continue;
                JsonNode attrs = filter.get("attrs");
                boolean ok = true;
                if (attrs != null && attrs.isObject()) {
                    Iterator<String> it = attrs.fieldNames();
                    while (it.hasNext()) { String k = it.next(); if (!n.path("attrs").path(k).equals(attrs.get(k))) ok = false; }
                }
                if (ok && filter.has("textContains") && !n.toString().contains(str(filter.get("textContains")))) ok = false;
                if (ok) found.add(nr);
            }
        }
        int offset = 0;
        if (args.has("cursor")) {
            try { offset = Integer.parseInt(new String(Base64.getUrlDecoder().decode(str(args.get("cursor"))))); }
            catch (Exception e) { throw err("INVALID_ARGUMENT", "invalid cursor"); }
        }
        offset = Math.min(offset, found.size());
        int end = Math.min(offset + limit, found.size());
        ArrayNode matches = arr();
        for (int k = offset; k < end; k++) {
            Object[] nr = found.get(k); JsonNode n = (JsonNode) nr[1];
            ObjectNode m = obj().put("pointer", (String) nr[0]).put("stableId", str(n.get("stableId"))).put("type", str(n.get("type")));
            m.set("node", clip(n, depth)); matches.add(m);
        }
        ObjectNode result = obj().put("total", found.size()).put("truncated", end < found.size());
        result.set("matches", matches);
        if (end < found.size()) result.put("nextCursor", Base64.getUrlEncoder().withoutPadding().encodeToString(String.valueOf(end).getBytes()));
        return result;
    }

    static final Map<String, String[]> REQUIRED = Map.of(
        "insert", new String[]{"position", "value"}, "replace", new String[]{"value"},
        "delete", new String[]{}, "move", new String[]{"anchorPath", "position"}, "setAttrs", new String[]{"attrs"});

    static String[] applyOne(JsonNode root, JsonNode patch) {
        String op = str(patch.get("op")), path = str(patch.get("path"));
        String[] req = REQUIRED.get(op);
        check(req != null, "PATCH_INVALID", "unknown op: " + op);
        check(path.startsWith("/"), "INVALID_POINTER", "invalid path: " + path);
        for (String f : req) check(patch.has(f), "PATCH_INVALID", op + " requires " + f);
        if (op.equals("insert") || op.equals("replace"))
            check(patch.path("value").has("type"), "PATCH_INVALID", "value must be a complete IR node");
        if (op.equals("insert") || op.equals("move"))
            check(Set.of("before", "after", "prepend", "append").contains(str(patch.get("position"))), "PATCH_INVALID", "invalid position");
        List<String> tokens = pointerTokens(path);
        String key = tokens.get(tokens.size() - 1);
        List<String> parentTokens = tokens.subList(0, tokens.size() - 1);
        try {
            JsonNode parent = resolve(root, parentTokens);
            switch (op) {
                case "replace" -> {
                    if (parent.isArray()) ((ArrayNode) parent).set(Integer.parseInt(key), patch.get("value"));
                    else if (parent instanceof ObjectNode) ((ObjectNode) parent).set(key, patch.get("value"));
                    else throw err("NODE_NOT_FOUND", "cannot replace here");
                }
                case "delete" -> {
                    if (parent.isArray()) ((ArrayNode) parent).remove(Integer.parseInt(key));
                    else if (parent instanceof ObjectNode) ((ObjectNode) parent).remove(key);
                    else throw err("NODE_NOT_FOUND", "cannot delete here");
                }
                case "insert" -> {
                    ObjectNode value = (ObjectNode) patch.get("value").deepCopy();
                    if (!value.has("stableId")) value.put("stableId", "p" + newDocId().substring(4, 16));
                    if (Set.of("prepend", "append").contains(str(patch.get("position")))) {
                        ObjectNode container = resolveMut(root, tokens);
                        ArrayNode ch = (ArrayNode) container.path("children");
                        if (str(patch.get("position")).equals("prepend")) ch.insert(0, value); else ch.add(value);
                    } else {
                        ArrayNode arr = (ArrayNode) parent;
                        int i = Integer.parseInt(key) + (str(patch.get("position")).equals("before") ? 0 : 1);
                        arr.insert(i, value);
                    }
                }
                case "move" -> {
                    JsonNode node = resolve(root, tokens).deepCopy();
                    List<String> anchor = pointerTokens(str(patch.get("anchorPath")));
                    String anchorKey = anchor.get(anchor.size() - 1);
                    if (parent.isArray()) ((ArrayNode) parent).remove(Integer.parseInt(key));
                    else if (parent instanceof ObjectNode) ((ObjectNode) parent).remove(key);
                    if (Set.of("prepend", "append").contains(str(patch.get("position")))) {
                        ObjectNode container = resolveMut(root, anchor);
                        ArrayNode ch = (ArrayNode) container.path("children");
                        if (str(patch.get("position")).equals("prepend")) ch.insert(0, node); else ch.add(node);
                    } else {
                        ArrayNode target = (ArrayNode) resolve(root, anchor.subList(0, anchor.size() - 1));
                        int i = Integer.parseInt(anchorKey) + (str(patch.get("position")).equals("before") ? 0 : 1);
                        target.insert(i, node);
                    }
                }
                case "setAttrs" -> {
                    ObjectNode node = resolveMut(root, tokens);
                    ObjectNode attrs = (ObjectNode) node.path("attrs").deepCopy();
                    patch.get("attrs").fields().forEachRemaining(e -> attrs.set(e.getKey(), e.getValue()));
                    node.set("attrs", attrs);
                }
                default -> {}
            }
        } catch (ToolError e) { throw new ToolError(e.code, e.getMessage(), path); }
        return new String[]{op, path};
    }

    public static ObjectNode mdApplyPatch(JsonNode args) {
        Doc d = getDoc(str(args.get("docId"))); checkVersion(d, args.get("version"));
        JsonNode patches = args.get("patches");
        check(patches != null && patches.isArray() && patches.size() >= 1 && patches.size() <= 100,
                "INVALID_ARGUMENT", "patches must have 1..100 items");
        boolean dry = bool(args.get("dryRun"), true);
        String key = str(args.get("idempotencyKey"));
        String variant = dry ? "dry" : "apply";
        return (ObjectNode) idempotent(d, "md_apply_patch", key, variant, () -> {
            ObjectNode draft = (ObjectNode) d.ir.deepCopy();
            ArrayNode changes = arr();
            for (int k = 0; k < patches.size(); k++) {
                JsonNode p = patches.get(k);
                check(p.isObject(), "PATCH_INVALID", "patch " + k + " must be object");
                String[] change = applyOne(draft.get("root"), p);
                ObjectNode c = obj().put("op", change[0]).put("path", change[1]);
                if (!str(p.get("note")).isEmpty()) c.put("note", str(p.get("note")));
                changes.add(c);
            }
            String before = renderMarkdown(d.ir, true, d.source);
            String after = renderMarkdown(draft, false, null);
            int newVersion = dry ? d.version : ++d.version;
            if (!dry) { d.ir = draft; d.source = after; }
            ObjectNode result = obj().put("docId", docIdOf(d)).put("version", newVersion)
                .put("dryRun", dry).put("applied", patches.size()).put("diff", unifiedDiff(before, after))
                .put("preview", trunc(after, 4000)).put("truncated", after.length() > 4000);
            result.set("changes", changes);
            return result;
        });
    }
    static String trunc(String s, int n) { return s.length() <= n ? s : s.substring(0, n); }

    public static ObjectNode mdCommit(JsonNode args) {
        Doc d = getDoc(str(args.get("docId"))); checkVersion(d, args.get("version"));
        String fmt = args.has("format") ? str(args.get("format")) : "markdown";
        check(Set.of("markdown", "html").contains(fmt), "INVALID_ARGUMENT", "invalid format");
        String target = args.has("targetPath") ? str(args.get("targetPath")) : null;
        if (target != null) check(validPath(target), "PATH_FORBIDDEN", "invalid targetPath");
        String key = str(args.get("idempotencyKey"));
        boolean sanitize = bool(args.get("sanitize"), true);
        return (ObjectNode) idempotent(d, "md_commit", key, fmt, () -> {
            String content = fmt.equals("html") ? renderHtml(d.ir, sanitize) : renderMarkdown(d.ir, false, null);
            ObjectNode result = obj().put("docId", docIdOf(d)).put("version", d.version)
                .put("diff", unifiedDiff(d.source, content));
            if (target == null) {
                result.put("content", trunc(content, 20000)).put("truncated", content.length() > 20000);
            } else {
                try { Files.writeString(Path.of(target), content); }
                catch (Exception e) { throw err("BACKEND_ERROR", "cannot write: " + e.getMessage()); }
                result.put("writtenPath", target);
            }
            result.put("bytes", blen(content)).put("sha256", sha256(content));
            return result;
        });
    }

    static final Pattern UNSAFE_HTML = Pattern.compile("(?i)<\\s*/?\\s*(script|iframe|object|embed|style)\\b|on\\w+\\s*=");

    public static ObjectNode mdValidate(JsonNode args) {
        boolean hasDoc = args.has("docId"), hasSource = args.has("source");
        check(hasDoc ^ hasSource, "INVALID_ARGUMENT", "exactly one of docId or source");
        String source; JsonNode ir;
        if (hasDoc) { Doc d = getDoc(str(args.get("docId"))); checkVersion(d, args.get("version")); source = d.source; ir = d.ir; }
        else { source = str(args.get("source")); ir = parseIR(source, args.has("flavor") ? str(args.get("flavor")) : "GFM"); }
        List<String> rules = new ArrayList<>(List.of("syntax", "ir-schema", "unsafe-html", "links"));
        if (args.has("rules")) {
            rules.clear(); for (JsonNode r : args.get("rules")) rules.add(str(r));
        }
        ArrayNode diagnostics = arr();
        java.util.function.BiConsumer<String, String[]> add = (sev, parts) -> {
            ObjectNode d = obj().put("severity", sev).put("code", parts[0]).put("message", parts[1]);
            if (parts.length > 2 && !parts[2].isEmpty()) d.put("pointer", parts[2]);
            if (parts.length > 3 && !parts[3].isEmpty()) d.put("hint", parts[3]);
            diagnostics.add(d);
        };
        if (rules.contains("syntax")) {
            if (source.chars().filter(c -> c == '[').count() % 2 == 1) add.accept("warning", new String[]{"UNBALANCED_DELIMITER", "unclosed link label", "", "检查 [ 是否成对。"});
            if (source.chars().filter(c -> c == '`').count() % 2 == 1) add.accept("warning", new String[]{"UNBALANCED_DELIMITER", "unclosed inline code", "", "检查 ` 是否成对。"});
        }
        if (rules.contains("ir-schema")) {
            for (Object[] nr : allNodes(ir.get("root"))) {
                JsonNode n = (JsonNode) nr[1]; String t = str(n.get("type"));
                if (!t.matches("^[a-zA-Z][a-zA-Z0-9]*$")) add.accept("error", new String[]{"IR_INVALID_TYPE", "invalid node type", (String) nr[0], ""});
                if (t.equals("heading")) {
                    long d = lng(n.path("attrs").get("depth"));
                    if (d < 1 || d > 6) add.accept("error", new String[]{"IR_INVALID_HEADING", "heading.depth must be 1..6", (String) nr[0], "设为 1~6 的整数。"});
                }
            }
        }
        if (rules.contains("unsafe-html") && UNSAFE_HTML.matcher(source).find())
            add.accept("warning", new String[]{"UNSAFE_HTML", "source contains unsafe HTML", "", "消毒 HTML 或确认来源可信。"});
        if (rules.contains("links")) {
            for (Object[] nr : allNodes(ir.get("root"))) {
                JsonNode n = (JsonNode) nr[1];
                if (Set.of("link", "image").contains(str(n.get("type"))) && UNSAFE_SCHEME.matcher(str(n.path("attrs").get("url"))).find())
                    add.accept("error", new String[]{"UNSAFE_LINK", "unsafe link scheme", (String) nr[0], "改用 https/http 链接。"});
            }
        }
        ObjectNode counts = obj().put("error", 0).put("warning", 0).put("info", 0);
        for (JsonNode d : diagnostics) counts.put(str(d.get("severity")), counts.path(str(d.get("severity"))).asInt() + 1);
        return buildValidate(counts, diagnostics);
    }
    static ObjectNode buildValidate(ObjectNode counts, ArrayNode diagnostics) {
        ObjectNode result = obj().put("valid", counts.path("error").asInt() == 0).put("truncated", diagnostics.size() > 200);
        result.set("diagnostics", diagnostics); result.set("counts", counts); return result;
    }

    public static ObjectNode mdRender(JsonNode args) {
        Doc d = getDoc(str(args.get("docId"))); checkVersion(d, args.get("version"));
        String fmt = args.has("format") ? str(args.get("format")) : "markdown";
        check(Set.of("markdown", "html").contains(fmt), "INVALID_ARGUMENT", "invalid format");
        int maxChars = args.has("maxChars") ? (int) lng(args.get("maxChars")) : 20000;
        check(maxChars >= 1 && maxChars <= 200000, "INVALID_ARGUMENT", "maxChars out of range");
        ObjectNode result = obj(); String content;
        if (fmt.equals("markdown")) {
            content = renderMarkdown(d.ir, bool(args.get("preserveFormatting"), true), d.source);
            result.put("format", "markdown");
            if (!bool(d.ir.path("meta").get("supportsRoundTrip"), false))
                result.put("roundTripNote", "该后端不保证无损回写原始空白；规范化输出与原文可能不同。");
        } else {
            content = renderHtml(d.ir, bool(args.get("sanitize"), true));
            result.put("format", "html").put("sanitized", bool(args.get("sanitize"), true));
        }
        return result.put("content", trunc(content, maxChars)).put("truncated", content.length() > maxChars);
    }

    public static ObjectNode mdExtract(JsonNode args) {
        Doc d = getDoc(str(args.get("docId"))); checkVersion(d, args.get("version"));
        String kind = str(args.get("kind"));
        check(Set.of("toc", "links", "frontmatter", "chunk").contains(kind), "INVALID_ARGUMENT", "invalid kind");
        JsonNode opts = args.path("options");
        List<Object[]> all = allNodes(d.ir.get("root"));
        ArrayNode items = arr();
        switch (kind) {
            case "toc" -> {
                int maxDepth = opts.has("maxDepth") ? (int) lng(opts.get("maxDepth")) : 6;
                for (Object[] nr : all) {
                    JsonNode n = (JsonNode) nr[1];
                    if (!str(n.get("type")).equals("heading")) continue;
                    int depth = (int) lng(n.path("attrs").get("depth"));
                    if (depth > maxDepth) continue;
                    items.add(obj().put("depth", depth).put("text", childText(n)).put("pointer", (String) nr[0]));
                }
            }
            case "links" -> {
                Pattern scheme = Pattern.compile("^[a-zA-Z][a-zA-Z0-9+.-]*:");
                for (Object[] nr : all) {
                    JsonNode n = (JsonNode) nr[1];
                    if (!Set.of("link", "image").contains(str(n.get("type")))) continue;
                    String url = str(n.path("attrs").get("url"));
                    boolean internal = !scheme.matcher(url).find();
                    if (bool(opts.get("internalOnly"), false) && !internal) continue;
                    if (opts.has("includeFragments") && !bool(opts.get("includeFragments"), true) && url.startsWith("#")) continue;
                    items.add(obj().put("url", url).put("title", str(n.path("attrs").get("title")))
                            .put("pointer", (String) nr[0]).put("internal", internal));
                }
            }
            case "frontmatter" -> {
                for (Object[] nr : all) {
                    JsonNode n = (JsonNode) nr[1];
                    if (!str(n.get("type")).equals("yamlFrontmatter")) continue;
                    if (str(opts.get("format")).equals("raw")) items.add(obj().put("key", "raw").put("value", str(n.get("value"))));
                    else for (String line : str(n.get("value")).split("\n")) {
                        int i = line.indexOf(':');
                        if (i >= 0) items.add(obj().put("key", line.substring(0, i).trim()).put("value", line.substring(i + 1).trim()));
                    }
                    break;
                }
            }
            case "chunk" -> {
                String text = renderMarkdown(d.ir, false, null);
                if (bool(opts.get("byHeading"), true)) {
                    List<Object[]> heads = all.stream().filter(nr -> str(((JsonNode) nr[1]).get("type")).equals("heading")).toList();
                    for (int i = 0; i < heads.size(); i++) {
                        Object[] h = heads.get(i); JsonNode n = (JsonNode) h[1];
                        int start = (int) lng(n.path("sourcePos").path("start").get("offset"));
                        int end = i + 1 < heads.size() ? (int) lng(((JsonNode) heads.get(i + 1)[1]).path("sourcePos").path("start").get("offset")) : text.length();
                        int maxChars = opts.has("maxChars") ? (int) lng(opts.get("maxChars")) : 4000;
                        end = Math.min(Math.min(end, start + maxChars), text.length());
                        items.add(obj().put("pointer", (String) h[0]).put("heading", childText(n))
                                .put("text", start <= end ? text.substring(start, end) : ""));
                    }
                } else {
                    int maxChars = opts.has("maxChars") ? (int) lng(opts.get("maxChars")) : 4000;
                    int overlap = opts.has("overlapChars") ? (int) lng(opts.get("overlapChars")) : 0;
                    int step = Math.max(1, maxChars - overlap);
                    for (int i = 0; i < text.length(); i += step) items.add(obj().put("pointer", "/").put("heading", "")
                            .put("text", text.substring(i, Math.min(i + maxChars, text.length()))));
                }
            }
            default -> {}
        }
        int total = items.size();
        ObjectNode result = obj().put("kind", kind).put("total", total).put("truncated", total > 50);
        ArrayNode page = arr(); for (int i = 0; i < Math.min(50, total); i++) page.add(items.get(i));
        result.set("items", page);
        return result;
    }

    public static ObjectNode mdListFlavors(JsonNode args) {
        ObjectNode f = obj().put("name", "GFM").put("version", FLAVOR_VERSION).put("backend", BACKEND)
            .put("supportsRoundTrip", false).put("supportsSourcePositions", true);
        ArrayNode exts = arr(); exts.add("frontmatter"); exts.add("tasklist"); exts.add("strikethrough"); exts.add("tables"); f.set("extensions", exts);
        ObjectNode result = obj(); ArrayNode flavors = arr(); flavors.add(f); result.set("flavors", flavors); return result;
    }

    public static JsonNode call(String name, JsonNode args) {
        try {
            return switch (name) {
                case "md_parse" -> mdParse(args); case "md_query" -> mdQuery(args);
                case "md_apply_patch" -> mdApplyPatch(args); case "md_commit" -> mdCommit(args);
                case "md_validate" -> mdValidate(args); case "md_render" -> mdRender(args);
                case "md_extract" -> mdExtract(args); case "md_list_flavors" -> mdListFlavors(args);
                default -> throw err("INVALID_ARGUMENT", "unknown tool: " + name);
            };
        } catch (ToolError e) { return e.envelope(); }
        catch (Exception e) { return err("BACKEND_ERROR", e.getClass().getSimpleName() + ": " + e.getMessage()).envelope(); }
    }
    public static JsonNode call(String name, String argsJson) {
        try { return call(name, argsJson == null ? obj() : JSON.readTree(argsJson)); }
        catch (Exception e) { return err("INVALID_ARGUMENT", "invalid JSON args").envelope(); }
    }

    // Backwards-compatible convenience API.
    public static ObjectNode parse(String source) { return parseIR(source, "GFM"); }
    public static String process(String source) { return renderMarkdown(parse(source), false, null); }
}
