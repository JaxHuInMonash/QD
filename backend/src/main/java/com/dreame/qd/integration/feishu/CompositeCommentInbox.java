package com.dreame.qd.integration.feishu;

import java.util.ArrayList;
import java.util.List;

/**
 * 把多张表（「全部任务」「个人清单」）的「每日新增评论」合并成一个收件箱。
 * 对外的 recordId 带来源序号前缀（"序号:原 recordId"），清空时据此回到对应的表。
 */
public class CompositeCommentInbox implements CommentInbox {
    private final List<CommentInbox> parts;

    public CompositeCommentInbox(List<CommentInbox> parts) { this.parts = List.copyOf(parts); }

    @Override
    public List<Pending> listPending() {
        List<Pending> out = new ArrayList<>();
        for (int i = 0; i < parts.size(); i++) {
            for (Pending p : parts.get(i).listPending()) out.add(new Pending(i + ":" + p.recordId(), p.key(), p.author(), p.text(), p.modifierName()));
        }
        return out;
    }

    @Override
    public void clear(String recordId) {
        int sep = recordId.indexOf(':');
        if (sep < 0) throw new IllegalArgumentException("recordId 缺少来源前缀：" + recordId);
        parts.get(Integer.parseInt(recordId.substring(0, sep))).clear(recordId.substring(sep + 1));
    }
}
