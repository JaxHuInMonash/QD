package com.dreame.qd.integration.local;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * INT-15 本地状态文件 bug-snapshot.json：记录每个关联 Bug 上次看到的经办人 / 评论数 / 是否已完成，用于变更检测。
 * 文件不存在（首次启用）返回 null，调用方据此只建立基线、不发变更通知；文件损坏同样按首次处理。
 */
public class BugSnapshotStore {
    private static final Logger log = LoggerFactory.getLogger(BugSnapshotStore.class);

    public record Snap(String assigneeAccount, String assigneeName, int commentCount, boolean done) {}

    private final Path file;
    private final ObjectMapper mapper;

    public BugSnapshotStore(Path file, ObjectMapper mapper) {
        this.file = file;
        this.mapper = mapper;
    }

    /** @return Bug 编号 → 快照；没有历史快照文件时为 null */
    public synchronized Map<String, Snap> load() {
        if (!Files.exists(file)) return null;
        try {
            JsonNode n = mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
            Map<String, Snap> out = new LinkedHashMap<>();
            n.path("bugs").fields().forEachRemaining(e -> {
                JsonNode v = e.getValue();
                out.put(e.getKey(), new Snap(v.hasNonNull("assignee") ? v.get("assignee").asText() : null,
                        v.hasNonNull("name") ? v.get("name").asText() : null, v.path("comments").asInt(0), v.path("done").asBoolean(false)));
            });
            return out;
        } catch (IOException | RuntimeException e) {
            log.warn("Bug 快照文件无法读取，按首次处理（只建立基线，不发变更通知）：{}", e.getClass().getSimpleName());
            return null;
        }
    }

    public synchronized void save(Map<String, Snap> snaps) {
        ObjectNode root = mapper.createObjectNode();
        ObjectNode bugs = root.putObject("bugs");
        snaps.forEach((k, s) -> {
            ObjectNode o = bugs.putObject(k);
            if (s.assigneeAccount() != null) o.put("assignee", s.assigneeAccount());
            if (s.assigneeName() != null) o.put("name", s.assigneeName());
            o.put("comments", s.commentCount());
            o.put("done", s.done());
        });
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("Bug 快照文件写入失败：{}", e.getClass().getSimpleName());
        }
    }
}
