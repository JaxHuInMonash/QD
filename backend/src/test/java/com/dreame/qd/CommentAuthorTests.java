package com.dreame.qd;

import static org.assertj.core.api.Assertions.assertThat;

import com.dreame.qd.integration.feishu.BitableCommentInbox;
import com.dreame.qd.integration.feishu.CommentInbox.Pending;
import com.dreame.qd.integration.local.CommentAuthorStore;
import com.dreame.qd.integration.local.CommentLedger;
import com.dreame.qd.service.AlertService;
import com.dreame.qd.service.CommentPushService;
import com.dreame.qd.service.RetryExecutor;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 评论回填署名：真正写评论的人（飞书「修改人」）> 同步前记下的修改人 > 任务经办人。 */
class CommentAuthorTests {
    final com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    final Clock clock = Clock.fixed(Instant.parse("2026-12-03T01:30:00Z"), ServiceTests.ZONE);
    final ServiceTests.FakeJira jira = new ServiceTests.FakeJira();
    final ServiceTests.FakeMessages messages = new ServiceTests.FakeMessages();
    final ServiceTests.FakeInbox inbox = new ServiceTests.FakeInbox();
    final RetryExecutor retry = new RetryExecutor(Duration.ZERO, ms -> { });
    final LocalDate day = LocalDate.of(2026, 12, 3);

    CommentPushService service(Path dir, CommentAuthorStore store) {
        var alerts = new AlertService(messages, new com.dreame.qd.integration.feishu.CardBuilder(mapper, ServiceTests.ZONE), SupportTests.complete(), clock);
        return new CommentPushService(inbox, jira, new CommentLedger(dir.resolve("posted.json"), mapper), retry, alerts, clock, store);
    }

    @Test
    void currentHumanModifierIsUsedAsSignature(@TempDir Path dir) {
        inbox.pending.add(new Pending("r1", "A-1", "经办人甲", "评论内容", "李四"));
        service(dir, new CommentAuthorStore(dir.resolve("authors.json"), mapper)).push(day);
        assertThat(jira.comments.get(0)[1]).startsWith("【来自飞书 · 李四 · 2026-12-03】");
    }

    @Test
    void authorRememberedBeforeSyncOverwroteModifierIsUsedLater(@TempDir Path dir) {
        var store = new CommentAuthorStore(dir.resolve("authors.json"), mapper);
        var svc = service(dir, store);
        // 同步写表之前：行的修改人还是真人
        svc.rememberAuthors(List.of(new Pending("r1", "A-1", "经办人甲", "评论内容", "李四")));
        // 回填时：同步已把修改人覆盖成机器人（modifierName 为空）
        inbox.pending.add(new Pending("r1", "A-1", "经办人甲", "评论内容", null));
        svc.push(day);
        assertThat(jira.comments.get(0)[1]).startsWith("【来自飞书 · 李四 · 2026-12-03】");
    }

    @Test
    void fallsBackToAssigneeWhenNobodyIsKnown(@TempDir Path dir) {
        inbox.pending.add(new Pending("r1", "A-1", "经办人甲", "评论内容", null));
        service(dir, new CommentAuthorStore(dir.resolve("authors.json"), mapper)).push(day);
        assertThat(jira.comments.get(0)[1]).startsWith("【来自飞书 · 经办人甲 · 2026-12-03】");
    }

    @Test
    void sameKeyDifferentTextDoesNotShareAuthor(@TempDir Path dir) {
        var svc = service(dir, new CommentAuthorStore(dir.resolve("authors.json"), mapper));
        svc.rememberAuthors(List.of(new Pending("r1", "A-1", "经办人甲", "旧评论", "李四")));
        inbox.pending.add(new Pending("r1", "A-1", "经办人甲", "另一条新评论", null));
        svc.push(day);
        assertThat(jira.comments.get(0)[1]).startsWith("【来自飞书 · 经办人甲 · ");
    }

    @Test
    void authorRecordsExpireAfterSevenDays(@TempDir Path dir) {
        var store = new CommentAuthorStore(dir.resolve("authors.json"), mapper);
        Instant t0 = Instant.parse("2026-12-03T00:00:00Z");
        store.remember("A-1|x", "李四", t0);
        assertThat(store.find("A-1|x", t0.plus(Duration.ofDays(6)))).contains("李四");
        assertThat(store.find("A-1|x", t0.plus(Duration.ofDays(8)))).isEmpty();
    }

    @Test
    void modifierFieldParsingIgnoresBotAndBlank() throws Exception {
        var inboxImpl = new BitableCommentInbox(null, SupportTests.complete(), "t");
        var m = mapper;
        assertThat(inboxImpl.humanModifier(m.readTree("[{\"id\":\"ou_1\",\"name\":\"李四\"}]"))).isEqualTo("李四");
        assertThat(inboxImpl.humanModifier(m.readTree("{\"id\":\"ou_1\",\"name\":\"王五\"}"))).isEqualTo("王五");
        assertThat(inboxImpl.humanModifier(m.readTree("[{\"id\":\"ou_bot\",\"name\":\"QD助手\"}]"))).isNull();   // 机器人写表后
        assertThat(inboxImpl.humanModifier(m.readTree("[]"))).isNull();
        assertThat(inboxImpl.humanModifier(null)).isNull();
    }
}
