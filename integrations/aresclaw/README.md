# AresClaw 原生问数与 ETL 审阅

[观看带中文讲解的两段原生对话实录](../../docs/product-demo/AresClaw-Native-Review.mp4) · [字幕](../../docs/product-demo/AresClaw-Native-Review.zh-CN.srt)

## 从个人查询到定时报表

原生 ETL 模式支持审阅新品激活量、Top 5 应用、APR 和指纹解锁报表。在下方的独立问数模式先保存个人查询，或使用本人通过 bd-cli 保存的同口径查询。复制查询编号后，显式开启一个绑定查询和执行身份的 ETL 会话。普通问数会话不能直接改作业。

```powershell
$env:UQP_WORKSPACE_URL = Read-Host "Workspace 本机 HTTPS 回环地址"
$query = Read-Host "本人保存的查询编号"
$principal = Read-Host "租户执行服务主体编号"
$dir = New-Item -ItemType Directory -Path (Join-Path $env:TEMP ("AresClaw-Review-" + [Guid]::NewGuid().ToString("N")))
python -B integrations/aresclaw/native_app.py --base $env:UQP_WORKSPACE_URL --directory $dir.FullName --query $query --service $principal
```

在本地开发环境启动，令牌仅通过终端隐藏输入。使用本机回环转发的安全限制见下节。选择新工作目录后，例如对话输入“按已保存的 OPPO 最新产品激活量查询起草每天上午八点的报表，先看变更”。一次会话绑定一个来源。

| 输入要求 | 工具和周期 | 需要核对的内容 |
| --- | --- | --- |
| 最新产品激活量 | `uqp_report` 每天 | 前一自然日，保留品牌限制和最新发布批次，按设备去重 |
| 应用活跃设备 Top 5 | `uqp_report` 每周一 | 上周日的 `week_end` 分区，去重排名与并列顺序 |
| APR 异常设备占比 | `uqp_report` 每周一 | 同一周分区，崩溃或无响应的设备占比，保留原分组 |
| 已有指纹周报模板 | `uqp_daily` 每天 | 前一自然日，允许改机型与系统版本维度 |

前三项只接受受控问数的完整聚合 SQL。数据源为 `10`，使用 Trino 和 `datalake.terminal_ops` 下的 `device_activation` 或 `app_weekly`。指纹模板仍要求原 bd-cli 周报。来源、租户、身份或任务定义不符会拒绝操作。首版与来源查询对比，后续调整可核对上版和累计差异。可选的异常检查只统计，不拦截或删除数据。

先查看右侧 SQL、时间和执行身份，再分别确认保存与提审。保存后可在 Workspace 核对停用草稿，使用 `--job` 重新打开，附带 `--approval` 时只能核对原审批。原生开发模式仍要求本地职责分离审批并关闭外部通知与 Git 投递，不会自动发布、批准或触发计算。企业 Git 和 Airflow 接入由平台接口承担。

## 独立问数

在 Workspace 的「智能问数」中选择专家。打开右侧「专家详情」里的「在 AresClaw 中问数」，点击「复制专家 ID」。请确认本人账号能访问该专家并读取其绑定的表。使用已安装的原生 Web 运行时，将开发集群通过 HTTPS 转发至可信本机回环地址后，在仓库根目录运行以下 PowerShell 命令。

默认只读。如果需要从回答保存个人查询，请在启动前单独运行 `$env:UQP_ASK_SAVE_QUERY = "1"`。仅在可信的本地开发环境使用。退出后用 `Remove-Item Env:UQP_ASK_SAVE_QUERY -ErrorAction SilentlyContinue` 恢复该终端的默认行为。

```powershell
$env:UQP_WORKSPACE_URL = Read-Host "Workspace 本机 HTTPS 回环地址"
$env:UQP_GENIE_SPACE_ID = Read-Host "专家 ID"
$dir = New-Item -ItemType Directory -Path (Join-Path $env:TEMP ("AresClaw-Ask-" + [Guid]::NewGuid().ToString("N")))
python -B integrations/aresclaw/native_app.py --base $env:UQP_WORKSPACE_URL --directory $dir.FullName
```

在终端隐藏输入个人令牌。选择新工作目录并新建会话。单独问数仅注册 `uqp_ask`，无需绑定周报和服务主体，也不会获得 ETL 写入工具。该开发入口仅接受 `https://127.0.0.1` 加端口的本地转发，原有本地模式不校验转发证书。仅在可信本机使用。不要在共享机器或生产环境中沿用该配置。

1. 问“折叠屏指纹解锁率是多少”，在问题卡选择日期。选择「返回对话」不会发送下一次查询。
2. 等结果返回，核对右侧「问数分析」里的时间、表、公式、图表和 SQL。再问“按版本呢”。
3. 需要从头分析时，明确要求“重新开始问数”。工具只能提交问题和重新开始标记。启动时用 `UQP_GENIE_SPACE_ID` 绑定专家。要更换专家，请更新该变量并重新启动。完整条件、授权及存储见[连续问数说明](../../docs/superpowers/plans/2026-12-14-agent-analysis.md)。

也可以说“上周 OPPO 最新上市产品的激活量，按机型统计”“上周 Top 5 应用有哪些”，再追问“同一时间段的 APR 呢”。需要分别绑定 `device_activation` 与 `app_weekly` 并具备读取权限。应用按去重活跃设备数排名，APR 展示发生崩溃或应用无响应的设备占比。周表按周结束日筛选，不能还原一天的设备明细。口径见[连续问数说明](../../docs/superpowers/plans/2026-12-14-agent-analysis.md)。

### 将聚合回答保存到 Workspace

1. 按上面的开关启动，问“上周 Top 5 应用有哪些”。在侧栏核对口径、日期、表、图表和 SQL。默认选择“仅查看”不会创建查询。
2. 在原生问答卡选择“保存为个人查询”或自定义名称。下一张卡再次显示名称和实际执行的 SQL。点“确认保存”才写入。关闭、返回或让模型口头确认都不能代替本人的操作。
3. 核对右侧查询编号，到 Workspace 的已保存查询中按名称查找。同租户的其他普通成员不会自动获得权限，租户管理员仍可按职权查看。重新执行将再次检查本人表权限。
4. 若回执不明确，可选择“确认重试”，沿用同一请求编号。若没有回执且未重试，请先到 Workspace 核实，避免重新保存出第二份。账号、专家配置或相对日期的解析结果变化时，请重新问数。

保存仅支持服务端返回指纹的受控 Trino 聚合回答。关闭开关、旧版服务端未提供指纹或当前运行时不支持原生交互确认时，不能借用模型工具写入。只保存原始只读查询定义，不带结果行。工作台接口和适用范围见 [A05 保存规则](../../docs/superpowers/plans/2026-12-14-agent-analysis.md)。

原生工具只展示核对通过的固定聚合。查询明细不会作为工具结果发给模型。临时会话会包含本地侧栏显示内容，正常退出由启动器清理。没有设置 `UQP_GENIE_SPACE_ID` 时，原 ETL 命令只加载 ETL 工具。使用独立终端或通过 `Remove-Item Env:UQP_GENIE_SPACE_ID` 清除当前进程中的问数配置。

回归测试包括 `python -B -m unittest discover -s integrations/aresclaw` 和 `node --test --test-isolation=none integrations/aresclaw/native/client.test.mjs integrations/aresclaw/native/host.test.mjs`。客户端渲染测试复用 Workspace 安装的 React 依赖。

## 既有 ETL 实录的观看位置

| 时间 | 在会话里做什么 | 看哪里 |
| --- | --- | --- |
| 00:00 | 提出把指纹周报改为前一自然日的日报，指定 08:15、失败重试两次 | 输入框与右侧排期 |
| 00:14 | 选择按机型和版本统计，再选择先检查后汇总 | 宿主原生问题卡和更新后的草稿 |
| 00:29 | 检查本次修改和累计修改 | “查看变更”可以切换上版草稿与来源周报，红色删除、绿色新增 |
| 00:51 | 打开“完整 SQL”，在保存确认中选“返回讨论” | 当前草稿不会写入 Workspace |
| 01:10 | 切到另一次独立新会话，复核一笔此前已提审的本地申请 | “查看变更”展示来源周报与提审版的差异 |
| 01:28 | 查看两段 SQL 和实际申请信息 | 01:39 起显示申请人、理由、编号、排期、超时、服务主体和完整摘要 |

实录使用本机原生 Web 客户端的对话框、问题卡与侧栏扩展位。会话和模型工具调用均为实际运行，数据为合成维测样本。只裁切构图、突出输入区、添加指针、章节、配音和字幕。两次会话分开录制，第二段复核此前的申请，第一段没有创建它。本次未执行批准、Git 合并或 Airflow 调度。

## 在本机使用

准备下方“独立 Web 版”启动步骤 1 至 3 所述的演示数据和个人身份。原生插件使用本机已配置模型的 Windows Web 运行时，在 0.2.2-rc.5 验证。请使用可信、独立的空工作目录，从项目根目录执行以下命令。开发集群必须通过 HTTPS 转发到本机回环地址。

```powershell
$dir = New-Item -ItemType Directory -Path (Join-Path $env:TEMP "AresClaw-ETL") -Force
python -B integrations/aresclaw/native_app.py --base $env:UQP_WORKSPACE_URL --query $env:UQP_QUERY_ID --service $env:UQP_ETL_PRINCIPAL_ID --directory $dir.FullName
```

在终端隐藏输入本人 Workspace 登录令牌。原生浏览器页面会自动打开。选 AresClaw-ETL 工作区，在新会话里说“把折叠屏解锁周报改成日报，分组和检查让我选”。随后可说“改成每天 08:23，失败重试三次”。查看右侧变更，在对话里分别要求保存停用草稿、提交本地审批，每次都需要本人点击确认。关闭服务请在终端按 Ctrl+C。

- 追加 `--job 作业编号` 接续本人已有的停用草稿。追加 `--job 作业编号 --approval 审批编号` 仅复核本人已提交、尚未执行且与该作业一致的申请。询问“和周报相比，提审版本改了什么？有没有运行？”即可查看。没有历史发布基线时只与周报或上一版草稿比较。
- 每个进程绑定一个可信目录和一个会话。宿主使用临时配置目录，仅复用原有 Web 模型设置与内置凭据解析服务。登录令牌不交给模型。会话和未保存草稿随进程退出清理。请勿把本地地址转发给他人。此方式不会永久安装桌面插件。
- `native/host.mjs` 注册受限工具和原生卡片。`native/client.js` 使用原生会话的插件事件渲染右栏。`native_app.py` 启动宿主及仅供宿主使用的本机连接。`native_review.py` 负责只读模板、差异和一次性确认。`release_check.py` 根据真实回执核对提交定义。插件依赖当前宿主 SDK，升级运行时后应重测。
- 在仓库根目录用 `python -B -m unittest discover -s integrations/aresclaw` 运行回归测试。测试使用内存工作台和临时本机端口。

## 审的是什么

[Databricks 管道开发](https://docs.databricks.com/aws/en/ldp/de-agent)提供逐文件差异和计划澄清，[Genie Code](https://docs.databricks.com/aws/en/genie-code/navigate-genie-code)支持按动作授权。这里按作业节点展示差异。个人的工具操作确认和另一个人做出的发布审批各有自己的边界。

1. **本人审阅草稿。** 来源是本人经 bd-cli 保存的湖仓周报。模板只读 `datalake.terminal_ops.fold_fingerprint`。先检查非法尝试次数和成功次数，只计数，随后按选定维度用成功总数除以尝试总数。不会写入新表。保存和提审都只针对确认的版本。取消、跳过、自定义文字或确认期间内容改变均不能授权写入。
2. **提交发布申请。** 本地申请包含 `ETL_RELEASE`、标题、理由、作业编号和服务主体编号。Workspace 对实际作业生成冻结版本。原生侧栏用申请人已有的作业权限读取节点，复算版本定义和审批摘要，再与服务端完整 SHA-256 比较。核对失败停止展示。实时状态、标题、申请理由不在摘要内。最后一次读取到服务端接收提交之间仍有并发窗口，后端尚无按预期版本条件提交接口。
3. **独立人员审批。** 现有 Workspace 审批 API 对审核人只返回裁剪后的载荷，含作业编号、排期、服务主体、节点数、版本、DAG 标识和摘要。审核身份不自动获得私有 SQL。影片中完整 SQL 来自申请人视角。通过后申请人仍需执行一次性票据完成版本绑定，调度开关和运行另行管理。
4. **企业 Git 接入。** 企业路径按仓库和目录走合并请求，审核变更的 Python DAG。合并后还需确认 Airflow 已加载。本机插件仅支持关闭企业 Git 与外发的开发环境，不代签、不启动作业，不引入调度时的个人权限复查。

## 独立 Web 版

在浏览器里输入需求，或选择分组、质量检查和排期卡片。每次操作都会发给本机智能体。右侧展示当前 SQL、执行顺序、失败重试次数和草稿指纹。保存时将这份定义提交给 Workspace，服务端读回一致后才会显示作业编号。另一张确认卡负责提审。

这是一个面向终端维测的单用户接入。它使用本机智能体的持久会话和 MCP 工具接口，单独提供 Web 界面。启动时不会改动桌面端、用户配置、原有会话或集群部署。

### 启动

1. 准备 Python 3.11 或更新版本和已完成登录的本机智能体运行时。运行时需支持 `headless --json`、`--session-id` 和 MCP 客户端配置。Python 侧只用标准库。
2. 在开发环境准备 [Iceberg 合成数据](../../docs/product-demo/iceberg/fixtures.sql)，使用本人账号通过 bd-cli 在 Workspace 保存[第二条周报查询](../../docs/product-demo/iceberg/analysis.sql)。当前模板限定 Trino 数据源 `10`、目录 `datalake` 和这条 SQL 的固定周区间。使用别的周报会停止。
3. 确认本地审批开启、要求职责分离、企业 Git 与外部通知均关闭。准备同租户的有效 ETL 服务主体编号。该编号用于审批绑定，用户的 Workspace 登录凭据用于个人操作。
4. 在仓库根目录运行下列 PowerShell 命令。三个环境变量依次表示 Workspace HTTPS 站点根地址、本人已保存的周报编号和服务主体编号。登录令牌由终端隐藏输入。

```powershell
python -B integrations/aresclaw/serve.py --base $env:UQP_WORKSPACE_URL --query $env:UQP_QUERY_ID --service $env:UQP_ETL_PRINCIPAL_ID --web-model
```

在本机浏览器打开终端给出的临时地址。不要转发该地址。关闭窗口不会停止服务，请在终端按 Ctrl+C。浏览器刷新保留当前进程的草稿，进程退出后未保存的草稿不保留。

- 命令行运行时已有模型时可省略 `--web-model`。该选项从本人可信的本机 Web 配置中选取兼容的两项模型设置，要求凭据通过环境变量引用。也可用 `--model-patch` 指定本人信任的配置文件。两者不可同时使用。
- `--runtime` 指定运行时入口。Windows 支持配套桌面安装中的 CLI。模型子进程不继承以 `UQP_` 或 `BD_CLI_` 开头的环境变量。
- 仅在本机开发集群端口转发时添加 `--local`。该选项仅允许 `https://127.0.0.1:端口`，用于不匹配本机地址的开发证书。其他站点必须通过标准证书校验。
- 需要核对此前保存的停用草稿时加 `--job 作业编号`。服务端按本人、租户、标签、节点、审批记录和执行状态重新检查，不载入历史录制文件。已提审时同时传入 `--job 作业编号 --approval 审批编号`，只能查阅该作业匹配的审批单。

## 从周报到待审核

先输入「根据工作台的折叠屏解锁周报，起草一份统计前一自然日的日报」。按机型和系统版本拆分，选择「先检查，再汇总」，点开两个节点的 SQL。也可以直接说「改成每天 08:23，失败重试三次」。同名草稿不能重复创建，重新试用时请先在对话里指定新作业名。

| 操作 | 当前轮唯一开放的业务工具 | 服务端结果 |
| --- | --- | --- |
| 文字输入或方案卡片 | `plan_daily` | 读取本人周报，校验来源，按受限参数生成只读节点。支持机型、版本、检查开关、上海时间、重试 0 至 5 次、名称 |
| 核对后点击「仅保存草稿」 | `save_draft` | 只创建一个停用作业。回读节点、SQL、排期、租户、所有者和运行状态 |
| 再次确认「仅提交审批」 | `submit_review` | 复查作业、服务身份和外发开关，创建本地审批，回读并核对完整的审批摘要 |
| 查询进度或保存后继续追问 | `read_status` | 按本次作业和审批编号向 Workspace 发起新的 GET。进度按钮直接显示回执中的状态，模型不生成操作建议 |

卡片的具体参数由服务端绑定。文字输入只允许调整白名单字段，模型无法传入任意 SQL、替换审批主体或指定远程地址。保存、提审必须携带页面当前版本及整份草稿的 SHA-256。页面仅显示摘要前 12 位。草稿指纹与工作台审批摘要的计算对象不同，不应比较这两个值是否相等。

质量检查只统计异常，汇总包含全部记录。无数据时异常数也可能为零，模板不自动阻断或告警。计划按上海时区配置，SQL 取 Trino 会话日期的前一天。演示不批准、不启动、不执行作业。没有接入企业 Git 或 Airflow。

## 运行边界和故障处理

本机服务只监听回环地址，服务端核对请求来源、临时会话键、操作版本和摘要。每个智能体回合有独立的短期 MCP 入口，每回合只允许执行一次对应工具。对话内容、演示 SQL、作业编号和状态会发给已配置的模型，运行时按照自身规则保留对话。只在可信开发环境使用合成信息。

- 出现 `TOKEN_EXPIRED` 时，先在 Workspace 查原作业和本人申请列表，更新本人的有效登录，再决定是否继续。已提交的审批请在工作台处理。确认无申请时可用 `--job` 重新打开同一停用作业。
- 接口超时或回执不一致时停止写入，不自动重试。以工作台记录为准。重复点击保护仅限当前本机服务，无法代替跨进程幂等或企业级并发控制。
- 当前版本不提供多用户登录、任意 SQL 编辑、历史审批导入或企业发布。查看产品片请打开[实录说明](../../docs/product-demo/README.md)。

## 验证

```powershell
python -B -m unittest discover -s integrations/aresclaw -v
```

测试通过真实的回环 HTTP 请求覆盖 Web 和 MCP 边界。模型与 Workspace 使用测试替身，不访问外部服务。产品视频另行连接了实际运行时和本机开发集群。
