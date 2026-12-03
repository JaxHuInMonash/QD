package com.dreame.qd.config;

import com.dreame.qd.integration.feishu.AdminConfigRepository;
import com.dreame.qd.integration.feishu.BitableClient;
import com.dreame.qd.integration.feishu.BitableCommentInbox;
import com.dreame.qd.integration.feishu.BitableTaskTableGateway;
import com.dreame.qd.integration.feishu.CommentInbox;
import com.dreame.qd.integration.local.CommentLedger;
import com.dreame.qd.service.CommentPushService;
import com.dreame.qd.integration.feishu.CardBuilder;
import com.dreame.qd.integration.feishu.ContactGateway;
import com.dreame.qd.integration.feishu.FeishuContactGateway;
import com.dreame.qd.integration.feishu.FeishuHttp;
import com.dreame.qd.integration.feishu.FeishuMessageGateway;
import com.dreame.qd.integration.feishu.MessageGateway;
import com.dreame.qd.integration.feishu.TaskTableGateway;
import com.dreame.qd.integration.jira.HttpJiraClient;
import com.dreame.qd.integration.jira.JiraClient;
import com.dreame.qd.integration.jira.RateLimiter;
import com.dreame.qd.integration.local.DailyStateStore;
import com.dreame.qd.rule.ReminderComposer;
import com.dreame.qd.rule.TaskMapper;
import com.dreame.qd.service.AlertService;
import com.dreame.qd.service.ReminderService;
import com.dreame.qd.service.RetryExecutor;
import com.dreame.qd.service.SyncService;
import com.dreame.qd.trigger.CatchUpRunner;
import com.dreame.qd.integration.feishu.ChatGateway;
import com.dreame.qd.integration.feishu.FeishuChatGateway;
import com.dreame.qd.integration.local.BugSnapshotStore;
import com.dreame.qd.service.BugNotifyService;
import com.dreame.qd.trigger.LongConnectionListener;
import com.dreame.qd.trigger.ManualSyncHandler;
import com.dreame.qd.trigger.ScheduledJobs;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;

/** 装配所有组件。构造时先校验配置：有错误则拒绝启动（04 1.4、Q4），并尽力通知运维负责人与备份负责人。 */
@Configuration
@EnableConfigurationProperties(QdProperties.class)
public class AppConfig {
    private static final Logger log = LoggerFactory.getLogger(AppConfig.class);

    private final QdProperties props;
    private final ZoneId zone;

    public AppConfig(QdProperties props) {
        this.props = props;
        var errors = ConfigValidator.validate(props);
        if (!errors.isEmpty()) {
            StringBuilder sb = new StringBuilder("QD-CONFIG-001 配置有误，拒绝启动：");
            errors.forEach(e -> sb.append("\n  · ").append(e));
            sb.append("\n修改方法：编辑 application.yml / config 目录下的覆盖配置，或设置对应的环境变量后重启。");
            log.error(sb.toString());
            notifyConfigErrors(errors);
            throw new IllegalStateException(sb.toString());
        }
        this.zone = ZoneId.of(props.getTimezone());
    }

    @Bean Clock clock() { return Clock.system(zone); }

    @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }

    @Bean TaskMapper taskMapper() { return new TaskMapper(props.getJira().getIssueTypes(), props.getJira().getBaseUrl()); }

    @Bean RetryExecutor retryExecutor() { return new RetryExecutor(props.getHttp().getRetryInterval()); }

    @Bean JiraClient jiraClient(ObjectMapper mapper) {
        return new HttpJiraClient(props, mapper, new RateLimiter(props.getJira().getMaxRequestsPerMinute(), 60_000));
    }

    @Bean FeishuHttp feishuHttp(ObjectMapper mapper) { return new FeishuHttp(props, mapper); }

    @Bean BitableClient bitableClient(FeishuHttp http) { return new BitableClient(http); }

    @Bean TaskTableGateway taskTableGateway(BitableClient c, TaskMapper m) { return new BitableTaskTableGateway(c, props, m); }

    @Bean AdminConfigRepository adminConfigRepository(BitableClient c) { return new AdminConfigRepository(c, props); }

    @Bean ContactGateway contactGateway(FeishuHttp http) { return new FeishuContactGateway(http); }

    @Bean MessageGateway messageGateway(FeishuHttp http) { return new FeishuMessageGateway(http); }

    @Bean CardBuilder cardBuilder(ObjectMapper mapper) { return new CardBuilder(mapper, zone); }

    @Bean DailyStateStore dailyStateStore(ObjectMapper mapper) { return new DailyStateStore(Path.of(props.getStorage().getStateFile()), mapper); }

    @Bean ReminderComposer reminderComposer(TaskMapper m) { return new ReminderComposer(m, props.getFeishu().getMain().getViewMineUrl(), props.getFeishu().getMain().getViewAllUrl()); }

    @Bean AlertService alertService(MessageGateway g, CardBuilder c, Clock clock) { return new AlertService(g, c, props, clock); }

    /** 评论收件箱：「全部任务」与「个人清单」两张表的「每日新增评论」合并处理。 */
    @Bean CommentInbox commentInbox(BitableClient c) {
        var main = props.getFeishu().getMain();
        java.util.List<CommentInbox> parts = new java.util.ArrayList<>();
        parts.add(new BitableCommentInbox(c, props, main.getTaskTableId()));
        if (main.getMineTableId() != null && !main.getMineTableId().isBlank()) parts.add(new BitableCommentInbox(c, props, main.getMineTableId()));
        return new com.dreame.qd.integration.feishu.CompositeCommentInbox(parts);
    }

    @Bean CommentLedger commentLedger(ObjectMapper mapper) {
        return new CommentLedger(Path.of(props.getStorage().getStateFile()).resolveSibling("posted-comments.json"), mapper);
    }

    @Bean com.dreame.qd.integration.local.CommentAuthorStore commentAuthorStore(ObjectMapper mapper) {
        return new com.dreame.qd.integration.local.CommentAuthorStore(Path.of(props.getStorage().getStateFile()).resolveSibling("comment-authors.json"), mapper);
    }

    @Bean CommentPushService commentPushService(CommentInbox inbox, JiraClient jira, CommentLedger ledger, RetryExecutor retry,
                                                AlertService alerts, Clock clock, com.dreame.qd.integration.local.CommentAuthorStore authors) {
        return new CommentPushService(inbox, jira, ledger, retry, alerts, clock, authors);
    }

    @Bean ChatGateway chatGateway(FeishuHttp http) { return new FeishuChatGateway(http); }

    @Bean BugSnapshotStore bugSnapshotStore(ObjectMapper mapper) {
        return new BugSnapshotStore(Path.of(props.getStorage().getStateFile()).resolveSibling("bug-snapshot.json"), mapper);
    }

    @Bean BugNotifyService bugNotifyService(TaskTableGateway table, JiraClient jira, AdminConfigRepository admin, ContactGateway contacts,
                                            ChatGateway chats, CardBuilder cards, BugSnapshotStore snapshots, DailyStateStore state,
                                            RetryExecutor retry, AlertService alerts, Clock clock) {
        return new BugNotifyService(table, jira, admin, contacts, chats, cards, snapshots, state, retry, alerts, clock,
                props.getJira().getBaseUrl(), props.getBugNotify().getMaxBugsPerCard());
    }

    @Bean SyncService syncService(JiraClient jira, ContactGateway contacts, AdminConfigRepository admin, TaskTableGateway table,
                                  BitableClient bitable, CommentInbox inbox, TaskMapper tm, RetryExecutor retry, AlertService alerts, Clock clock,
                                  BugNotifyService bugNotify, CommentPushService commentPush) {
        SyncService svc = new SyncService(jira, contacts, admin, table, tm, retry, alerts, clock);
        if (props.getBugNotify().isEnabled()) {
            svc.setAfterSync(bugNotify::detectChanges);
            log.info("Story 关联 Bug 群通知已启用：每个工作日 {} 发送汇总，同步成功后检测变更", props.getBugNotify().getTime());
        }
        // 同步写表会把每行的「修改人」改成机器人：写表之前先记下待回填评论的真人修改人
        svc.setMirrorGuard(() -> {
            var pending = inbox.listPending();
            commentPush.rememberAuthors(pending);
            return pending.stream().map(CommentInbox.Pending::key).collect(java.util.stream.Collectors.toSet());
        });
        String mine = props.getFeishu().getMain().getMineTableId();
        if (mine != null && !mine.isBlank()) {
            svc.setMirrors(java.util.List.of(new BitableTaskTableGateway(bitable, props, tm, mine)));
            log.info("同步将同时写入副本表格（个人清单）：{}", mine);
        }
        log.info("评论回填每个工作日 {}（全部任务与个人清单）", props.getSchedule().getCommentPushTime());
        return svc;
    }

    @Bean ReminderService reminderService(TaskTableGateway table, AdminConfigRepository admin, ContactGateway contacts, JiraClient jira,
                                          ReminderComposer composer, CardBuilder cards, MessageGateway messages, DailyStateStore state,
                                          RetryExecutor retry, AlertService alerts, Clock clock) {
        ReminderService svc = new ReminderService(table, admin, contacts, jira, composer, cards, messages, state, retry, alerts, clock);
        svc.setOnlyOpenIds(props.getReminderTestOpenIds());
        if (!props.getReminderTestOpenIds().isEmpty()) log.warn("联调模式：每日提醒仅发送给 {} 人", props.getReminderTestOpenIds().size());
        return svc;
    }

    @Bean ScheduledJobs scheduledJobs(SyncService sync, ReminderService reminder, AdminConfigRepository admin, AlertService alerts,
                                      DailyStateStore state, Clock clock, CommentPushService commentPush, BugNotifyService bugNotify) {
        ScheduledJobs jobs = new ScheduledJobs(sync, reminder, admin, alerts, state, clock, ConfigValidator.parseMonthDay(props.getSchedule().getCalendarCheckStart()));
        jobs.setRemindDeadline(ConfigValidator.parseTime(props.getSchedule().getRemindCatchupDeadline()));
        var sc = props.getSchedule();
        jobs.setScheduledTimes(ConfigValidator.parseTime(sc.getSyncTimes().get(0)), ConfigValidator.parseTime(sc.getSyncTimes().get(1)),
                ConfigValidator.parseTime(sc.getRemindTime()), ConfigValidator.parseTime(sc.getCommentPushTime()));
        jobs.setCommentPush(commentPush);
        if (props.getBugNotify().isEnabled()) jobs.setBugNotify(bugNotify, ConfigValidator.parseTime(props.getBugNotify().getTime()));
        return jobs;
    }

    @Bean CatchUpRunner catchUpRunner(ScheduledJobs jobs, SyncService sync, ReminderService reminder, DailyStateStore state, Clock clock) {
        var s = props.getSchedule();
        CatchUpRunner runner = new CatchUpRunner(jobs, sync, reminder, state, clock, ConfigValidator.parseTime(s.getSyncTimes().get(0)),
                ConfigValidator.parseTime(s.getSyncTimes().get(1)), ConfigValidator.parseTime(s.getRemindTime()),
                ConfigValidator.parseTime(s.getRemindCatchupDeadline()));
        runner.setCommentPushTime(ConfigValidator.parseTime(s.getCommentPushTime()));
        if (props.getBugNotify().isEnabled()) runner.setBugNotifyTime(ConfigValidator.parseTime(props.getBugNotify().getTime()));
        return runner;
    }

    @Bean ManualSyncHandler manualSyncHandler(SyncService sync, ObjectMapper mapper, CommentPushService commentPush, ChatGateway chats) {
        ManualSyncHandler h = new ManualSyncHandler(sync, mapper);
        h.setCommentPush(commentPush, () -> LocalDate.now(zone));
        h.setReplier(chats, props.getInstanceName());
        h.setRelayTo(props.getManualSyncRelayTo().stream().map(s -> java.nio.file.Path.of(s)).toList());
        return h;
    }

    @Bean(destroyMethod = "stop") LongConnectionListener longConnectionListener(ManualSyncHandler handler) {
        return new LongConnectionListener(props.getFeishu().getAppId(), props.getFeishu().getAppSecret(), handler);
    }

    @Bean ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler s = new ThreadPoolTaskScheduler();
        s.setPoolSize(2);
        s.setThreadNamePrefix("qd-job-");
        return s;
    }

    /** 启动顺序：建立长连接 → 注册定时点（北京时间）→ 后台补执行当天错过的定时点。 */
    @Bean ApplicationRunner starter(LongConnectionListener listener, ManualSyncHandler manualHandler, ThreadPoolTaskScheduler scheduler, ScheduledJobs jobs, CatchUpRunner catchUp) {
        return (ApplicationArguments args) -> {
            if (props.getFeishu().isLongConnection()) listener.start(); else log.info("长连接已关闭（qd.feishu.long-connection=false），本实例不响应 #QD立即同步");
            var s = props.getSchedule();
            scheduler.schedule(jobs::runSync0900, cron(s.getSyncTimes().get(0), "*"));
            scheduler.schedule(jobs::runSync1650, cron(s.getSyncTimes().get(1), "*"));
            scheduler.schedule(jobs::runRemind1700, cron(s.getRemindTime(), "*"));
            scheduler.schedule(jobs::runCommentPush0930, cron(s.getCommentPushTime(), "*"));
            if (props.getBugNotify().isEnabled()) scheduler.schedule(jobs::runBugNotify1000, cron(props.getBugNotify().getTime(), "*"));
            String[] cal = ConfigValidator.parseCalendarCheck(s.getCalendarCheck());
            scheduler.schedule(jobs::runCalendarCheck, cron(cal[1], cal[0]));
            if (!s.getRemindRetryAt().isBlank()) {
                java.time.Instant at = java.time.LocalDateTime.parse(s.getRemindRetryAt()).atZone(zone).toInstant();
                if (at.isAfter(java.time.Instant.now())) {
                    scheduler.schedule(jobs::runRemindRetry, at);
                    log.info("已安排一次性补发提醒：{}（只发送当天未送达的人）", s.getRemindRetryAt());
                } else log.info("一次性补发提醒时间 {} 已过，不再安排", s.getRemindRetryAt());
            }
            if (!props.getManualSyncRelayFrom().isBlank()) {
                java.nio.file.Path signal = java.nio.file.Path.of(props.getManualSyncRelayFrom());
                scheduler.scheduleWithFixedDelay(() -> manualHandler.pollRelay(signal), java.time.Duration.ofSeconds(5));
                log.info("已开启立即同步转发监听：{}", signal);
            }
            scheduler.execute(catchUp::runOnStartup);
            // 休眠 / 断网 / 定时器延迟后恢复：每 5 分钟检查一次是否有错过的定时点（首次检查在 5 分钟后）
            scheduler.scheduleWithFixedDelay(catchUp::runPeriodic, java.time.Instant.now().plus(java.time.Duration.ofMinutes(5)), java.time.Duration.ofMinutes(5));
            log.info("QD助手已启动：同步 {}，提醒 {}，补发截止 {}", s.getSyncTimes(), s.getRemindTime(), s.getRemindCatchupDeadline());
        };
    }

    private CronTrigger cron(String hhmm, String dayOfWeek) {
        LocalTime t = LocalTime.parse(hhmm);
        return new CronTrigger("0 " + t.getMinute() + " " + t.getHour() + " * * " + dayOfWeek, zone);
    }

    /** 飞书相关配置本身正确时，把配置错误同时私聊运维与备份负责人（尽力而为，失败只写日志）。 */
    private void notifyConfigErrors(java.util.List<String> errors) {
        var f = props.getFeishu();
        boolean canSend = ok(f.getAppId()) && ok(f.getAppSecret()) && !f.getOpsOpenIds().isEmpty()
                && f.getOpsOpenIds().stream().noneMatch(s -> s == null || s.isBlank() || s.startsWith("<"));
        if (!canSend) return;
        try {
            ObjectMapper mapper = new ObjectMapper();
            CardBuilder cards = new CardBuilder(mapper, zone);
            AlertService alerts = new AlertService(new FeishuMessageGateway(new FeishuHttp(props, mapper)), cards, props, Clock.system(zone));
            alerts.custom("QD助手启动失败", "QD-CONFIG-001 配置有误，服务未启动：\n" + String.join("\n", errors.stream().map(e -> "· " + e).toList()));
        } catch (RuntimeException e) {
            log.error("配置错误通知发送失败：{}", e.getMessage());
        }
    }

    private static boolean ok(String s) { return s != null && !s.isBlank() && !s.startsWith("<"); }
}
