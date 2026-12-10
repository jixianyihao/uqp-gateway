# Agents（/ml/agents）参考

- H1「Agents」+ `Beta` 徽标（22px/600，x=217, y=67）
- 头部动作：`Agents (Legacy)`（切换到旧版）、`New agent` 下拉（aria-haspopup=menu），菜单项：
  - Build an agent — Create it with the CLI and run it on Agent Bricks.
  - Document Intelligence agent — Extract, parse, or classify documents with …
- 简介：「Agent Bricks allows you to develop custom agents on Databricks infrastructure. Learn more」

## 引导区（可折叠，`Collapse setup guide`，默认展开）

- H3「Get started with agents」18px/600
- 副文案：「Ship agents as code with a single CLI. Run locally with hot-reload and automatic
  tracing. Deploy governed, monitored agents in one command.」
- 标签页：`AI Assistant`（选中）| `CLI`
- `Copy prompt` 按钮
- 提示词正文（AI Assistant 页签）：
  「Set up and deploy a Databricks agent with the Agent Bricks CLI. Install the CLI
  (`pip install databricks-agentbricks`) and run `agentbricks login --profile <profile>`, then:
  1. Scaffold: `agentbricks init my-agent && cd my-agent`.
  2. Run locally: `agentbricks dev`; add tools with `agentbricks tools add mcp system.ai.web_search`.
  3. Deploy: `agentbricks deploy my-agent` (auto-creates Session/Memory stores + deploys to the
  Databricks agent runtime).」+ `Show more`

## 列表区

- 筛选：`Type`（listbox，aria「Type: All types」）、`Created by me`、`Status`（listbox）
- 搜索框：placeholder `Search by name`（aria「Search agents」）
- 空态：「No agents yet.」
- 该工作区无数据：表格列与行内菜单**未采集到**。
