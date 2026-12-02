package com.dreame.qd.integration.feishu;

import com.dreame.qd.model.Models.TaskRow;
import java.util.List;
import java.util.Map;

/** INT-06 主表格读写网关（03 2.1 的 13 个字段）。失败抛 QdException（QD-FEISHU-*）。 */
public interface TaskTableGateway {
    List<TaskRow> listAll();

    void createBatch(List<TaskRow> rows);

    /** rows 必须带 recordId。 */
    void updateBatch(List<TaskRow> rows);

    void deleteBatch(List<String> recordIds);

    /** Story 记录上人工填写的「通知群」（群名称或 oc_ 开头的群 ID）：Issue 编号 → 群。没有该列或没有填写的行不出现在结果中。 */
    default Map<String, String> notifyGroups() { return Map.of(); }
}
