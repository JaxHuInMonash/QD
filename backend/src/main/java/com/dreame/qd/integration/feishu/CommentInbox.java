package com.dreame.qd.integration.feishu;

import java.util.List;

/**
 * INT-14 评论回填的"收件箱"：「全部任务」「个人清单」表里的「每日新增评论」字段（03 2.1 第 15 项）。
 * 用户在表里输入，后端每天定时取走并写入 Jira，成功后清空该字段。失败抛 QdException（QD-FEISHU-*）。
 */
public interface CommentInbox {
    /**
     * @param author       任务经办人的显示名（来自「经办人（显示）」，可能为"未分配"）；找不到真正写评论的人时作为署名兜底
     * @param modifierName 该行「修改人」字段里的真人姓名；为空表示没有该字段，或最后修改这一行的是机器人（同步写表会覆盖修改人）
     */
    record Pending(String recordId, String key, String author, String text, String modifierName) {
        public Pending(String recordId, String key, String author, String text) { this(recordId, key, author, text, null); }
    }

    /** 取出「每日新增评论」非空的记录。 */
    List<Pending> listPending();

    /** 清空指定记录的「每日新增评论」。 */
    void clear(String recordId);
}
