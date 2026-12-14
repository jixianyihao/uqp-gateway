# AresClaw 对话问数与 UQP 产品实录

> 上周 OPPO 新品激活了多少台？再按机型和系统版本看看，哪些折叠屏的指纹解锁成功率低于 98%？

从这两次提问开始，跟随分析师核对激活量、追查指纹解锁率、比较热门应用和 APR 稳定性，最后让智能体把四组结果排成一页交互周报。

![UQP 企业级湖仓数据平台产品实录封面](UQP-AresClaw-Overview.jpg)

## 观看

下载本目录后，用浏览器打开 [AresClaw.html](AresClaw.html)。保持文件名和相对位置不变，即可离线切换影片、跳转章节和打开[交互周报](AresClaw-Weekly.html)。在 GitHub 上单独观看时，可进入对应 MP4 文件页下载原文件。

| 影片 | 时长 | 适合谁看 | 中文字幕 |
| --- | --- | --- | --- |
| [AresClaw 问数短片](AresClaw-Analytics.mp4) | 02:10 | 想了解如何连续追问、读图和生成周报的业务人员与分析师 | [SRT](AresClaw-Analytics.zh-CN.srt) |
| [UQP 完整产品介绍](UQP-AresClaw-Overview.mp4) | 约 13 分钟 | 想了解从分析到作业调度、租户管理和审计全流程的团队 | [SRT](UQP-AresClaw-Overview.zh-CN.srt) |

两版均为 1080p，含中文配音和画面字幕。独立字幕供检索和剪辑使用。

## 完整版章节

| 起点 | 画面与操作 |
| --- | --- |
| 00:00 | AresClaw 对话问数、追问与交互周报 |
| 02:04 | 用 `bd-cli` 查询、复核结果并将查询保存到 Workspace |
| 04:17 | 在 Workspace 找回查询、只读运行、生成图表并分享 |
| 06:09 | 将分析整理成看板、告警和笔记本 |
| 07:18 | 从数据接入到作业开发、权限预检、Airflow 调度与 Kubernetes 原生 Spark 弹性计算 |
| 09:40 | 在 Console 查看租户、资源组、查询路由和配额 |
| 11:44 | 从服务账号、用量和变更记录追溯运行情况 |
| 12:44 | 回看终端维测周报 |

## 演示范围

片中数据均为合成维测数据，不能用于评估厂商产品表现。AresClaw 是片中的问数场景名称。对话与制图实录自 Web 智能体，读取的是 `bd-cli` 预先查出的汇总结果。命令行查询、跨端保存和工作台复跑在本地开发环境实际执行。审批和发布展示配置及执行流程，未向生产调度器提交任务。

## 导出离线包

在包含本次提交的仓库根目录执行以下命令，可将播放页、周报、两版影片、字幕和封面打入同一个 ZIP 文件。解压后打开 `AresClaw.html` 即可。

```sh
git archive --format=zip --output=AresClaw-Product-Kit.zip HEAD:docs/product-demo "*.html" "*.mp4" "*.srt" "*.jpg"
```
