---
title: 从模型到视图、分析与 AI
description: Wow 的第三大核心价值“用”如何把同一份领域模型直接延展为交互式视图工作台、带访问血缘的受治理 ClickHouse 数据集与安全可控的企业级 AI 工具。
---

# 从模型到视图、分析与 AI

把后端写稳往往只完成了产品交付的一半。多数研发团队不得不围绕业务服务再搭**三套额外技术栈**：

- 前端团队反复手写相似的列表表格、筛选表单、视图保存与操作弹窗，随时和后端字段漂移；
- 数据团队编写脆弱的 ETL 脚本同步到独立 BI 数仓，结果悄悄绕开了应用层的多租户与行级权限；
- AI 团队把接口或裸 SQL 临时包成大模型工具，动辄编造字段名、泄露敏感列，或在超时重试时重复执行未获批准的写操作。

Wow 的第三大宪法价值（**用**）将这三条链路收拢为一套受治理的闭环——全部从领域模型、编译期 [Manifest](./contract) 以及实时查询能力描述直接推导。

```mermaid
flowchart TB
    MODEL[领域模型<br/>聚合 · 归属 · @Access · @Sensitive] --> MAN[(Manifest)]
    MODEL --> LOG[(事件日志)]
    LOG --> SNAP[快照与事件查询]
    LOG -->|ClickHouse Sink + wow_catalog| CH[(ClickHouse 数仓)]
    CH --> CAT[分析目录 Analytics Catalog<br/>受治理关联 · 预汇总 · 版本化视图]
    SNAP & CAT --> QE[统一查询引擎<br/>能力描述 · 作用域与访问血缘 · 自动脱敏]
    MAN & QE --> TS[TypeScript 客户端与 React]
    MAN & QE --> VE[视图引擎与工作台<br/>表格 · 看板 · 图表 · 已保存视图]
    QE --> INS[Wow Insights 数据洞察<br/>面向业务租户的自助探索门户]
    MAN & QE & VE --> AI[AI 工具与 Agent Skills<br/>契约发现 · 审批冻结 · 幂等写入]
```

## 传统多栈拼装 vs. Wow v10 {#traditional-stack-vs-wow-v10}

| 能力层 | 传统架构 | Wow v10 |
| --- | --- | --- |
| **管理后台与运营界面** | 每个页面手写表格、筛选表单与列配置 | **视图引擎**直接从 Manifest 与能力描述派生表格、筛选、图表与业务操作 |
| **跨服务经营分析** | 另建 CDC/ETL 同步到独立 BI，权限另写一遍 | **ClickHouse Sink + 分析目录**编译版本化视图，自动继承**访问血缘** |
| **关联查询的行/列权限** | 要么绕过权限，要么直接丢行导致成交额失真 | **不失真的左关联列遮罩**：隐藏无权查看的关联列，同时保持主表合计 100% 准确 |
| **企业级 AI 助手** | 脆弱的页面抓取或裸 SQL 工具，存在幻觉与越权风险 | **`@ahoo-wang/wow-ai-tools`** 提供权威契约发现、大数防丢精、审批冻结与幂等重试 |

## 自助视图与交互式工作台 {#self-service-views-and-the-workbench}

`@ahoo-wang/wow-view-engine` 可以将任意 Wow 快照、事件流或数据集立刻变成交互式**工作台（Workbench）**——自带虚拟滚动表格、看板、详情抽屉、分析图表、动态筛选与视图保存，无需为每个页面写后端胶水代码：

- **零重复 Schema**：字段类型、允许的筛选操作符、可排序列与敏感脱敏列全部来自 Manifest 和路由的实时 `GET` 能力描述。
- **操作直连契约**：行内或批量操作直接打开带校验的命令表单，或发送强类型命令并原生支持 `WaitPlan` 状态反馈。
- **灵活的视图持久化**：个人视图、共享视图与系统视图可由 `platform/view-store`（`@ahoo-wang/wow-view-store`）统一托管，也可以零后端依赖回退到浏览器本地存储。

## 受治理数据集与访问血缘 {#governed-datasets-and-access-lineage}

日常业务查询直接跑在聚合快照上，而跨聚合、跨服务的分析由 ClickHouse Sink 持续喂入 **ClickHouse 数仓** 支撑：

1. **带血缘的受控数据源**：ClickHouse Sink 将每个聚合的字段结构、访问属性列与 `@Sensitive` 敏感标记写入 `wow_catalog`。敏感级别沿血缘只升不降，放宽保护必须经过显式审批。
2. **版本化宽表，告别野 SQL 漂移**：分析师在**分析目录（Analytics Catalog，`platform/analytics/catalog`）** 中通过声明式关联、一对多预汇总（`rollups`，避免主表合计翻倍）、过滤和指标来定义宽表。每次发布编译为不可变的 ClickHouse 版本视图（`_v1`、`_v2`…），并通过通道（`stable`、`canary`）灰度发布——回滚只需切回版本号；若源表字段改了类型，旧版视图会拒绝返回被悄悄截断的错误数据（返回 `409`）。
3. **不失真的左关联列遮罩**：宽表左关联了一张受访问策略保护的从表时，如果调用方无权查看某条关联记录，Wow 会**遮罩该从表的列**（在过滤、分组和指标计算中同样视为空值/空数组，防止通过条件探测猜出原值），但**绝不删掉主表行**——订单数与成交额合计始终真实准确。
4. **高可用、权责分离的消费体验**：业务节点本地缓存已发布的数据集描述，分析目录停机也不影响看板查询。业务租户通过无状态的 **Wow Insights（`platform/analytics/insights`）** 探索和嵌入看板——它不持有数仓管理员凭据，一切权限交由上游服务实时裁决。

## 安全可控的企业级 AI（`@ahoo-wang/wow-ai-tools` 与 Skills） {#safe-enterprise-ai}

AI 助手在生产环境频频翻车，根源在于靠猜 Schema、抓 DOM 残缺表格、JavaScript 丢失 64 位 ID 精度，或网络超时后把写命令盲目执行两遍。`@ahoo-wang/wow-ai-tools` 从第一性原理出发，构建**权威、可审计、纵深防御的 AI 交互层**：

- **读权威来源，绝不抓页面 DOM**：启动时注册精简固定的工具集（`catalog_discover`、`wow_query`、`wow_aggregate` 以及视图/表单/命令工具），直接读取 Manifest、实时能力描述与视图引擎运行时状态——即使表格开启虚拟滚动或图表画在 Canvas 上，总数、跨页勾选与锁定范围也绝不出错。
- **精确数值与完整 JSON 契约**：`int64`、`bigint` 与 `decimal` 以文本形式传输，防止 `JSON.parse` 悄悄舍入 ID 或金额；读工具响应超出字节预算时自动结构化收缩并标记 `outputTruncated`，绝不把截断一半的残缺 JSON 丢给模型。
- **面向写操作的审批冻结机制**：所有写工具默认关闭，必须由宿主显式开启并列入白名单（`@InternalCommand` 命令永不可调）。每次写入先执行预检，再向用户请求确认，并在确认瞬间**冻结目标与内容快照**——若执行前表单或目标发生变化，审批立即作废重来。
- **结果未知时的幂等恢复**：网络中断导致写入结果未知时，工具如实回报 `outcome_unknown`（绝不误报失败或取消），并保留确定性 `Request-Id`，同会话重试同一意图绝不重复提交。
- **服务端兜底与提示词注入隔离**：协议工具拒绝模型传入请求头、租户或作用域参数，即便工单或备注中藏有提示词注入也无法越权；视图工具对输出隐去敏感值（并拒绝拆掉仍带隐去值的看板筛选接线，防猜探测交由数据源把关），协议查询工具（`wow_query` 与 `wow_aggregate`）则在浏览器或 Node/MCP 宿主发出请求前直接拒绝不可比较或不可聚合的字段，最终权限统一由服务端按当前调用方裁决。

除应用内 AI 工具外，Wow 还面向研发、运维与数据分析工作流提供七个官方 **Agent Skills**：`wow-develop`、`wow-operate`、`wow-client`、`wow-data-query`、`wow-view-definition`、`wow-view-host` 与 `wow-migrate`。

## 延伸阅读 {#go-deeper}

- 构建交互式视图与嵌入工作台：[视图引擎](../typescript/view-engine/)、[工作台](../data/workbench)
- 定义受治理数据集并使用数据洞察：[数据集与分析目录](../data/datasets)、[Wow Insights 与联邦 BFF](../data/insights)
- 接入安全 AI 工具与 Agent Skills：[AI 工具](../typescript/ai-tools)、[让 Agent 回答](../data/agents)、[Agent Skills](../start/skills)
