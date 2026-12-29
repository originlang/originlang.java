package dev.originlang.json;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;

/**
 * OriginLang JSON — Java backend: parse / stringify / JSON Pointer (RFC 6901).
 */
public final class JsonKit {
    private JsonKit() {}

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static final ObjectWriter PRETTY_WRITER = createPrettyWriter();

    private static ObjectWriter createPrettyWriter() {
        DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
        DefaultPrettyPrinter printer = new DefaultPrettyPrinter()
                .withObjectIndenter(indenter)
                .withArrayIndenter(indenter);
        return MAPPER.writer(printer);
    }

    /** Parses JSON text into a tree; throws on empty input, trailing tokens, or syntax errors. */
    public static JsonNode parse(String text) throws JsonProcessingException {
        if (text == null || text.trim().isEmpty()) {
            throw new JsonParseException((JsonParser) null, "JSON input is empty");
        }
        JsonNode node = MAPPER.readTree(text);
        if (node == null || node.isMissingNode()) {
            throw new JsonParseException((JsonParser) null, "JSON input is empty");
        }
        return node;
    }

    /** Compact JSON without extra whitespace. */
    public static String stringify(JsonNode value) throws JsonProcessingException {
        return MAPPER.writeValueAsString(value);
    }

    /** Pretty JSON: 2-space indentation, newline separated. */
    public static String stringifyPretty(JsonNode value) throws JsonProcessingException {
        return PRETTY_WRITER.writeValueAsString(value);
    }

    /** True only when the whole input is a single valid JSON value. */
    public static boolean isValid(String text) {
        try {
            parse(text);
            return true;
        } catch (JsonProcessingException e) {
            return false;
        }
    }

    /** Resolves an RFC 6901 JSON Pointer; returns null when missing or malformed. */
    public static JsonNode pointerGet(JsonNode value, String pointer) {
        if (value == null || pointer == null) return null;
        if (pointer.isEmpty()) return value;
        if (pointer.charAt(0) != '/') return null;

        JsonNode current = value;
        for (String raw : pointer.substring(1).split("/", -1)) {
            if (!validEscape(raw)) return null;
            String token = raw.replace("~1", "/").replace("~0", "~");
            if (current.isObject()) {
                current = current.get(token);
                if (current == null) return null;
            } else if (current.isArray()) {
                int index = arrayIndex(token);
                if (index < 0 || index >= current.size()) return null;
                current = current.get(index);
            } else {
                return null;
            }
        }
        return current;
    }

    private static int arrayIndex(String token) {
        if (token.isEmpty()) return -1;
        if (token.equals("0")) return 0;
        if (token.charAt(0) < '1' || token.charAt(0) > '9') return -1;
        for (int i = 1; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < '0' || c > '9') return -1;
        }
        try {
            return Integer.parseInt(token);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static boolean validEscape(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) == '~') {
                if (i + 1 >= raw.length()) return false;
                char next = raw.charAt(i + 1);
                if (next != '0' && next != '1') return false;
                i++;
            }
        }
        return true;
    }
}
