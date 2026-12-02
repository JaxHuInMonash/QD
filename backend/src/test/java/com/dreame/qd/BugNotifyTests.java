package com.dreame.qd;

import static org.assertj.core.api.Assertions.assertThat;

import com.dreame.qd.integration.feishu.CardBuilder;
import com.dreame.qd.integration.feishu.ChatGateway;
import com.dreame.qd.integration.local.BugSnapshotStore;
import com.dreame.qd.integration.local.DailyStateStore;
import com.dreame.qd.model.ErrorCode;
import com.dreame.qd.model.Models.JiraComment;
import com.dreame.qd.model.Models.JiraIssue;
import com.dreame.qd.model.Models.JiraUser;
import com.dreame.qd.model.Models.TaskType;
import com.dreame.qd.model.QdException;
import com.dreame.qd.service.AlertService;
import com.dreame.qd.service.BugNotifyService;
import com.dreame.qd.service.RetryExecutor;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Story 关联 Bug 群通知（INT-16）：每日汇总、变更检测、群解析失败的处理。 */
class BugNotifyTests {
    static final String GROUP = "Jira问题QD展示";

    static class LinkedJira extends ServiceTests.FakeJira {
        Map<String, List<JiraIssue>> linked = new HashMap<>();
        public Map<String, List<JiraIssue>> fetchLinkedBugs(Collection<String> storyKeys) { return linked; }
    }

    static class FakeChats implements ChatGateway {
        Map<String, String> byName = new HashMap<>();
        List<String[]> sent = new ArrayList<>();            // [chatId, card]
        QdException sendFailure;
        public ChatLookup find(String nameOrId) {
            String id = nameOrId.startsWith("oc_") ? nameOrId : byName.get(nameOrId);
            return id == null ? new ChatLookup(null, "找不到名为「" + nameOrId + "」的群") : new ChatLookup(id, null);
        }
        public void sendCard(String chatId, String cardJson, String uuid) {
            if (sendFailure != null) throw sendFailure;
            sent.add(new String[] {chatId, cardJson});
        }
    }

    final com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    final Clock clock = Clock.fixed(Instant.parse("2026-12-02T02:00:00Z"), ServiceTests.ZONE);   // 北京时间 10:00
    final ServiceTests.FakeTable table = new ServiceTests.FakeTable();
    final ServiceTests.FakeContacts contacts = new ServiceTests.FakeContacts();
    final ServiceTests.FakeMessages messages = new ServiceTests.FakeMessages();
    final LinkedJira jira = new LinkedJira();
    final FakeChats chats = new FakeChats();
    Map<String, String> storyGroups = new HashMap<>();
    Map<String, String> accountGroups = new HashMap<>();
    BugNotifyService service;
    BugSnapshotStore snapshots;
    DailyStateStore state;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        var props = SupportTests.complete();
        var cards = new CardBuilder(mapper, ServiceTests.ZONE);
        var admin = new ServiceTests.FakeAdmin() {
            @Override public Map<String, String> loadNotifyGroups() { return accountGroups; }
        };
        var tableWithGroups = new ServiceTests.FakeTable() {
            @Override public List<com.dreame.qd.model.Models.TaskRow> listAll() { return table.listAll(); }
            @Override public Map<String, String> notifyGroups() { return storyGroups; }
        };
        snapshots = new BugSnapshotStore(dir.resolve("bug-snapshot.json"), mapper);
        state = new DailyStateStore(dir.resolve("state.json"), mapper);
        var alerts = new AlertService(messages, cards, props, clock);
        service = new BugNotifyService(tableWithGroups, jira, admin, contacts, chats, cards, snapshots, state,
                new RetryExecutor(Duration.ZERO, ms -> { }), alerts, clock, "https://jira.example.com", 40);
        chats.byName.put(GROUP, "oc_group1");
        contacts.byEmail.put("a@dreame.tech", "ou_a");
        table.rows.add(RuleTests.row("S-1", TaskType.STORY, "ou_a", "甲", "2026-10-01T00:00:00Z"));
        table.rows.add(RuleTests.row("S-2", TaskType.STORY, "ou_a", "甲", "2026-10-02T00:00:00Z"));
        table.rows.add(RuleTests.row("T-1", TaskType.TASK, "ou_a", "甲", "2026-10-03T00:00:00Z"));
    }

    JiraUser user(String acc, String name) { return new JiraUser(acc, name, acc + "@dreame.tech"); }

    JiraIssue bug(String key, JiraUser assignee, String statusCategory, int comments) {
        List<JiraComment> cs = new ArrayList<>();
        for (int i = 0; i < comments; i++) cs.add(new JiraComment("评论人" + i, Instant.parse("2026-12-01T00:00:00Z"), "第" + i + "条评论内容"));
        return new JiraIssue(key, "标题" + key, "Bug（软件测试）", "BUG", assignee, user("zz", "朱卓"),
                "done".equals(statusCategory) ? "已完成" : "待开发", statusCategory, "中",
                Instant.parse("2026-11-20T00:00:00Z"), Instant.parse("2026-12-01T00:00:00Z"), "", cs);
    }

    @Test
    void dailyDigestGroupsOpenBugsByStoryGroupAndMentionsAssignee() {
        storyGroups.put("S-1", GROUP);
        jira.linked.put("S-1", List.of(bug("B-1", user("a", "甲"), "indeterminate", 0), bug("B-2", user("a", "甲"), "done", 0),
                bug("B-3", user("x", "孙伟"), "new", 0)));
        jira.linked.put("S-2", List.of(bug("B-9", user("a", "甲"), "new", 0)));      // S-2 没填群且无兜底 → 不发

        var r = service.sendDaily(LocalDate.of(2026, 12, 2));

        assertThat(r.success()).isTrue();
        assertThat(chats.sent).hasSize(1);
        assertThat(chats.sent.get(0)[0]).isEqualTo("oc_group1");
        String card = chats.sent.get(0)[1];
        assertThat(card).contains("B-1").contains("B-3").contains("<at id=ou_a></at>").contains("孙伟（未对应）");
        assertThat(card).doesNotContain("B-2").doesNotContain("B-9");                 // 已完成的、没有群的不出现
        assertThat(card).contains("还有 **2** 个未完成").doesNotContain("T-1");

        service.sendDaily(LocalDate.of(2026, 12, 2));                                 // 同一天重复执行不重复发送
        assertThat(chats.sent).hasSize(1);
    }

    @Test
    void assigneeFallbackGroupIsUsedWhenStoryHasNoGroup() {
        accountGroups.put("a", GROUP);
        jira.linked.put("S-2", List.of(bug("B-9", user("a", "甲"), "new", 0), bug("B-8", user("x", "孙伟"), "new", 0)));

        service.sendDaily(LocalDate.of(2026, 12, 2));

        assertThat(chats.sent).hasSize(1);
        assertThat(chats.sent.get(0)[1]).contains("B-9").doesNotContain("B-8");        // 孙伟没有兜底群
    }

    @Test
    void unresolvableGroupIsReportedToOpsAndDoesNotStopOthers() {
        storyGroups.put("S-1", "不存在的群");
        storyGroups.put("S-2", GROUP);
        jira.linked.put("S-1", List.of(bug("B-1", user("a", "甲"), "new", 0)));
        jira.linked.put("S-2", List.of(bug("B-2", user("a", "甲"), "new", 0)));

        var r = service.sendDaily(LocalDate.of(2026, 12, 2));

        assertThat(r.groupsSent()).isEqualTo(1);
        assertThat(r.groupsFailed()).isEqualTo(1);
        assertThat(messages.to("ou_ops")).hasSize(1);
        assertThat(messages.to("ou_ops").get(0)[1]).contains("不存在的群");
    }

    @Test
    void sendFailureIsRetriedOnceAndReported() {
        storyGroups.put("S-1", GROUP);
        jira.linked.put("S-1", List.of(bug("B-1", user("a", "甲"), "new", 0)));
        chats.sendFailure = new QdException(ErrorCode.FEISHU_SEND, false, "机器人不在群内");

        var r = service.sendDaily(LocalDate.of(2026, 12, 2));

        assertThat(r.groupsFailed()).isEqualTo(1);
        assertThat(messages.to("ou_ops").get(0)[1]).contains("机器人不在群内");
    }

    @Test
    void firstDetectionOnlyBuildsBaselineThenChangesAreNotified() {
        storyGroups.put("S-1", GROUP);
        jira.linked.put("S-1", List.of(bug("B-1", user("a", "甲"), "new", 1)));

        service.detectChanges();                                                       // 基线：不发
        assertThat(chats.sent).isEmpty();
        assertThat(snapshots.load()).containsKey("B-1");

        service.detectChanges();                                                       // 没变化：不发
        assertThat(chats.sent).isEmpty();

        jira.linked.put("S-1", List.of(bug("B-1", user("x", "孙伟"), "new", 3)));      // 换经办人 + 新增 2 条评论
        service.detectChanges();

        assertThat(chats.sent).hasSize(1);
        String card = chats.sent.get(0)[1];
        assertThat(card).contains("经办人：甲 → 孙伟").contains("新增 2 条评论").contains("评论人2：第2条评论内容").contains("孙伟（未对应）");

        service.detectChanges();                                                       // 快照已更新，不重复通知
        assertThat(chats.sent).hasSize(1);
    }

    @Test
    void closedBugIsAnnouncedOnceAndNewlyLinkedBugIsNotAChange() {
        storyGroups.put("S-1", GROUP);
        jira.linked.put("S-1", List.of(bug("B-1", user("a", "甲"), "new", 0)));
        service.detectChanges();

        jira.linked.put("S-1", List.of(bug("B-1", user("a", "甲"), "done", 0), bug("B-5", user("a", "甲"), "new", 0)));
        service.detectChanges();

        assertThat(chats.sent).hasSize(1);
        assertThat(chats.sent.get(0)[1]).contains("已完成").contains("B-1").contains("<at id=ou_a></at>").doesNotContain("B-5");
        service.detectChanges();
        assertThat(chats.sent).hasSize(1);                                             // 之后不再提示
    }

    @Test
    void failedChangeNotificationKeepsOldSnapshotSoItIsRetriedNextSync() {
        storyGroups.put("S-1", GROUP);
        jira.linked.put("S-1", List.of(bug("B-1", user("a", "甲"), "new", 0)));
        service.detectChanges();

        jira.linked.put("S-1", List.of(bug("B-1", user("a", "甲"), "new", 1)));
        chats.sendFailure = new QdException(ErrorCode.FEISHU_SEND, false, "机器人不在群内");
        service.detectChanges();
        assertThat(chats.sent).isEmpty();
        assertThat(messages.to("ou_ops")).hasSize(1);

        service.detectChanges();                                                       // 仍失败：不再重复打扰运维（当天一次）
        assertThat(messages.to("ou_ops")).hasSize(1);

        chats.sendFailure = null;
        service.detectChanges();                                                       // 恢复后补发
        assertThat(chats.sent).hasSize(1);
        assertThat(chats.sent.get(0)[1]).contains("新增 1 条评论");
    }
}
