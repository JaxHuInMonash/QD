package com.dreame.qd.integration.local;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * INT-17 评论作者记录（comment-authors.json）：键 = Issue 编号 + 评论内容摘要（同 {@link CommentLedger#keyOf}），值 = 写评论的人。
 * 同步写表会把每一行的「修改人」改成机器人，所以每次同步写表之前先把"待回填评论 + 当时的修改人"记下来，回填时优先使用。
 * 保留 7 天；只存姓名与摘要，不存评论正文。
 */
public class CommentAuthorStore {
    private static final Logger log = LoggerFactory.getLogger(CommentAuthorStore.class);
    private static final Duration KEEP = Duration.ofDays(7);

    private record Entry(String name, Instant at) {}

    private final Path file;
    private final ObjectMapper mapper;

    public CommentAuthorStore(Path file, ObjectMapper mapper) {
        this.file = file;
        this.mapper = mapper;
    }

    /** 记录写评论的人；同一条评论后来又被别人改动，以最新看到的修改人为准。 */
    public synchronized void remember(String entryKey, String name, Instant now) {
        Map<String, Entry> m = read();
        Entry old = m.get(entryKey);
        if (old != null && old.name().equals(name)) return;
        m.put(entryKey, new Entry(name, now));
        m.values().removeIf(e -> !e.at().isAfter(now.minus(KEEP)));
        write(m);
    }

    public synchronized Optional<String> find(String entryKey, Instant now) {
        Entry e = read().get(entryKey);
        return e != null && e.at().isAfter(now.minus(KEEP)) ? Optional.of(e.name()) : Optional.empty();
    }

    private Map<String, Entry> read() {
        Map<String, Entry> out = new LinkedHashMap<>();
        if (!Files.exists(file)) return out;
        try {
            JsonNode n = mapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
            n.fields().forEachRemaining(e -> out.put(e.getKey(), new Entry(e.getValue().path("name").asText(), Instant.parse(e.getValue().path("at").asText()))));
        } catch (IOException | RuntimeException e) {
            log.warn("评论作者记录无法读取，按空处理（{}）", e.getClass().getSimpleName());
        }
        return out;
    }

    private void write(Map<String, Entry> m) {
        ObjectNode root = mapper.createObjectNode();
        m.forEach((k, v) -> root.putObject(k).put("name", v.name()).put("at", v.at().toString()));
        try {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(root), StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.error("评论作者记录写入失败：{}", e.getClass().getSimpleName());
        }
    }
}
