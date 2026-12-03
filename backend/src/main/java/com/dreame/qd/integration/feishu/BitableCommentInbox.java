package com.dreame.qd.integration.feishu;

import com.dreame.qd.config.QdProperties;
import com.dreame.qd.integration.feishu.BitableClient.Record;
import com.dreame.qd.model.QdException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@link CommentInbox} 的多维表格实现：只读取四个字段（经办人显示、编号、评论、修改人），只写「每日新增评论」。 */
public class BitableCommentInbox implements CommentInbox {
    private static final Logger log = LoggerFactory.getLogger(BitableCommentInbox.class);
    static final String F_KEY = BitableTaskTableGateway.F_KEY;
    static final String F_AUTHOR = BitableTaskTableGateway.F_ASSIGNEE_DISPLAY;
    public static final String F_INBOX = "每日新增评论";
    /** 飞书「修改人」字段（类型 1004）：记录最后一次修改这一行的人。 */
    public static final String F_MODIFIER = "修改人";

    private final BitableClient client;
    private final QdProperties.Main cfg;
    private final String tableId;
    private final java.util.Set<String> botNames;
    private volatile boolean modifierFieldMissing;

    public BitableCommentInbox(BitableClient client, QdProperties props, String tableId) {
        this.client = client;
        this.cfg = props.getFeishu().getMain();
        this.tableId = tableId;
        this.botNames = new java.util.HashSet<>(props.getFeishu().getBotNames());
    }

    @Override
    public List<Pending> listPending() {
        List<Record> records;
        if (modifierFieldMissing) {
            records = client.searchAll(cfg.getAppToken(), tableId, List.of(F_KEY, F_AUTHOR, F_INBOX));
        } else {
            try {
                records = client.searchAll(cfg.getAppToken(), tableId, List.of(F_KEY, F_AUTHOR, F_INBOX, F_MODIFIER));
            } catch (QdException e) {
                // 表里没有「修改人」字段时接口会报错：退回只读三个字段，署名用经办人
                log.warn("读取「{}」失败，改为不读取修改人（表格 {} 是否已新增该字段？）：{}", F_MODIFIER, tableId, e.summary());
                modifierFieldMissing = true;
                records = client.searchAll(cfg.getAppToken(), tableId, List.of(F_KEY, F_AUTHOR, F_INBOX));
            }
        }
        List<Pending> out = new ArrayList<>();
        for (Record r : records) {
            String text = BitableClient.text(r.fields().get(F_INBOX));
            String key = BitableClient.text(r.fields().get(F_KEY));
            if (text == null || text.isBlank() || key == null || key.isBlank()) continue;
            String author = BitableClient.text(r.fields().get(F_AUTHOR));
            out.add(new Pending(r.recordId(), key.trim(), author == null || author.isBlank() ? "未知" : author.trim(), text.strip(),
                    humanModifier(r.fields().get(F_MODIFIER))));
        }
        return out;
    }

    /** 「修改人」是人员值（数组或单个对象）；机器人（同步写表）或没有值返回 null。 */
    public String humanModifier(JsonNode v) {
        if (v == null || v.isNull() || v.isMissingNode()) return null;
        JsonNode first = v.isArray() ? (v.isEmpty() ? null : v.get(0)) : v;
        if (first == null) return null;
        String name = first.hasNonNull("name") ? first.get("name").asText().trim() : "";
        if (name.isEmpty() || botNames.contains(name)) return null;
        return name;
    }

    @Override
    public void clear(String recordId) {
        client.batchUpdate(cfg.getAppToken(), tableId, List.of(Map.of("record_id", recordId, "fields", Map.of(F_INBOX, ""))));
    }
}
