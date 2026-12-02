package com.dreame.qd.rule;

import com.dreame.qd.model.Models.ReminderItem;
import com.dreame.qd.model.Models.ReminderMessage;
import com.dreame.qd.model.Models.ReminderSection;
import com.dreame.qd.model.Models.ReminderTarget;
import com.dreame.qd.model.Models.TaskRow;
import com.dreame.qd.model.Models.TaskType;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;

/**
 * INT-10 生成提醒消息：Story / Task / Bug 三段，每段"共 N 条"（0 也显示）+ 最多 3 条。
 * 排序：有计划完成日期的在前，按日期从早到晚（即延期最久的在前，其后是即将到期的）；没有日期的在后，
 * 两组内部都按创建时间早→晚。条目后附括号：已延期 N 天 / 今天到期 / 计划 N 天内完成（天数按自然日）。
 */
public final class ReminderComposer {
    public static final int MAX_ITEMS = 3;

    private final TaskMapper taskMapper;
    private final String viewMineUrl;
    private final String viewAllUrl;

    public ReminderComposer(TaskMapper taskMapper, String viewMineUrl, String viewAllUrl) {
        this.taskMapper = taskMapper;
        this.viewMineUrl = viewMineUrl;
        this.viewAllUrl = viewAllUrl;
    }

    /** 不带日期的旧入口：不标注延期。 */
    public ReminderMessage compose(ReminderTarget target, Instant dataAsOf) { return compose(target, dataAsOf, null); }

    /** @param today 提醒当天（北京时间）；为 null 时不标注延期、不按日期排序 */
    public ReminderMessage compose(ReminderTarget target, Instant dataAsOf, LocalDate today) {
        Comparator<TaskRow> byCreated = Comparator.comparing(TaskRow::created, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(TaskRow::key);
        Comparator<TaskRow> order = today == null ? byCreated
                : Comparator.comparing(TaskRow::plannedDue, Comparator.nullsLast(Comparator.<LocalDate>naturalOrder())).thenComparing(byCreated);
        List<ReminderSection> sections = java.util.Arrays.stream(TaskType.values()).map(type -> {
            List<TaskRow> list = target.tasks().stream().filter(r -> r.type() == type).sorted(order).toList();
            List<ReminderItem> items = list.stream().limit(MAX_ITEMS)
                    .map(r -> new ReminderItem(r.key(), taskMapper.browseUrl(r.key()), r.title(), r.status(), dueNote(r.plannedDue(), today)))
                    .toList();
            return new ReminderSection(type, list.size(), items);
        }).toList();
        return new ReminderMessage(target.openId(), dataAsOf, sections, viewMineUrl, viewAllUrl);
    }

    /** 已延期 N 天 / 今天到期 / 计划 N 天内完成；没有日期返回 null。 */
    public static String dueNote(LocalDate due, LocalDate today) {
        if (due == null || today == null) return null;
        long days = ChronoUnit.DAYS.between(today, due);
        if (days < 0) return "已延期 " + (-days) + " 天";
        if (days == 0) return "今天到期";
        return "计划 " + days + " 天内完成";
    }
}
