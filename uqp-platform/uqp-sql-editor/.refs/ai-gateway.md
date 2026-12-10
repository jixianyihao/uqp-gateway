# AI Gateway（/ml/ai-gateway，标题为「Unity Gateway」）参考

- H2「Unity Gateway」+ `Send feedback`（22px/600，x=217, y=67）
- 头部动作：`What's new`、`Govern`（菜单）
- 简介：「Govern and access your AI. Learn more」
- 标签页（按钮式）：`Models` | `Providers` | `MCPs` | `Skills` | `Coding & Work Agents` |
  `Agent registry` | `Labs`
- 工具行：`Labs`（菜单）、`Capabilities`（菜单）、`Owned by me`、`Add custom model`、
  搜索框 `Search models`（aria「Search models」）、`Select columns`、
  左侧 `Show all filters`（testid `filter-panel-toggle-button`）
- 表格（role=table，aria-label「Models」，12 行数据）：
  - 列：`Model | Capabilities | Total tokens (7d) | Provider | Last modified | Location`
  - 行（供应方 | 模型 | 最后修改 | 位置）：
    - Qwen | Qwen3.5 122B A10B | Apr 22, 2026 | system.ai
    - OpenAI | GPT OSS 120B | Aug 2, 2025 | system.ai
    - OpenAI | GPT OSS 20B | Aug 2, 2025 | system.ai
    - Gte Large EN | Nov 10, 2023 | system.ai
    - Meta | Meta Llama 3.3 70B Instruct | Nov 10, 2023 | system.ai
    - Meta | Llama 4 Maverick | Nov 10, 2023 | system.ai
    - Qwen | Qwen3 Embedding 0 6B | Nov 10, 2023 | system.ai
    - Qwen | Qwen3 Next 80B A3B Instruct | Nov 10, 2023 | system.ai
    - Meta | Meta Llama 3.1 8B Instruct | Nov 10, 2023 | system.ai
    - Gemma | Gemma 3 12B | Nov 10, 2023 | system.ai
    - BGE Large EN | Nov 10, 2023 | system.ai
    - Databricks Genie | — | Apr 30, 2026 | Workspace
  - 每行有一个 `Copy` 图标按钮；**没有行内 ⋮ 菜单**（未采集到）
  - Capabilities 与 Total tokens (7d) 两列在该工作区为空
