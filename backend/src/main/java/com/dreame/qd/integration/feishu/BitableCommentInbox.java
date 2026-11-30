package com.dreame.qd.integration.feishu;

import com.dreame.qd.config.QdProperties;
import com.dreame.qd.integration.feishu.BitableClient.Record;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** {@link CommentInbox} 的多维表格实现：只读取三个字段，只写「每日新增评论」。 */
public class BitableCommentInbox implements CommentInbox {
    static final String F_KEY = BitableTaskTableGateway.F_KEY;
    static final String F_AUTHOR = BitableTaskTableGateway.F_ASSIGNEE_DISPLAY;
    public static final String F_INBOX = "每日新增评论";

    private final BitableClient client;
    private final QdProperties.Main cfg;
    private final String tableId;

    public BitableCommentInbox(BitableClient client, QdProperties props, String tableId) {
        this.client = client;
        this.cfg = props.getFeishu().getMain();
        this.tableId = tableId;
    }

    @Override
    public List<Pending> listPending() {
        List<Pending> out = new ArrayList<>();
        for (Record r : client.searchAll(cfg.getAppToken(), tableId, List.of(F_KEY, F_AUTHOR, F_INBOX))) {
            String text = BitableClient.text(r.fields().get(F_INBOX));
            String key = BitableClient.text(r.fields().get(F_KEY));
            if (text == null || text.isBlank() || key == null || key.isBlank()) continue;
            String author = BitableClient.text(r.fields().get(F_AUTHOR));
            out.add(new Pending(r.recordId(), key.trim(), author == null || author.isBlank() ? "未知" : author.trim(), text.strip()));
        }
        return out;
    }

    @Override
    public void clear(String recordId) {
        client.batchUpdate(cfg.getAppToken(), tableId, List.of(Map.of("record_id", recordId, "fields", Map.of(F_INBOX, ""))));
    }
}
