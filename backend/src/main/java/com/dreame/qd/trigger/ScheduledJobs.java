package com.dreame.qd.trigger;

import com.dreame.qd.integration.feishu.AdminConfigRepository;
import com.dreame.qd.integration.local.DailyStateStore;
import com.dreame.qd.model.Models.Holiday;
import com.dreame.qd.model.Models.ReminderResult;
import com.dreame.qd.model.Models.SyncResult;
import com.dreame.qd.model.Models.SyncTrigger;
import com.dreame.qd.model.QdException;
import com.dreame.qd.rule.WorkdayCalendar;
import com.dreame.qd.service.AlertService;
import com.dreame.qd.service.CommentPushService;
import com.dreame.qd.service.ReminderService;
import com.dreame.qd.service.SyncService;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.MonthDay;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * INT-01 定时任务入口。非工作日直接返回（INT-03）；所有异常在此兜底，保证单次失败不影响后续定时任务（04 1.5）。
 */
public class ScheduledJobs {
    public static final String JOB_SYNC_0900 = "sync0900";
    public static final String JOB_SYNC_1650 = "sync1650";
    public static final String JOB_REMIND = "remind1700";
    public static final String JOB_COMMENT = "commentPush0930";
    private static final Logger log = LoggerFactory.getLogger(ScheduledJobs.class);

    private final SyncService syncService;
    private final ReminderService reminderService;
    private final AdminConfigRepository adminConfig;
    private final AlertService alerts;
    private final DailyStateStore state;
    private final Clock clock;
    private final MonthDay calendarCheckStart;

    public ScheduledJobs(SyncService syncService, ReminderService reminderService, AdminConfigRepository adminConfig,
                         AlertService alerts, DailyStateStore state, Clock clock, MonthDay calendarCheckStart) {
        this.syncService = syncService;
        this.reminderService = reminderService;
        this.adminConfig = adminConfig;
        this.alerts = alerts;
        this.state = state;
        this.clock = clock;
        this.calendarCheckStart = calendarCheckStart;
    }

    private LocalTime remindDeadline;
    private CommentPushService commentPush;
    private LocalTime atSync0900, atSync1650, atRemind, atComment;

    /**
     * 各定时点的钟点。设置后，定时任务只在"当前时间已到该钟点"时才执行：电脑休眠期间错过的定时器会在唤醒时立刻补触发
     * （例如周末的 17:58 提醒在周一 08:53 触发），这类"过早的补触发"直接跳过，由真正的定点或补执行处理。
     */
    public void setScheduledTimes(LocalTime sync0900, LocalTime sync1650, LocalTime remind, LocalTime comment) {
        this.atSync0900 = sync0900;
        this.atSync1650 = sync1650;
        this.atRemind = remind;
        this.atComment = comment;
    }

    private boolean tooEarly(String label, LocalTime scheduled) {
        if (scheduled == null || !LocalTime.now(clock).isBefore(scheduled)) return false;
        log.warn("{}：触发时刻 {} 早于定点 {}（多半是休眠恢复后定时器补触发），本次跳过", label, LocalTime.now(clock).withNano(0), scheduled);
        return true;
    }

    public static final String JOB_BUG_NOTIFY = "bugNotify1000";
    private com.dreame.qd.service.BugNotifyService bugNotify;
    private LocalTime atBugNotify;

    /** Story 关联 Bug 群通知（可选）：配置启用后每个工作日定点发送汇总；变更检测挂在同步成功之后。 */
    public void setBugNotify(com.dreame.qd.service.BugNotifyService s, LocalTime at) { this.bugNotify = s; this.atBugNotify = at; }

    public boolean hasBugNotify() { return bugNotify != null; }

    /** 工作日 10:00：向各通知群发送"Story 关联 Bug"汇总。 */
    public void runBugNotify1000() {
        try {
            if (bugNotify == null) return;
            LocalDate today = today();
            if (!isWorkday(today)) { log.info("Bug 群汇总：今天不是法定工作日，跳过"); return; }
            if (tooEarly("Bug 群汇总", atBugNotify)) return;
            if (remindDeadline != null && !LocalTime.now(clock).isBefore(remindDeadline)) {
                log.warn("Bug 群汇总触发过晚（已过 {}），不发送", remindDeadline);
                return;
            }
            var r = bugNotify.sendDaily(today);
            if (r.success()) state.markRun(today, JOB_BUG_NOTIFY, clock.instant());
        } catch (Throwable t) {
            log.error("Bug 群汇总异常：{}", t.toString(), t);
        }
    }

    /** 评论回填（可选）：配置了副本表才启用。 */
    public void setCommentPush(CommentPushService s) { this.commentPush = s; }

    public boolean hasCommentPush() { return commentPush != null; }

    /** 工作日 9:30：把表格里「每日新增评论」写入 Jira；有写入则随后同步一次，让「评论」字段显示出来。 */
    public void runCommentPush0930() {
        try {
            if (commentPush == null) return;
            LocalDate today = today();
            if (!isWorkday(today)) { log.info("评论回填：今天不是法定工作日，跳过"); return; }
            if (tooEarly("评论回填", atComment)) return;
            var r = commentPush.push(today);
            if (r.success()) state.markRun(today, JOB_COMMENT, clock.instant());
            if (r.success() && r.posted() > 0) syncService.sync(SyncTrigger.AFTER_COMMENT_PUSH);
        } catch (Throwable t) {
            log.error("评论回填异常：{}", t.toString(), t);
        }
    }

    /** 提醒截止时间：定时器延迟到此之后才触发的 每日提醒不再发送（默认不限制）。 */
    public void setRemindDeadline(LocalTime deadline) { this.remindDeadline = deadline; }

    public void runSync0900() { runSync(SyncTrigger.SCHEDULED_0900, JOB_SYNC_0900, atSync0900); }

    public void runSync1650() { runSync(SyncTrigger.SCHEDULED_1650, JOB_SYNC_1650, atSync1650); }

    private void runSync(SyncTrigger trigger, String job, LocalTime scheduled) {
        try {
            LocalDate today = today();
            if (!isWorkday(today)) { log.info("{}：今天不是法定工作日，跳过", trigger.label()); return; }
            if (tooEarly(trigger.label(), scheduled)) return;
            SyncResult r = syncService.sync(trigger);
            if (r.success()) state.markRun(today, job, clock.instant());
        } catch (Throwable t) {
            log.error("{}异常：{}", trigger.label(), t.toString(), t);
        }
    }

    public void runRemind1700() {
        try {
            LocalDate today = today();
            if (!isWorkday(today)) { log.info("每日提醒：今天不是法定工作日，跳过"); return; }
            if (tooEarly("每日提醒", atRemind)) return;
            if (remindDeadline != null && !LocalTime.now(clock).isBefore(remindDeadline)) {
                log.warn("每日提醒触发过晚（已过截止时间 {}，可能是休眠后定时器延迟），不发送", remindDeadline);
                return;
            }
            ReminderResult r = reminderService.sendDailyReminders(today, false);
            if (r.success()) state.markRun(today, JOB_REMIND, clock.instant());
        } catch (Throwable t) {
            log.error("每日提醒异常：{}", t.toString(), t);
        }
    }

    /** 一次性补发：只给当天还没送达的人发送每日提醒（已送达的跳过），不影响正常的提醒时间。 */
    public void runRemindRetry() {
        try {
            LocalDate today = today();
            if (!isWorkday(today)) { log.info("补发提醒：今天不是法定工作日，跳过"); return; }
            reminderService.sendDailyReminders(today, true);
        } catch (Throwable t) {
            log.error("补发提醒异常：{}", t.toString(), t);
        }
    }

    /** 每周一 09:00：12 月 1 日起，次年日历未录入则提醒运维与备份；同一天只提醒一次。 */
    public void runCalendarCheck() {
        try {
            LocalDate today = today();
            if (MonthDay.from(today).isBefore(calendarCheckStart)) return;
            if (today.equals(state.load(today).lastCalendarCheck())) return;
            List<Holiday> holidays = adminConfig.load().holidays();
            int next = today.getYear() + 1;
            if (!WorkdayCalendar.isYearEntered(next, holidays)) {
                alerts.calendarMissing(next);
                state.markCalendarChecked(today);
            }
        } catch (Throwable t) {
            log.error("年底日历检查异常：{}", t.toString(), t);
        }
    }

    /** 工作日判断；管理表格读取失败时退化为"周一至周五"并写日志，避免因配置读取失败而漏同步。 */
    boolean isWorkday(LocalDate day) {
        try {
            return WorkdayCalendar.isWorkday(day, adminConfig.load().holidays());
        } catch (QdException e) {
            log.warn("读取节假日日历失败，按周一至周五判断：{}", e.summary());
            return WorkdayCalendar.isWorkday(day, List.of());
        }
    }

    private LocalDate today() { return LocalDate.now(clock); }
}
