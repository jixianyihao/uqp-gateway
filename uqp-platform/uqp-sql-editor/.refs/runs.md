# Runs（/jobs/runs）参考

与 Jobs 同一页面外壳与标签页（`Runs` 选中），标题仍是 H2「Jobs & Pipelines」22px/600。

## 工具栏

- `Name` 多选筛选（listbox，aria「Name, multiselectable, 0 options selected」）
- 单选组：`All` | `Jobs` | `Pipelines`
- `Run as` 多选筛选（testid `run-as-filter-label`）
- `Start:` / `End:` 两个 datetime-local 输入（aria「Start time from」「Start time to」），各带 `Clear date` 按钮
- `Run status`（listbox，aria「Run status, no option selected」）
- `Error code`（listbox）
- `Run ID` 文本输入
- `Create` 下拉按钮（与 Jobs 页相同的三个创建项）

## 时间直方图

位于工具栏与表格之间：堆叠柱状图，x 轴为日期刻度（例：8 Dec 12 PM … 10 Dec 12 AM），
y 轴 0..N，图例 `Failed` / `Skipped` / `Succeeded`。

## 表格（role=table）

- 列：`Start time | Name | Type | Run as | Launched | Duration | Status | Error code | Run parameters`
- `Customize columns` 菜单：Start time, End time, Run ID, Name, Type, Run as, Launched, Duration, Run parameters
  （Status 与 Error code 是固定列，不在可定制列表里）
- 空态文案：`No runs found.`
- 行内操作菜单：工作区无数据，**未采集到**。
