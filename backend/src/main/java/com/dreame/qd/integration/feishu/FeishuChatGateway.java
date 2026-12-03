package com.dreame.qd.integration.feishu;

import com.dreame.qd.integration.feishu.FeishuHttp.FeishuApiException;
import com.dreame.qd.model.ErrorCode;
import com.dreame.qd.model.QdException;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class FeishuChatGateway implements ChatGateway {
    private static final long CACHE_MILLIS = 10 * 60_000L;
    private static final long MIN_REFRESH_MILLIS = 60_000L;
    /** 机器人不在群里等"重试也没用"的飞书错误码。 */
    private static final java.util.Set<Integer> NO_RETRY_CODES = java.util.Set.of(230002, 230006, 230013, 230027, 230099, 99991663);

    private final FeishuHttp http;
    private Map<String, List<String>> idsByName = Map.of();
    private long loadedAt;

    public FeishuChatGateway(FeishuHttp http) { this.http = http; }

    @Override
    public synchronized ChatLookup find(String nameOrId) {
        String s = nameOrId == null ? "" : nameOrId.trim();
        if (s.isEmpty()) return new ChatLookup(null, "未填写群");
        if (s.startsWith("oc_")) return new ChatLookup(s, null);
        long now = System.currentTimeMillis();
        if (now - loadedAt > CACHE_MILLIS) reload(now);
        ChatLookup r = lookup(s);
        if (!r.found() && now - loadedAt > MIN_REFRESH_MILLIS) { reload(now); r = lookup(s); }  // 刚把机器人拉进群的情况
        return r;
    }

    private ChatLookup lookup(String name) {
        List<String> ids = idsByName.get(name);
        if (ids == null || ids.isEmpty()) return new ChatLookup(null, "找不到名为「" + name + "」的群（机器人 QD助手 是否已加入该群？群名是否填写一致？）");
        if (ids.size() > 1) return new ChatLookup(null, "有 " + ids.size() + " 个群都叫「" + name + "」，无法确定；请改填群 ID（oc_ 开头）");
        return new ChatLookup(ids.get(0), null);
    }

    private void reload(long now) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        String pageToken = null;
        do {
            String path = "/open-apis/im/v1/chats?page_size=100&user_id_type=open_id" + (pageToken == null ? "" : "&page_token=" + pageToken);
            JsonNode data = http.call("GET", path, null);
            for (JsonNode it : data.path("items")) {
                String name = it.path("name").asText("").trim();
                String id = it.path("chat_id").asText("");
                if (!name.isEmpty() && !id.isEmpty()) map.computeIfAbsent(name, k -> new ArrayList<>()).add(id);
            }
            pageToken = data.path("has_more").asBoolean(false) ? data.path("page_token").asText(null) : null;
        } while (pageToken != null);
        idsByName = map;
        loadedAt = now;
    }

    @Override
    public void sendText(String chatId, String text, String uuid) {
        try {
            sendCard0(chatId, "text", new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(Map.of("text", text)), uuid);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new QdException(ErrorCode.FEISHU_SEND, false, "回执内容无法序列化", e);
        }
    }

    @Override
    public void sendCard(String chatId, String cardJson, String uuid) { sendCard0(chatId, "interactive", cardJson, uuid); }

    private void sendCard0(String chatId, String msgType, String cardJson, String uuid) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("receive_id", chatId);
        body.put("msg_type", msgType);
        body.put("content", cardJson);
        if (uuid != null) body.put("uuid", uuid);
        try {
            http.call("POST", "/open-apis/im/v1/messages?receive_id_type=chat_id", body);
        } catch (FeishuApiException e) {
            boolean retry = e.retryable() || (e.errorCode() == ErrorCode.SYS && !NO_RETRY_CODES.contains(e.feishuCode()));
            String reason = e.feishuCode() == 230002 ? "机器人 QD助手 不在该群内，请把它拉进群" : e.getMessage();
            throw new QdException(ErrorCode.FEISHU_SEND, retry, reason, e);
        } catch (QdException e) {
            throw new QdException(ErrorCode.FEISHU_SEND, e.retryable(), e.getMessage(), e);
        }
    }
}
