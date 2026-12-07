package com.dreame.qd.trigger;

import com.dreame.qd.integration.local.DailyStateStore;
import com.dreame.qd.model.Models.DailyState;
import com.dreame.qd.model.Models.ReminderResult;
import com.dreame.qd.model.Models.SyncResult;
import com.dreame.qd.model.Models.SyncTrigger;
import com.dreame.qd.service.ReminderService;
import com.dreame.qd.service.SyncService;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * INT-02 启动补执行（02 2.5）：
 * 当天（法定工作日）错过 09:00 / 17:55 同步 → 立即补同步一次；
 * 错过 每日提醒且当前时间早于截止时间（默认 20:00）→ 先补同步再补发提醒；已过截止时间或非工作日 → 不补。
 * 每人每天最多 1 条由本地状态文件保证。
 */
public class CatchUpRunner {
    private static final Logger log = LoggerFactory.getLogger(CatchUpRunner.class);

    private final ScheduledJobs jobs;
    private final SyncService syncService;
    private final ReminderService reminderService;
    private final DailyStateStore state;
    private final Clock clock;
    private final LocalTime sync0900;
    private final LocalTime sync1650;
    private final LocalTime remindTime;
    private final LocalTime deadline;
    private LocalTime commentPushTime;
    private LocalTime bugNotifyTime;

    /** Story 关联 Bug 群汇总的定时点（可选）；设置后错过的汇总也会补发（过了提醒截止时间则不补）。 */
    public void setBugNotifyTime(LocalTime t) { this.bugNotifyTime = t; }

    /** 评论回填的定时点（可选）；设置后休眠 / 断网恢复时也会补跑错过的回填。 */
    public void setCommentPushTime(LocalTime t) { this.commentPushTime = t; }

    public CatchUpRunner(ScheduledJobs jobs, SyncService syncService, ReminderService reminderService, DailyStateStore state,
                         Clock clock, LocalTime sync0900, LocalTime sync1650, LocalTime remindTime, LocalTime deadline) {
        this.jobs = jobs;
        this.syncService = syncService;
        this.reminderService = reminderService;
        this.state = state;
        this.clock = clock;
        this.sync0900 = sync0900;
        this.sync1650 = sync1650;
        this.remindTime = remindTime;
        this.deadline = deadline;
    }

    /** 周期检查时，定时点过后多久才算"错过"，避免与正常定时任务同时执行。 */
    static final Duration PERIODIC_GRACE = Duration.ofMinutes(3);

    /** 周期检查中已尝试补过的定时点（日期|任务）：首次尝试之后，失败的定时点在截止时间前每 5 分钟重试。 */
    private final Set<String> attempted = ConcurrentHashMap.newKeySet();

    /** 启动补执行：当天已过的定时点立即补。 */
    public void runOnStartup() { run(Duration.ZERO, false); }

    /** 周期检查（休眠 / 断网 / 定时器延迟后恢复）：定时点已过 3 分钟仍无成功记录则补；失败则截止时间前每 5 分钟重试。 */
    public void runPeriodic() { run(PERIODIC_GRACE, true); }

    private void run(Duration grace, boolean oncePerPoint) {
        try {
            LocalDate today = LocalDate.now(clock);
            LocalTime now = LocalTime.now(clock);
            if (!jobs.isWorkday(today)) { log.info("补执行：今天不是法定工作日，不补"); return; }
            DailyState s = state.load(today);
            boolean need0900 = due(now, sync0900, grace) && !s.runs().containsKey(ScheduledJobs.JOB_SYNC_0900)
                    && claim(oncePerPoint, today, ScheduledJobs.JOB_SYNC_0900);
            boolean need1650 = due(now, sync1650, grace) && !s.runs().containsKey(ScheduledJobs.JOB_SYNC_1650)
                    && claim(oncePerPoint, today, ScheduledJobs.JOB_SYNC_1650);
            boolean needRemind = due(now, remindTime, grace) && now.isBefore(deadline) && !s.runs().containsKey(ScheduledJobs.JOB_REMIND)
                    && claim(oncePerPoint, today, ScheduledJobs.JOB_REMIND);
            boolean needPush = commentPushTime != null && jobs.hasCommentPush() && due(now, commentPushTime, grace)
                    && !s.runs().containsKey(ScheduledJobs.JOB_COMMENT) && claim(oncePerPoint, today, ScheduledJobs.JOB_COMMENT);
            boolean needBug = bugNotifyTime != null && jobs.hasBugNotify() && due(now, bugNotifyTime, grace) && now.isBefore(deadline)
                    && !s.runs().containsKey(ScheduledJobs.JOB_BUG_NOTIFY) && claim(oncePerPoint, today, ScheduledJobs.JOB_BUG_NOTIFY);
            boolean needSync = need0900 || need1650 || needRemind;
            if (!needSync && !needPush && !needBug) {
                if (!oncePerPoint) log.info("补执行：当天无错过的定时点");
                return;
            }

            log.info("补执行：同步={}，提醒={}，评论回填={}", needSync, needRemind, needPush);
            if (needSync) {
                SyncResult r = syncService.sync(SyncTrigger.CATCH_UP);
                if (r.success()) {
                    if (need0900 || needRemind) state.markRun(today, ScheduledJobs.JOB_SYNC_0900, clock.instant());
                    if (need1650 || needRemind) state.markRun(today, ScheduledJobs.JOB_SYNC_1650, clock.instant());
                }
            }
            if (needPush) jobs.runCommentPush0930();
            if (needBug) jobs.runBugNotify1000();
            if (needRemind) {
                ReminderResult rr = reminderService.sendDailyReminders(today, true);
                if (rr.success()) state.markRun(today, ScheduledJobs.JOB_REMIND, clock.instant());
            }
        } catch (Throwable t) {
            log.error("补执行异常：{}", t.toString(), t);
        }
    }

    private static boolean due(LocalTime now, LocalTime point, Duration grace) {
        return !now.isBefore(point.plus(grace));
    }

    /**
     * 周期检查时：每个定时点当天第一次尝试总是允许；之后只要仍无成功记录，截止时间（默认 20:00）前每次周期检查（5 分钟）继续重试。
     * 启动补执行不受限制。失败通知由 SyncService 限制为每天一次（CATCH_UP 失败不重复通知）。
     */
    private boolean claim(boolean oncePerPoint, LocalDate day, String job) {
        if (!oncePerPoint) return true;
        boolean first = attempted.add(day + "|" + job);
        return first || LocalTime.now(clock).isBefore(deadline);
    }
}
