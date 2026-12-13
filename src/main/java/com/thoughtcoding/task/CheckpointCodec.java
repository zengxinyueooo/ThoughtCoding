package com.thoughtcoding.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;

import static com.thoughtcoding.task.SqliteTaskStore.JSON;

/**
 * On-disk format 2 stores the complete control state plus two list suffixes.
 * Only committed prefix fingerprints are cached. A miss simply writes an anchor.
 * Historical format 1 rows remain self-contained and are never rewritten.
 */
final class CheckpointCodec {
    static final int INTERVAL = 32;
    private static final int INLINE_LIMIT = 1024;
    private static final List<String> LISTS = List.of("messages", "invocations");
    private static final String END = "\n</tool_output>";

    record Index(String task, long version, Map<String, List<String>> hashes) {}
    record Encoded(String json, Index index) {}

    private final Map<String, Index> recent = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<String, Index> oldest) {
                    return size() > 16;
                }
            });

    void committed(Index index) {
        recent.put(index.task(), index);
    }

    Encoded encode(Connection connection, ExecutionCheckpoint cp) throws SQLException, IOException {
        String id = cp.task().taskId();
        long version = cp.task().version();
        Index previous = recent.get(id);
        boolean anchor = (version - 1) % INTERVAL == 0 || previous == null || previous.version() != version - 1;
        var hashes = new HashMap<String, List<String>>();
        ObjectNode frame = JSON.valueToTree(cp);
        frame.put("format", 2);
        frame.put("baseVersion", anchor ? 0 : version - 1);
        try (var put = connection.prepareStatement(
                "INSERT INTO checkpoint_bodies(digest,body) VALUES(?,?) ON CONFLICT(digest) DO NOTHING")) {
            for (String name : LISTS) {
                var entries = (ArrayNode) frame.get(name);
                var current = new ArrayList<String>(entries.size());
                for (var entry : entries) current.add(digest(JSON.writeValueAsBytes(entry)));
                hashes.put(name, List.copyOf(current));
                int keep = 0;
                if (!anchor) {
                    var last = previous.hashes().get(name);
                    while (keep < last.size() && keep < current.size()
                            && last.get(keep).equals(current.get(keep))) keep++;
                }
                frame.put(name + "Prefix", keep);
                ArrayNode suffix = frame.putArray(name);
                for (int i = keep; i < entries.size(); i++) {
                    var entry = (ObjectNode) entries.get(i);
                    for (String field : List.of("content", "output", "error")) {
                        if (entry.path(field).isTextual()) storeBody(put, entry, field);
                    }
                    suffix.add(entry);
                }
            }
        }
        return new Encoded(JSON.writeValueAsString(frame), new Index(id, version, Map.copyOf(hashes)));
    }

    private static String opening(JsonNode node) {
        return "<tool_output tool=\"" + node.path("toolName").asText() + "\">\n";
    }

    private static void storeBody(PreparedStatement put, ObjectNode entry, String field) throws SQLException {
        String text = entry.get(field).textValue();
        if (text.length() < INLINE_LIMIT) return;
        // The tool log stores raw text and the history stores its wrapped representation.
        boolean wrapped = field.equals("content") && "tool".equals(entry.path("role").asText())
                && text.startsWith(opening(entry)) && text.endsWith(END);
        if (wrapped && text.length() < opening(entry).length() + END.length()) wrapped = false;
        if (wrapped) text = text.substring(opening(entry).length(), text.length() - END.length());
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        // Preserve invalid UTF-16 exactly in Jackson's inline encoding.
        if (!text.equals(new String(bytes, StandardCharsets.UTF_8))) return;
        String key = digest(bytes);
        put.setString(1, key);
        put.setBytes(2, bytes);
        put.executeUpdate();
        entry.putObject(field).put("digest", key).put("wrapped", wrapped);
    }

    static ExecutionCheckpoint load(Connection c, String id, long version) throws SQLException, IOException {
        long required = version;
        var stack = new ArrayDeque<ObjectNode>();
        try (var query = c.prepareStatement("""
                SELECT version,checkpoint_json FROM checkpoints
                WHERE task_id=? AND version BETWEEN ? AND ? ORDER BY version DESC
                """)) {
            query.setString(1, id);
            query.setLong(2, Math.max(1, version - INTERVAL + 1));
            query.setLong(3, version);
            try (var rows = query.executeQuery()) {
                while (required > 0 && rows.next()) {
                    long number = rows.getLong(1);
                    String json = rows.getString(2);
                    if (number != required) throw new IOException("检查点版本不连续");
                    if (!(JSON.readTree(json) instanceof ObjectNode frame)) throw new IOException("检查点格式错误");
                    if (!frame.has("format") && stack.isEmpty()) return SqliteTaskStore.decode(json, id, number);
                    if (frame.path("format").asInt() != 2 || frame.path("schemaVersion").asInt() != 1
                            || !id.equals(frame.path("task").path("taskId").asText())
                            || frame.path("task").path("version").asLong() != number)
                        throw new IOException("检查点格式、任务或版本错误");
                    required = frame.path("baseVersion").asLong(-1);
                    if (required != 0 && required != number - 1) throw new IOException("检查点前序版本错误");
                    stack.push(frame);
                }
            }
        }
        if (required != 0 || stack.isEmpty()) throw new IOException("缺少检查点快照");
        ObjectNode current = stack.getLast();
        try (var get = c.prepareStatement("SELECT body FROM checkpoint_bodies WHERE digest=?")) {
            for (String name : LISTS) {
                var entries = JSON.createArrayNode();
                for (var frame : stack) {
                    int keep = frame.path(name + "Prefix").asInt(-1);
                    if (keep < 0 || keep > entries.size() || !frame.path(name).isArray())
                        throw new IOException("检查点增量无效: " + name);
                    while (entries.size() > keep) entries.remove(entries.size() - 1);
                    entries.addAll((ArrayNode) frame.get(name));
                }
                for (var entry : entries) {
                    if (!(entry instanceof ObjectNode record)) throw new IOException("检查点条目无效");
                    for (String field : List.of("content", "output", "error")) {
                        if (entry.path(field).isObject()) restoreBody(get, record, field);
                    }
                }
                current.set(name, entries);
                current.remove(name + "Prefix");
            }
        }
        current.remove(List.of("format", "baseVersion"));
        return JSON.treeToValue(current, ExecutionCheckpoint.class);
    }

    private static void restoreBody(PreparedStatement get, ObjectNode entry, String field)
            throws IOException, SQLException {
        var ref = entry.get(field);
        String key = ref.path("digest").asText();
        get.setString(1, key);
        try (var row = get.executeQuery()) {
            if (!row.next()) throw new IOException("检查点正文缺失");
            byte[] bytes = row.getBytes(1);
            if (!key.equals(digest(bytes))) throw new IOException("检查点正文校验失败");
            String text = new String(bytes, StandardCharsets.UTF_8);
            entry.put(field, ref.path("wrapped").asBoolean() ? opening(entry) + text + END : text);
        }
    }

    private static String digest(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
