package com.dreame.qd;

import static org.assertj.core.api.Assertions.assertThat;

import com.dreame.qd.integration.feishu.ChatGateway;
import com.dreame.qd.trigger.ManualSyncHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 立即同步 / 立即回填 按钮：识别口令、群内回执、转发给其他实例。 */
class ManualButtonTests extends ServiceTests {
    static final java.util.concurrent.ExecutorService DIRECT = new java.util.concurrent.AbstractExecutorService() {
        public void shutdown() {}
        public List<Runnable> shutdownNow() { return List.of(); }
        public boolean isShutdown() { return false; }
        public boolean isTerminated() { return false; }
        public boolean awaitTermination(long t, java.util.concurrent.TimeUnit u) { return true; }
        public void execute(Runnable r) { r.run(); }
    };

    static class Replies implements ChatGateway {
        List<String> texts = new ArrayList<>();
        public ChatLookup find(String n) { return new ChatLookup(n, null); }
        public void sendCard(String c, String card, String u) {}
        public void sendText(String c, String t, String u) { texts.add(c + "|" + t); }
    }

    @Test
    void pushKeywordPostsCommentsAndRepliesWithResult(@TempDir Path dir) {
        inbox.pending.add(new com.dreame.qd.integration.feishu.CommentInbox.Pending("rec1", "VERA-1", "甲", "内容"));
        var h = new ManualSyncHandler(sync, mapper, DIRECT);
        var replies = new Replies();
        h.setCommentPush(commentPush(dir), () -> LocalDate.of(2026, 12, 3));
        h.setReplier(replies, "魔法原子");

        assertThat(h.onMessage("p1", "text", "{\"text\":\"#QD立即回填\"}", "oc_g", "user")).isTrue();

        assertThat(jira.comments).hasSize(1);
        assertThat(replies.texts).containsExactly("oc_g|【魔法原子】评论回填完成：已写入 1 条，异常 0 条");
    }

    @Test
    void syncKeywordRepliesWithCount() {
        jira.issues = List.of();
        var h = new ManualSyncHandler(sync, mapper, DIRECT);
        var replies = new Replies();
        h.setReplier(replies, "搬运");

        h.onMessage("s1", "text", "{\"text\":\"#QD立即同步\"}", "oc_g", "user");

        assertThat(replies.texts).containsExactly("oc_g|【搬运】同步完成：0 条未完成任务");
    }

    @Test
    void pushIsRelayedWithChatIdAndLegacySignalStillMeansSync(@TempDir Path dir) throws Exception {
        Path signal = dir.resolve("sig");
        var sender = new ManualSyncHandler(sync, mapper, DIRECT);
        sender.setRelayTo(List.of(signal));
        sender.setCommentPush(commentPush(dir), () -> LocalDate.of(2026, 12, 3));
        sender.onMessage("p1", "text", "{\"text\":\"#QD立即回填\"}", "oc_g", "user");
        assertThat(Files.readString(signal)).startsWith("push\noc_g\n");

        inbox.pending.add(new com.dreame.qd.integration.feishu.CommentInbox.Pending("rec1", "VERA-1", "甲", "内容"));
        var receiver = new ManualSyncHandler(sync, mapper, DIRECT);
        var replies = new Replies();
        receiver.setCommentPush(commentPush(dir), () -> LocalDate.of(2026, 12, 3));
        receiver.setReplier(replies, "搬运");
        receiver.pollRelay(signal);
        assertThat(replies.texts).containsExactly("oc_g|【搬运】评论回填完成：已写入 1 条，异常 0 条");

        jira.issues = List.of();
        int before = jira.calls;
        Files.writeString(signal, "2026-12-03T10:00:00Z");                                   // 旧格式 → 同步
        receiver.pollRelay(signal);
        assertThat(jira.calls).isEqualTo(before + 1);
    }
}
