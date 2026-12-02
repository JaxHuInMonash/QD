package com.dreame.qd.service;

import com.dreame.qd.integration.feishu.AdminConfigRepository;
import com.dreame.qd.integration.feishu.CardBuilder;
import com.dreame.qd.integration.feishu.ChatGateway;
import com.dreame.qd.integration.feishu.ChatGateway.ChatLookup;
import com.dreame.qd.integration.feishu.ContactGateway;
import com.dreame.qd.integration.feishu.TaskTableGateway;
import com.dreame.qd.integration.jira.JiraClient;
import com.dreame.qd.integration.local.BugSnapshotStore;
import com.dreame.qd.integration.local.BugSnapshotStore.Snap;
import com.dreame.qd.integration.local.DailyStateStore;
import com.dreame.qd.model.Models.BugChange;
import com.dreame.qd.model.Models.BugLine;
import com.dreame.qd.model.Models.JiraComment;
import com.dreame.qd.model.Models.JiraIssue;
import com.dreame.qd.model.Models.JiraUser;
import com.dreame.qd.model.Models.PersonRef;
import com.dreame.qd.model.Models.StoryBugs;
import com.dreame.qd.model.Models.TaskRow;
import com.dreame.qd.model.Models.TaskType;
import com.dreame.qd.model.QdException;
import com.dreame.qd.rule.AccountMapper;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * INT-16 Story 关联 Bug 的群通知。
 * <ul>
 *   <li>每日汇总（{@link #sendDaily}）：按"通知群"汇总 Story 问题链接里未完成的 Bug，一群一张卡片；</li>
 *   <li>变更通知（{@link #detectChanges}）：每次同步成功后对比本地快照，经办人变化 / 新评论 / 已完成合并为一张卡片发到对应群。</li>
 * </ul>
 * 群的确定：Story 记录上的「通知群」优先；没填则按 Bug 经办人查「经办人通知群」兜底表；都没有就不发。
 * 找不到群 / 机器人不在群里 / 发送失败不影响其他群，并汇总通知运维负责人（每个群每天最多通知一次）。
 */
public class BugNotifyService {
    private static final Logger log = LoggerFactory.getLogger(BugNotifyService.class);
    private static final DateTimeFormatter AT = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final int COMMENT_EXCERPT = 80;

    /** 一个 (Story, Bug) 关系及其应通知的群。 */
    record Item(String storyKey, String storyTitle, JiraIssue bug, PersonRef assignee, String group) {}

    private final TaskTableGateway table;
    private final JiraClient jira;
    private final AdminConfigRepository adminConfig;
    private final ContactGateway contacts;
    private final ChatGateway chats;
    private final CardBuilder cards;
    private final BugSnapshotStore snapshots;
    private final DailyStateStore state;
    private final RetryExecutor retry;
    private final AlertService alerts;
    private final Clock clock;
    private final String jiraBaseUrl;
    private final int maxBugsPerCard;

    public BugNotifyService(TaskTableGateway table, JiraClient jira, AdminConfigRepository adminConfig, ContactGateway contacts,
                            ChatGateway chats, CardBuilder cards, BugSnapshotStore snapshots, DailyStateStore state,
                            RetryExecutor retry, AlertService alerts, Clock clock, String jiraBaseUrl, int maxBugsPerCard) {
        this.table = table;
        this.jira = jira;
        this.adminConfig = adminConfig;
        this.contacts = contacts;
        this.chats = chats;
        this.cards = cards;
        this.snapshots = snapshots;
        this.state = state;
        this.retry = retry;
        this.alerts = alerts;
        this.clock = clock;
        this.jiraBaseUrl = jiraBaseUrl.replaceAll("/+$", "");
        this.maxBugsPerCard = maxBugsPerCard;
    }

    /** @param success 是否完整执行（个别群发送失败仍算执行完成，失败的群已通知运维） */
    public record Result(boolean success, String message, int groupsSent, int groupsFailed, int bugs) {}

    // ---------------- 每日汇总 ----------------

    public Result sendDaily(LocalDate date) {
        List<Item> items;
        try {
            items = collect();
        } catch (QdException e) {
            log.error("Bug 群汇总无法准备数据：{}", e.summary());
            alerts.custom("Bug 群汇总失败", "每日 Bug 群汇总因无法读取数据而未发送。\n原因：" + e.summary());
            return new Result(false, e.getMessage(), 0, 0, 0);
        }
        Map<String, List<Item>> byGroup = new LinkedHashMap<>();
        int open = 0;
        for (Item it : items) {
            if (isDone(it.bug()) || it.group() == null) continue;
            byGroup.computeIfAbsent(it.group(), g -> new ArrayList<>()).add(it);
            open++;
        }
        List<String> problems = new ArrayList<>();
        int sent = 0, failed = 0;
        for (var e : byGroup.entrySet()) {
            String group = e.getKey();
            String sentKey = "bugdigest|" + group;
            if (state.isSent(date, sentKey)) continue;
            ChatLookup lk = chats.find(group);
            if (!lk.found()) { problems.add("「" + group + "」：" + lk.error()); failed++; continue; }
            String card = cards.bugDigest(group, date.toString(), storyBlocks(e.getValue()), maxBugsPerCard);
            String uuid = "bd-" + date + "-" + Integer.toHexString(lk.chatId().hashCode());
            var outcome = retry.run(() -> { chats.sendCard(lk.chatId(), card, uuid); return Boolean.TRUE; });
            if (outcome.success()) { state.markSent(date, sentKey); sent++; }
            else {
                problems.add("「" + group + "」：" + outcome.failure().getMessage());
                failed++;
            }
        }
        if (!problems.isEmpty()) alerts.custom("Bug 群汇总有群未送达", String.join("\n", problems));
        log.info("Bug 群汇总完成：未完成 Bug {} 个，发送 {} 个群，失败 {} 个群", open, sent, failed);
        return new Result(true, "已发送 " + sent + " 个群，失败 " + failed + " 个", sent, failed, open);
    }

    private List<StoryBugs> storyBlocks(List<Item> items) {
        Map<String, List<Item>> byStory = new LinkedHashMap<>();
        items.forEach(it -> byStory.computeIfAbsent(it.storyKey(), k -> new ArrayList<>()).add(it));
        List<StoryBugs> out = new ArrayList<>();
        byStory.forEach((story, list) -> {
            List<BugLine> lines = list.stream()
                    .sorted(java.util.Comparator.comparing((Item i) -> i.bug().created(), java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))
                            .thenComparing(i -> i.bug().key()))
                    .map(i -> new BugLine(i.bug().key(), url(i.bug().key()), i.bug().summary(), i.bug().statusName(),
                            i.assignee() == null ? null : i.assignee().feishuOpenId(), personText(i)))
                    .toList();
            out.add(new StoryBugs(story, url(story), list.get(0).storyTitle(), lines));
        });
        return out;
    }

    // ---------------- 变更通知 ----------------

    /** 同步成功后调用：对比快照，发现变化就发群通知。首次（没有快照）只建立基线。出错只写日志，不影响同步结果。 */
    public void detectChanges() {
        try {
            doDetect();
        } catch (QdException e) {
            log.error("Bug 变更检测失败：{}", e.summary());
        } catch (RuntimeException e) {
            log.error("Bug 变更检测发生未预期错误：{}", e.toString(), e);
        }
    }

    private void doDetect() {
        List<Item> items = collect();
        Map<String, Snap> old = snapshots.load();
        boolean baseline = old == null;
        Map<String, Snap> next = new LinkedHashMap<>();
        Map<String, List<BugChange>> byGroup = new LinkedHashMap<>();
        Map<String, Set<String>> bugKeysByGroup = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (Item it : items) {
            JiraIssue bug = it.bug();
            if (!seen.add(bug.key())) continue;
            Snap cur = new Snap(account(bug), name(it), bug.comments() == null ? 0 : bug.comments().size(), isDone(bug));
            next.put(bug.key(), cur);
            Snap prev = baseline ? null : old.get(bug.key());
            if (prev == null || prev.done() || it.group() == null) continue;
            List<String> changes = new ArrayList<>();
            if (!Objects.equals(AccountMapper.normalize(prev.assigneeAccount()), AccountMapper.normalize(cur.assigneeAccount()))) {
                changes.add("经办人：" + (prev.assigneeName() == null ? "未分配" : prev.assigneeName()) + " → " + (cur.assigneeName() == null ? "未分配" : cur.assigneeName()));
            }
            if (cur.commentCount() > prev.commentCount()) {
                changes.add("新增 " + (cur.commentCount() - prev.commentCount()) + " 条评论，最新：" + lastComment(bug));
            }
            if (cur.done()) changes.add("已完成（" + bug.statusName() + "）");
            if (changes.isEmpty()) continue;
            byGroup.computeIfAbsent(it.group(), g -> new ArrayList<>()).add(new BugChange(bug.key(), url(bug.key()), bug.summary(),
                    it.storyKey(), changes, it.assignee() == null ? null : it.assignee().feishuOpenId(), personText(it)));
            bugKeysByGroup.computeIfAbsent(it.group(), g -> new LinkedHashSet<>()).add(bug.key());
        }

        LocalDate today = LocalDate.now(clock);
        String at = AT.format(clock.instant().atZone(ZoneId.of("Asia/Shanghai")));
        List<String> problems = new ArrayList<>();
        for (var e : byGroup.entrySet()) {
            String group = e.getKey();
            boolean ok = false;
            ChatLookup lk = chats.find(group);
            String reason = lk.error();
            if (lk.found()) {
                String card = cards.bugChanges(group, at, e.getValue());
                String uuid = "bc-" + clock.millis() + "-" + Integer.toHexString(lk.chatId().hashCode());
                var outcome = retry.run(() -> { chats.sendCard(lk.chatId(), card, uuid); return Boolean.TRUE; });
                ok = outcome.success();
                if (!ok) reason = outcome.failure().getMessage();
            }
            if (ok) {
                log.info("Bug 变更通知已发送：群「{}」，{} 个 Bug", group, e.getValue().size());
            } else {
                // 没发出去：这些 Bug 保留旧快照，下次同步再试
                bugKeysByGroup.get(group).forEach(k -> { if (old.containsKey(k)) next.put(k, old.get(k)); });
                log.warn("Bug 变更通知发送失败：群「{}」：{}", group, reason);
                if (!state.isSent(today, "bugchange|" + group)) {
                    state.markSent(today, "bugchange|" + group);
                    problems.add("「" + group + "」：" + reason);
                }
            }
        }
        snapshots.save(next);
        if (baseline) log.info("Bug 变更检测：首次运行，已记录 {} 个 Bug 的基线（不发通知）", next.size());
        if (!problems.isEmpty()) alerts.custom("Bug 变更通知有群未送达", String.join("\n", problems) + "\n将在下次同步时重试。");
    }

    // ---------------- 数据 ----------------

    /** 读取表格里的 Story 与通知群，取 Jira 里它们关联的 Bug，并确定每个 (Story, Bug) 应通知的群。 */
    List<Item> collect() {
        List<TaskRow> rows = call(table::listAll);
        List<TaskRow> stories = rows.stream().filter(r -> r.type() == TaskType.STORY && r.key() != null && !r.key().isEmpty()).toList();
        if (stories.isEmpty()) return List.of();
        Map<String, String> storyGroups = table.notifyGroups();
        Map<String, String> accountGroups = adminConfig.loadNotifyGroups();
        Map<String, List<JiraIssue>> linked = call(() -> jira.fetchLinkedBugs(stories.stream().map(TaskRow::key).toList()));

        Map<String, JiraUser> users = new LinkedHashMap<>();
        linked.values().forEach(l -> l.forEach(b -> { if (b.assignee() != null) users.putIfAbsent(AccountMapper.normalize(b.assignee().account()), b.assignee()); }));
        Set<String> emails = new LinkedHashSet<>();
        users.values().forEach(u -> { if (u.email() != null) emails.add(u.email()); });
        Map<String, String> byEmail = emails.isEmpty() ? Map.of() : contacts.findOpenIdsByEmail(emails);
        Map<String, String> byAccount = users.values().stream().anyMatch(u -> !byEmail.containsKey(AccountMapper.normalize(u.email())))
                ? adminConfig.loadMappings() : Map.of();
        Map<String, PersonRef> people = AccountMapper.map(users.values(), byEmail, byAccount);

        List<Item> out = new ArrayList<>();
        for (TaskRow s : stories) {
            for (JiraIssue b : linked.getOrDefault(s.key(), List.of())) {
                PersonRef p = b.assignee() == null ? null : people.get(AccountMapper.normalize(b.assignee().account()));
                String group = storyGroups.get(s.key());
                if (group == null && b.assignee() != null) group = accountGroups.get(AccountMapper.normalize(b.assignee().account()));
                out.add(new Item(s.key(), s.title() == null ? "" : s.title(), b, p, group));
            }
        }
        return out;
    }

    private <T> T call(Supplier<T> action) {
        var outcome = retry.run(action);
        if (!outcome.success()) throw outcome.failure();
        return outcome.value();
    }

    private static boolean isDone(JiraIssue bug) { return "done".equalsIgnoreCase(bug.statusCategoryKey()); }

    private static String account(JiraIssue bug) { return bug.assignee() == null ? null : bug.assignee().account(); }

    private static String name(Item it) {
        if (it.bug().assignee() == null) return null;
        String n = it.bug().assignee().displayName();
        return n == null || n.isBlank() ? it.bug().assignee().account() : n;
    }

    private static String personText(Item it) { return it.assignee() == null ? "未分配" : it.assignee().displayText(); }

    private static String lastComment(JiraIssue bug) {
        List<JiraComment> cs = bug.comments();
        if (cs == null || cs.isEmpty()) return "";
        JiraComment c = cs.get(cs.size() - 1);
        String text = c.text() == null ? "" : c.text().replaceAll("\\s+", " ").trim();
        if (text.length() > COMMENT_EXCERPT) text = text.substring(0, COMMENT_EXCERPT) + "…";
        return c.author() + "：" + text;
    }

    private String url(String key) { return jiraBaseUrl + "/browse/" + key; }
}
