package com.dreame.qd.model;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 跨层业务对象（03 第 8 章）。 */
public final class Models {
    private Models() {}

    /** 表格类型。 */
    public enum TaskType {
        STORY("Story"), TASK("Task"), BUG("Bug");
        private final String label;
        TaskType(String label) { this.label = label; }
        public String label() { return label; }
        public static TaskType fromLabel(String s) {
            for (TaskType t : values()) if (t.label.equals(s)) return t;
            return null;
        }
    }

    /** 状态类别（"完成"类不会进入主表格）。 */
    public enum StatusCategory {
        TODO("待办"), IN_PROGRESS("进行中");
        private final String label;
        StatusCategory(String label) { this.label = label; }
        public String label() { return label; }
        public static StatusCategory fromLabel(String s) {
            for (StatusCategory c : values()) if (c.label.equals(s)) return c;
            return null;
        }
    }

    public enum SyncTrigger {
        SCHEDULED_0900("上午定时同步"), SCHEDULED_1650("下午定时同步"), MANUAL("手动同步"), CATCH_UP("补执行同步"),
        AFTER_COMMENT_PUSH("评论回填后同步");
        private final String label;
        SyncTrigger(String label) { this.label = label; }
        public String label() { return label; }
    }

    public record JiraUser(String account, String displayName, String email) {}

    /** Jira 评论（正文已转为纯文本）。 */
    public record JiraComment(String author, Instant created, String text) {}

    public record JiraIssue(String key, String summary, String typeName, String projectKey,
                            JiraUser assignee, JiraUser reporter, String statusName,
                            String statusCategoryKey, String priority, Instant created, Instant updated,
                            String description, List<JiraComment> comments, java.time.LocalDate plannedDue) {
        /** 不含计划完成日期的构造。 */
        public JiraIssue(String key, String summary, String typeName, String projectKey, JiraUser assignee, JiraUser reporter,
                         String statusName, String statusCategoryKey, String priority, Instant created, Instant updated,
                         String description, List<JiraComment> comments) {
            this(key, summary, typeName, projectKey, assignee, reporter, statusName, statusCategoryKey, priority,
                    created, updated, description, comments, null);
        }

        /** 不含描述 / 评论的简化构造（测试与不关心这两项的场景）。 */
        public JiraIssue(String key, String summary, String typeName, String projectKey, JiraUser assignee,
                         JiraUser reporter, String statusName, String statusCategoryKey, String priority,
                         Instant created, Instant updated) {
            this(key, summary, typeName, projectKey, assignee, reporter, statusName, statusCategoryKey, priority,
                    created, updated, "", List.of(), null);
        }
    }

    /** 账号对应结果。displayText 如 "孙伟（未对应）"。 */
    public record PersonRef(JiraUser jiraUser, String feishuOpenId, String displayText, boolean mapped) {}

    /** 主表格中的一行（03 2.1）。recordId 仅后端内部使用，新建时为 null。 */
    public record TaskRow(String recordId, String key, String title, TaskType type, String project,
                          String assigneeOpenId, String assigneeDisplay, String reporter, String status,
                          StatusCategory category, String priority, Instant created, Instant updated,
                          Instant syncedAt, String description, String comments, java.time.LocalDate plannedDue) {
        /** 不含计划完成日期的构造。 */
        public TaskRow(String recordId, String key, String title, TaskType type, String project,
                       String assigneeOpenId, String assigneeDisplay, String reporter, String status,
                       StatusCategory category, String priority, Instant created, Instant updated,
                       Instant syncedAt, String description, String comments) {
            this(recordId, key, title, type, project, assigneeOpenId, assigneeDisplay, reporter, status, category,
                    priority, created, updated, syncedAt, description, comments, null);
        }

        /** 不含描述 / 评论的构造（从表格读回现有行时只需要键与记录 ID）。 */
        public TaskRow(String recordId, String key, String title, TaskType type, String project,
                       String assigneeOpenId, String assigneeDisplay, String reporter, String status,
                       StatusCategory category, String priority, Instant created, Instant updated, Instant syncedAt) {
            this(recordId, key, title, type, project, assigneeOpenId, assigneeDisplay, reporter, status, category,
                    priority, created, updated, syncedAt, null, null, null);
        }

        public TaskRow withRecordId(String id) {
            return new TaskRow(id, key, title, type, project, assigneeOpenId, assigneeDisplay, reporter,
                    status, category, priority, created, updated, syncedAt, description, comments, plannedDue);
        }
    }

    public record ReminderTarget(String openId, String displayName, List<TaskRow> tasks) {}

    public record Undelivered(String person, String reason) {}

    public record RecipientResolution(List<ReminderTarget> targets, List<Undelivered> undelivered) {}

    public record Holiday(LocalDate date, boolean makeup, String name) {}

    /** 管理表格读取结果。mappings：Jira 账号（小写）→ 飞书 open_id。 */
    public record AdminConfig(Set<String> excludes, Map<String, String> mappings, List<Holiday> holidays) {}

    public record DailyState(LocalDate date, Map<String, Instant> runs, Set<String> sentOpenIds,
                             LocalDate lastCalendarCheck) {
        public static DailyState empty(LocalDate date) {
            return new DailyState(date, new java.util.HashMap<>(), new java.util.HashSet<>(), null);
        }
    }

    public record SyncResult(SyncTrigger trigger, boolean success, String code, int count, int retried,
                             String message, Instant finishedAt) {}

    /** dueNote：延期说明（如"已延期 5 天"），没有计划日期时为 null。 */
    public record ReminderItem(String key, String url, String title, String status, String dueNote) {
        public ReminderItem(String key, String url, String title, String status) { this(key, url, title, status, null); }
    }

    public record ReminderSection(TaskType type, int total, List<ReminderItem> items) {}

    public record ReminderMessage(String receiverOpenId, Instant dataAsOf, List<ReminderSection> sections,
                                  String viewMineUrl, String viewAllUrl) {}

    public record ReminderResult(boolean success, String code, String message, Instant finishedAt,
                                 int sentCount, int skippedCount, int retriedCount, List<Undelivered> undelivered) {}

    // ---------- Story 关联 Bug 群通知 ----------

    /** 群汇总里的一行 Bug。openId 非空时卡片里 @ 该人；否则显示 personText（如"张三（未对应）""未分配"）。 */
    public record BugLine(String key, String url, String title, String status, String openId, String personText) {}

    public record StoryBugs(String storyKey, String storyUrl, String storyTitle, List<BugLine> bugs) {}

    /** 变更通知里的一个 Bug：changes 为变更描述（每项一行）；@ 的是当前经办人。 */
    public record BugChange(String key, String url, String title, String storyKey, List<String> changes,
                            String openId, String personText) {}
}
