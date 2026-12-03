package com.dreame.qd.trigger;

import com.dreame.qd.integration.feishu.ChatGateway;
import com.dreame.qd.model.Models.SyncResult;
import com.dreame.qd.model.Models.SyncTrigger;
import com.dreame.qd.service.CommentPushService;
import com.dreame.qd.service.SyncService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * EVT-01 / EVT-02 处理：识别 #QD立即同步（执行手动同步，不发提醒）与 #QD立即回填（执行评论回填）；进行中则忽略。
 * 在独立线程执行（同一线程串行，回填不会与同步并行），避免阻塞长连接的事件线程；按消息 ID 去重。
 * 执行完成后向消息所在群回一句结果（尽力而为，失败只写日志）。
 * 转发：信号文件内容为「类型\n群ID」（sync / push），旧格式（时间戳）按 sync 处理；各实例分别回执，前缀为实例名称。
 */
public class ManualSyncHandler {
    private static final Logger log = LoggerFactory.getLogger(ManualSyncHandler.class);
    private static final int DEDUP_SIZE = 200;

    private final SyncService syncService;
    private final ObjectMapper mapper;
    private final ExecutorService executor;
    private final Set<String> seen = new LinkedHashSet<>();
    private final List<Path> relayTo = new ArrayList<>();
    private CommentPushService commentPush;
    private Supplier<LocalDate> today = LocalDate::now;
    private ChatGateway chats;
    private String instanceName = "QD助手";

    /** 收到立即同步 / 回填请求时，向这些信号文件写入请求，通知其他实例同样执行。 */
    public void setRelayTo(List<Path> files) { relayTo.clear(); relayTo.addAll(files); }

    public void setCommentPush(CommentPushService s, Supplier<LocalDate> today) { this.commentPush = s; this.today = today; }

    public void setReplier(ChatGateway chats, String instanceName) { this.chats = chats; this.instanceName = instanceName; }

    public ManualSyncHandler(SyncService syncService, ObjectMapper mapper) {
        this(syncService, mapper, Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "manual-sync");
            t.setDaemon(true);
            return t;
        }));
    }

    public ManualSyncHandler(SyncService syncService, ObjectMapper mapper, ExecutorService executor) {
        this.syncService = syncService;
        this.mapper = mapper;
        this.executor = executor;
    }

    /** @return 是否已受理（识别为立即同步 / 回填请求且已提交执行） */
    public boolean onMessage(String messageId, String messageType, String contentJson, String chatId, String senderType) {
        String text = SyncRequestParser.extractText(mapper, messageType, contentJson);
        boolean push = SyncRequestParser.isPushRequest(text);
        if (!push && !SyncRequestParser.isSyncRequest(text)) return false; // 非本系统消息，忽略
        synchronized (seen) {
            if (messageId != null && !seen.add(messageId)) return false;
            if (seen.size() > DEDUP_SIZE) seen.remove(seen.iterator().next());
        }
        String kind = push ? "push" : "sync";
        log.info("收到立即{}请求（messageType={}, senderType={}, chat={}）", push ? "回填" : "同步", messageType, senderType, chatId);
        relay(kind, chatId);
        return execute(kind, chatId);
    }

    private boolean execute(String kind, String chatId) {
        boolean push = "push".equals(kind);
        if (push && commentPush == null) return false;
        if (syncService.isRunning()) {
            log.info("已有同步正在进行，本次立即{}请求忽略", push ? "回填" : "同步");
            reply(chatId, "已有同步正在进行，本次请求已忽略，请稍后再试");
            return false;
        }
        executor.submit(() -> {
            try {
                if (push) {
                    var r = commentPush.push(today.get());
                    reply(chatId, r.success() ? "评论回填完成：" + r.message() : "评论回填失败：" + r.message());
                } else {
                    SyncResult r = syncService.sync(SyncTrigger.MANUAL);
                    reply(chatId, r.success() ? "同步完成：" + r.count() + " 条未完成任务" : "同步失败：" + r.message());
                }
            } catch (Throwable t) { // 触发层兜底，保证不影响后续请求
                log.error("立即{}异常：{}", push ? "回填" : "同步", t.toString(), t);
                reply(chatId, (push ? "评论回填" : "同步") + "出现异常，请查看运行日志或等待运维通知");
            }
        });
        return true;
    }

    /** 向群回一句结果，前缀为实例名称；失败只写日志。 */
    private void reply(String chatId, String text) {
        if (chats == null || chatId == null || chatId.isBlank()) return;
        try {
            chats.sendText(chatId, "【" + instanceName + "】" + text, null);
        } catch (RuntimeException e) {
            log.warn("回执发送失败（{}）：{}", chatId, e.toString());
        }
    }

    private void relay(String kind, String chatId) {
        for (Path p : relayTo) {
            try {
                if (p.getParent() != null) Files.createDirectories(p.getParent());
                Files.writeString(p, kind + "\n" + (chatId == null ? "" : chatId) + "\n" + Instant.now(), StandardCharsets.UTF_8);
                log.info("已通知其他实例立即执行（{}）：{}", kind, p);
            } catch (IOException e) {
                log.warn("通知其他实例失败（{}）：{}", p, e.toString());
            }
        }
    }

    /** 检查信号文件：存在则读取并删除，执行一次对应操作（进行中则忽略）。由定时器每 5 秒调用。 */
    public void pollRelay(Path signal) {
        String content;
        try {
            if (!Files.exists(signal)) return;
            content = Files.readString(signal, StandardCharsets.UTF_8);
            Files.deleteIfExists(signal);
        } catch (IOException e) {
            log.warn("读取转发信号失败（{}）：{}", signal, e.toString());
            return;
        }
        String[] lines = content.split("\\R");
        String kind = lines.length > 0 && "push".equals(lines[0].trim()) ? "push" : "sync";
        String chatId = lines.length > 1 && lines[1].trim().startsWith("oc_") ? lines[1].trim() : null;
        log.info("收到其他实例转发的立即{}请求", "push".equals(kind) ? "回填" : "同步");
        execute(kind, chatId);
    }
}
