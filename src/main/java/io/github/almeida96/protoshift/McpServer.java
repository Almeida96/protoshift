package io.github.almeida96.protoshift;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A single MCP connection. The caller owns both streams. */
public final class McpServer {
    static final int MAX_FRAME_BYTES = 64 * 1024;
    private static final String PROTOCOL = "2025-11-25";
    private static final Set<String> SUPPORTED = Set.of(PROTOCOL, "2025-06-18", "2025-03-26");
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(48).maxTokenCount(8192).build())
            .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final SchemaDiff.Report report;
    private enum State { NEW, INITIALIZING, READY }
    private State state = State.NEW;
    private String negotiatedVersion;

    private McpServer(SchemaDiff.Report report) { this.report = report; }

    public static void run(SchemaDiff.Report report, InputStream in, OutputStream out) throws IOException {
        McpServer server = new McpServer(report);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        boolean oversized = false;
        int count;
        while ((count = in.read(buffer)) != -1) {
            int start = 0;
            for (int i = 0; i <= count; i++) {
                if (i < count && buffer[i] != '\n') continue;
                int length = i - start;
                if (length > MAX_FRAME_BYTES - frame.size()) oversized = true;
                if (!oversized) frame.write(buffer, start, length);
                if (i < count) {
                    server.handleFrame(frame, oversized, out);
                    frame.reset();
                    oversized = false;
                    start = i + 1;
                }
            }
        }
        if (oversized || frame.size() > 0) server.handleFrame(frame, oversized, out);
    }

    private void handleFrame(ByteArrayOutputStream frame, boolean oversized, OutputStream out) throws IOException {
        JsonNode response;
        if (oversized) {
            response = error(null, -32700, "Message exceeds the 64 KiB input limit.");
        } else {
            try {
                String line = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(frame.toByteArray())).toString();
                response = dispatch(JSON.readTree(line));
            } catch (CharacterCodingException | JsonProcessingException ex) {
                response = error(null, -32700, "Expected one UTF-8 JSON object per line.");
            }
        }
        if (response != null) {
            out.write(JSON.writeValueAsBytes(response));
            out.write('\n');
            out.flush();
        }
    }

    private JsonNode dispatch(JsonNode message) throws JsonProcessingException {
        if (message == null || !message.isObject() || !"2.0".equals(message.path("jsonrpc").textValue())
                || !message.path("method").isTextual()) {
            return error(null, -32600, "Invalid JSON-RPC request.");
        }
        JsonNode id = message.get("id");
        JsonNode params = message.path("params");
        String method = message.get("method").textValue();
        if (id == null) {
            if (state == State.INITIALIZING && "notifications/initialized".equals(method)
                    && (params.isMissingNode() || params.isObject())) state = State.READY;
            return null;
        }
        if (!id.isTextual() && !id.isIntegralNumber()) return error(null, -32600, "Invalid request ID.");
        if (!params.isMissingNode() && !params.isObject()) return error(id, -32602, "Expected object parameters.");
        if (method.equals("initialize")) return initialize(id, params);
        if (method.equals("ping")) return result(id, JSON.createObjectNode());
        if (state != State.READY) return error(id, -32600, "Complete MCP initialization first.");
        return switch (method) {
            case "tools/list" -> result(id, Map.of("tools", tools()));
            case "tools/call" -> callTool(id, params);
            default -> error(id, -32601, "Unknown method.");
        };
    }

    private JsonNode initialize(JsonNode id, JsonNode params) {
        if (state != State.NEW) return error(id, -32600, "Already initialized.");
        JsonNode client = params.path("clientInfo");
        if (!params.path("protocolVersion").isTextual() || !params.path("capabilities").isObject()
                || !client.path("name").isTextual() || !client.path("version").isTextual()) {
            return error(id, -32602, "initialize requires protocolVersion, capabilities and clientInfo.");
        }
        String requested = params.get("protocolVersion").textValue();
        negotiatedVersion = SUPPORTED.contains(requested) ? requested : PROTOCOL;
        state = State.INITIALIZING;
        return result(id, Map.of(
                "protocolVersion", negotiatedVersion,
                "serverInfo", Map.of("name", "protoshift", "version", "0.1.0"),
                "capabilities", Map.of("tools", Map.of())));
    }

    private static List<Map<String, Object>> tools() {
        var summary = tool("schema_summary", "Count findings for the configured baseline and candidate descriptors.", Map.of());
        var changes = tool("list_changes", "Read a page of changes, optionally filtered by severity or subject prefix.", Map.of(
                "severity", Map.of("type", "string", "enum", List.of("BREAKING", "REVIEW", "INFO")),
                "subjectPrefix", Map.of("type", "string", "maxLength", 512),
                "offset", Map.of("type", "integer", "minimum", 0, "default", 0),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", 100, "default", 20)));
        return List.of(summary, changes);
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> properties) {
        return Map.of("name", name, "description", description,
                "annotations", Map.of("readOnlyHint", true, "destructiveHint", false, "openWorldHint", false, "idempotentHint", true),
                "inputSchema", Map.of("type", "object", "additionalProperties", false, "properties", properties));
    }

    private JsonNode callTool(JsonNode id, JsonNode params) throws JsonProcessingException {
        String name = params.path("name").asText("");
        if (!Set.of("schema_summary", "list_changes").contains(name)) return error(id, -32602, "Unknown tool.");
        JsonNode args = params.has("arguments") ? params.get("arguments") : JSON.createObjectNode();
        try {
            if (!args.isObject()) throw new IllegalArgumentException("Expected an arguments object.");
            Set<String> allowed = name.equals("schema_summary") ? Set.of() : Set.of("severity", "subjectPrefix", "offset", "limit");
            for (var names = args.fieldNames(); names.hasNext();) {
                if (!allowed.contains(names.next())) throw new IllegalArgumentException("Unknown tool argument.");
            }
            Object payload = name.equals("schema_summary")
                    ? Map.of("direction", report.direction(), "breaking", report.breaking(), "review", report.review(), "info", report.info())
                    : page(args);
            ObjectNode response = toolResult(JSON.writeValueAsString(payload), false);
            if (!"2025-03-26".equals(negotiatedVersion)) response.set("structuredContent", JSON.valueToTree(payload));
            return envelope(id).set("result", response);
        } catch (IllegalArgumentException ex) {
            return result(id, toolResult(ex.getMessage(), true));
        }
    }

    private ObjectNode page(JsonNode args) {
        String severity = text(args, "severity");
        if (args.has("severity") && !Set.of("BREAKING", "REVIEW", "INFO").contains(severity))
            throw new IllegalArgumentException("severity must be BREAKING, REVIEW or INFO.");
        String prefix = text(args, "subjectPrefix");
        int offset = (int) integer(args, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = (int) integer(args, "limit", 20, 1, 100);
        var matches = report.findings().stream()
                .filter(f -> severity.isEmpty() || f.severity().equals(severity))
                .filter(f -> f.subject().startsWith(prefix))
                .toList();
        int from = Math.min(offset, matches.size());
        int end = from + Math.min(limit, matches.size() - from);
        ObjectNode page = JSON.createObjectNode().put("total", matches.size()).put("offset", offset);
        if (end < matches.size()) page.put("nextOffset", end); else page.putNull("nextOffset");
        page.set("findings", JSON.valueToTree(matches.subList(from, end)));
        return page;
    }

    private static String text(JsonNode args, String name) {
        if (!args.has(name)) return "";
        JsonNode value = args.get(name);
        if (!value.isTextual() || value.textValue().length() > 512) throw new IllegalArgumentException(name + " must be a string of up to 512 characters.");
        return value.textValue();
    }

    private static long integer(JsonNode args, String name, int fallback, long min, long max) {
        JsonNode value = args.get(name);
        if (value == null) return fallback;
        if (!value.isIntegralNumber() || !value.canConvertToLong()
                || value.longValue() < min || value.longValue() > max) {
            throw new IllegalArgumentException(name + " must be an integer in [" + min + ", " + max + "].");
        }
        return value.longValue();
    }

    private static ObjectNode toolResult(String text, boolean isError) {
        ObjectNode result = JSON.createObjectNode().put("isError", isError);
        result.putArray("content").addObject().put("type", "text").put("text", text);
        return result;
    }

    private static ObjectNode envelope(JsonNode id) {
        ObjectNode message = JSON.createObjectNode().put("jsonrpc", "2.0");
        message.set("id", id);
        return message;
    }

    private static JsonNode result(JsonNode id, Object value) {
        return envelope(id).set("result", JSON.valueToTree(value));
    }

    private static JsonNode error(JsonNode id, int code, String description) {
        return envelope(id).set("error", JSON.createObjectNode().put("code", code).put("message", description));
    }
}
