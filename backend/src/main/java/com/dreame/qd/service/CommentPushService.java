package com.dreame.qd.service;

import com.dreame.qd.integration.feishu.CommentInbox;
import com.dreame.qd.integration.feishu.CommentInbox.Pending;
import com.dreame.qd.integration.jira.JiraClient;
import com.dreame.qd.integration.local.CommentLedger;
import com.dreame.qd.model.QdException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * INT-14 评论回填：把「我的未完成任务」里「每日新增评论」非空的内容，以服务账号写入对应 Jira Issue 的评论，
 * 正文前加署名【来自飞书 · 经办人 · 日期】；成功后清空该字段（再次同步后会出现在「评论」字段里）。
 * 幂等：写入成功即登记台账；若清空失败，下次不会重复写入，只重试清空。单条失败不影响其他条，汇总通知运维。
 */
public class CommentPushService {
    private static final Logger log = LoggerFactory.getLogger(CommentPushService.class);

    public record Result(boolean success, String code, String message, Instant finishedAt, int posted, int failed) {}

    private final CommentInbox inbox;
    private final JiraClient jira;
    private final CommentLedger ledger;
    private final RetryExecutor retry;
    private final AlertService alerts;
    private final Clock clock;
    private final com.dreame.qd.integration.local.CommentAuthorStore authors;

    public CommentPushService(CommentInbox inbox, JiraClient jira, CommentLedger ledger, RetryExecutor retry,
                              AlertService alerts, Clock clock) {
        this(inbox, jira, ledger, retry, alerts, clock, null);
    }

    public CommentPushService(CommentInbox inbox, JiraClient jira, CommentLedger ledger, RetryExecutor retry,
                              AlertService alerts, Clock clock, com.dreame.qd.integration.local.CommentAuthorStore authors) {
        this.inbox = inbox;
        this.jira = jira;
        this.ledger = ledger;
        this.retry = retry;
        this.alerts = alerts;
        this.clock = clock;
        this.authors = authors;
    }

    /**
     * 记下每条待回填评论当前的真人修改人。必须在同步写表之前调用（同步会把修改人改成机器人）。
     * 修改人为空（没有该字段或已被机器人覆盖）的不记录，已记录的保持不变。
     */
    public void rememberAuthors(List<Pending> pending) {
        if (authors == null) return;
        for (Pending p : pending) {
            if (p.modifierName() != null) authors.remember(CommentLedger.keyOf(p.key(), p.text()), p.modifierName(), clock.instant());
        }
    }

    /** 署名：当前真人修改人 > 同步前记下的修改人 > 任务经办人。 */
    private String authorOf(Pending p, String entry) {
        if (p.modifierName() != null) return p.modifierName();
        if (authors != null) return authors.find(entry, clock.instant()).orElse(p.author());
        return p.author();
    }

    /** synchronized：定时点与补执行（或按钮）可能同时触发，不加锁会各自读到同一批待回填内容而重复写入 Jira。 */
    public synchronized Result push(LocalDate date) {
        var listed = retry.run(inbox::listPending);
        if (!listed.success()) {
            QdException e = listed.failure();
            log.error("评论回填无法读取表格：{}", e.summary());
            alerts.custom("评论回填失败", "评论回填因无法读取表格而未执行。\n原因：" + e.summary() + "\n待回填的内容仍保留在表格里，下一个工作日 9:30 会再次尝试。");
            return new Result(false, e.errorCode().code(), e.getMessage(), clock.instant(), 0, 0);
        }
        rememberAuthors(listed.value());
        int posted = 0;
        List<String> problems = new ArrayList<>();
        for (Pending p : listed.value()) {
            String entry = CommentLedger.keyOf(p.key(), p.text());
            if (!ledger.isPosted(entry, clock.instant())) {
                String body = "【来自飞书 · " + authorOf(p, entry) + " · " + date + "】\n" + p.text();
                var r = retry.run(() -> { jira.addComment(p.key(), body); return Boolean.TRUE; });
                if (!r.success()) {
                    log.warn("评论回填失败 {}：{}", p.key(), r.failure().summary());
                    problems.add(p.key() + "（" + authorOf(p, entry) + "）：" + r.failure().getMessage() + "，内容保留在表格中");
                    continue;
                }
                ledger.markPosted(entry, clock.instant());
                posted++;
            }
            var cleared = retry.run(() -> { inbox.clear(p.recordId()); return Boolean.TRUE; });
            if (!cleared.success()) {
                log.warn("评论已写入 Jira 但清空表格字段失败 {}：{}", p.key(), cleared.failure().summary());
                problems.add(p.key() + "（" + authorOf(p, entry) + "）：评论已写入 Jira，但清空「每日新增评论」失败，请手动清空（不会重复写入）");
            }
        }
        if (!problems.isEmpty()) {
            alerts.custom("评论回填有 " + problems.size() + " 条异常", date + " 9:30 评论回填完成，已写入 " + posted + " 条；以下异常：\n" + String.join("\n", problems));
        }
        log.info("评论回填完成：写入 Jira {} 条，异常 {} 条", posted, problems.size());
        return new Result(true, "OK", "已写入 " + posted + " 条，异常 " + problems.size() + " 条", clock.instant(), posted, problems.size());
    }
}
