# Playground（/ml/playground）参考

三栏式工作台：页面标题栏 + 工具行 + 中间可滚动的引导卡片 + 底部输入框。

## 标题栏

- 大标题「Playground」+ 右侧链接 `Provide feedback`（带外链图标）；标题栏下方有一条分隔线。

## 工具行（从左到右）

- 左侧齿轮图标按钮（aria「Configure endpoint」，aria-haspopup=dialog）
- 中右：模型选择 `GPT OSS 120B ⌄`（testid `genai.playground.model-menu-v2-trigger`）、
  `Tools ⌄`（aria-haspopup=dialog）、带边框的 `Get code ⌄`（aria-haspopup=menu）
- 最右三个图标按钮：`Clear History`（无历史时 disabled）、`Remove this endpoint`（disabled）、
  `Add endpoint`

## 主体：两张带边框的卡片

卡片 1「Prototype an Agent」

- 行 1：扳手图标 + 「Add a pre-built tool from the catalog」+ 粗体 `system.ai`；
  副行「Ready to use tools provided by Databricks. Learn more ↗」；右侧带边框按钮 `Choose ⌄`（菜单）
  - 示例条（浅灰底）：`"Calculate the 15th Fibonacci number"` + 紫色代码 chip `system.ai.python_exec`
    + 右侧 `Try`
- 行 2：扳手图标 + 「Add your own tool」；副行「Get an agent LLM to execute a specific task using
  functions as tools. Learn more about Unity Catalog tools. ↗」；右侧 `Add ⌄` 链接与带边框的
  `Create tool ↗`

卡片 2「Start with an example」

- `fx` 图标 + 「Function calling」；副行「What is the distance in miles between San Francisco and
  New York?」；代码 chip `get_distance_between_locations`；右侧 `Try`
- 文档图标 + 「Summarization」；副行「You will be provided with a document and asked to summarize
  it.」；右侧 `Try`
- 文档图标 + 「Document Q&A」；副行「You will be provided with a document and asked a question about
  it.」；右侧 `Try`

## 底部

- 浅灰条上的蓝色链接 `Add system prompt`（带加号图标）
- 输入框：带边框圆角容器，textarea placeholder `Start typing ...`（aria「Prompt Input」），
  右侧纸飞机发送按钮（aria「Send」，空输入时 disabled）
- 页脚居中说明：「Models called in Playground may be subject to license requirements and/or use
  policies. Learn more ↗」
