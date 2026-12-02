package com.dreame.qd.integration.jira;

import com.dreame.qd.model.Models.JiraIssue;
import com.dreame.qd.model.Models.JiraUser;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** INT-05：读取 Jira 数据（封装 EXT-J01）。失败抛 QdException（QD-JIRA-*，携带是否可重试）。 */
public interface JiraClient {
    /** 按配置的看板 JQL 取全部未完成 Issue（循环分页，限流）。 */
    List<JiraIssue> fetchUnfinishedIssues();

    /** 按 Jira 账号查询用户（用于把排除名单里的账号对应到飞书人员）。查不到返回空。 */
    Optional<JiraUser> findUser(String account);

    /** 在指定 Issue 下新增一条评论（评论回填，INT-14）。失败抛 QdException（可重试性由错误码决定）。 */
    void addComment(String issueKey, String body);

    /**
     * 取 Story「问题链接」里的 Bug（类型名见配置 qd.jira.issue-types.Bug，含评论）：Story 编号 → 关联的 Bug。
     * 含已完成的 Bug，由调用方按状态类别过滤；查不到或无权访问的 Bug 不出现在结果中。
     */
    default Map<String, List<JiraIssue>> fetchLinkedBugs(Collection<String> storyKeys) { return Map.of(); }
}
