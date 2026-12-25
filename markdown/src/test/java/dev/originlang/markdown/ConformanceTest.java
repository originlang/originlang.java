package dev.originlang.markdown;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import static org.junit.jupiter.api.Assertions.*;

class ConformanceTest {
    JsonNode ex() throws Exception {
        return MarkdownKit.JSON.readTree(Files.readString(Path.of("spec/example.json")));
    }
    String sha(String s) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(s.getBytes())) sb.append(String.format("%02x", b));
        return sb.toString();
    }
    void normalize(ObjectNode n) {
        if (!"root".equals(MarkdownKit.str(n.get("type")))) n.remove("stableId");
        JsonNode ch = n.get("children");
        if (ch != null) for (JsonNode c : ch) normalize((ObjectNode) c);
    }

    @Test void exampleIr() throws Exception {
        JsonNode e = ex(); String source = MarkdownKit.str(e.get("source"));
        JsonNode ir = MarkdownKit.parseIR(source, "GFM");
        ObjectNode actual = (ObjectNode) ir.get("root").deepCopy();
        ObjectNode expected = (ObjectNode) e.at("/ir/root").deepCopy();
        normalize(actual); normalize(expected);
        assertEquals(expected, actual);
        assertEquals(e.at("/ir/meta/sourceSha256").asText(), ir.at("/meta/sourceSha256").asText());
        assertEquals(15, ir.at("/meta/nodeCount").asInt());
        assertEquals(sha(source), ir.at("/meta/sourceSha256").asText());
    }

    @Test void toolChain() throws Exception {
        String source = MarkdownKit.str(ex().get("source"));
        JsonNode parsed = MarkdownKit.call("md_parse", MarkdownKit.obj().put("source", source).put("flavor", "GFM"));
        assertTrue(!parsed.has("isError"), parsed.toString());
        assertEquals(15, parsed.at("/nodeCount").asInt());
        String id = parsed.at("/docId").asText(); int ver = parsed.at("/version").asInt();
        JsonNode q = MarkdownKit.call("md_query", MarkdownKit.obj().put("docId", id).put("version", ver)
                .put("pointer", "/children/1").put("depth", 1));
        assertTrue(!q.has("isError"), q.toString());
        assertEquals(1, q.at("/matches/0/node/attrs/depth").asInt());

        ObjectNode patch = MarkdownKit.obj().put("docId", id).put("version", ver).put("dryRun", true)
                .put("idempotencyKey", "example-20261212-0001");
        ArrayNode patches = patch.putArray("patches");
        ObjectNode p1 = patches.addObject().put("op", "setAttrs").put("path", "/children/1");
        p1.putObject("attrs").put("depth", 2);
        ObjectNode ins = patches.addObject().put("op", "insert").put("path", "/children/2").put("position", "append");
        ObjectNode val = ins.putObject("value").put("type", "paragraph");
        val.putArray("children").addObject().put("type", "text").put("value", "Appended.");

        JsonNode dry = MarkdownKit.call("md_apply_patch", patch);
        assertTrue(!dry.has("isError"), dry.toString());
        assertEquals(ver, dry.at("/version").asInt());
        assertEquals(2, dry.at("/applied").asInt());
        assertTrue(dry.at("/diff").asText().contains("@@"));
        assertTrue(dry.at("/preview").asText().contains("## Hello"));
        assertEquals(dry, MarkdownKit.call("md_apply_patch", patch));

        ((ObjectNode) patch).put("dryRun", false);
        JsonNode applied = MarkdownKit.call("md_apply_patch", patch);
        assertTrue(!applied.has("isError"), applied.toString());
        assertEquals(ver + 1, applied.at("/version").asInt());

        for (String kind : new String[]{"toc", "links", "frontmatter", "chunk"}) {
            JsonNode r = MarkdownKit.call("md_extract", MarkdownKit.obj().put("docId", id).put("version", ver + 1).put("kind", kind));
            assertTrue(!r.has("isError"), kind + r.toString());
        }
        JsonNode v = MarkdownKit.call("md_validate", MarkdownKit.obj().put("docId", id).put("version", ver + 1));
        assertTrue(v.at("/valid").asBoolean(), v.toString());
        JsonNode md = MarkdownKit.call("md_render", MarkdownKit.obj().put("docId", id).put("version", ver + 1).put("format", "markdown"));
        assertTrue(md.at("/content").asText().contains("## Hello"));
        JsonNode html = MarkdownKit.call("md_render", MarkdownKit.obj().put("docId", id).put("version", ver + 1).put("format", "html"));
        assertTrue(html.at("/content").asText().contains("<h2>Hello</h2>"));
        JsonNode c = MarkdownKit.call("md_commit", MarkdownKit.obj().put("docId", id).put("version", ver + 1)
                .put("idempotencyKey", "commit-20261212-0001"));
        assertTrue(!c.has("isError"), c.toString());
        assertEquals(sha(c.at("/content").asText()), c.at("/sha256").asText());
    }

    @Test void errors() throws Exception {
        String source = MarkdownKit.str(ex().get("source"));
        String id = MarkdownKit.call("md_parse", MarkdownKit.obj().put("source", source)).at("/docId").asText();
        Object[][] cases = {
            {MarkdownKit.call("md_parse", MarkdownKit.obj().put("source", "").put("path", "a.md")), "INVALID_ARGUMENT"},
            {MarkdownKit.call("md_parse", MarkdownKit.obj().put("path", "../secret.md")), "PATH_FORBIDDEN"},
            {MarkdownKit.call("md_query", MarkdownKit.obj().put("docId", "doc_00000000").put("version", 1).put("type", "heading")), "DOC_NOT_FOUND"},
            {MarkdownKit.call("md_query", MarkdownKit.obj().put("docId", id).put("version", 99).put("type", "heading")), "VERSION_CONFLICT"},
            {MarkdownKit.call("md_query", MarkdownKit.obj().put("docId", id).put("version", 1).put("pointer", "children/0")), "INVALID_POINTER"},
            {MarkdownKit.call("md_query", MarkdownKit.obj().put("docId", id).put("version", 1).put("stableId", "missing")), "NODE_NOT_FOUND"},
        };
        for (Object[] c : cases) {
            JsonNode r = (JsonNode) c[0];
            assertTrue(r.at("/isError").asBoolean(), r.toString());
            assertEquals(c[1], r.at("/structuredContent/code").asText(), r.toString());
            assertFalse(r.at("/structuredContent/hint").asText().isEmpty());
        }
    }
}
