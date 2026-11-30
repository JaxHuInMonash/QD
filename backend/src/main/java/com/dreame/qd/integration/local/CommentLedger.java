package com.dreame.qd.integration.local;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 已写入 Jira 的评论台账（posted-comments.json）：键 = Issue 编号 + 内容摘要，保留 7 天。
 * 用途：写入 Jira 成功但清空表格字段失败时，下次不会重复写入同一条评论（Jira 写评论不可重入）。
 * 只保存摘要，不保存评论正文。
 */
public class CommentLedger {
    private static final Logger log = LoggerFactory.getLogger(CommentLedger.class);
    private static final Duration KEEP = Duration.ofDays(7);

    private final Path file;
    private final ObjectMapper mapper;

    public CommentLedger(Path file, ObjectMapper mapper) {
        this.file = file;
        this.mapper = mapper;
    }

    public static String keyOf(String issueKey, String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return issueKey + "|" + HexFormat.of().formatHex(d, 0, 12);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public synchronized boolean isPosted(String entryKey, Instant now) {
        Instant at = read().get(entryKey);
        return at != null && at.isAfter(now.minus(KEEP));
    }

    public synchronized void markPosted(String entryKey, Instant now) {
        Map<String, Instant> m = read();
        m.put(entryKey, now);
        m.values().removeIf(t -> !t.isAfter(now.minus(KEEP)));
        write(m);
    }

    private Map<String, Instant> read() {
        Map<String, Instant> out = new LinkedHashMap<>();
        if (!Files.exists(file)) return out;
        try {
            JsonNode n = mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
            n.fields().forEachRemaining(e -> out.put(e.getKey(), Instant.parse(e.getValue().asText())));
        } catch (IOException | RuntimeException e) {
            log.warn("评论台账无法读取，按空处理（{}）", e.getClass().getSimpleName());
        }
        return out;
    }

    private void write(Map<String, Instant> m) {
        ObjectNode root = mapper.createObjectNode();
        m.forEach((k, v) -> root.put(k, v.toString()));
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("评论台账写入失败：{}", e.getClass().getSimpleName());
        }
    }
}
