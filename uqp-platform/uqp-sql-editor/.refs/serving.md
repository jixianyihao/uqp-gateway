# Serving（/ml/endpoints）参考

- 页面标题「Serving endpoints」；无标签页
- H2「Serving endpoints」22px/600（x=217, y=67），标题行右侧紧跟 `Send feedback`
- 主按钮：`Create serving endpoint`（普通按钮，无分裂下拉）
- 信息横幅（不可关闭样式，内容两段）：
  - 「Important: Foundation model serving (e.g. GPT 5.2) has moved to Unity Gateway. Click **here** to access the legacy experience.」
  - 「New foundation models launched after October 15 will only be available in Unity Gateway. Learn how to migrate.」
- 工具行：过滤片 `Owned by me`；搜索框 placeholder `Filter serving endpoints by name`；右侧 `Select columns`（`aria-haspopup="menu"`）
- `Select columns` 菜单项（8 个可选列）：`Served entities` / `Tags` / `Task` / `Created by` / `Last modified` / `Inference tables` / `Usage tracking` / `Rate limits`
  - 默认勾选前 5 个；`Name` 与 `State` 是固定列，不在菜单里
- 表格（role=table）列：`Name | State | Served entities | Tags | Task | Created by | Last modified`
- 空态：H3「No endpoints found」18px/600 `#6f6f6f`（x=655, y=374）；说明「There are no endpoints created yet. Learn more about Model Serving.」；操作按钮 `Create an endpoint`

## 未采集

- 用户工作区没有 endpoint，因此**行内 ⋮ 菜单、行操作、endpoint 详情页均未采集**
- 排序控件未出现（空态下工具行只有上面这些）
- `State` 的取值集合（Ready / Not ready / Updating …）未采集
