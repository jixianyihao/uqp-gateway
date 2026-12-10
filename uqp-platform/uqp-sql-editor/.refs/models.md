# Models（/ml/models）参考

- 页面标题「Registered Models - Databricks」
- H2「Registered Models」22px/600（x=233, y=75）；副标题「Share and serve machine learning models. Learn more」
- 标签页（31px 高）：`Unity Catalog`（选中）| `Workspace Model Registry`
- 过滤片（chip）：`Domain`（listbox）、`Owned by me`、`Favorited`、`Certified`
- 左侧筛选面板（入口 `Show all filters`）：
  - Location：输入框 `Select location`
  - Status：`Certified` / `Deprecated` / `Favorited`
  - Domains：`General` + `Search 1 Domains`
- 搜索框：`Search Unity Catalog models...`，带 `Clear search` 按钮
- 右侧控件：`Send feedback`、排序菜单（当前 `Modified`）、视图菜单（当前 `List`）、`Select columns`
- H3「All Unity Catalog models」15px/500（y≈326）
- 表格（role=table，26 行 = 表头 + 25 行，虚拟滚动）列：`Name | Location | Modified | Owner | Tags`
  - `databricks-gemini-3-1-flash-lite | system.ai | 18 hours ago | System user | model_creator:google +1`
  - `llama-4-maverick | system.ai | 18 hours ago | System user | model_creator:meta +1`
  - `databricks-deepseek-v4-pro-0813 | system.ai | 18 hours ago | System user | model_creator:deepseek +1`
  - `databricks-claude-fable-5-2 | system.ai | … | System user | model_creator:anthropic +1`
  - `dbrx_base | system.ai | … | System user | model_creator:databricks +1`
  - `databricks-gpt-5 | system.ai | … | System user | model_creator:openai +1`
  - `databricks-kimi-k3 | system.ai | … | System user | model_creator:moonshot_ai +1`
  - `databricks-deepseek-v4-1-flash-1017 | system.ai | … | System user | model_creator:deepseek +1`
  - `meta_llama_3_8b | system.ai | …`（第 9 行起截断）
- 行内控件：`+1` 溢出标签按钮（`aria-haspopup="dialog"`）、`Favorite`（testid `UC_MODEL-<uuid>-favorite-asset-indicator`）、`Preview`
- **无行内 ⋮ 菜单**（本页面只有上面三个行内控件）

## 未采集

- `Workspace Model Registry` 标签页内容（未切换）
- 模型详情页（未进入）
- `Select columns` 的可选列清单（未展开）
- 排序菜单与视图菜单的选项（未展开）

## 实测补充（2026-12-10，只读测量）

以下数值来自对原版 `/ml/models` 的两轮只读测量，供共享骨架与页面样式引用：

- 页面容器左右内边距 32px（内容左缘 233 = 侧栏 200 + 1px 边框）
- 标题行：`display:flex; justify-content:space-between; align-items:flex-start; gap:8px; padding:2px 0`
- 标签页：高 31px、13px/600/20px、padding `4px 0 7px`、间距 16px、未选中 `#6f6f6f`
- 大搜索框：高 48px、圆角 16px、边框 1px `#cbcbcb`、阴影 `rgba(0,0,0,.05) 0 3px 6px 0`、内层 padding `5px 12px`、gap 8px
- 过滤片：高 32px、胶囊 `999px`、边框 1px `#cbcbcb`、13px/400/18px、`#161616`；带下拉时 padding `6px 8px 6px 12px`；`Show all filters` 为 42×32 图标胶囊
- 排序/视图菜单按钮：高 32px、无边框、圆角 4px、padding `4px 12px`、`#11171c`；`Send feedback` 为 `#2272b4` 文字链
- 表格：表头 13px/700/18px、padding 8px、sticky；行高 37px；单元格 padding `6px 8px`、下边框 1px `#ebebeb`；行 hover `rgba(82,82,82,.04)`；操作列 56px、padding 4px；`Select columns` 在表头尾列（24×24）
- 列宽比例：`Name 264 | Location 181 | Modified 140 | Owner 140 | Tags 181` + 操作列 56
- 行内：`+1` 溢出标签按钮 `#2272b4`、`Favorite` / `Preview` 24×24 `#6f6f6f`；名称链接默认正文色 `#161616`
- 筛选面板：分区标题按钮 13px/600、高 24px、右侧 24px 给 chevron；复选框 16×16

