package com.dreame.qd.integration.feishu;

/** EXT-F09 群消息：按群名称 / 群 ID 找群，向群发送卡片（应用 QD助手 为发送者，机器人须已在群内）。 */
public interface ChatGateway {
    /** @param chatId 找到时为群 ID；error 非空表示找不到 / 重名等原因（面向运维负责人） */
    record ChatLookup(String chatId, String error) {
        public boolean found() { return chatId != null; }
    }

    /** 以 oc_ 开头的直接当作群 ID；否则按群名称在机器人所在的群里精确匹配（重名视为无法确定）。 */
    ChatLookup find(String nameOrId);

    /**
     * @param uuid 去重标识（同一 uuid 在 1 小时内至多成功一条），重试时必须复用同一个
     * @throws com.dreame.qd.model.QdException QD-FEISHU-005 发送失败（retryable 标记是否值得重试）
     */
    void sendCard(String chatId, String cardJson, String uuid);

    /** 向群发送一段文本（用于按钮触发后的结果回执）；默认不发送。 */
    default void sendText(String chatId, String text, String uuid) {}
}
