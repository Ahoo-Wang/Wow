# 面向 LLM 工具调用的 Wow 全栈能力与视图引擎开放设计

日期：2026-12-15（2026-12-16 范围升维为全栈 LLM Tool 能力规划，全面对齐 `10.0.0-rc.20` 基线、实际实现及 Prajna 团队安全/协议/UX 评审结论）。基线：`main` `9cd7d46ed3`（`@ahoo-wang/wow-client`、`@ahoo-wang/wow-view-engine` `10.0.0-rc.20`+；下游实测对照 `@linyi/saas-ui` `3.0.0-beta.9`、`@linyi/prajna-chat-sdk`、`crm-ui`、`prajna-ui`）。状态：实施中。上位文档：[目标架构](00-architecture.md)、[读平面与契约](05-read-and-contract.md)、[安全性统一讨论](2026-10-26-security-review-design.md)、[数据权限](2026-11-02-data-permission-design.md)、[数据集、统一权限与数据洞察](2026-12-15-dataset-insights-design.md)（D623–D625）、[决策台账](decisions.md)。

> **快速导航**：[全量工具清单与典型场景速查](#全量工具清单与典型场景速查)（[15 个标准工具总览清单](#速查-115-个标准工具总览清单) · [四档 Profile 工具装配对照表](#速查-2四档-profile-工具装配对照表) · [七大端到端业务场景与工具编排链路](#速查-3七大端到端业务场景与工具编排链路)）｜[1. 起因与能力基线](#1-起因实测痛点与全栈能力视野)｜[2. 架构与无环分层](#2-第一性原理llm-ergonomics-与无环全栈分层)｜[3. ViewToolRegistry](#3-活跃实例注册表与多态表面路由viewtoolregistry)｜[4. 15 工具接口详解](#4-四大能力域15-个标准工具全景与接口设计)｜[5. Profile 与一行接入](#5-profile-预算精算跨包适配与一行接入)｜[6. 工程落点与验收](#6-仓库工程落点清单分期路线图与验收矩阵)｜[7. 设计取舍](#7-不采用的方案设计取舍)

---

## 全量工具清单与典型场景速查

本节与当前仓库 `@ahoo-wang/wow-client/tools`（`typescript/wow-client/src/tools/`）和 `@ahoo-wang/wow-view-engine/tools`（`typescript/wow-view-engine/src/tools/`）的实际代码实现 **100% 同步**，作为开发者、产品与提示词工程师查阅 **15 个标准工具**、**四档 Profile 装配**与**七大端到端编排链路**（含 AI 设计并实时呈现「分析视图」与「仪表盘」）的一页速查手册。

### 速查 1：15 个标准工具总览清单

> **说明**：
> - 所有工具共享 `@ahoo-wang/wow-client/dsl` 导出的协议中立契约 `WowTool<Args>`（零第三方 AI/Chat/MCP SDK 依赖）；
> - 安全级别分三档：`read`（纯只读查询/渲染切换，零写库）、`draft`（内存草稿编辑/预填，零落库、绝不提交）、`write`（持久化变更或领域写操作，全部**默认关闭 fail-closed**，须显式开启对应 Policy 白名单并经静态 `confirm: 'user'` 真人确认与 Anti-TOCTOU 校验）；
> - 标注 `（条件）` 的 Profile 表示该档位支持此工具，但仅当宿主显式配置对应 `*Policy.enabled: true` 及白名单时才会注册暴露给模型。

| # | 工具名 | 所属子路径 | 所属域 | 安全级别 | 默认确认与门禁 | 适用 Profile | 核心能力与关键动作 | 一句话适用场景 |
|---|---|---|---|---|---|---|---|---|
| 1 | `catalog_discover` | `wow-view-engine/tools`（无视图引擎时由 `wow-client/tools` 提供同名独立版） | 域 A：全局发现（`catalog`） | `read`（P0） | 无确认；自动排除 `internal: true` 命令；浏览器主路径采用宿主注入静态裁剪 `Manifest`（`allowManifestFetch: false`）+ `canAccess`（`useCan()`）最小暴露过滤；单服务/单项 403/404 局部降级为 `degraded[]`；24 KB 软预算 | `readonly` / `analyst` / `operator` / `full` | 视图引擎版 `action`: `list` \| `view_schema` \| `model_descriptor` \| `command_schema` \| `routes`（`scope`: `all\|definitions\|datasets\|dashboards\|views\|contexts\|aggregates\|commands\|routes`）；客户端独立版 `action`: `list` \| `model_descriptor` \| `command_schema` \| `list_routes`；覆盖聚合级与上下文级命令 | 渐进式盘点数据集、视图定义、仪表盘、字段能力、命令 `$defs` Schema 与服务路由 |
| 2 | `field_lookup_values` | `wow-view-engine/tools` | 域 A：全局发现（`catalog`） | `read`（P0） | 无确认；严格限定在当前 `scopeFilter` / `fixed` / `HeldFilters` 内；24 KB 软预算 | `readonly` / `analyst` / `operator` / `full` | `source`: `auto` \| `surface` \| `form` \| `dashboard_filter`；`mode`: `auto` \| `remote_options` \| `value_candidates` \| `resolve_ids`；支持游标分页搜索与批量 ID 反查标签 | 筛选或填表前检索远程实体候选项、探测字段高频真实值、将外键 ID 反查为可读名称 |
| 3 | `view_inspect` | `wow-view-engine/tools` | 域 B：视图引擎（`view`） | `read`（P0） | 无确认；`targetId` 多态路由 + 仪表盘 `panelId` 单面板寻址；24 KB 软预算渐进收缩 | `readonly` / `analyst` / `operator` / `full` | 多态感知 `record` / `analysis` / `dashboard`（含 `QuickAnalysis`/`QuickTable`）；`include`: `views` \| `schema` \| `data` \| `insights` \| `actions` \| `panels` \| `detail`；返回 `fitCharts`、结构化图表洞察与行/批量操作 `disabledReason` | 读懂当前页面的列表/分析图表/仪表盘权威状态、数据摘要与按钮禁用原因 |
| 4 | `view_query` | `wow-view-engine/tools` | 域 B：视图引擎（`view`） | `read`（P0） | 无确认；`validateDataConfig` 校验（失败不污染当前查询）；永不改 `scopeFilter`；切视图走 `LeaveGuard` | `readonly` / `analyst` / `operator` / `full` | 通用：`presetId`、`reset`、`refresh`、`removeUnavailable`、`search`、`clearFilter`、`filter`（`merge\|replace` + `and\|or`）、`sort`（`asc\|desc`）；`record`: 分页/布局（`table\|card\|kanban`）/列/汇总（`sum\|avg\|min\|max\|count`）/看板泳道/勾选/详情抽屉；`analysis`: `elements`/`groups`/`metrics`/`having`/`top`/`limit`/`totals`/`layout`/`chart`（22 种图表） | 驱动当前记录表筛选排序切布局，或实时迭代分析视图的维度、指标与 22 种图表 |
| 5 | `view_explore` | `wow-view-engine/tools` | 域 B：视图引擎（`view`） | `read`（P0） | 无确认；`open_ad_hoc` 经 `validateDataConfig` 校验、零落库；CSV 导出强制公式中和且受 `maxExportRows` 限制 | `analyst` / `operator` / `full` | `action`: `drill_records`（别名 `drill_to_records`）\| `focus_group` \| `split_by` \| `cross_dataset_drill` \| `open_ad_hoc` \| `navigate`（别名 `open_view`）\| `back` \| `to_dashboard`（别名 `to_board`）\| `export_csv`（`all\|selected`） | 将聚合问答一键呈现在工作台、分析下钻/跨宽表下钻、返回导航与无头 CSV 导出 |
| 6 | `dashboard_control` | `wow-view-engine/tools` | 域 B：视图引擎（`view`） | `read`（仅阅读态）或 `draft`（含草稿编排） | 无确认（零持久化落库）；严守 `fixed`/`HeldFilters`；`EmbeddedDashboard`（`editable: false`）禁编排；`markdown`/`image`/`links` 内容面板强制安全 URL 校验（拒 `javascript:`/`vbscript:`/`data:text/html`/`data:image/svg+xml`） | `readonly`（阅读）/ `analyst`（阅读+编排）/ `operator`（阅读，可显式开编排）/ `full`（阅读+编排） | 阅读态 9 动作：`show_tab` \| `set_filter` \| `clear_filters` \| `set_time_grouping` \| `cross_filter` \| `brush_span` \| `refresh` \| `refresh_panel` \| `open_panel`；草稿编排 12 动作：`enter_edit` \| `exit_edit` \| `add_panel` \| `update_panel` \| `remove_panel` \| `duplicate_panel` \| `manage_tab` \| `manage_filter` \| `set_width` \| `undo` \| `redo` \| `revert` | 操控仪表盘筛选联动与时间粒度，或在 24 列画布上零落库编排面板、Tab 与全局筛选 |
| 7 | `view_manage` | `wow-view-engine/tools` | 域 B：视图引擎（`view`） | `write`（P2） | **默认关闭（fail-closed）**；需 `viewManagePolicy.enabled: true`（分项 `allowSavePersonal`/`allowSaveShared`/`allowPublishSystem`/`allowDelete`）+ `engine.permissions` + 静态 `confirm: 'user'` + Anti-TOCTOU（复合键 `${turnId}#${callId}`，`revision` + `draftFingerprint`） | `analyst`（条件）/ `operator`（条件）/ `full`（条件） | `action`: `save` \| `save_as` \| `rename` \| `duplicate` \| `change_audience`（`personal\|shared`）\| `publish_as_system` \| `set_default` \| `add_to_dashboard` \| `save_owned_view` \| `delete` \| `resolve_conflict`（`reload\|overwrite\|retry\|abandon`） | 经用户确认将分析视图或仪表盘草稿保存、另存、共享、加入仪表盘或解决写冲突 |
| 8 | `form_inspect` | `wow-view-engine/tools` | 域 C：表单与动作（`form`） | `read`（P1） | 无确认；优先按显式 `FormFieldDescriptor.sensitive` / Manifest `confidential`（再兜底正则启发式）硬脱敏（`value: null`, `redacted: true`）；24 KB 软预算 | `operator` / `full` | 定位 LIFO 栈顶或指定 `formId` 表单（`includeHidden`），读取字段类型、控件、校验约束（`scale`/`unit`）、静态选项、当前值、`dirtyFields` 与字段/表单错误 | 读取当前打开的命令抽屉或动作弹窗完整结构、已填值与报错以规划填表 |
| 9 | `form_prefill` | `wow-view-engine/tools` | 域 C：表单与动作（`form`） | `draft`（P1） | 无确认（恒返回 `submitted: false` 永不提交）；默认跳过用户 `dirtyFields`；优先按显式 `sensitive` 阻断，拒绝 `read_only`/`disabled`/`hidden`/`sensitive`/`unknown_path`/`invalid_option` | `operator` / `full` | 结构化写入 `values` 与远程实体回显 `labels`（覆盖全部 Base UI 控件与远程 Combobox），支持 `overwriteDirty`（默认 `false`）与 `validate`（默认 `true`），返回 `applied`/`skipped`/`rejected` | 根据对话或识图结果安全回填复杂命令表单草稿，不闪屏、不覆盖人工修改 |
| 10 | `form_submit` | `wow-view-engine/tools` | 域 C：表单与动作（`form`） | `write`（P2） | **默认关闭（fail-closed）**；需 `submitPolicy.enabled: true` + `allowedCommands`/`allowedFormIds` 白名单 + 禁 `destructive` 与含显式/推断 `sensitive` 字段表单 + `validate()` + 静态 `confirm: 'user'` + Anti-TOCTOU（复合键 `${turnId}#${callId}`，`sessionId` + `fingerprint`） | `operator`（条件）/ `full`（条件） | `formId?`, `summary?`；六道安全门禁受控提交栈顶表单，结构化映射服务端 RFC 9457 / `fieldErrors` | 填表校验通过后，弹出真实字段摘要卡片经人类确认并提交当前表单 |
| 11 | `view_run_action` | `wow-view-engine/tools` | 域 C：表单与动作（`view`） | `write`（P2） | **默认关闭（fail-closed）**；需 `actionPolicy.enabled: true` + `allowedActions` 白名单 + 默认禁 `danger` + `maxBulkCount`（默认 20）+ 静态 `confirm: 'user'` + Anti-TOCTOU（复合键 `${turnId}#${callId}` 冻结 `resolvedRowKeys` 与这些记录展示时的内容，执行对着它们，D634） | `operator`（条件）/ `full`（条件） | `actionId` + `place`（`global\|bulk\|row\|detail`）+ `rowKeys?` + `moveToLane?`；覆盖声明式 `RecordAction`、宿主自定义按钮、看板跨列移动与数据集引用动作；带表单动作仅打开抽屉不直接提交 | 受控触发白名单行/批量/全局业务动作或看板跨列流转 |
| 12 | `wow_query` | `wow-client/tools` | 域 D：Wow 协议（`wow`） | `read`（P0） | 无确认；冷缓存自动拉取快照 Descriptor 脱敏 `confidential` 字段；禁止 `comparable: false` 筛选；禁传 `headers`/`targetScope`/`space`；全模式受 24 KB 软预算保护 | `readonly` / `analyst` / `operator` / `full` | `target.kind`: `snapshot` \| `events` \| `dataset`；`mode`: `single` \| `list` \| `paged` \| `count` \| `cursor` \| `state` \| `own_state` \| `trace` \| `events`；支持 `stateOptions`（`version`/`minVersion`/`at` 互斥及 `fromVersion`/`toVersion`/`limit`）、`filter`、`sort`、`projection`、`pagination`、`deletion` | 跨页面即席查询任意聚合快照、本人/指定聚合实时状态、历史版本回溯与领域事件流 |
| 13 | `wow_aggregate` | `wow-client/tools` | 域 D：Wow 协议（`wow`） | `read`（P0） | 无确认；校验 `FilterOperator.EXPRESSION`、`elements[].filter`、`group.expression`、`metric.orderBy` 与 `aggregatable`；24 KB 软预算 | `readonly` / `analyst` / `operator` / `full` | `target`（`snapshot\|events\|dataset`）+ `filter`/`deletion` + `elements` + `groupBy`（`terms\|histogram\|date-histogram\|date-part`）+ `metrics`（`count\|numeric\|distinct-count\|percentile\|any\|first\|last\|derived` 含窗口）+ `having` + `sort` + `limit` + `suggestChart`（默认 `true`，输出可直接开图的 `suggestedAnalysisConfig`） | 跨页面执行多维即席聚合分析，并输出可直接交由 `view_explore(open_ad_hoc)` 渲染的图表配置 |
| 14 | `wow_command_execute` | `wow-client/tools` | 域 D：Wow 协议（`wow`） | `write`（P2） | **默认关闭（fail-closed）**；需 `commandPolicy.enabled: true` + `allowedCommands` 白名单 + 永禁 `internal: true` + 默认禁 `system`/`DELETE`/`LifecycleCommands` + `$defs` 校验 + 静态 `confirm: 'user'` + Anti-TOCTOU（复合键 `${turnId}#${callId}` 冻结 `resolvedMode`/`preferForm`/`targetAggregateKey`/`bodyFingerprint`） | `operator`（条件）/ `full`（条件） | `command` + `targetAggregate?: { context, name }`（多聚合系统/生命周期命令消歧）+ `aggregateId?` + `body?` + `expectedVersion?`（`If-Match`）+ `wait`（`default\|accepted\|committed\|snapshot`，策略 `defaultWait` 支持 `Hop.queryable`）+ `preferForm`（默认 `true` 合流打开并预填命令抽屉）+ `summary?` | 跨页面受控执行白名单领域命令，有可视化抽屉时优先打开预填交由人工核对 |
| 15 | `wow_service_route` | `wow-client/tools` | 域 D：Wow 协议（`wow`） | `write`（P2） | **默认关闭（fail-closed）**；需 `routePolicy.enabled: true` + `allowedRoutes`（`<context>:<route>`）白名单 + `allowWriteMethods` 默认 `false`（仅放行 `GET`）+ 静态 `confirm: 'user'` + Anti-TOCTOU（复合键 `${turnId}#${callId}` 冻结并校验 `method` + `payloadFingerprint`） | `operator`（条件）/ `full`（条件） | `context` + `route` + `pathParams?` + `query?` + `body?` + `summary?`；底层调用 4 参数 `ServiceRoutes.call`；自动脱敏响应并按 24 KB 预算裁剪 | 白名单受控调用 Manifest 中声明的自定义服务路由（无头或浏览器均可） |

---

### 速查 2：四档 Profile 工具装配对照表

图例：`✅` 默认注册启用 ｜ `⚙️` 支持但默认关闭（须显式配置对应 `*Policy.enabled: true` 及白名单，fail-closed） ｜ `—` 该 Profile 不注册。

| # | 工具名 | 所属子路径 | `readonly`（只读看板） | `analyst`（分析洞察与编排） | `operator`（业务操作台，视图引擎默认） | `full`（全能工作台，协议客户端默认） |
|---|---|---|---|---|---|---|
| 1 | `catalog_discover` | `wow-view-engine/tools` / `wow-client/tools` | ✅ | ✅ | ✅ | ✅ |
| 2 | `field_lookup_values` | `wow-view-engine/tools` | ✅ | ✅ | ✅ | ✅ |
| 3 | `view_inspect` | `wow-view-engine/tools` | ✅ | ✅ | ✅ | ✅ |
| 4 | `view_query` | `wow-view-engine/tools` | ✅ | ✅ | ✅ | ✅ |
| 5 | `view_explore` | `wow-view-engine/tools` | — | ✅ | ✅ | ✅ |
| 6 | `dashboard_control` | `wow-view-engine/tools` | ✅（仅阅读态） | ✅（阅读 + 草稿编排） | ✅（默认阅读态，可显式开编排） | ✅（阅读 + 草稿编排） |
| 7 | `view_manage` | `wow-view-engine/tools` | — | ⚙️ `viewManagePolicy` | ⚙️ `viewManagePolicy` | ⚙️ `viewManagePolicy` |
| 8 | `form_inspect` | `wow-view-engine/tools` | — | — | ✅ | ✅ |
| 9 | `form_prefill` | `wow-view-engine/tools` | — | — | ✅ | ✅ |
| 10 | `form_submit` | `wow-view-engine/tools` | — | — | ⚙️ `submitPolicy` | ⚙️ `submitPolicy` |
| 11 | `view_run_action` | `wow-view-engine/tools` | — | — | ⚙️ `actionPolicy` | ⚙️ `actionPolicy` |
| 12 | `wow_query` | `wow-client/tools` | ✅ | ✅ | ✅ | ✅ |
| 13 | `wow_aggregate` | `wow-client/tools` | ✅ | ✅ | ✅ | ✅ |
| 14 | `wow_command_execute` | `wow-client/tools` | — | — | ⚙️ `commandPolicy` | ⚙️ `commandPolicy` |
| 15 | `wow_service_route` | `wow-client/tools` | — | — | ⚙️ `routePolicy` | ⚙️ `routePolicy` |
| | **标准工具数（默认 / 策略全开）** | | **7 / 7** | **8 / 9** | **10 / 15** | **10 / 15** |
| | **估算声明体积（含 8～11 个保留 `page_*`，上限 64 KB）** | | **~22～24 KB（~36%）** | **~26～30 KB（~45%）** | **~29～38 KB（~48%～60%）** | **~30～38.5 KB（~47%～60%）** |
| | **合计工具数（含保留 `page_*`，上限 32）** | | **15～18** | **16～20** | **19～26** | **18～26** |

---

### 速查 3：七大端到端业务场景与工具编排链路

下图直观展示最核心的两类「AI 设计并实时呈现」闭环——**分析视图（场景 1）**与**仪表盘编排（场景 2）**的标准编排节奏（全程先只读/草稿即时可见，仅在用户明确要求落库时才触发 P2 确认保存）：

```mermaid
flowchart LR
    subgraph S1["场景 1: AI 设计分析视图并实时呈现"]
        A1["1. catalog_discover<br/>发现宽表/预置 KPI/能力"] --> A2["2. field_lookup_values<br/>探测高频值与实体 ID"]
        A2 --> A3["3. wow_aggregate 或<br/>view_explore(open_ad_hoc)<br/>工作台实时渲染图表"]
        A3 --> A4["4. view_inspect + view_query<br/>解读洞察与迭代 22 种图表"]
        A4 --> A5["5. view_explore<br/>drill_to_records / split_by<br/>cross_dataset_drill"]
        A5 -. 用户要求保存 .-> A6["6. view_manage(save_as)<br/>P2 真人确认落库"]
    end

    subgraph S2["场景 2: AI 编排仪表盘并实时呈现"]
        B1["1. catalog_discover +<br/>view_inspect(panels)<br/>盘点可用视图与当前画布"] --> B2["2. dashboard_control<br/>enter_edit / manage_tab<br/>24 列 add_panel + update_panel"]
        B2 --> B3["3. dashboard_control<br/>manage_filter(add/bind)<br/>sameEntityReference 跨宽表连线"]
        B3 --> B4["4. dashboard_control<br/>set_filter / set_time_grouping<br/>cross_filter / undo / redo"]
        B4 -. 用户确认定稿 .-> B5["5. view_manage(save/save_as)<br/>P2 真人确认落库"]
    end
```

#### 场景 1：AI 设计「分析视图」并实时呈现 & 迭代微调

- **典型用户诉求**：「帮我分析近 90 天各区域的成交金额与客单价趋势，画出组合图，再按高客单价区域下钻看明细，合适的话帮我存成一个个人视图。」
- **工具编排链路**：
  1. **发现契约与指标口径**：`catalog_discover(action: 'list', scope: 'datasets' | 'definitions')` 锁定宽表/定义 ID → `catalog_discover(action: 'view_schema', definitionId)` 或 `model_descriptor` 读取字段类型、预置 KPI（`metrics`）、可展开数组元素链与聚合能力上限。
  2. **确认真实筛选值**：`field_lookup_values(mode: 'value_candidates' | 'remote_options')` 获取区域枚举或负责人 ID，避免凭空猜测导致空图。
  3. **生成并实时呈现在工作台（零落库）**：
     - **问答即图表路径**：先调 `wow_aggregate(target, groupBy, metrics, suggestChart: true)` 计算精确数值并获取内带 `kind: 'analysis'` 与推荐 `chart.type` 的 `suggestedAnalysisConfig` → 一步调用 `view_explore(action: 'open_ad_hoc', targetDefinitionId, adHoc: { kind: 'analysis', title, config: suggestedAnalysisConfig, showInWorkbench: true })` 直接在工作台渲染可交互图表；
     - **工作台直调路径**：若用户已在分析视图中，直接调用 `view_query(analysis: { elements, groups, metrics, having, top, limit, totals, layout: 'chart', chart: { type, options } })` 校验并渲染。
  4. **读取洞察并多轮迭代微调**：`view_inspect(include: ['insights', 'data', 'schema'])` 读取结构化洞察（MetricCard 头条同环比、Funnel 最大流失环节、Gauge 达成率、Cartesian 极值）与 `fitCharts` 推荐 → 再用 `view_query(analysis: { chart: { type: 'combo' | 'line' | 'bar' | 'pie' | ... } })` 实时切换 22 种图表或增减维度/指标/Top-N（纯视觉切换零重查，首次引入窗口指标时自动补拉服务端数据）。
  5. **下钻归因**：`view_explore(action: 'drill_to_records' | 'focus_group' | 'split_by' | 'cross_dataset_drill', row)` 深入异常桶明细或跨宽表追踪关联单据，随时可 `view_explore(action: 'back')` 无损返回原图。
  6. **可选确认保存（P2）**：用户明确满意后，调用 `view_manage(action: 'save_as', title, audience: 'personal')`，弹出确认卡片并经用户点击允许后落库。

#### 场景 2：AI 编排「仪表盘」并实时呈现

- **典型用户诉求**：「帮我在经营看板新建一个『华东复盘』页签，放一个 KPI 指标卡、一个按月趋势图和一个重点说明 Markdown，加上日期与区域全局筛选并和两张图联动，先预览给我看。」
- **工具编排链路**（需 `analyst` / `full` 或显式 `allowDashboardDraftEdit: true`，且当前表面 `editable !== false`）：
  1. **盘点素材与画布现状**：`catalog_discover(action: 'list', scope: 'views' | 'definitions' | 'dashboards')` 查可用已保存视图与宽表；`view_inspect(include: ['panels', 'schema'])` 读出当前 Tab 列表、24 列栅格占位、已有全局筛选（含 `lockedByHost` 宿主锁定项）与各面板运行状态。
  2. **草稿排布（P1，纯内存零落库）**：
     - `dashboard_control(action: 'enter_edit')` 与 `set_width('full' | 'fixed')`；
     - `dashboard_control(action: 'manage_tab', tabSpec: { op: 'add', title: '华东复盘' })` 创建并切换到新页签；
     - 连续调用 `dashboard_control(action: 'add_panel', tabId, panelSpec)` 添加三类面板：引用已保存视图的数据面板（`instanceId`）、`owned` 嵌入式分析面板（直接内嵌 `AnalysisViewConfig`）以及内容面板（`heading` / `markdown` / `image` / `links`），并可用 `update_panel` / `duplicate_panel` / `remove_panel` 精调 24 列 `{ x, y, w, h }` 布局、标题、展示覆盖与点击跳转。
  3. **全局筛选与跨宽表自动连线**：`dashboard_control(action: 'manage_filter', filterSpec: { op: 'add', label, type: 'date' | 'text' | 'id' | 'number' | 'boolean' | 'search' })` + `manage_filter(op: 'bind', name, panelId, panelField)`，底层自动借助 `sameEntityReference` 为共享同一实体的多宽表面板建立联动。
  4. **实时交互验证与撤销重做**：`dashboard_control(action: 'set_filter' | 'set_time_grouping' | 'cross_filter' | 'brush_span' | 'refresh')` 现场演示全局筛选、时间粒度切换与交叉联动（绝不越过 `fixed` / `HeldFilters`）；不满意可随时 `dashboard_control(action: 'undo' | 'redo' | 'revert')`（100 步历史栈）。
  5. **可选确认保存（P2）**：用户审定后，调用 `view_manage(action: 'save' | 'save_as' | 'save_owned_view')` 经权限校验与真人确认卡片落库。

#### 场景 3：复杂列表多条件筛选、排序、切视图与行操作 `disabledReason` 排障

- **典型用户诉求**：「筛出张伟负责、本月金额大于 5 万且处于审批中的商机，按金额降序，告诉我为什么第 2 条不能发起审批。」
- **工具编排链路**：
  1. `view_inspect(include: ['views', 'schema', 'data', 'actions'])` 读取当前表全部可筛字段、合法操作符、宿主锁定范围（`lockedScopeFilterSummary`）与系统预设视图清单。
  2. `field_lookup_values(field: 'ownerId', mode: 'remote_options', query: '张伟')` 与 `field_lookup_values(field: 'stage', mode: 'value_candidates')` 解析真实 ID 与枚举值。
  3. `view_query(filter: { mode: 'replace', op: 'and', conditions: [...] }, sort: [{ field: 'amount', direction: 'desc' }], record: { layout: 'table' | 'card' | 'kanban', columns, summaries, page, selection, detail })` 一次完成筛选排序、列调整、汇总行、翻页或打开记录详情抽屉；切换系统预设则传 `presetId`（有未保存修改时由 `LeaveGuard` 拦截返回 `blocked_dirty`）。
  4. **精准排障与导出**：`view_inspect(include: ['actions'], actionRowKeys: [rowKey])` 读取 `actions.byRow[].actions[].disabledReason`（及批量操作 `bulkSummary.topRefusalReasons`），准确解释业务阻断原因；需要导出时调 `view_explore(action: 'export_csv', export: { scope: 'all' | 'selected' })`；执行允许的动作（如看板跨列移动 `moveToLane`）则走 P2 `view_run_action` 弹窗确认。

#### 场景 4：附件识图 / 文档解析自动填表（Base UI 全控件 + 远程 Combobox + 脏字段保护）

- **典型用户诉求**：「根据我上传的营业执照和名片截图，把当前打开的『新建客户』抽屉填好，我刚才手改的备注别动。」
- **工具编排链路**：
  1. `form_inspect()` 读取 LIFO 栈顶 `CommandForm` / `CommandTaskDrawer` / `ActionDialog` 的全部字段路径、类型、控件、校验约束（含 `PercentControl` `scale`/`unit`）、静态选项、`dirtyFields` 与当前报错（密钥/敏感字段自动硬脱敏 `redacted: true`）。
  2. 对 `searchable: true` 的远程下拉字段（`EntitySelect` / `ActionFormField.optionsFor`）调用 `field_lookup_values(source: 'form', field, query)` 检索远程候选项 ID 与展示名。
  3. `form_prefill(values, labels, overwriteDirty: false, validate: true)` 原地经 `react-hook-form` 灌入全部 Base UI 控件（`SelectControl`、`EntitySelect`、`SwitchControl`、`CheckboxGroupControl`、`PercentControl`、`TagsControl`、日期控件），自动跳过用户手工编辑的 `dirtyFields` 并即时回报 `applied / skipped / rejected / fieldErrors`（恒返回 `submitted: false`，无闪屏、不抢焦点）。

#### 场景 5：受控业务提交与 `preferForm: true` 命令表单合流（白名单 + 确认卡片 + Anti-TOCTOU）

- **典型用户诉求**：「确认没问题了帮我提交表单」或「帮我给客户 C-1024 新增一条跟进记录」。
- **工具编排链路**：
  - **路径 A（表单受控提交）**：`form_inspect` → `form_prefill` → `form_submit(summary)`：依次通过 6 道门禁（`submitPolicy` 白名单 + 禁 `destructive` + 禁含 `sensitive` 字段 + 提交前 `validate()` + 静态 `confirm: 'user'` 确认卡片 + Anti-TOCTOU 核验 `sessionId`/`fingerprint` + 服务端 CoSec/`@Access` 终审）。
  - **路径 B（协议命令优先合流抽屉）**：`catalog_discover(action: 'command_schema', command)` 核对完整 `Manifest.$defs` 与精确数值字段 → `wow_command_execute(command, targetAggregate?, aggregateId?, body, expectedVersion?, wait, preferForm: true, summary)`：
    - 多聚合重名的系统/生命周期命令须传 `targetAggregate: { context, name }` 消歧；
    - 确认阶段冻结 `resolvedMode`（`open_form | direct_execute`）、`preferForm`、`targetAggregateKey` 与 `bodyFingerprint`；
    - 宿主已绑定命令抽屉时，仅弹出轻量确认后打开并预填抽屉供人工核对，且**确认期间抽屉失效绝不降级裸发 HTTP**（返回 `stale_confirmation`）；无抽屉或显式 `preferForm: false` 时经完整确认卡片 + `CommandClient.wait`（自动 `Wow-Request-Id`、`If-Match`、`TextNumbers`）执行。

#### 场景 6：跨页面即席查数与领域事件溯源（不打断当前页面）

- **典型用户诉求**：「别切走我现在正在看的客户列表，顺手帮我查下订单 ORD-9988 当前实时状态和最近 10 次状态变更事件，以及我名下的个人配额状态。」
- **工具编排链路**：
  1. `catalog_discover(action: 'list', scope: 'aggregates' | 'datasets')` → `catalog_discover(action: 'model_descriptor', model)` 获取目标模型字段、操作符与敏感级。
  2. `wow_query(target, mode, ...)` 在后台静默读取（零界面打断），按需选用 9 种模式：
     - `state`（支持 `version` / `minVersion` / `at` 时间点回溯）查指定聚合最新或历史状态；
     - `own_state` 查服务端按当前登录成员推导的个人聚合状态；
     - `trace`（返回提交轨迹 + `next` 游标）与 `events`（条件过滤事件流）做领域事件溯源；
     - `single` / `list` / `paged` / `count` / `cursor` 跨聚合/宽表查明细与计数（自动 `textNumbersFromDescriptor` 精确数值、冷缓存自动拉取 Descriptor 脱敏 `confidential` 字段，全模式含 `single`/`state`/`own_state` 均受 24 KB 软预算保护）。
  3. 需要跨表汇总时搭配 `wow_aggregate` 直接给出汇总数字；若用户进一步想看图，再通过 `view_explore(action: 'open_ad_hoc')` 一键呈现在工作台。

#### 场景 7：无头 Node / MCP Server / CLI 复用（零 React / 零 DOM）

- **典型用户诉求**：在研发/运维 CLI Agent、自动化巡检脚本或企业级 MCP Server 中直接接入 Wow 领域查询、聚合与受控命令能力，无需浏览器与 React 环境。
- **工具编排链路**：
  1. 仅引入 `@ahoo-wang/wow-client/tools`（ESM-only，纯 Node 运行），调用 `createWowClientTools({ services, includeCatalogTool: true, profile, commandPolicy, routePolicy })`，即刻产出最多 5 个协议级无头工具（`catalog_discover`、`wow_query`、`wow_aggregate` + fail-closed `wow_command_execute` / `wow_service_route`）；管理端、Node 服务、CLI 与 MCP Server 场景可直接保留运行时 `GET /wow/manifest`（浏览器业务应用则优先注入构建期/静态裁剪版 `manifest` 并置 `allowManifestFetch: false`）。
  2. 运行闭环：`catalog_discover(action: 'list' | 'model_descriptor' | 'command_schema' | 'list_routes')` 发现服务目录与 Schema → `wow_query` / `wow_aggregate` 读取数据与聚合 → 经外层宿主人工审批（`confirmedAt`）调用白名单 `wow_command_execute(preferForm: false)` 或 `wow_service_route`（默认仅放行 `GET`，写路由需显式 `allowWriteMethods: true` 且 Anti-TOCTOU 冻结校验 `method` 与参数指纹）。

---

## 1. 起因、实测痛点与全栈能力视野

### 1.1 页面 DOM 工具的四大实测瓶颈

在 V10 业务线（`crm-ui`、`prajna-ui` 等）集成嵌入式 AI 对话侧栏（`@linyi/prajna-chat-sdk`）后，仅靠 SDK 内置的 12 个通用 DOM 工具（`page_*`）驱动基于 `@ahoo-wang/wow-view-engine` 与 `@linyi/saas-ui` 构建的数据工作台和命令表单，在真实环境（dev-crm、dev-ai）中暴露出四类结构性瓶颈：

1. **`page_fill` 拒绝非原生控件，Base UI 表单组件全面失效**：`@linyi/prajna-chat-sdk` 的内置 `page_fill`（`packages/chat-sdk/src/builtin/fill.ts`，`fillProblem()`）硬性校验目标元素 `localName` 必须为原生 `input | select | textarea`，否则直接返回 `"this ... control is not a native input; click it to choose or toggle"`。而 `@linyi/saas-ui` 的 `CommandForm` / `CommandTaskDrawer` 基于 `react-hook-form` + `@base-ui/react`（`SelectControl`、`EntitySelect` 异步 300ms 远程搜索 Combobox、`SwitchControl`、`CheckboxGroupControl`、`TagsControl`、`PercentControl`），导致 AI 除纯文本框外几乎无法结构化填表。
2. **`page_state` 丢弃按钮的 `disabledReason`，AI 无法解释业务阻断**：`@linyi/saas-ui` 的 `ActionButton` 与 `RowMenu` 通过 `aria-describedby`、Tooltip 与 `.dt-menu-reason` 输出禁用原因，但 `page_state`（`packages/chat-sdk/src/builtin/inspect.ts`，`stateOf()`）仅在 `kind === 'field'` 分支读取 `aria-describedby`，对 `kind === 'button'` 丢失具体阻断说明。
3. **DOM 缺失视图引擎权威状态**：虚拟滚动（`@tanstack/react-virtual`）与 Canvas/ECharts 图表导致 DOM 仅存零散可见切片——既无法读出分页总量（`paged.total`/`exact`/`reachable`）与跨页勾选 `RecordKey[]`，更无法读取分析视图的维度/指标/衍生计算/22 种图表配置、仪表盘的全局筛选/交叉筛选/面板绑定、以及宿主注入的锁定范围（`scopeFilter`、`refusedScopeFilter`、`fixed`、`HeldFilters`）与宽表访问裁剪信息（`DataViewDefinition.access`）。
4. **表单控制器被抽屉封装遮蔽，应用被迫手写脆弱 hack**：`prajna-ui/docs/saas-ui-issues.md`（针对 `@linyi/saas-ui@3.0.0-beta.9`）记录的 **#3、#4、#5** 迫使应用手写 `assistant-dock.css` 强改定位、在 `footnote` 塞隐藏 `<FormWatch>` + 改 `key={generation}` 强制重挂载抽屉灌值（引发闪屏与焦点抢夺，又被迫写 `assistant-focus.ts`）、爬 DOM `.cf-drawer-foot` 模拟点击提交按钮并用 5 秒定时器猜校验失败，最终只能硬编码覆盖 4 个纯文本表单的 `console_*` 工具，无法全线复用。

### 1.2 从“页面补丁”升维到“LLM-First 全栈能力开放”

如果仅停留在“修好记录表筛选 + 填命令表单”，仍把 Wow 与视图引擎最具价值的 80% 能力锁在黑盒里。面向真实业务与数据分析助手，我们需要一套**面向 LLM Tool 调用第一性设计的全栈开放能力面**，一次打通五大核心场景：

1. **分析视图（Analysis Views）**：支持 LLM 读懂狭义化后的 `AnalysisCapability`、展开数组元素链（`elements`）、配置 4 类维度（`terms`/`histogram`/`date-histogram`/`date-part`）与 7 类指标（`count`/`numeric`/`distinct-count`/`percentile`/`any`/`first|last`/`derived` 含指标级筛选）、复用宽表预置业务指标（`DataViewDefinition.metrics`）、设置 `having` / 分组 Top-N（`top`）/ 排序 / 汇总，并在 22 种图表间经 `switchChartType` + `fitChartSlots` 安全切换与解读结构化图表洞察。
2. **仪表盘（Dashboards）**：阅读态支持多 Tab 切换、全局筛选（6 类 `DashboardFilterType`，严守不可变 `fixed` 与 `HeldFilters`）、全局时间粒度切换、面板交叉筛选（`crossFilter`）与时间刷选（`pressSpan`）、基于共享实体的跨宽表自动连线（`sameEntityReference`）、单面板/全盘刷新与面板下钻工作台；编排态支持草稿增删改查数据面板（引用已保存视图或 `owned` 嵌入式分析）与内容面板（`heading`/`markdown`/`image`/`links`）、24 列栅格排布、筛选绑定（`PanelBinding.dashboardField`）与撤销/重做（`EditHistory`）。
3. **数据洞察（Data Insights，D623–D625 一等原生能力）**：无缝打通 `rc.20` 落地的数据洞察全栈能力——支持通过 `DatasetPlaza` / `listDatasetsCached` / `DatasetClient.open` 发现多域 ClickHouse 宽表与指标口径、感知 L1 零存储直连组件（`<QuickAnalysis>` / `<QuickTable>`）与 L2 一站式应用装配（`createWowViewApp` / `bindEntity`）、执行字段高频真实值探索（`valueCandidates`）、同数据集下钻明细（`drill`）与聚焦拆解（`focusOn` / `splitBy`）、**跨数据集实体下钻（`crossDatasetDrillConditions`）**、自动聚合多实体行动作与实时状态抽屉（`datasetReferenceActions` / `DatasetActionsClient` / `auto-state`），以及将即席聚合问答结果**一步渲染为工作台可交互图表（「问答即图表」）**。
4. **记录视图与视图生命周期管理**：覆盖 `table | card | kanban` 多布局切换、列显隐/排序/左固定、汇总行（`RecordSummary.function`）、分页与勾选、记录详情抽屉、看板跨列移动（`moves`）、无头 CSV 导出（`fetchExportRows` + `serializeCsv` 公式中和），以及受四档 `ViewStore`（`ephemeralViewStore` / `localViewStore` 含 `exportBundle`/`importBundle` / 远程 `ViewStore` + `probeRemoteViewStoreCapabilities`）、`ViewRolePreset`、`ViewPermissions` 与确认门禁控制的视图保存/另存/重命名/共享/发布系统视图/加入仪表盘与 `WriteLedger` 冲突恢复。
5. **Wow 协议原语直调（Command / Query / Aggregate / State / Routes / DatasetActions）**：面向不局限于当前屏幕的跨聚合问答、状态追踪、即席聚合与受控业务执行，直接开放基于完整 `Manifest`（浏览器端优先由宿主注入构建期/静态裁剪 `Manifest` 子集并置 `allowManifestFetch: false`，管理端/Node/MCP 保留运行时 `GET /wow/manifest` + `$defs` JSON Schema）、`QueryModelDescriptor`、`SnapshotQueryClient`、`EventQueryClient`、`DatasetClient`、`DatasetActionsClient`、`StateClient`/`OwnStateClient`、`CommandClient`（`wait`/`WaitPlan`/`Hop`/`WowHeaders`/`textNumbersFromDescriptor`）、`./errors` 诊断辅助与 `ServiceRoutes` 的无头工具层，不仅服务浏览器侧栏，也可原样复用于 Node / MCP Server / CLI Agent。

### 1.3 `10.0.0-rc.20` 原生能力基线与工具层整合矩阵

当前仓库 `main`（`9cd7d46ed3`，`10.0.0-rc.20`）已原生具备完整的数据洞察 L1/L2 与客户端协议基础设施，本设计直接以 `rc.20` 为唯一基线，将所有新增能力作为**一等原生能力**融入 4 域 15 工具架构，并遵循 D486 ② / D625 的 `@experimental` 标记纪律：

| 能力维度 | `10.0.0-rc.20`（`9cd7d46ed3`）原生基线 | 工具层一等整合方式 |
|---|---|---|
| **核心引擎与三视图** | `ViewEngine`（`optionSource`、`maxListedViews`、`maxExportRows`、`addToDashboard`）、`RecordViewRuntime`、`AnalysisViewRuntime`（`@experimental`）、`DashboardRuntime`（`DestinationDashboard`、`DashboardFilterModes`、`PanelBinding.dashboardField`）、22 种图表、`validateDataConfig`、`drillGroups`/`drillSpan`/`focusOn`/`splitBy`、`fetchExportRows`/`serializeCsv`、写冲突恢复（内部 `WriteLedger`）、`ViewRouter` | 直接作为 `@ahoo-wang/wow-view-engine/tools` 无头内核底座；`useWorkbench` 对齐 `viewKinds`/`dashboardOrigin`/`toDashboard`/`scopeFilterIssues` |
| **L1 轻嵌入与 L2 数据洞察装配（D623/D624）** | `/ui/embed`（`QuickAnalysis`、`QuickTable`、`ephemeralViewStore`）、`/ui/workbench`（`DatasetPlaza`、`createWowViewApp`、`bindEntity`、`AutoStateDetail`）、`/ui/dashboard`、`synthesizeDefaultDatasetViews`、`listDatasetsCached`、`ViewHost`（`app`/`rolePreset`/`entities`/`tokenSource="auto"`） | `QuickAnalysis`/`QuickTable` 自动经 `useRegisterSurface` 注册为 `embed`（详情抽屉内升为 `modal`）；`DatasetPlaza`、`createWowViewApp` 与 `bindEntity` 自动向 `ViewToolRegistry` 注入数据集目录、实体路由与状态预览；`catalog_discover` 一等暴露默认合成视图与宽表指标 |
| **跨数据集联动与多聚合行动作** | `crossDatasetDrillConditions`、`sameEntityReference`、`datasetReferenceActions`、`DatasetActionsClient`（`list`/`send`/`readState`）、`FieldDefinition.{description,duration,reference,sensitivity,exactNumbers}`、`DataViewDefinition.{metrics,access}` | `view_explore(cross_dataset_drill)` 原生调用 `crossDatasetDrillConditions`；`dashboard_control` 自动借助 `sameEntityReference` 跨宽表连线；`view_run_action` 与 `catalog_discover` 一等支持 `datasetReferenceActions` 与 `DatasetActionsClient` |
| **四档存储与权威权限探测** | `ephemeralViewStore`（Tier 0）、`localViewStore`（Tier 1，含 `exportBundle`/`importBundle` `wow-view-bundle/1`）、`ViewRolePreset`（`'viewer' \| 'analyst' \| 'admin'`）、`probeRemoteViewStoreCapabilities` / `viewPermissionsFromCapabilities` / `permissionsForRolePreset`、`ViewStoreCapabilities` | `view_manage` 原生感知 Tier 0–3 存储与权威 `ViewPermissions`（支持 `localViewStore` 视图包导出与受控导入）；`catalog_discover` 显式回报各作用域（`personal`/`shared`/`system`）的写权限能力 |
| **协议客户端（`wow-client` `rc.20`）** | ESM-only 5 子入口（`.` / `./dsl` / `./errors` / `./testing` / `./routes`）、全量 `as const` 联合类型替代 `enum`、`QueryModelClient.list` → `ListResult<R>`、`aggregate` → `AggregationResult<ROW>`、`withDescriptor`、`textNumbersFromDescriptor`、`CommandRequest.aggregateId`、`Hop`（含 `Hop.queryable`）、`CommandFailedError` + `./errors` 辅助函数、`ServiceRouteOptions`（第 4 参数）、`StateReadOptions.minVersion`、`StateTrace.next` | `@ahoo-wang/wow-client/tools` 直接消费上述全部 `rc.20` 原语，所有新导出严格带 JSDoc 并按 D486 ② / D625 对数据集/洞察/工具实验面标注 `@experimental` |

---

## 2. 第一性原理、LLM Ergonomics 与无环全栈分层

### 2.1 第一性原理与架构硬约束

**核心洞察**：Wow 服务端的 `Manifest` / `QueryModelDescriptor` 与前端的 `ViewEngine` / `CommandForm` 共同构成了业务系统的**权威契约、状态机与校验器**。AI 工具层不应再绕道猜测像素和 DOM，也不应另起一套平行协议，而应以**协议中立、无环分层、渐进披露、只读默认、写操作受控**的薄工具面直接桥接这两套权威契约。

由此确立 10 条不可退让的工程硬约束：

| 编号 | 硬约束 | 对应仓库与系统依据（`rc.20` `9cd7d46ed3`） |
|---|---|---|
| **R1** | **零第三方 AI SDK 锁死**：`@ahoo-wang/wow-client` 与 `@ahoo-wang/wow-view-engine` 的公开 API 与依赖树绝不引入 `@linyi/prajna-chat-sdk`、MCP SDK、Vercel AI SDK 等外部类型 | `wow-view-engine/test/publicSurface.test.ts` 的 `PEERS = /^(?:react\|@ahoo-wang\/[\w-]+)(?:\/[\w./-]+)?$/` |
| **R2** | **严守 `wow-view-engine/tools` 的 HTTP-free 边界**：`wow-view-engine/tools` 仅允许从 `@ahoo-wang/wow-client/dsl` 导入协议类型与查询 DSL，绝不导入 `@ahoo-wang/wow-client` 主入口或 `Fetcher`（不加入 `allowedRootFiles` 白名单），保持离线/纯内存可测 | `wow-view-engine/test/architecture.test.ts`：`Wow protocol` 规则（默认仅允许 `@ahoo-wang/wow-client/dsl`）与 `HEADLESS_DEPENDENCIES` |
| **R3** | **无头核心零 React / 零 DOM**：`wow-client/tools` 与 `wow-view-engine/tools` 均为纯无头 TypeScript，在纯 Node 与 `tsconfig.headless.json`（`lib: ["ES2022"]`）下编译与单测 | `wow-view-engine/test/architecture.test.ts`、`wow-view-engine/scripts/verify-package.mjs`、`wow-client/scripts/verify-package.mjs` |
| **R4** | **严格遵守 `rc.20` 打包、JSDoc、`@experimental` 与公开面纪律**：各自使用独立子路径 `./tools`（`wow-client` 为 ESM-only `dist/*.es.js`，无 `.cjs`/`.d.cts`，所有顶层导出必带 JSDoc；`wow-view-engine` 保持 8 个既有 JS 入口不变、根入口锁定 **70** 个值导出、严禁 `export *`、主入口值导出互不相交、`./ui/*` 为 `./ui` 严格子集且过 `Object.is` 校验；`wow-client/dsl` 仅追加纯类型导出 0 B 运行时增量）；工具与数据集/洞察实验表面遵循 D486 ② / D625 标 `@experimental` | D64、D486 ②、D625、`wow-client/scripts/{api-report,verify-package}.mjs`、`wow-view-engine/test/{publicSurface,architecture,referenceSignatures,docsReferences,agentsStructure}.test.ts` |
| **R5** | **基于含 `$defs` 的 `Manifest` 与最小暴露策略（CoSec 403/404 对齐）**：`wow-generator` 生成的 `manifest.ts` 仅含路由表（无 `$defs`、无 `description`/`creation`/`queries`），不能直接用于命令校验；同时 `iam/document/cosec/` 网关策略**并未向普通业务成员开放 `GET /<service>/wow/manifest`**，按最小暴露原则亦不应向普通成员暴露服务端全量 `Manifest`。因此**浏览器应用（`crm-ui` / `prajna-ui`）的主路径为宿主注入构建期/静态裁剪后的 `Manifest` 子集（`manifest` + `allowManifestFetch: false`）**，运行时 `GET /wow/manifest` 保留给管理端/Node/MCP/CLI 环境；再辅以 `canAccess`（绑定 `useCan()`）、`DatasetClient.list()`/`listTagged()`、`DatasetActionsClient.list()`、`QueryModelClient.describe()`（ETag 缓存）及单服务/单项 403/404 局部降级（`degraded[]`） | `iam/document/cosec/`、`wow-generator/src/emitters/manifestClients.ts`、`wow-client/src/manifestTypes.ts`、`src/queries.ts`、`src/datasets.ts`、`src/datasetActions.ts` |
| **R6** | **前端绝非安全边界，严禁越权与参数注入**：锁定 `scopeFilter`/`refusedScopeFilter`/`fixed`/`HeldFilters`、`ViewPermissions`、`RecordAction.available` 与前端白名单仅治理交互与可发现性；所有请求全程走当前登录成员 JWT + CoSec + 后端 `@Access`（D390）；**严禁向 LLM 暴露 `headers`、`targetScope`（含租户/属主/空间覆写）或 `space` 参数** | [安全性统一讨论](2026-10-26-security-review-design.md)（D295/D296）、[数据权限](2026-11-02-data-permission-design.md)（D390） |
| **R7** | **不可信工具入参全量校验与间接提示词注入防护**：LLM 构造的筛选、分析、仪表盘编辑、表单预填、聚合查询与命令体一律视为不可信输入，经 `validateDataConfig`、`aggregation.query`、`QueryModelDescriptor`、`Manifest.$defs` 与表单校验器验收，返回结构化自纠错误而非抛异常；针对不可信业务文本经 `view_inspect`/`wow_query` 进入上下文引发的间接提示词注入，强制对仪表盘 `markdown`/`image`/`links` 内容面板执行安全 URL 协议校验（拒绝 `javascript:`/`vbscript:`/`data:text/html`/`data:image/svg+xml`），并在表单工具中优先以显式 `FormFieldDescriptor.sensitive` / Manifest `confidential` 阻断脱敏，而非仅依赖字段名正则 | `wow-view-engine/src/runtime/execute.ts`、`wow-client/src/dsl/aggregation/builders.ts` |
| **R8** | **分层可控（P0 → P1 → P2）**：P0 只读/查询/分析/探索默认开启；P1 表单感知与草稿预填、仪表盘草稿编排默认开启且**零持久化落库**；P2 视图持久化管理、表单提交、记录动作、命令执行与写路由**默认关闭（fail-closed）**，强制白名单 + 弹窗前预检 + 真人确认 + Anti-TOCTOU | [安全性统一讨论](2026-10-26-security-review-design.md) 原则 P1～P6 |
| **R9** | **不做通用事件总线**：`ViewToolRegistry` 仅面向视图表面与命令表单的 AI 寻址与状态读取，不演化为通用业务 pub/sub 总线 | `wow-view-engine/docs/design/README.md`「范围」 |
| **R10** | **尊重用户现场与未保存草稿**：切视图遵守 `LeaveGuard`；`form_prefill` 默认不覆盖 `dirtyFields`；`dashboard_control` 不覆盖 `fixed`/`HeldFilters`；`form_submit`/`view_run_action`/`view_manage`/`wow_command_execute` 在确认期发现状态漂移即中止 | `src/react/workbench/leaveGuard.ts`、`prajna-ui` 实测经验 |

### 2.2 面向 LLM Tool 调用的五大设计原则（LLM Ergonomics）

直接把前端/后端上百个 API 方法 1:1 暴露给 LLM 是反模式：工具选择准确率骤降、工具声明挤爆 32 工具 / 64 KB 协议上限、模型在碎片步骤间反复空转。本设计遵循五条 LLM 工效学原则：

1. **多态收敛 + 场景 Profile（15 个高内聚工具）**：按意图而非内部类收敛为 **4 大能力域、15 个标准工具**（如用多态 `view_inspect` / `view_query` 统一覆盖记录/分析/仪表盘，而非拆分 40 个 `add_group`/`set_chart`/`switch_tab` 微工具），并提供 `readonly` / `analyst` / `operator` / `full` 四档预设 Profile。全开 15 工具 + 8～10 个内置 `page_*` 仍 ≤ 27 工具、总声明约 35～37 KB，远低于 32 工具 / 64 KB 上限。
2. **渐进披露（Progressive Disclosure）**：`catalog_discover` 列表模式只返回名称、标题、标签、指标概览与简短描述；仅当 LLM 锁定具体数据集/聚合/命令后，再按需展开单个 `QueryModelDescriptor`、单条命令 `$defs` Schema、数据集引用动作清单或单个仪表盘面板数据，绝不一次性吐出整站 Schema。
3. **Token 预算控制与结构化图表洞察**：所有读工具内建软字节预算裁剪器（默认 **24 KB**，远低于 64 KB 硬截断线），确保返回永远是完整合法 JSON；分析视图优先回传结构化洞察（`MetricCard` 头条与同环比、`Funnel` 转化率与最大流失环节、`Gauge` 目标达成率、`Cartesian` 极值/参考线/缺失段），**绝不同时冗余返回全量 `rows` 与 `chart.points`**。
4. **自修复结构化报错（Self-Correcting Errors）**：校验失败或服务端返回错误时绝不抛出模糊异常，而是结合内核 `Issue[]`、`QueryErrorCodes` 与 `@ahoo-wang/wow-client/errors`（`isWowProblemError`/`isCommandRejectedError`/`isCommandFailedError`/`problemOf`/`violationsMessage`）返回 `{ ok: false, code, issues, hints }`，附带合法操作符、可用维度/指标字段或 `fitCharts` 推荐图表，让 LLM 在下一轮自动修正入参。
5. **交互与协议合流（Form Convergence & Answer-to-Chart）**：
   - **问答即图表**：`wow_aggregate` 在返回即席聚合数据的同时，自动附带标准 `suggestedAnalysisConfig`，LLM 可一步调 `view_explore(action: 'open_ad_hoc')` 在工作台渲染交互式图表；
   - **命令优先走表单**：`wow_command_execute` 默认开启 `preferForm: true`——当宿主为目标命令注册了 `CommandDrawer` 时，自动打开抽屉并预填草稿供用户核对，而非跳过业务校验和交互提示盲目裸发 HTTP 命令。

### 2.3 无环全栈包分层与共享工具契约

为同时满足 **R1（零外部 AI SDK 锁死）** 与 **R2（`wow-view-engine/tools` 仅导入 `@ahoo-wang/wow-client/dsl` 且零 HTTP/Fetcher）**，我们将协议中立的工具契约作为**纯 TypeScript 类型**置于 `@ahoo-wang/wow-client/dsl`（`src/dsl/toolContract.ts`），使两层工具包共享完全一致的 `WowTool<Args>` 类型且保持严格 DAG 无环依赖：

```mermaid
flowchart TB
    subgraph DSL["共享纯类型契约: @ahoo-wang/wow-client/dsl (零 HTTP / 零 React / 0 字节 JS 增量)"]
        TC["WowTool / ToolJsonValue / ToolJsonObject<br/>ToolSafety / ToolProfile / ToolCallContext / ToolPrecheckContext<br/>ToolConfirmDecision / ToolConfirmationPrompt<br/>WowCatalogProvider / CommandFormOpener (跨层纯类型端口)"]
    end

    subgraph L1A["L1-A: @ahoo-wang/wow-client/tools (ESM-only 协议级无头工具, 浏览器/Node/MCP/CLI 通用)"]
        WCT["createWowClientTools() + createWowCatalogProvider()<br/>Manifest ($defs) + DatasetClient.open + DatasetActionsClient + QueryModelDescriptor<br/>wow_query / wow_aggregate / wow_command_execute / wow_service_route<br/>CommandClient.wait + WaitPlan/Hop + textNumbersFromDescriptor + ./errors 诊断"]
    end

    subgraph L1B["L1-B: @ahoo-wang/wow-view-engine (./tools 保持零 HTTP/Fetcher, 仅依赖 wow-client/dsl)"]
        VET["./tools (无头纯 TS, 零 React/DOM)<br/>ViewToolRegistry (record/analysis/dashboard/form)<br/>createViewEngineTools() (域 A/B/C 共 11 工具)<br/>crossDatasetDrillConditions / datasetReferenceActions / localViewStore 视图包 / 图表洞察 / Anti-TOCTOU"]
        VER["./react (Hooks 与控制器桥接)<br/>ViewToolRegistryContext / useRegisterSurface<br/>useRegisterForm / useRegisterPendingActionForm"]
        VEU["./ui 及 ./ui/{embed,workbench,dashboard} (自动装配)<br/>ViewHost (app + toolRegistry) 级联透传<br/>DataWorkbench / DatasetWorkbench (DatasetPlaza) / DashboardWorkbench<br/>EmbeddedView / EmbeddedDashboard / QuickAnalysis / QuickTable 自动注册"]
        VER --> VET
        VEU --> VER
    end

    subgraph L2["L2: @linyi/saas-ui (宿主组件桥接 + 薄适配器)"]
        WB["Workbench / Dashboard / Dataset 桥接<br/>WorkbenchActionProvider / RecordDetailBridge<br/>CommandDrawer 合流打开器 (preferForm)"]
        CF["CommandForm / CommandTaskDrawer 桥接<br/>暴露 CommandFormController + FormToolHandle<br/>全量 Base UI 控件预填 + --saas-viewport-inset-inline-end"]
        AD["toPrajnaClientTools() 一行组合适配器<br/>compose(createWowClientTools, createViewEngineTools)<br/>precheck -> confirmToolCall 统一预检桥接"]
        WB --> VER
        CF --> VER
        AD --> DSL
    end

    subgraph L3["L3: @linyi/prajna-chat-sdk / MCP Server / 应用壳"]
        SDK["createPrajnaChat({ tools, confirmToolCall, builtinTools })<br/>静态注册 + 动态注册表路由 + 确认卡片 UI<br/>内置 page_* 互补 (保留读/高亮, 关 page_fill)"]
        MCP["Node / MCP Server / CLI 宿主<br/>直接消费 @ahoo-wang/wow-client/tools"]
        AUTH["后端零信任终审<br/>当前登录成员 JWT -> CoSec 网关 -> Wow @Access 策略"]
        AD --> SDK
        WCT -. 无头直连 .-> MCP
        SDK -. 全部工具经宿主 Fetcher .-> AUTH
        MCP -. 服务凭据/成员 JWT .-> AUTH
    end

    WCT --> DSL
    VET --> DSL
```

依赖方向严格无环：`@ahoo-wang/wow-client/dsl` ← `{ @ahoo-wang/wow-client/tools, @ahoo-wang/wow-view-engine/tools }` ← `@linyi/saas-ui` ← `{ @linyi/prajna-chat-sdk, 业务应用 }`。

- **为什么契约放 `@ahoo-wang/wow-client/dsl`**：`wow-view-engine` 本身已将 `@ahoo-wang/wow-client` 声明为 `peerDependencies` 且受 `architecture.test.ts` 约束默认仅从 `@ahoo-wang/wow-client/dsl` 导入；纯 `export type` 在打包后不产生任何运行时 JS 代码，不改变 `wow-client/test/surface/dsl.txt`（165 个命名绑定）的运行时值列表，也不增加 `./dsl` 哪怕 1 字节的 gzip 体积，同时彻底消除了两包之间重复定义 `Tool` 契约的维护漂移。
- **跨域目录联合而不产生反向依赖**：`catalog_discover` 位于 `wow-view-engine/tools`，通过纯类型端口 `WowCatalogProvider`（定义在 `wow-client/dsl`）可选接收由 `wow-client/tools` 导出的 `createWowCatalogProvider(...)` 实例；仅使用 `wow-client/tools` 的无头 MCP/CLI 场景也可由 `createWowClientTools()` 直接附带协议级 `catalog_discover`（与视图引擎侧同名同契约，组合时按工具名去重合并）。

### 2.4 对齐 `@linyi/prajna-chat-sdk` 真实协议约束

| 维度 | `prajna-chat-sdk` / `PrajnaBot` 实测约束 | 全栈 15 工具设计的直接应对 |
|---|---|---|
| **选项字段名** | `createPrajnaChat(options)` 接收 `options.tools?: readonly ClientTool[]`（`clientTools` 仅为服务端 HTTP wire 字段） | 适配器输出 `{ tools, confirmToolCall }` 直接展开给 `createPrajnaChat` |
| **静态注册模型** | `PrajnaChatHandle` 无动态 `setTools()`，工具列表在应用壳启动时静态注册 | 15 个高内聚通用工具在启动期一次性注册，执行期经 `ViewToolRegistry` 与 `Manifest`/`DatasetCatalog` 动态解析目标 |
| **工具数量上限** | 宿主 + 内置合计 **≤ 32 个**；超限时从内置尾部淘汰（`page_selection` 最先，`page_info` 最后） | 全栈 15 个工具 + 8～10 个保留 `page_*` = **23～25 个**，留足 7～9 个业务专有工具余量 |
| **声明总字节上限** | 合并 JSON **≤ 64 KB** UTF-8（12 个内置约 10 KB） | 单工具 Schema 控制在 0.9～4.9 KB（远低于 16 KB 上限），15 工具合计约 **28.5 KB**，加 8～10 个保留内置合计约 35～37 KB（占上限 ~55%） |
| **单工具声明限制** | `name` 匹配 `/^[a-zA-Z0-9_-]{1,64}$/`（`merge.ts` 中同名 `page_*` 覆盖内置，故 `page_` 约定保留给内置）；`description` ≤ 1024 字；`parameters` ≤ 16 KB、嵌套 ≤ 32 层 | 工具名统一使用 `catalog_*` / `field_*` / `view_*` / `dashboard_*` / `form_*` / `wow_*` 前缀；Schema 扁平化无循环 `$ref` |
| **输出截断上限** | **≤ 64 KB** UTF-8；超限时按字符截断并追加截断提示破坏 JSON | 全部读工具内建 **24 KB** 软预算裁剪器，按优先级收缩次要块并置 `outputTruncated: true`，永不吐出半截 JSON |
| **拒绝语义区分** | `confirm: 'user'` 用户拒点 → `refusedBy: 'user'`；`confirmToolCall` 返回 `{ allowed: false, reason }` → `refusedBy: 'host'`（告知模型非用户拒绝） | 全部前置资格/校验/权限/白名单门禁放在 `precheck` 映射到 `confirmToolCall`，绝不给用户弹必败确认卡 |
| **用户确认与超时** | 确认等待期使用服务端 `deadline - 5_000 ms`（默认 10 分钟），不占 `tool.timeoutMs`；`ToolCallContext.confirmedAt` 仅用户点允许后赋值；`confirm` 对单工具为静态声明 | 所有 P2 写工具统一声明静态 `confirm: 'user'`；`confirmation()` 拍 Anti-TOCTOU 快照，`execute()` 强制核验 `confirmedAt` 与指纹 |
| **并发与中止** | 同 step 多工具 `Promise.all` 并行；跨标签页 Web Locks exactly-once；`runtime.ts:197` 中 `callId` 可能跨回合复用；`runtime.ts:475` 的 `bounded()` 为 `confirmation()` 创建局部 `AbortController` 并在 `finally` 返回时即解除外层 abort 转发，故用户后续点拒绝/停止时 `confirmation()` 的 `ctx.signal` 不会中止 | 所有读/查/提交全链透传 `ctx.signal`；写工具内置并发互斥锁；Anti-TOCTOU 快照改用复合键 `${ctx.turnId ?? ''}#${ctx.callId}` 防跨回合碰撞，并以**有界 LRU（16 条）+ TTL（10 分钟）**作为主防泄漏回收机制 |

---

## 3. 活跃实例注册表与多态表面路由（`ViewToolRegistry`）

### 3.1 为什么升级为多态表面注册表

仅靠 `ViewEngine.openRuntimes()` 无法满足全栈视图工具需求：

1. **三类视图表面与 L1/L2 壳层并存**：同一应用内会同时存在记录表（`DataWorkbench`）、分析图表、仪表盘（`DashboardWorkbench` / `EmbeddedDashboard`）、数据广场（`DatasetPlaza`）以及内嵌在业务页或详情抽屉中的 `EmbeddedView` / `QuickAnalysis` / `QuickTable`，需要统一的焦点层级与 `panelId` 子面板寻址。
2. **工作台与控制器状态在 React 层**：预设/已保存视图切换与 `LeaveGuard`、`HeldView` 下钻返回栈（`drill`/`follow`/`back`/`dashboardOrigin`/`toDashboard`）、`scopeFilterIssues`、详情抽屉（宿主侧滑栈或 `bindEntity` 的 `auto-state` 详情）、`RecordActionSlots`（宿主自定义按钮）以及文本本地化词表 `TextWords` 均位于控制器与 `ViewHost` 层。
3. **表单栈独立于视图运行时**：`@linyi/saas-ui` 的 `CommandForm` / `CommandTaskDrawer` 与引擎原生的 `ActionDialog`（`RecordActionsController.pending`，支持 `rc.20` 的 `ActionFormField.optionsFor` 与 `PendingAction.fieldOptions`）需以 LIFO 打开栈托管，确保嵌套弹窗始终指向最上层活跃表单。

### 3.2 多态目标解析规则

注册表维护两个有序集合：**表面集合（`surfaces`：`record | analysis | dashboard`）** 与 **表单栈（`forms`）**，并可选持有全局 `ViewEngine`、`ViewRouter`、`WowViewApp`（L2 装配上下文）与数据集目录回调，以支持数据广场页或无活跃视图时的目录发现与导航。

- **表面解析（`resolveSurface(targetId?, expectedKinds?)`）**：
  1. 显式传入 `targetId` 时精确匹配；不存在直接返回 `{ status: 'not_found', available }`，绝不静默回退；若与 `expectedKinds` 不符（如对记录表调 `dashboard_control`），返回 `{ status: 'kind_mismatch', actualKind, expectedKinds }`。
  2. 省略 `targetId` 时按表面角色权重排序：`modal`（3，详情抽屉/弹窗内视图） > `workbench`（2，页面主工作台/主仪表盘） > `embed`（1，页面内嵌子视图/内嵌仪表盘/`QuickAnalysis`/`QuickTable`）；同权重按最近交互 `activatedAt` 降序；若最高权重下多个平级实例均无显式交互聚焦（`explicitlyFocused === false`），返回 `{ status: 'ambiguous', candidates }` 交由模型选定 `targetId`。
  3. 当目标是 `dashboard` 且工具传入 `panelId` 时，经 `dashboardRuntime.panelRuntime(panelId)` 精确寻址该面板的子 `RecordViewRuntime` / `AnalysisViewRuntime`（若面板位于非激活 Tab 且处于 `waiting: true`，直接返回明确提示，不偷偷切走用户当前 Tab）。
- **表单解析（`resolveForm(formId?)`）**：显式 `formId` 精确匹配；省略时取处于打开态（`isOpen() !== false`）的 LIFO 栈顶表单。

### 3.3 共享契约与核心无头 TypeScript 接口

#### A. 共享纯类型契约（`@ahoo-wang/wow-client/dsl`，纯 `export type`，0 运行时字节，全量 JSDoc）

```ts
/**
 * 递归只读 JSON 值，与标准 JSON Schema 及下游只读工具协议（如 @linyi/prajna-chat-sdk 的 JsonValue）
 * 结构兼容，避免与可变数组 JsonValue 在 strict: true 下产生只读性冲突。
 *
 * @experimental
 */
export type ToolJsonValue =
  | string
  | number
  | boolean
  | null
  | readonly ToolJsonValue[]
  | { readonly [key: string]: ToolJsonValue };

/**
 * 顶层键值对受限为 {@link ToolJsonValue} 的只读 JSON 对象。
 *
 * @experimental
 */
export type ToolJsonObject = Readonly<Record<string, ToolJsonValue>>;

/**
 * 工具安全分级：
 * - `read`: 纯只读感知、查询、聚合、探索或筛选展示（零持久化写库）
 * - `draft`: 修改表单草稿或仪表盘编辑草稿，绝不自动提交或落库
 * - `write`: 触发领域命令、业务动作、视图持久化变更或写路由（默认关闭，白名单 + 真人确认）
 *
 * @experimental
 */
export type ToolSafety = 'read' | 'draft' | 'write';

/**
 * 面向常见业务定位的四档预设工具档位。
 *
 * @experimental
 */
export type ToolProfile = 'readonly' | 'analyst' | 'operator' | 'full';

/**
 * 单次工具调用的运行时上下文。
 *
 * @experimental
 */
export interface ToolCallContext {
  readonly callId?: string;
  readonly turnId?: string;
  readonly conversationId?: string | null;
  readonly signal: AbortSignal;
  /** 仅当用户对确认卡片点击“允许”后由宿主适配器透传，供 Anti-TOCTOU 校验。 */
  readonly confirmedAt?: number;
}

/**
 * 弹窗前预检门禁的裁决结果。
 *
 * @experimental
 */
export type ToolConfirmDecision =
  | boolean
  | { readonly allowed: boolean; readonly reason?: string };

/**
 * 确认卡片中的单行摘要项。
 *
 * @experimental
 */
export interface ToolConfirmationLine {
  readonly label?: string;
  readonly value: string;
}

/**
 * 渲染给人类审批的确认卡片载荷。
 *
 * @experimental
 */
export interface ToolConfirmationPrompt {
  readonly title: string;
  readonly lines: readonly ToolConfirmationLine[];
  readonly note?: string;
  readonly allowLabel?: string;
  readonly denyLabel?: string;
  readonly tone?: 'default' | 'danger';
}

/**
 * `precheck` 钩子的轻量调用上下文。
 *
 * @experimental
 */
export interface ToolPrecheckContext {
  /** 可选取消信号；若宿主确认钩子未透传回合 signal，适配器使用 AbortSignal.timeout 兜底。 */
  readonly signal?: AbortSignal;
}

/**
 * 协议中立的 Wow 全栈工具契约，同时由 `@ahoo-wang/wow-client/tools`
 * 与 `@ahoo-wang/wow-view-engine/tools` 产出，零第三方 AI/Chat SDK 依赖。
 *
 * @experimental
 */
export interface WowTool<Args extends ToolJsonObject = ToolJsonObject> {
  readonly name: string;
  readonly title: string;
  readonly description: string;
  readonly domain: 'catalog' | 'view' | 'form' | 'wow';
  readonly safety: ToolSafety;
  /** JSON Schema 2020-12 对象（顶层 type: 'object'，单 schema 严控 ≤ 16 KB）。 */
  readonly parameters: ToolJsonObject;
  /** 是否要求宿主向用户渲染确认卡片；所有 P2 写工具统一静态声明 'user'。 */
  readonly confirm?: 'user';
  /**
   * 弹窗前门禁（失败即以 refusedBy: 'host' 返回模型，绝不弹必败确认卡）。
   * 由适配器统一挂入 PrajnaChatOptions.confirmToolCall。
   */
  readonly precheck?: (
    args: Args,
    ctx?: ToolPrecheckContext,
  ) => ToolConfirmDecision | Promise<ToolConfirmDecision>;
  /** 基于实时状态生成确认卡片并拍摄 Anti-TOCTOU 快照。 */
  readonly confirmation?: (
    args: Args,
    ctx: ToolCallContext,
  ) => ToolConfirmationPrompt | Promise<ToolConfirmationPrompt>;
  readonly timeoutMs?: number;
  /** 执行器返回值经序列化器去除 undefined 属性，严格满足 ToolJsonValue 契约。 */
  readonly execute: (
    args: Args,
    ctx: ToolCallContext,
  ) => Promise<ToolJsonValue> | ToolJsonValue;
}

/**
 * 协议侧目录发现端口：由 `@ahoo-wang/wow-client/tools` 实现，
 * 可选注入 `@ahoo-wang/wow-view-engine/tools` 的 `catalog_discover`，彻底保持无环依赖。
 *
 * @experimental
 */
export interface WowCatalogProvider {
  listCatalog(input: {
    readonly scope?: 'contexts' | 'aggregates' | 'commands' | 'datasets' | 'routes' | 'all';
    readonly service?: string;
    readonly context?: string;
    readonly tag?: string;
    readonly keyword?: string;
    readonly limit?: number;
    readonly signal?: AbortSignal;
  }): Promise<ToolJsonObject>;
  describeModel(input: {
    readonly kind: 'snapshot' | 'events' | 'dataset';
    readonly context: string;
    readonly name: string;
    readonly service?: string;
    readonly signal?: AbortSignal;
  }): Promise<ToolJsonObject>;
  describeCommand(input: {
    readonly command: string;
    readonly service?: string;
    readonly signal?: AbortSignal;
  }): Promise<ToolJsonObject>;
  describeDatasetActions?(input: {
    readonly context: string;
    readonly name: string;
    readonly service?: string;
    readonly signal?: AbortSignal;
  }): Promise<ToolJsonObject>;
  listRoutes(input: {
    readonly service?: string;
    readonly context?: string;
    readonly signal?: AbortSignal;
  }): Promise<ToolJsonObject>;
}

/**
 * 宿主可选注册的命令表单打开器，由 `@ahoo-wang/wow-client/dsl` 共享纯类型导出，
 * 供 `wow_command_execute(preferForm: true)` 与 `ViewToolRegistry` 共同复用，保持零循环依赖。
 *
 * @experimental
 */
export interface CommandFormOpener {
  canOpen(command: string): boolean;
  open(input: {
    readonly command: string;
    readonly aggregateId?: string;
    readonly initialValues?: ToolJsonObject;
    readonly signal?: AbortSignal;
  }): Promise<
    | { readonly ok: true; readonly formId: string; readonly title: string }
    | { readonly ok: false; readonly message: string }
  >;
}
```

#### B. 视图表面与表单桥接端口（`@ahoo-wang/wow-view-engine/tools`，仅依赖 `@ahoo-wang/wow-client/dsl` 与本包无头层）

```ts
import type {
  CommandFormOpener,
  ToolConfirmDecision,
  ToolJsonObject,
  ToolJsonValue,
  ToolProfile,
  WowCatalogProvider,
  WowTool,
} from '@ahoo-wang/wow-client/dsl';
import type {
  AnalysisViewConfig,
  AnalysisViewRuntime,
  DashboardRuntime,
  FilterNode,
  LocalViewStore,
  RecordActions,
  RecordData,
  RecordKey,
  RecordViewConfig,
  RecordViewRuntime,
  TextWords,
  ViewEngine,
  ViewInstanceSummary,
  ViewNavigation,
  ViewRolePreset,
  ViewRouter,
  ViewScope,
} from '@ahoo-wang/wow-view-engine';

export type SurfaceKind = 'record' | 'analysis' | 'dashboard';
export type SurfaceRole = 'workbench' | 'embed' | 'modal';
export type WorkbenchActionPlace = 'global' | 'bulk' | 'row' | 'detail';
export type WorkbenchActionTone = 'default' | 'danger';

export interface WorkbenchActionDescriptor {
  readonly id: string;
  readonly label: string;
  readonly place: WorkbenchActionPlace;
  readonly tone: WorkbenchActionTone;
  readonly primary?: boolean;
  readonly available: boolean;
  /** available === false 时的业务阻断原因，补齐 DOM page_state 丢失按钮 reason 的缺口。 */
  readonly disabledReason: string | null;
  readonly asksFirst: boolean;
  readonly hasForm: boolean;
  /** 来源于数据集引用动作（datasetReferenceActions）时标出所属目标实体分组（如 'crm.customer'）。 */
  readonly entityGroup?: string;
  /** 若为看板跨列移动动作（RecordAction.moves），标出对应泳道字段名。 */
  readonly movesField?: string;
  readonly bulkSummary?: {
    readonly selectedCount: number;
    readonly ableCount: number;
    readonly refusedCount: number;
    readonly topRefusalReasons: readonly { readonly reason: string; readonly count: number }[];
  };
}

export interface WorkbenchActionProvider {
  listGlobalActions?(): readonly WorkbenchActionDescriptor[];
  listBulkActions?(selectedKeys: readonly RecordKey[]): readonly WorkbenchActionDescriptor[];
  listRowActions?(row: RecordData, rowKey: RecordKey): readonly WorkbenchActionDescriptor[];
  runAction?(input: {
    readonly actionId: string;
    readonly place: WorkbenchActionPlace;
    readonly rowKeys?: readonly RecordKey[];
    readonly moveToLane?: string;
    readonly signal: AbortSignal;
  }): Promise<WorkbenchActionRunResult>;
}

export type WorkbenchActionRunResult =
  | {
      readonly ok: true;
      readonly kind: 'completed';
      readonly message?: string;
      readonly succeededKeys?: readonly RecordKey[];
      readonly failed?: readonly { readonly key: RecordKey; readonly reason: string }[];
    }
  | {
      readonly ok: true;
      readonly kind: 'opened_form';
      readonly formId: string;
      readonly title: string;
      readonly message?: string;
    }
  | {
      readonly ok: false;
      readonly code: 'not_found' | 'disabled' | 'refused' | 'failed';
      readonly message: string;
    };

export type WorkbenchSwitchResult =
  | { readonly ok: true; readonly instanceId: string; readonly title: string }
  | {
      readonly ok: false;
      readonly blockedBy: 'dirty' | 'unknown_write' | 'not_found' | 'unsupported';
      readonly message: string;
    };

/** 记录详情抽屉桥接（对应宿主侧滑详情栈或 bindEntity 的 auto-state 详情抽屉）。 */
export interface RecordDetailBridge {
  readonly openKey: RecordKey | null;
  readonly status: 'idle' | 'loading' | 'success' | 'error';
  readonly record: RecordData | null;
  open(rowKey: RecordKey): Promise<{ readonly ok: boolean; readonly message?: string }> | void;
  close(): void;
}

/** 工作台探索与栈导航桥接（对齐 rc.20 useWorkbench 的 drill / follow / back / dashboardOrigin / toDashboard）。 */
export interface WorkbenchExploreBridge {
  readonly canBack: boolean;
  readonly canReturnToDashboard: boolean;
  drill?(conditions: readonly FilterNode[], title: string, subject?: string): Promise<void> | void;
  follow?(
    config: AnalysisViewConfig | RecordViewConfig,
    title: string,
    conditions?: readonly FilterNode[],
    subject?: string,
  ): Promise<void> | void;
  back?(): void;
  toDashboard?(): void;
  navigate?(target: ViewNavigation): void;
}

interface SurfaceBindingBase {
  readonly targetId: string;
  readonly surfaceRole: SurfaceRole;
  readonly title?: string;
  readonly engine: ViewEngine;
  readonly textWords?: TextWords;
  /** 对应 rc.20 useWorkbench.scopeFilterIssues，显式向 AI 报告宿主 scopeFilter 的异常问题。 */
  readonly scopeFilterIssues?: readonly { readonly severity: string; readonly code: string; readonly message: string }[];
  readonly listViews?: () => readonly ViewInstanceSummary[];
  readonly switchView?: (
    instanceId: string,
    options?: { readonly forceDiscardDirty?: boolean },
  ) => Promise<WorkbenchSwitchResult>;
  readonly explore?: WorkbenchExploreBridge;
  readonly pageContext?: () => { readonly path?: string; readonly label?: string };
}

export interface RecordSurfaceBinding extends SurfaceBindingBase {
  readonly kind: 'record';
  readonly runtime: RecordViewRuntime;
  readonly declaredActions?: RecordActions;
  readonly actionProvider?: WorkbenchActionProvider;
  readonly detail?: RecordDetailBridge;
}

export interface AnalysisSurfaceBinding extends SurfaceBindingBase {
  readonly kind: 'analysis';
  readonly runtime: AnalysisViewRuntime;
}

export interface DashboardSurfaceBinding extends SurfaceBindingBase {
  readonly kind: 'dashboard';
  readonly runtime: DashboardRuntime;
  /** 嵌入式仪表盘时宿主是否允许进入编辑态（EmbeddedDashboard 恒为 false）。 */
  readonly editable?: boolean;
  /** 在工作台中打开面板的回调（对应 DashboardWorkbench / EmbeddedDashboard 导航）。 */
  readonly openPanelInWorkbench?: (panelId: string) => Promise<boolean> | boolean;
}

export type SurfaceToolBinding =
  | RecordSurfaceBinding
  | AnalysisSurfaceBinding
  | DashboardSurfaceBinding;

/* ==================== CommandForm / ActionDialog 端口 ==================== */

export type FormMode = 'create' | 'edit' | 'action';
export type FormRiskLevel = 'safe' | 'confirm' | 'destructive';
export type FormFieldType =
  | 'string' | 'text' | 'number' | 'integer' | 'boolean'
  | 'enum' | 'multi_enum' | 'reference' | 'multi_reference'
  | 'date' | 'datetime' | 'tags' | 'object' | 'array' | 'secret';

export interface FormFieldOption {
  readonly value: string | number | boolean;
  readonly label: string;
  readonly description?: string;
  readonly group?: string;
  readonly disabled?: boolean;
}

export interface FormFieldConstraints {
  readonly min?: number;
  readonly max?: number;
  readonly exclusiveMinimum?: number;
  readonly exclusiveMaximum?: number;
  readonly minLength?: number;
  readonly maxLength?: number;
  readonly minItems?: number;
  readonly maxItems?: number;
  readonly pattern?: string;
  readonly format?: string;
  /** 如 PercentControl 的展示比例（100 表示 0.15 展示为 15%）；prefill 与读取保持同一领域语义单位。 */
  readonly scale?: number;
  readonly unit?: string;
}

export interface FormFieldDescriptor {
  readonly path: string;
  readonly label: string;
  readonly type: FormFieldType;
  readonly widget?: string;
  readonly required: boolean;
  readonly visible: boolean;
  readonly readOnly: boolean;
  readonly disabled: boolean;
  /**
   * 显式敏感字段主信号（第一优先级，先于字段名正则启发式生效）：
   * 由宿主基于 Manifest / FieldDefinition.sensitivity === 'confidential'、
   * 密钥值或含密钥占位/凭据的中性命名模板控件（如 prajna-ui 密钥与模板字段）标注。
   */
  readonly sensitive?: boolean;
  readonly description?: string;
  readonly placeholder?: string;
  readonly options?: readonly FormFieldOption[];
  readonly searchable?: boolean;
  /** 对应 rc.20 ActionDialog 的 PendingFieldOptions 状态（如异步 optionsFor 正在加载或失败）。 */
  readonly optionsStatus?: 'idle' | 'loading' | 'ready' | 'error';
  readonly constraints?: FormFieldConstraints;
}

export interface FormSnapshot {
  readonly formId: string;
  /** 每次打开抽屉/弹窗的单调会话 ID，关闭重开必变，用于 Anti-TOCTOU。 */
  readonly sessionId: string;
  readonly title: string;
  readonly commandName?: string;
  readonly mode: FormMode;
  readonly aggregateId?: string;
  readonly risk: FormRiskLevel;
  readonly readOnly: boolean;
  readonly submitting: boolean;
  readonly dirty: boolean;
  readonly dirtyFields: readonly string[];
  readonly valid: boolean;
  readonly requiresManualHandling?: boolean;
  readonly submitBlockedReason: string | null;
  readonly fields: readonly FormFieldDescriptor[];
  readonly values: Readonly<Record<string, unknown>>;
  readonly displayValues?: Readonly<Record<string, string>>;
  readonly fieldErrors: Readonly<Record<string, string>>;
  readonly formErrors: readonly string[];
  readonly fingerprint?: string;
}

export interface FormPrefillPatch {
  readonly values: Readonly<Record<string, ToolJsonValue>>;
  readonly labels?: Readonly<Record<string, string | readonly string[]>>;
}

export interface FormPrefillOptions {
  readonly overwriteDirty?: boolean;
  readonly validate?: boolean;
  readonly signal?: AbortSignal;
}

export interface FormPrefillResult {
  readonly applied: readonly {
    readonly path: string;
    readonly value: ToolJsonValue;
    readonly displayValue?: string;
  }[];
  readonly skipped: readonly {
    readonly path: string;
    readonly reason: 'user_dirty' | 'unchanged';
  }[];
  readonly rejected: readonly {
    readonly path: string;
    readonly reason:
      | 'unknown_path' | 'read_only' | 'disabled' | 'hidden'
      | 'sensitive' | 'type_mismatch' | 'invalid_option';
    readonly message: string;
  }[];
  readonly valid: boolean;
  readonly dirtyFields: readonly string[];
  readonly fieldErrors: Readonly<Record<string, string>>;
  readonly formErrors: readonly string[];
}

export interface FormOptionCandidate {
  readonly value: string | number;
  readonly label: string;
  readonly description?: string;
  readonly disabled?: boolean;
}

export interface FormOptionSearchResult {
  readonly items: readonly FormOptionCandidate[];
  readonly nextCursor: string | null;
}

export type FormSubmitResult =
  | {
      readonly ok: true;
      readonly commandId?: string;
      readonly aggregateId?: string;
      readonly message?: string;
      readonly data?: ToolJsonValue;
    }
  | {
      readonly ok: false;
      readonly code:
        | 'validation_failed' | 'conflict' | 'forbidden'
        | 'not_found' | 'rejected' | 'aborted' | 'failed';
      readonly message: string;
      readonly fieldErrors?: Readonly<Record<string, string>>;
      readonly formErrors?: readonly string[];
    };

export interface FormToolHandle {
  readonly formId: string;
  isOpen(): boolean;
  snapshot(): FormSnapshot;
  validate(): Promise<readonly { readonly path: string | null; readonly message: string }[]>;
  prefill(patch: FormPrefillPatch, options?: FormPrefillOptions): Promise<FormPrefillResult> | FormPrefillResult;
  searchOptions?(
    path: string,
    query: string,
    options?: { readonly cursor?: string; readonly limit?: number; readonly signal?: AbortSignal },
  ): Promise<FormOptionSearchResult>;
  submit?(options: { readonly signal: AbortSignal }): Promise<FormSubmitResult>;
}

export interface SurfaceRegistrationEntry {
  readonly targetId: string;
  readonly binding: SurfaceToolBinding;
  readonly registeredAt: number;
  readonly activatedAt: number;
  readonly explicitlyFocused: boolean;
}

export interface FormRegistrationEntry {
  readonly formId: string;
  readonly handle: FormToolHandle;
  readonly registeredAt: number;
  readonly activatedAt: number;
}

export type RegistryResolveResult<T> =
  | { readonly status: 'ok'; readonly entry: T }
  | { readonly status: 'empty' }
  | { readonly status: 'not_found'; readonly requestedId: string; readonly available: readonly T[] }
  | { readonly status: 'ambiguous'; readonly candidates: readonly T[] };

export type SurfaceResolveResult =
  | RegistryResolveResult<SurfaceRegistrationEntry>
  | {
      readonly status: 'kind_mismatch';
      readonly entry: SurfaceRegistrationEntry;
      readonly actualKind: SurfaceKind;
      readonly expectedKinds: readonly SurfaceKind[];
    };

export interface ViewManagePolicy {
  /** 必须显式置为 true 才会注册 view_manage（默认 false，fail-closed）。 */
  readonly enabled: boolean;
  /** 开启 view_manage 后是否允许保存/重命名个人视图，默认 true。 */
  readonly allowSavePersonal?: boolean;
  /** 是否允许创建/修改/共享给团队的视图，默认 false。 */
  readonly allowSaveShared?: boolean;
  /** 是否允许发布或修改存储态系统视图（高危），默认 false。 */
  readonly allowPublishSystem?: boolean;
  /** 是否允许删除已保存视图或仪表盘（高危），默认 false。 */
  readonly allowDelete?: boolean;
  /** 当宿主使用 localViewStore 时，是否允许 import_bundle 导入视图包，默认 false。 */
  readonly allowBundleImport?: boolean;
}

export interface FormSubmitPolicy {
  /** 必须显式置为 true 才会注册 form_submit（默认 false，fail-closed）。 */
  readonly enabled: boolean;
  readonly allowedCommands?: readonly string[];
  readonly allowedFormIds?: readonly string[];
  /** 默认 false（强烈建议保持 false）。 */
  readonly allowDestructive?: boolean;
  readonly canSubmit?: (snapshot: FormSnapshot) => ToolConfirmDecision | Promise<ToolConfirmDecision>;
}

export interface ViewActionPolicy {
  /** 必须显式置为 true 才会注册 view_run_action（默认 false，fail-closed）。 */
  readonly enabled: boolean;
  /** 允许的动作 ID 白名单（支持 '<definitionId>:<actionId>' 或 '<actionId>'）。 */
  readonly allowedActions: readonly string[];
  /** 允许的最大批量条数（默认 20）。 */
  readonly maxBulkCount?: number;
  /** 默认 false。 */
  readonly allowDanger?: boolean;
}

export interface CreateViewEngineToolsOptions {
  readonly registry: ViewToolRegistry;
  /** 可选注入协议侧目录发现端口（由 @ahoo-wang/wow-client/tools 提供），保持无环依赖。 */
  readonly catalogProvider?: WowCatalogProvider;
  /** 预设场景 Profile，默认 'operator'；可按需由各项 Policy 显式收敛或放开。 */
  readonly profile?: ToolProfile;
  /** 默认本地化词表，用于解析 text(key) 的 \uE000...\uE001 标记。 */
  readonly textWords?: TextWords;
  /** 是否允许 dashboard_control 进入草稿编排态（不落库），默认在 analyst/full 下为 true。 */
  readonly allowDashboardDraftEdit?: boolean;
  /** 输出软字节预算（默认 24_576 字节，远低于 64 KB 协议硬截断线）。 */
  readonly maxOutputBytes?: number;
  readonly viewManagePolicy?: ViewManagePolicy;
  readonly submitPolicy?: FormSubmitPolicy;
  readonly actionPolicy?: ViewActionPolicy;
}

export interface ViewToolHostDatasetSummary {
  readonly id: string;
  readonly title: string;
  readonly tags?: readonly string[];
  readonly description?: string;
  readonly version?: string;
  readonly actionsPath?: string;
  readonly favorite?: boolean;
}

export interface ViewToolHostContext {
  readonly engine?: ViewEngine;
  readonly router?: ViewRouter;
  readonly textWords?: TextWords;
  readonly rolePreset?: ViewRolePreset;
  /** 当宿主使用 Tier 1 localViewStore 时自动透传，支撑 exportBundle / importBundle。 */
  readonly localStore?: LocalViewStore;
  readonly commandFormOpener?: CommandFormOpener;
  readonly listDatasets?: () => Promise<readonly ViewToolHostDatasetSummary[]>;
  /** 宿主已通过 bindEntity 注册的实体清单（context.aggregate），便于 catalog_discover 告知支持路由跳转与 auto-state 详情的实体。 */
  readonly boundEntities?: readonly string[];
}

export interface ViewToolRegistry {
  /** 可选绑定全局 ViewEngine、ViewRouter、localStore 与数据集目录，使 catalog_discover / view_explore 在数据广场或空白页也能工作。 */
  setHostContext(ctx: ViewToolHostContext): void;
  getHostContext(): ViewToolHostContext;
  registerSurface(binding: SurfaceToolBinding): () => void;
  updateSurface(binding: SurfaceToolBinding): void;
  focusSurface(targetId: string): void;
  registerForm(handle: FormToolHandle): () => void;
  updateForm(handle: FormToolHandle): void;
  focusForm(formId: string): void;
  resolveSurface(targetId?: string, kinds?: readonly SurfaceKind[]): SurfaceResolveResult;
  resolveForm(formId?: string): RegistryResolveResult<FormRegistrationEntry>;
  getSnapshot(): {
    readonly surfaces: readonly SurfaceRegistrationEntry[];
    readonly forms: readonly FormRegistrationEntry[];
  };
  subscribe(listener: () => void): () => void;
  dispose(): void;
}

/** @experimental */
export function createViewToolRegistry(options?: { readonly now?: () => number }): ViewToolRegistry;
/** @experimental */
export function createViewEngineTools(options: CreateViewEngineToolsOptions): readonly WowTool[];
```

### 3.4 React 19 StrictMode 安全装配与生命周期协同（`./react` & `./ui`）

1. **Token 化幂等注销（StrictMode 安全）**：`registerSurface` / `registerForm` 为每次注册分配唯一 `Symbol` token，cleanup 仅在槽位 token 匹配时删除，杜绝 React 19 StrictMode 双重 mount/cleanup/remount 误删新注册项；回调闭包变化通过 `updateSurface` / `updateForm` 原地更新，**不修改 `activatedAt`**，防止后台面板刷新抢走主工作台焦点；同时遵守 `rc.20` 的 `React Compiler hygiene` 规则（严禁在 `useMemo`/`useCallback` 中写无效的 `void x;` 依赖）。
2. **`./react` 桥接 Hooks**：
   - `ViewToolRegistryContext` 与 `useViewToolRegistry(own?)`；
   - `useRegisterSurface(binding: SurfaceToolBinding | null, options?)`（及类型收窄便捷包装 `useRegisterWorkbench` / `useRegisterDashboard`）；
   - `useRegisterForm(handle: FormToolHandle | null, options?)`；
   - `useRegisterPendingActionForm(controller: RecordActionsController, options?)`：自动将 `ActionDialog`（`controller.pending` 且 `pending.form === true`）入栈为 `FormToolHandle`，同时消费 `rc.20` 的 `PendingAction.fieldOptions`（映射 `ActionFormField.optionsFor` 的异步选项与 `optionsStatus`，并在 `searchOptions` 中支持按需检索与 `controller.retryOptions?(name)` 重试）；`submit({ signal })` 调用同步 `void` 的 `controller.confirm()`，监听 `controller.running` 落定为 `null`（`signal` 中止时调用 `controller.stop()`），借助 `isActionInputError` 从 `controller.outcome` 与重新打开的 `controller.pending?.returned` 提取结果与字段级 `fieldErrors`。
3. **`./ui` 及 `./ui/{embed,workbench,dashboard}` 自动挂载**：
   - `ViewHostProps` 新增可选 `toolRegistry?: ViewToolRegistry`（嵌套 `ViewHost` 自动继承；若传入 `app?: WowViewApp`（`createWowViewApp` 产物），自动从 `app` 提取 `engine`、`datasets`、`entities`、`localStore`（如适用）与 `rolePreset` 写入 `toolRegistry.setHostContext(...)`）；
   - **七大一等壳层自动注册（未传 `toolRegistry` 时零副作用）**：
     - `DataWorkbench`（按当前打开运行时自动注册 `record` 或 `analysis`，绑定 `useWorkbench` 的 `choose`+`LeaveGuard`、`drill`、`follow`、`back`、`dashboardOrigin`/`toDashboard` 与 `scopeFilterIssues`）；
     - `DatasetWorkbench`（包含 `DatasetPlaza` 视图模式：广场态时向 `toolRegistry` 提供 `listDatasets`（含标签与收藏态），切入具体数据集后注册对应工作台表面）；
     - `DashboardWorkbench`（注册 `dashboard`，`editable: true`）；
     - `EmbeddedView`（`DetailLayerContext` 内自动升权为 `modal`，否则 `embed`）；
     - `EmbeddedDashboard`（注册 `dashboard`，`editable: false`，角色 `embed`，遵守 `DashboardFilterModes`）；
     - **`QuickAnalysis` 与 `QuickTable`（`./ui/embed`）**：L1 零 `ViewStore` 直连组件内部在挂载其临时运行时后自动调用 `useRegisterSurface`（`DetailLayerContext` 内为 `modal`，否则为 `embed`），让业务详情页内嵌宽表天然被 AI 看见与交互，且保持 `./ui/embed` 零 `react-grid-layout` 依赖；
     - 内部组件 `RecordParts`（`src/ui/workbench/RecordParts.tsx`，`rc.20` 已从 `/ui` 公开面收敛为内部实现）自动挂载 `useRegisterPendingActionForm` 与记录详情桥接（含 `bindEntity(..., { detail: 'auto-state' })` 构建的 `AutoStateDetail` 抽屉）。

---

## 4. 四大能力域、15 个标准工具全景与接口设计

### 4.1 15 个标准工具全景矩阵（Schema 体积与架构分工）

> 完整 9 列工具速查清单（含全部枚举动作、Profile 对照与七大端到端场景）见文档顶部 [全量工具清单与典型场景速查](#全量工具清单与典型场景速查)；下表侧重展示各工具的架构归属、安全分层与估算 Schema 声明体积。

| # | 工具名 | 所属域 | 归属子路径 | 安全级别 | 分层 | 确认机制 | 估算 Schema | 核心职责 |
|---|---|---|---|---|---|---|---|---|
| 1 | `catalog_discover` | 域 A：发现 | `wow-view-engine/tools`（无视图引擎时由 `wow-client/tools` 提供同名独立版） | `read` | P0 | 无 | ~1.9 KB | 渐进发现视图定义、数据广场数据集（含标签/默认合成视图/预置 KPI/访问裁剪）、仪表盘、预设视图、存储权限能力、Wow `Manifest`（聚合级与上下文级命令 `$defs`）、`QueryModelDescriptor` 与服务路由 |
| 2 | `field_lookup_values` | 域 A：发现 | `wow-view-engine/tools` | `read` | P0 | 无 | ~1.3 KB | 统一检索远程实体候选项（`ViewEngine.optionSource` / `EntitySelect.load` / `ActionFormField.optionsFor`）、ID 反查标签与字段高频真实值（`valueCandidates`） |
| 3 | `view_inspect` | 域 B：视图引擎 | `wow-view-engine/tools` | `read` | P0 | 无 | ~1.6 KB | 多态只读查看活跃 `record` / `analysis` / `dashboard`（含 `QuickAnalysis`/`QuickTable` 及 `panelId` 单面板）的结构、语义字段与 KPI、`access` 范围/脱敏说明、操作 `disabledReason` 与结构化图表洞察 |
| 4 | `view_query` | 域 B：视图引擎 | `wow-view-engine/tools` | `read` | P0 | 无 | ~4.9 KB | 多态驱动 `record`（筛选/搜索/排序/分页/切视图/布局/列/汇总 `function`/勾选/详情）与 `analysis`（元素/维度/指标/Having/Top-N/22 种图表切换） |
| 5 | `view_explore` | 域 B：视图引擎 | `wow-view-engine/tools` | `read` | P0 | 无 | ~2.0 KB | 分析下钻明细（`drill_records` / `drill_to_records`）、桶聚焦、按维度拆解、**原生跨数据集实体下钻（`crossDatasetDrillConditions`）**、**即席开图（问答即图表）**、跨视图导航/返回仪表盘（`to_dashboard` / `to_board`）与无头 CSV 导出（`maxExportRows`） |
| 6 | `dashboard_control` | 域 B：视图引擎 | `wow-view-engine/tools` | `read` / `draft` | P0 / P1 | 无 | ~2.6 KB | 仪表盘阅读态（Tab/全局筛选/时间粒度/交叉筛选/刷选/刷新/下钻）与草稿编排态（24 列布局/增删改面板、Tab、筛选 `dashboardField` + `sameEntityReference` 自动连线/撤销重做，零落库） |
| 7 | `view_manage` | 域 B：视图引擎 | `wow-view-engine/tools` | `write` | P2 | 静态 `'user'` | ~1.8 KB | 视图与仪表盘持久化生命周期（`save` / `save_as` / `rename` / `duplicate` / `change_audience` / `publish_as_system` / `set_default` / `add_to_dashboard` / `save_owned_view` / `delete` / `resolve_conflict`），默认关闭 |
| 8 | `form_inspect` | 域 C：表单动作 | `wow-view-engine/tools` | `read` | P1 | 无 | ~1.0 KB | 读取当前最上层打开的 `CommandForm` / `ActionDialog`（含 `PendingAction.fieldOptions`）字段、约束、当前值、脏字段与报错；敏感字段强制脱敏 |
| 9 | `form_prefill` | 域 C：表单动作 | `wow-view-engine/tools` | `draft` | P1 | 无 | ~1.4 KB | 结构化写入表单草稿（覆盖全量 Base UI 控件与远程实体展示标签），默认跳过用户 `dirtyFields`，绝不提交 |
| 10 | `form_submit` | 域 C：表单动作 | `wow-view-engine/tools` | `write` | P2 | 静态 `'user'` | ~0.9 KB | 六道安全门禁 + Anti-TOCTOU 受控提交当前表单，借 `./errors` 与 `isActionInputError` 结构化映射 RFC 9457 字段错误；默认关闭 |
| 11 | `view_run_action` | 域 C：表单动作 | `wow-view-engine/tools` | `write` | P2 | 静态 `'user'` | ~1.3 KB | 受控触发白名单声明式 `RecordAction` / 宿主安全动作 / 看板跨列移动 `moves` / **原生数据集多实体引用动作（`datasetReferenceActions`）**；带表单者仅打开抽屉 |
| 12 | `wow_query` | 域 D：Wow 协议 | `wow-client/tools` | `read` | P0 | 无 | ~2.4 KB | 协议直调 `SnapshotQueryClient` / `EventQueryClient` / `StateClient`（含 `minVersion`、`StateTrace.next`）/ `OwnStateClient` / `DatasetClient.open`，支持 9 种模式（`single\|list\|paged\|count\|cursor\|state\|own_state\|trace\|events`）、冷缓存脱敏与全模式 24 KB 软预算 |
| 13 | `wow_aggregate` | 域 D：Wow 协议 | `wow-client/tools` | `read` | P0 | 无 | ~2.4 KB | 协议直调 `QueryModelClient.aggregate`（`AggregationResult`，含维度/指标/衍生/窗口/`having` 精确文本数及全路径受保护字段校验），返回聚合摘要与含 `kind: 'analysis'` 的 `suggestedAnalysisConfig` |
| 14 | `wow_command_execute` | 域 D：Wow 协议 | `wow-client/tools` | `write` | P2 | 静态 `'user'` | ~1.9 KB | 基于完整 `Manifest` 与 `$defs` 校验执行 `CommandClient.wait`（支持 `targetAggregate` 多聚合消歧、`aggregateId`、`WaitPlan`、`textNumbers`）；支持 **`preferForm: true` 合流打开抽屉**并冻结 `resolvedMode`/`preferForm`/`targetAggregateKey` |
| 15 | `wow_service_route` | 域 D：Wow 协议 | `wow-client/tools` | `write` | P2 | 静态 `'user'` | ~1.3 KB | 白名单受控调用 `ContextManifest.routes` 自定义服务路由（`ServiceRoutes.call` 4 参数含 `ServiceRouteOptions`；默认 `allowWriteMethods: false` 仅放行 `GET`，Anti-TOCTOU 冻结校验 `method`）；默认关闭 |

> **声明体积合计**：15 个标准工具完整 Schema + 描述总计约 **28.7 KB**（单工具全部 ≤ 4.9 KB，远低于 16 KB 单 Schema 上限），配合 8～10 个保留 `page_*`（~7.0 KB），总计 23～25 工具 / **~35.7 KB**（占 64 KB 总预算 ~56%），稳居安全区间内。

---

### 4.2 域 A：全局目录、能力与值域发现（2 个只读工具）

#### #1 `catalog_discover`（全局渐进式元数据与能力发现）

**设计意图**：让 LLM 无需猜测数据集 ID、字段名、合法操作符、聚合函数、宽表指标口径或领域命令签名，通过“先列目录、再按需展开单项”的两步渐进披露获取全部权威元数据。

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["action"],
  "properties": {
    "action": {
      "type": "string",
      "enum": ["list", "view_schema", "model_descriptor", "command_schema", "dataset_actions", "routes"],
      "description": "list: 检索视图定义/数据广场数据集/仪表盘/预设视图/已绑定实体/聚合/命令目录; view_schema: 展开单个视图定义、预置 KPI (metrics)、访问裁剪 (access) 与狭义化分析能力; model_descriptor: 按需拉取 QueryModelDescriptor; command_schema: 展开单条命令的 Manifest $defs Schema; dataset_actions: 查询宽表可用的多实体引用命令与 statePreview 能力; routes: 列出服务自定义路由。"
    },
    "scope": {
      "type": "string",
      "enum": ["all", "definitions", "datasets", "dashboards", "views", "entities", "contexts", "aggregates", "commands", "routes"],
      "description": "action=list 时的检索范围，默认 all。"
    },
    "keyword": { "type": "string", "maxLength": 100, "description": "按 ID、标题、标签或描述过滤的关键词。" },
    "tag": { "type": "string", "maxLength": 64, "description": "按数据集主题标签过滤（如 crm、finance，透传至 DatasetClient.list({ tag }) 与 DatasetPlaza 目录）。" },
    "service": { "type": "string", "description": "多服务场景下指定服务名；省略时遍历全部已注册服务。" },
    "context": { "type": "string", "description": "按限界上下文名过滤（如 crm、ops、trading）。" },
    "definitionId": { "type": "string", "description": "action=view_schema 或 list(scope=views) 时的视图/数据集定义 ID。" },
    "model": {
      "type": "object",
      "additionalProperties": false,
      "required": ["kind", "context", "name"],
      "properties": {
        "kind": { "type": "string", "enum": ["snapshot", "events", "dataset"] },
        "context": { "type": "string" },
        "name": { "type": "string" }
      },
      "description": "action=model_descriptor 或 dataset_actions 时指定的目标查询模型。"
    },
    "command": { "type": "string", "description": "action=command_schema 时指定的完整命令名（如 crm.customer.CreateCustomer）。" },
    "limit": { "type": "integer", "minimum": 1, "maximum": 100, "description": "列表每组返回上限，默认 30。" }
  }
}
```

**关键实现与安全约定**：
- **视图与数据洞察侧发现**：读取 `ViewEngine.definitions`（区分 `data` 与 `dashboard`，并透传 `rc.20` 的 `DataViewDefinition.metrics`、`DataViewDefinition.access`、`FieldDefinition.{description,duration,reference,sensitivity,exactNumbers}`）、`listDatasets()`（聚合 `DatasetResources` / `DatasetPlaza` / `listDatasetsCached`，返回 `version`/`tags`/`description`/`actionsPath`/`favorite`）、`engine.list(definitionId)`（含 `synthesizeDefaultDatasetViews` 自动生成的 `detail` / `overview` 默认系统视图及 `ViewPermissions` / `ViewRolePreset` 权限摘要）、`boundEntities`（经 `bindEntity` 绑定的实体清单）与 `router` 导航清单；所有 `Text` 键经过 `sayKeys` 解析为自然语言，零 `\uE000...\uE001` 残留。
- **CoSec 网关 403/404 与最小暴露 Manifest 策略**：生产 CoSec 网关策略（`iam/document/cosec/`）**并未向普通业务成员授予 `GET /<service>/wow/manifest` 权限**，且遵循最小暴露原则亦不应向普通业务成员下发服务端全量 `Manifest`。因此：
  - **浏览器业务应用（`crm-ui` / `prajna-ui`）主路径**：由宿主在构建期/静态配置中注入裁剪后的含 `$defs` `Manifest` 子集（`manifest` 选项），并显式设置 `allowManifestFetch: false` 跳过运行时网络拉取；
  - **管理台 / 无头 Node / MCP Server / CLI 路径**：继续保留运行时 `GET /wow/manifest`（内存缓存，绝不依赖剥离 `$defs` 的生成 `RoutingManifest`）；
  - 其余元数据仍经 `DatasetClient.list({ tag })` / `listTagged()`（`ETag`/304 返回 `DatasetList`）、`DatasetActionsClient.list(entry)`（展开 `ReferenceActions` 的实体命令与 `CommandInput` 定义）与 `QueryModelClient.describe()`（`ETag` / `If-None-Match` 缓存，读取 `FieldDescriptor.{title,group,exactNumber}`、`SensitivityDescriptor.{level,comparable,aggregatable,mask}`、`ReferenceSemantic.tenantField` 与顶层 `metrics`/`access`）获取。
- **宿主权限裁剪（`canAccess`）与单点 403/404 局部降级（`degraded[]`）**：
  - `createWowCatalogProvider` / `createWowClientTools` 支持配置 `canAccess?: (subject: WowCatalogAccessSubject) => boolean`（浏览器宿主可直接接入 `@linyi/saas-ui` 的 `useCan()`），在目录列表与单项展开阶段前置过滤当前成员无权访问的聚合、命令、数据集与路由；
  - 对 `GET /wow/manifest`、`DatasetClient.listTagged()`、`QueryModelClient.describe()` 等多服务/多条目调用，按服务/单项捕获 HTTP `403` / `404` 并收集到返回的 `degraded[]`（`WowCatalogDegradedItem[]`）中，同时正常返回其余可用服务与条目，确保单服务或单项 403/404 绝不击穿整次 `catalog_discover(action: 'list')`（`signal.aborted` 中止错误照常抛出）。
- **自动过滤不可达与敏感元数据**：`commands` 列表同时遍历聚合级命令（`agg.commands`）与上下文级命令（`ctx.commands`），自动永久排除 `internal === true` 命令，并显式标注每条命令的 `safetyClass: 'create' | 'mutate' | 'destructive' | 'system'`、`creation`、`idProperty`、`idSource` 与是否已入 P2 白名单；`model_descriptor` 显式标出 `sensitivity.level`、`comparable`、`aggregatable` 与 `mask`，避免模型对不可比或不可聚合字段编写筛选或分组。（注：视图引擎融合版 `catalog_discover` 的路由查询动作名为 `routes`，客户端无头独立版 `createWowClientTools({ includeCatalogTool: true })` 的对应动作名为 `list_routes`。）

#### #2 `field_lookup_values`（统一远程实体检索、ID 反查与真实值域发现）

**设计意图**：同时解决“写筛选/填表前不知道实体 ID”（`ViewEngine.optionSource` / `EntitySelect.load` / `ActionFormField.optionsFor`）和“写枚举/文本筛选前不知道表里有哪些真实分类值”（`runtime.valueCandidates`）两大高频难题。

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["field"],
  "properties": {
    "source": {
      "type": "string",
      "enum": ["auto", "surface", "form", "dashboard_filter"],
      "description": "解析来源：auto（优先按 targetId/formId，否则依次查活跃表单与活跃工作台）、surface、form、dashboard_filter。"
    },
    "targetId": { "type": "string", "description": "source 为 surface 或 dashboard_filter 时的目标表面 ID。" },
    "panelId": { "type": "string", "description": "目标为 dashboard 时，可选指定某面板内字段。" },
    "formId": { "type": "string", "description": "source 为 form 时的目标表单 ID。" },
    "field": { "type": "string", "description": "字段名、点路径或仪表盘全局筛选名。" },
    "mode": {
      "type": "string",
      "enum": ["auto", "remote_options", "value_candidates", "resolve_ids"],
      "description": "auto: 字段有远程 OptionSource/searchable 走 remote_options，否则走 value_candidates; resolve_ids: 按 ID 列表反查可读名称。"
    },
    "query": { "type": "string", "maxLength": 120, "description": "搜索关键词（可为空字符串以获取前 N 个高频值或默认候选项）。" },
    "ids": {
      "type": "array",
      "maxItems": 50,
      "items": { "type": ["string", "number"] },
      "description": "mode=resolve_ids 时待反查展示标签的实体 ID 列表。"
    },
    "cursor": { "type": "string" },
    "limit": { "type": "integer", "minimum": 1, "maximum": 50 }
  }
}
```

**执行与安全边界**：
- `remote_options`：视图侧调用 `engine.optionSource(fieldDef.remote).search({ query, cursor }, { signal })`（对齐 `rc.20` 重命名后的 `ViewEngine.optionSource`）；仪表盘筛选器调用 `dashboardRuntime.wiredOptions(field)`；表单侧调用 `FormToolHandle.searchOptions(field, query, { cursor, limit, signal })`（同步覆盖 `@linyi/saas-ui` `EntitySelect.load` 与引擎 `ActionDialog` 的 `ActionFormField.optionsFor`）。
- `value_candidates`：调用 `runtime.valueCandidates(field).search(query ?? '', ctx.signal)`，在当前视图的 `scopeFilter`（及仪表盘 `fixed`/`HeldFilters`）范围内通过受限聚合返回 `{ values: [{ value, label?, count? }], complete }`，绝不越过当前权限与范围条件。
- `resolve_ids`：调用 `OptionSource.resolve(ids)` 或 `ReferenceLabelReader` 批量反查 ID → 展示名（遇到 `isReferenceLabelTimeoutError` 时优雅降级为原始 ID 并标注 `timedOut: true`），帮助 LLM 在阅读外键列或组织确认摘要时输出准确业务名称。

---

### 4.3 域 B：视图引擎全能力——记录、分析、仪表盘、数据洞察与生命周期（5 个工具）

#### #3 `view_inspect`（多态只读感知：Record / Analysis / Dashboard）

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "properties": {
    "targetId": { "type": "string", "description": "可选。指定目标表面 targetId；省略时按角色与最近活跃自动解析。" },
    "panelId": { "type": "string", "description": "可选。当目标为 dashboard 时，传入 panelId 深入查看该数据面板的详细记录/分析数据摘要。" },
    "include": {
      "type": "array",
      "items": {
        "type": "string",
        "enum": ["views", "schema", "data", "insights", "actions", "panels", "detail"]
      },
      "description": "可选按需子块（默认返回核心子块，data/insights 受 24 KB 软预算自动裁剪）：views(预设与已保存视图)、schema(字段/语义/预置 KPI/能力/可适配图表)、data(行或聚合表)、insights(结构化图表洞察)、actions(全局/批量/行级操作及 disabledReason)、panels(仪表盘面板清单)、detail(当前打开记录详情)。"
    },
    "rowLimit": { "type": "integer", "minimum": 0, "maximum": 50, "description": "可选。返回记录行或聚合行上限，默认 20。" },
    "actionRowKeys": {
      "type": "array",
      "maxItems": 10,
      "items": { "type": ["string", "number"] },
      "description": "可选。评估记录行级动作及 disabledReason 的行键列表；省略时优先取已勾选行，否则取当前页前 5 行。"
    }
  }
}
```

**多态出参 TypeScript 类型（核心摘要）**：

```ts
export interface ViewInspectBase {
  readonly ok: true;
  readonly targets: readonly {
    readonly targetId: string;
    readonly kind: SurfaceKind;
    readonly definitionId: string;
    readonly title: string;
    readonly surfaceRole: SurfaceRole;
    readonly active: boolean;
  }[];
  readonly target: {
    readonly targetId: string;
    readonly kind: SurfaceKind;
    readonly runtimeId: string;
    readonly definitionId: string;
    readonly title: string;
    readonly surfaceRole: SurfaceRole;
    readonly instanceId: string | null;
    readonly dirty: boolean;
    /** 透传 rc.20 DataViewDefinition.access，帮助 AI 主动向用户解释数据范围裁剪与脱敏列。 */
    readonly access?: {
      readonly scoped: boolean;
      readonly maskedColumns?: readonly string[];
      readonly joinMasks?: readonly { readonly source: string; readonly columns: readonly string[] }[];
    };
    readonly refusedScopeFilter?: boolean;
    readonly page?: { readonly path?: string; readonly label?: string };
  };
  readonly views?: readonly {
    readonly id: string;
    readonly title: string;
    readonly scope: ViewScope;
    readonly isSystem: boolean;
    readonly isDefault: boolean;
    readonly isCurrent: boolean;
  }[];
  readonly outputTruncated: boolean;
}

export type RecordInspectPaging =
  | {
      readonly mode: 'paged';
      readonly index: number;
      readonly size: number;
      readonly total: number | null;
      readonly exact: boolean;
      readonly pages: number | null;
      readonly hasNext: boolean;
      /** 对应 PagedPaging.reachable：分页窗口内可达的最大行数，无上限时为 null。 */
      readonly reachable: number | null;
    }
  | {
      readonly mode: 'cursor';
      readonly size: number;
      readonly nextCursor: string | null;
      readonly hasNext: boolean;
    };

export interface RecordInspectOutput extends ViewInspectBase {
  readonly kind: 'record';
  readonly layout: 'table' | 'card' | 'kanban';
  readonly queryStatus: 'idle' | 'loading' | 'success' | 'error';
  readonly queryError?: string;
  readonly fields?: readonly {
    readonly name: string;
    readonly label: string;
    readonly kind: string;
    readonly description?: string;
    readonly filterable: boolean;
    readonly operators: readonly string[];
    readonly sortable: boolean;
    readonly visible: boolean;
    readonly pinned: boolean;
    readonly duration?: { readonly unit: string };
    readonly reference?: { readonly context: string; readonly aggregate: string; readonly tenantField?: string };
    readonly sensitivity?: { readonly level: string; readonly comparable?: boolean; readonly aggregatable?: boolean; readonly mask?: string };
    readonly exactNumbers?: 'integer' | 'decimal';
    readonly options?: readonly { readonly value: string | number | boolean; readonly label: string }[];
    readonly searchable?: boolean;
    readonly supportsCandidates?: boolean;
  }[];
  readonly query: {
    readonly search: string | null;
    /** 由 describeFilter 返回的 FilterSummaryItem[] 格式化后的可读中文摘要。 */
    readonly appliedFilterSummary: readonly string[];
    readonly lockedScopeFilterSummary: readonly string[];
    readonly scopeFilterIssues?: readonly { readonly severity: string; readonly code: string; readonly message: string }[];
    readonly hasUnappliedDraft: boolean;
    /** 与内核 SortDirectionName 一致，统一小写 'asc' | 'desc'。 */
    readonly sort: readonly { readonly field: string; readonly direction: 'asc' | 'desc' }[];
    readonly paging: RecordInspectPaging | null;
    readonly summaries: Readonly<Record<string, ToolJsonValue>> | null;
    readonly kanban?: {
      readonly laneField: string;
      readonly lanes: readonly { readonly id: string; readonly label: string; readonly count: number | null; readonly loaded: number; readonly hasMore: boolean }[];
    };
  };
  readonly selection: { readonly count: number; readonly keys: readonly RecordKey[]; readonly truncated: boolean };
  readonly detail?: { readonly open: boolean; readonly key: RecordKey | null; readonly status: string; readonly fields?: ToolJsonObject };
  readonly rows?: {
    readonly returnedCount: number;
    readonly pageRowCount: number;
    readonly truncated: boolean;
    readonly items: readonly { readonly key: RecordKey; readonly selected: boolean; readonly cells: ToolJsonObject }[];
  };
  readonly actions?: {
    readonly global: readonly WorkbenchActionDescriptor[];
    readonly bulk: readonly WorkbenchActionDescriptor[];
    readonly byRow: readonly { readonly rowKey: RecordKey; readonly actions: readonly WorkbenchActionDescriptor[] }[];
  };
}

export interface AnalysisInspectOutput extends ViewInspectBase {
  readonly kind: 'analysis';
  readonly layout: 'table' | 'chart';
  readonly chartType: string;
  readonly queryStatus: 'idle' | 'loading' | 'success' | 'error';
  readonly queryError?: string;
  /** 宽表预置语义 KPI（rc.20 DataViewDefinition.metrics），辅助 LLM 直接选用权威口径。 */
  readonly predefinedMetrics?: readonly {
    readonly name: string;
    readonly label: string;
    readonly description?: string;
    readonly metric: ToolJsonObject;
  }[];
  /** 狭义化后的分析能力与可展开数组元素链，指导 LLM 构造 100% 合法分析问题。 */
  readonly capability?: {
    readonly count: boolean;
    readonly expressions: boolean;
    readonly dateDiffUnits: readonly string[];
    readonly having: boolean;
    readonly havingMetrics: boolean;
    readonly topAllowed: boolean;
    readonly windows: readonly string[];
    readonly metricSort: boolean;
    readonly dense: boolean;
    readonly rootGroups: boolean;
    readonly approximateMetrics?: readonly { readonly function: string; readonly reason?: string }[];
    readonly limits: { readonly maxGroups: number; readonly maxMetrics: number; readonly maxElements: number; readonly maxLimit: number };
    readonly elementsChain: readonly { readonly path: string; readonly label: string }[];
  };
  readonly fieldOptions?: readonly {
    readonly name: string;
    readonly label: string;
    readonly kind: string;
    readonly description?: string;
    readonly groups: readonly string[];
    readonly dateUnits?: readonly string[];
    readonly dateParts?: readonly string[];
    readonly functions: readonly string[];
    readonly distinctCount: boolean;
    readonly percentile: boolean;
    readonly firstLast: boolean;
    readonly any: boolean;
    readonly expressionInput: boolean;
  }[];
  readonly question: {
    readonly elements: readonly { readonly path: string; readonly filterSummary: readonly string[] }[];
    readonly appliedFilterSummary: readonly string[];
    readonly lockedScopeFilterSummary: readonly string[];
    readonly groups: readonly ToolJsonObject[];
    readonly metrics: readonly ToolJsonObject[];
    readonly having: ToolJsonObject | null;
    readonly top: ToolJsonObject | null;
    readonly sort: readonly { readonly alias: string; readonly direction: 'asc' | 'desc' }[];
    readonly limit: number;
    readonly totalsEnabled: boolean;
    readonly issues: readonly { readonly severity: string; readonly code: string; readonly path?: string; readonly message: string }[];
    readonly unavailableCount: number;
  };
  /** 22 种图表适配结果（推荐图表 + 可用列表 + 当前图表是否适配）。 */
  readonly fitCharts?: {
    readonly recommended: string | null;
    readonly currentFit: boolean;
    readonly compatible: readonly string[];
    readonly incompatibleReasons?: Readonly<Record<string, string>>;
  };
  /** 结构化图表洞察（按当前 chartType 精简提炼，绝不与 rows 重复传输全量 points）。 */
  readonly insights?: ToolJsonObject;
  readonly result?: {
    readonly columns: readonly { readonly alias: string; readonly label: string; readonly role: 'group' | 'metric'; readonly approximate?: boolean }[];
    readonly rowCount: number;
    readonly truncated: boolean;
    readonly atLimit: number | null;
    readonly narrowed: boolean;
    readonly totals: ToolJsonObject | null;
    readonly overall: ToolJsonObject | null;
    readonly resultIssues: readonly { readonly severity: string; readonly code: string; readonly message: string }[];
    readonly rows: readonly ToolJsonObject[];
  };
}

export interface DashboardInspectOutput extends ViewInspectBase {
  readonly kind: 'dashboard';
  readonly editable: boolean;
  readonly building: boolean;
  readonly width: 'fixed' | 'full';
  readonly history: { readonly canUndo: boolean; readonly canRedo: boolean };
  readonly tabs: readonly { readonly id: string; readonly title: string; readonly active: boolean; readonly panelCount: number }[];
  readonly activeTabId: string | null;
  readonly timeGrouping: { readonly units: readonly string[]; readonly currentUnit: string | null } | null;
  readonly filters: readonly {
    readonly name: string;
    readonly label: string;
    readonly type: 'date' | 'text' | 'id' | 'number' | 'boolean' | 'search';
    readonly value: ToolJsonValue;
    readonly required: boolean;
    readonly multiple: boolean;
    readonly lockedByHost: boolean;
    readonly crossFilteredFromPanelId: string | null;
    readonly options?: readonly { readonly value: string | number | boolean; readonly label: string }[];
    readonly searchable?: boolean;
  }[];
  readonly fixedScopeSummary: readonly string[];
  readonly panels?: readonly {
    readonly id: string;
    readonly kind: 'view' | 'heading' | 'markdown' | 'image' | 'links';
    readonly title: string;
    readonly tabId: string | null;
    readonly layout: { readonly x: number; readonly y: number; readonly w: number; readonly h: number };
    readonly source?: { readonly mode: 'saved' | 'owned'; readonly definitionId?: string; readonly instanceId?: string; readonly viewKind?: 'record' | 'analysis' };
    readonly bindings?: readonly { readonly dashboardField: string; readonly panelField: string }[];
    readonly status: 'ready' | 'loading' | 'error' | 'waiting_inactive_tab' | 'static';
    readonly grouping: 'taken' | 'kept' | null;
    readonly clickKind: 'filter' | 'view' | 'dashboard' | 'url' | 'follow_up';
    readonly summary?: string;
    readonly contentPreview?: string;
  }[];
  /** 当传入 panelId 时附带该子面板的完整 RecordInspectOutput / AnalysisInspectOutput 数据切片。 */
  readonly panelDetail?: Omit<RecordInspectOutput, 'targets'> | Omit<AnalysisInspectOutput, 'targets'>;
}
```

**结构化图表洞察提炼策略（Token 优化）**：
- `MetricCardData` → `{ headline, unit, period, delta, ratio, against, target, whole, partial }`；
- `FunnelData` → `{ stages: [{ label, value, conversion, share, drop }], cumulative, largestDrop }`；
- `GaugeData` → `{ value, target, reached, min, max, beyond }`；
- `CartesianData` → `{ series, extremes, references, derivedSummaries, unfinished, gaps, crowded }`（不再重复传输 `points[]`，明细由裁剪后的 `result.rows` 提供）；
- `PieData` / `WaterfallData` / `BoxplotData` / `HeatmapData` → 返回 Top 切片/汇总阶梯/五数极值/热点单元 Top-N。

#### #4 `view_query`（多态视图态控制与查询：Record + Analysis）

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "properties": {
    "targetId": { "type": "string" },
    "presetId": { "type": "string", "description": "切换到系统预设（system:<defId>:<viewId>）或已保存视图 ID；脏状态默认由 LeaveGuard 拦截。" },
    "reset": { "type": "boolean", "description": "重置当前视图至已保存基线（revert + apply）。" },
    "refresh": { "type": "boolean", "description": "强制重新执行当前已生效查询（含刷新描述符与值候选缓存）。" },
    "removeUnavailable": { "type": "boolean", "description": "当后端能力收缩导致当前配置出现不可用项时，自动清理不可用筛选/排序/分组。" },
    "search": { "type": ["string", "null"], "description": "记录视图快速搜索关键词；null 清空。" },
    "filter": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "mode": { "type": "string", "enum": ["replace", "merge"] },
        "op": { "type": "string", "enum": ["and", "or"] },
        "conditions": {
          "type": "array",
          "maxItems": 20,
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["field", "operator"],
            "properties": {
              "field": { "type": "string" },
              "operator": { "type": "string" },
              "value": {}
            }
          }
        }
      }
    },
    "clearFilter": { "type": "boolean", "description": "清空视图自身筛选（绝不影响宿主锁定 scopeFilter）。" },
    "sort": {
      "type": "array",
      "maxItems": 8,
      "items": {
        "type": "object",
        "additionalProperties": false,
        "required": ["field", "direction"],
        "properties": {
          "field": { "type": "string", "description": "记录视图为字段名，分析视图为 group/metric 的 alias。" },
          "direction": { "type": "string", "enum": ["asc", "desc"] }
        }
      }
    },
    "record": {
      "type": "object",
      "additionalProperties": false,
      "description": "仅目标为 record 时生效：分页、布局、列配置、汇总行、看板、勾选与详情抽屉控制。",
      "properties": {
        "page": {
          "type": "object",
          "additionalProperties": false,
          "properties": {
            "index": { "type": "integer", "minimum": 1 },
            "cursor": { "type": ["string", "null"] },
            "size": { "type": "integer", "minimum": 1, "maximum": 200 }
          }
        },
        "layout": { "type": "string", "enum": ["table", "card", "kanban"] },
        "columns": {
          "type": "object",
          "additionalProperties": false,
          "properties": {
            "show": { "type": "array", "items": { "type": "string" }, "maxItems": 50 },
            "hide": { "type": "array", "items": { "type": "string" }, "maxItems": 50 },
            "order": { "type": "array", "items": { "type": "string" }, "maxItems": 50 },
            "pin": { "type": "array", "items": { "type": "string" }, "maxItems": 10 },
            "unpin": { "type": "array", "items": { "type": "string" }, "maxItems": 10 }
          }
        },
        "summaries": {
          "type": "array",
          "maxItems": 20,
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["field", "function"],
            "properties": {
              "field": { "type": "string" },
              "function": { "type": ["string", "null"], "enum": ["sum", "avg", "min", "max", "count", null] }
            }
          }
        },
        "kanban": {
          "type": "object",
          "additionalProperties": false,
          "properties": {
            "laneField": { "type": "string" },
            "loadMoreLaneId": { "type": "string", "description": "为指定泳道加载下一页卡片。" }
          }
        },
        "selection": {
          "type": "object",
          "additionalProperties": false,
          "properties": {
            "mode": { "type": "string", "enum": ["replace", "add", "remove", "clear"] },
            "keys": { "type": "array", "maxItems": 100, "items": { "type": ["string", "number"] } }
          }
        },
        "detail": {
          "type": "object",
          "additionalProperties": false,
          "properties": {
            "action": { "type": "string", "enum": ["open", "close"] },
            "rowKey": { "type": ["string", "number"] }
          }
        }
      }
    },
    "analysis": {
      "type": "object",
      "additionalProperties": false,
      "description": "仅目标为 analysis 时生效：元素展开、维度、指标、Having、Top-N、限制、汇总行与 22 种图表可视化配置。",
      "properties": {
        "elements": {
          "type": "array",
          "maxItems": 5,
          "items": {
            "type": "object",
            "additionalProperties": false,
            "required": ["path"],
            "properties": {
              "path": { "type": "string" },
              "filter": { "type": "object" }
            }
          }
        },
        "groups": { "type": "array", "maxItems": 8, "items": { "type": "object" } },
        "metrics": { "type": "array", "minItems": 1, "maxItems": 16, "items": { "type": "object" } },
        "having": { "type": ["object", "null"] },
        "top": {
          "type": ["object", "null"],
          "additionalProperties": false,
          "required": ["within", "metric", "count"],
          "properties": {
            "within": { "type": "string" },
            "metric": { "type": "string" },
            "count": { "type": "integer", "minimum": 1, "maximum": 100 },
            "direction": { "type": "string", "enum": ["asc", "desc"] }
          }
        },
        "limit": { "type": "integer", "minimum": 1, "maximum": 1000 },
        "totals": { "type": "boolean" },
        "layout": { "type": "string", "enum": ["table", "chart"] },
        "chart": {
          "type": "object",
          "additionalProperties": false,
          "properties": {
            "type": {
              "type": "string",
              "enum": [
                "bar", "line", "area", "combo", "metric", "gauge", "pie", "treemap",
                "sunburst", "tree", "sankey", "waterfall", "funnel", "heatmap",
                "calendar", "themeRiver", "map", "scatter", "boxplot", "candlestick",
                "radar", "parallel"
              ]
            },
            "options": { "type": "object", "description": "对应图表家族配置（如 splitBy/series/stack/percentStack/orientation/referenceLines/derived/compare/target/donut/order 等），自动经 switchChartType 与 fitChartSlots 校验补齐。" }
          }
        }
      }
    }
  }
}
```

**关键执行不变式与异步落定协议**：
1. **同步 `void` 方法的正确等待（含静默请求处理）**：`runtime.apply()`、`runtime.page(target)` 与 `runtime.loadLane(laneId)` 均为同步 `void` 方法（绝不可写 `await runtime.apply()`）。
   - 对于常规查询（`apply()` / `page(target)`）：触发前订阅 `runtime.subscribe(...)` 并记录触发前的 `prevRequestId = snap.query.requestId`，等待新请求落定为 `query.status === 'success' | 'error'`；
   - 对于静默请求（如 `loadLane(laneId)` 及仅汇总刷新，内部使用 `quiet: true`，`query.status` 始终保持 `'success'` 而不会进入 `'loading'`）：必须同时记录触发前的 `prevRequestId` 与 `prevResult = snap.result`，通过 `runtime.subscribe(...)` 等待 `snap.query.requestId !== prevRequestId` 且 `snap.result !== prevResult`（或 `snap.query.status === 'error'`），避免直接判 `status === 'success'` 立即拿到旧快照；
   - 以上全部监听均绑定 `ctx.signal`，用户停止生成或超时时立即退订中止等待。
2. **区分重查与纯重绘**：
   - 记录视图：改 `page.size`、筛选、搜索、排序或看板 `laneField` 走 `edit + apply()`（支持 `rc.20` 的局部 `apply({ filter })`）；纯翻页 `page.index`/`page.cursor` 走 `page(target)`；改 `columns`/`layout: 'table' | 'card'`/`selection`/`detail` 不必触发重查（除非切换为 `'kanban'` 首次加载泳道）；汇总行配置对齐 `rc.20` `RecordSummary.function`；
   - 分析视图：仅改 `layout` / `chart`（`ANALYSIS_PRESENTATION_MEMBERS`）时通过 `switchChartType` + `fitChartSlots` 更新草稿即可实时重绘；但当新图表配置首次触发 `asksForWhole`（如 `MetricCard` `trend.headline === 'whole'`）、`foldsSplit` 或服务端窗口 `hiddenMetrics`（`previous`/`previous-year`/server running lines）时，自动调用 `apply()` 补拉服务端数据。
3. **统一校验与自修复**：所有变更在触碰 `applied` 前构造候选 `nextConfig`，对 `sort[].direction` 兼容大小写归一化为小写 `'asc' | 'desc'`（`SortDirectionName`），并经 `validateDataConfig(...)` 整体验收；存在 `severity === 'error'` 的 `Issue` 时中止应用，返回 `{ ok: false, code: 'validation_failed', issues, hints }`（例如提示 `fitCharts` 推荐的合法图表类型或 `limitBounds` 允许上限），绝不污染用户当前已生效查询。
4. **`scopeFilter` 绝对隔离**：本工具永不调用 `runtime.setScopeFilter()`。

#### #5 `view_explore`（交互探索、跨数据集下钻、即席可视化与无头导出）

**设计意图**：把视图引擎的交互探索链（`followUpOf` / `drill` / `follow` / `back` / `toDashboard` / `ViewRouter` / `fetchExportRows`）与 `rc.20` 原生跨数据集下钻能力凝聚为一个语义工具，并承担**「`wow_aggregate` 问答结果 → 工作台可交互图表」**的一键视觉桥梁。

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["action"],
  "properties": {
    "action": {
      "type": "string",
      "enum": [
        "drill_records",
        "drill_to_records",
        "focus_group",
        "split_by",
        "cross_dataset_drill",
        "open_ad_hoc",
        "open_view",
        "navigate",
        "back",
        "to_dashboard",
        "to_board",
        "export_csv"
      ]
    },
    "targetId": { "type": "string" },
    "panelId": { "type": "string", "description": "从仪表盘某分析面板发起下钻时指定面板 ID。" },
    "row": { "type": "object", "description": "drill_records / focus_group / split_by / cross_dataset_drill 时指定的分析结果桶行对象（按 group alias 键值给出）。" },
    "throughRow": { "type": "object", "description": "可选。时间轴区间下钻时的结束桶行（调用 drillSpan）。" },
    "splitField": { "type": "string", "description": "action=split_by 时拆解的目标维度字段名。" },
    "targetDefinitionId": { "type": "string", "description": "cross_dataset_drill 或 open_ad_hoc 时的目标视图/数据集定义 ID。" },
    "adHoc": {
      "type": "object",
      "additionalProperties": false,
      "description": "action=open_ad_hoc 时创建的临时未保存视图配置（可直接传入 wow_aggregate 返回的 suggestedAnalysisConfig）。",
      "required": ["kind", "config"],
      "properties": {
        "title": { "type": "string", "maxLength": 120 },
        "kind": { "type": "string", "enum": ["record", "analysis"] },
        "config": { "type": "object" },
        "showInWorkbench": { "type": "boolean", "description": "默认 true：通过 workbench.follow / ViewRouter 在工作台展示给用户；false 时仅无头计算摘要后自动 close()。" }
      }
    },
    "navigation": {
      "type": "object",
      "additionalProperties": false,
      "description": "action=navigate 时的跳转目标（亦支持从 DatasetPlaza 打开指定宽表）。",
      "properties": {
        "definitionId": { "type": "string" },
        "instanceId": { "type": "string" },
        "dashboardId": { "type": "string" },
        "tabId": { "type": "string" },
        "path": { "type": "string" }
      }
    },
    "export": {
      "type": "object",
      "additionalProperties": false,
      "description": "action=export_csv 时的导出选项。",
      "properties": {
        "scope": { "type": "string", "enum": ["all", "selected"], "description": "记录视图支持 all/selected，分析视图导出当前聚合投影。" },
        "filename": { "type": "string", "maxLength": 120 },
        "previewLines": { "type": "integer", "minimum": 0, "maximum": 20, "description": "返回前 N 行 CSV 预览，默认 5；大结果仅交付导出摘要或触发宿主下载回调，绝不超 24 KB。" }
      }
    }
  }
}
```

**核心工作流**：
- **分析下钻与探索**：调用无头内核 `drillGroups` / `drillSpan` + `drillRecordConditions` 计算精确筛选条件；若命中 `drillGap(config) === 'nested-elements'` 或 `DATE_PART`/表达式直方图不可逆，返回明确原因而非构造错误筛选；有效时经 `workbench.drill` / `workbench.follow` 打开 `HeldView`（保留源分析与 `scopeFilter`，支持 `action: 'back'` 零重查恢复及 `action: 'to_dashboard'` 返回来源仪表盘 `dashboardOrigin`）。
- **原生跨数据集实体下钻（`cross_dataset_drill`）**：直接调用 `rc.20` 无头内核的 `crossDatasetDrillConditions(sourceDef, targetDef, conditions)`，优先按共享 `FieldDefinition.reference`（`context` + `aggregate`）映射外键列、再按同名同滤型字段回退，并返回精确的 `{ matched, unmatched }` 映射报告告知 LLM 哪些条件已带入目标宽表。
- **即席开图（问答即图表）**：经 `validateDataConfig` 校验 `adHoc.config`（也可直接配合 `synthesizeDefaultDatasetViews` 为未预建视图的数据集打开默认概览图），当 `showInWorkbench !== false` 时通过 `engine.create` + `workbench.follow`（或 `ViewNavigation` `UnsavedViewTarget`）在页面上即时渲染可交互图表；全程零写库，用户满意后可再明确指示保存。
- **无头 CSV 导出**：记录视图调用 `fetchExportRows`（不打断页面分页状态、解析引用标签、遵守 `limits.maxExportRows`），分析视图复用 `analysisFile` 逻辑，统一经 `serializeCsv(..., { neutralizeFormulas: true })` 防 CSV 公式注入。

#### #6 `dashboard_control`（仪表盘阅读交互与草稿编排）

**设计意图**：将仪表盘高频的阅读控制（P0，`read`）与低频的画布草稿编排（P1，`draft`，不落库）统一收敛在一个清晰的工具内，避免在工具表里散落十几个 `add_panel`/`move_tab`/`bind_filter` 碎片工具。

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["action"],
  "properties": {
    "targetId": { "type": "string" },
    "action": {
      "type": "string",
      "enum": [
        "show_tab", "set_filter", "clear_filters", "set_time_grouping",
        "cross_filter", "brush_span", "refresh", "refresh_panel", "open_panel",
        "enter_edit", "exit_edit", "add_panel", "update_panel", "remove_panel",
        "duplicate_panel", "manage_tab", "manage_filter", "set_width",
        "undo", "redo", "revert"
      ]
    },
    "tabId": { "type": "string" },
    "panelId": { "type": "string" },
    "filterName": { "type": "string" },
    "filterValue": {},
    "timeUnit": { "type": ["string", "null"], "enum": ["year", "quarter", "month", "week", "day", "hour", "minute", "second", null] },
    "row": { "type": "object", "description": "cross_filter / brush_span 时的起始分组行。" },
    "throughRow": { "type": "object", "description": "brush_span 时的结束分组行。" },
    "panelSpec": {
      "type": "object",
      "description": "add_panel / update_panel 的面板配置：支持 kind='view'（instanceId 或 owned { definitionId, config }）、content 面板（heading/markdown/image/links）、24 列 layout { x, y, w, h }、title、tabId、bindings（使用 dashboardField + panelField，新增时可借 sameEntityReference 自动连线）、presentation 覆盖与 click 配置（DestinationDashboard 等）。"
    },
    "tabSpec": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "op": { "type": "string", "enum": ["add", "rename", "move", "remove"] },
        "tabId": { "type": "string" },
        "title": { "type": "string", "maxLength": 80 },
        "toIndex": { "type": "integer", "minimum": 0 }
      }
    },
    "filterSpec": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "op": { "type": "string", "enum": ["add", "rename", "retype", "update", "bind", "unbind", "remove"] },
        "name": { "type": "string" },
        "label": { "type": "string" },
        "type": { "type": "string", "enum": ["date", "text", "id", "number", "boolean", "search"] },
        "panelId": { "type": "string" },
        "panelField": { "type": "string" },
        "defaultValue": {},
        "required": { "type": "boolean" },
        "multiple": { "type": "boolean" }
      }
    },
    "width": { "type": "string", "enum": ["fixed", "full"] }
  }
}
```

**安全与不变式边界**：
- **读写分级**：`show_tab`、`set_filter`、`clear_filters`、`set_time_grouping`、`cross_filter`、`brush_span`、`refresh`、`refresh_panel`、`open_panel` 属于 P0 阅读态操作（尊重 `EmbeddedDashboard` 的 `DashboardFilterModes` 约束）；其余编排动作仅当 `binding.editable === true` 且策略允许 `allowDashboardDraftEdit !== false` 时生效，且自动检查/进入 `runtime.setBuilding(true)`（`EmbeddedDashboard` 恒定拒接编排动作）。
- **跨宽表实体自动连线与新字段名**：编排态 `add_panel` / `manage_filter(op: 'bind')` 使用 `rc.20` 的 `PanelBinding.dashboardField`（替代旧 `globalField`），并在未显式给出 `bindings` 时复用内核 `sameEntityReference` 自动完成跨宽表共享实体筛选连线；面板跳转配置对齐 `DestinationDashboard`。
- **不可变范围保护**：`set_filter` / `clear_filters` / `cross_filter` 严禁越过 `DashboardViewConfig.fixed` 与宿主 `HeldFilters`（命中 `runtime.refusedFilters` 时结构化返回被宿主锁定的筛选名）；编排态亦默认禁止 `removeFixedScope`（防止 AI 删除作者设定的固定数据范围）。
- **间接提示词注入与内容面板 XSS 防护（Safe URL 校验）**：当 LLM 通过 `view_inspect` / `wow_query` 读取客户备注、工单描述等不可信业务文本后，可能受间接提示词注入诱导在 `add_panel` / `update_panel` 中构造恶意链接。因此对 `markdown`、`image`（`src` / `href`）与 `links`（`items[].href`）三类内容面板的全部 URL 强制执行安全协议校验：**一律拒绝 `javascript:`、`vbscript:`、`data:text/html`、`data:image/svg+xml`**（仅允许 `http:`、`https:`、安全相对路径及页内 `#` 锚点），防止存储型/反射型 XSS。
- **零持久化写库**：所有编排态修改仅进入内存 `draft` 与 `EditHistory`（支持 100 步 `undo`/`redo` 与 `revert`）；如需真正保存仪表盘，必须走 P2 `view_manage(action: 'save')` 经权限检查与真人确认。

#### #7 `view_manage`（P2：视图与仪表盘持久化生命周期，默认关闭）

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["action"],
  "properties": {
    "action": {
      "type": "string",
      "enum": [
        "save", "save_as", "rename", "duplicate", "change_audience",
        "publish_as_system", "set_default", "add_to_dashboard",
        "save_owned_view", "delete", "resolve_conflict",
        "export_bundle", "import_bundle"
      ]
    },
    "targetId": { "type": "string", "description": "操作当前打开表面时的 targetId（save / save_as / save_owned_view）。" },
    "definitionId": { "type": "string" },
    "instanceId": { "type": "string", "description": "目标已保存视图/仪表盘 ID。" },
    "panelId": { "type": "string", "description": "action=save_owned_view 时指定仪表盘内的嵌入式面板 ID。" },
    "dashboardId": { "type": "string", "description": "action=add_to_dashboard 时目标仪表盘 ID（对应 engine.addToDashboard(dashboardId, instanceId)）。" },
    "title": { "type": "string", "maxLength": 120, "description": "save_as / rename / duplicate / save_owned_view 时的标题（遵循 MAX_VIEW_TITLE_LENGTH=120）。" },
    "audience": { "type": "string", "enum": ["personal", "shared"], "description": "对齐 rc.20 CreateInput.audience。" },
    "conflictResolution": { "type": "string", "enum": ["reload", "overwrite", "retry", "abandon"] },
    "bundle": {
      "type": "object",
      "additionalProperties": false,
      "description": "当宿主使用 Tier 1 localViewStore 时的便携视图包导入选项（wow-view-bundle/1）。",
      "properties": {
        "json": { "type": "string", "maxLength": 200000 },
        "mode": { "type": "string", "enum": ["merge", "replace"] }
      }
    }
  }
}
```

**门禁与安全策略（`ViewManagePolicy`，默认 fail-closed）**：
- `viewManagePolicy.enabled !== true` 时不注册本工具；
- 独立细粒度开关：`allowSavePersonal`（开启管理后默认 `true`）、`allowSaveShared`（默认 `false`）、`allowPublishSystem`（默认 `false`）、`allowDelete`（默认 `false`）、`allowBundleImport`（默认 `false`，且 `mode: 'replace'` 在确认卡上强制标 `tone: 'danger'`）；
- **四档存储与权威权限检查**：`precheck` 实时核验 `engine.permissions(definitionId)`（由远程 `probeRemoteViewStoreCapabilities` → `viewPermissionsFromCapabilities` 或 `permissionsForRolePreset(ViewRolePreset)` 生成的 `PermissionGuard`：`createPersonal`、`createShared`、`editSystem`、`instance(id).{save,rename,delete,changeAudience}`），遵守 `limits.maxListedViews` 上限，对代码级只读系统视图（`revision === 'code'`）或 Tier 0 `ephemeralViewStore` 拒接持久化操作并给出明确原因；
- **操作映射**：`save_as` / `duplicate` 使用 `rc.20` `CreateInput.audience`（`ViewEngine` 无原生 `duplicate()`，`action: 'duplicate'` 由工具层通过 `engine.open(instanceId)` + `engine.saveAs(runtime, { title, audience })` 组合实现；仪表盘内面板副本对应 `engine.copyPanelView`）；`add_to_dashboard` 调用 `engine.addToDashboard(dashboardId, instanceId)`；`resolve_conflict` 通过 `engine.pendingWrites()` 与 `resolveConflict`/`retryWrite`/`abandonWrite`（内部 `WriteLedger` 机制）执行；`export_bundle` / `import_bundle` 直接委托 `localStore.exportBundle()` / `localStore.importBundle(json, { mode })`（未配置 `localViewStore` 时在 `precheck` 清晰拒绝）；
- 统一静态 `confirm: 'user'`，确认卡片展示视图标题、定义、作用域变化（例如“个人 → 团队共享”、“发布为系统视图”或“覆盖导入本地视图包”标 `tone: 'danger'`），并在 `ConfirmationSnapshotStore` 中以复合键 `${ctx.turnId ?? ''}#${ctx.callId}` 缓存 Anti-TOCTOU 快照 `{ action, targetId, instanceId, revision, draftFingerprint, shownAt }`（以有界 LRU 16 条 + TTL 10 分钟为主回收机制）。

---

### 4.4 域 C：CommandForm / CommandDrawer / RecordActions（4 个工具）

域 C 复用经验证的 `FormToolHandle` 与 `WorkbenchActionProvider` 端口，既原生覆盖 `@ahoo-wang/wow-view-engine` 的 `ActionDialog`（`RecordActionsController.pending`，含 `rc.20` `ActionFormField.optionsFor` / `PendingAction.fieldOptions`）与声明式 `RecordActions`（含看板跨列移动 `moves` 和原生 `datasetReferenceActions`），也无缝桥接 `@linyi/saas-ui` 的 `CommandForm` / `CommandTaskDrawer` / `RowActions` / `BatchMenu`。

#### #8 `form_inspect`（P1 只读，敏感字段硬脱敏）

- **入参 Schema**：`{ formId?: string, includeHidden?: boolean }`（`additionalProperties: false`）。
- **出参核心**：`openForms[]`、当前活跃 `form` 元信息（`formId`/`title`/`commandName`/`mode`/`aggregateId`/`risk`/`readOnly`/`submitting`/`dirty`/`dirtyFields`/`valid`/`canSubmit`/`submitBlockedReason`/`formErrors`）与 `fields[]`（`path`/`label`/`type`/`widget`/`required`/`visible`/`readOnly`/`disabled`/`sensitive`/`dirty`/`constraints`/`options`/`optionsStatus`/`searchable`/`value`/`displayValue`/`hasValue`/`redacted`/`error`）。
- **硬脱敏不变式（显式元数据优先于名称正则）**：敏感字段判定严格分为两级优先级，且统一贯穿 `form_inspect`（硬脱敏）、`form_prefill`（禁止写入）与 `form_submit`（预检阻断）：
  1. **第一优先级（显式结构信号）**：优先检查 `FormFieldDescriptor.sensitive === true`（由宿主依据 `Manifest` / `FieldDefinition.sensitivity === 'confidential'` 显式映射，亦可覆盖 `prajna-ui` 密钥值与内含密钥/凭据占位的中性命名模板控件如 `templateBody`），以及 `field.type === 'secret'`、`field.widget === 'password'`；
  2. **第二优先级（兜底正则启发式）**：仅作为显式信号未命中时的防御纵深，匹配常见密钥路径模式（`secretValue`/`password`/`apiKey`/`accessSecret` 等）。
  命中任一级别即强制输出 `value: null`、`displayValue: null`、`redacted: true`，且 `hasValue` 精确判定为 `rawValue !== undefined && rawValue !== null && rawValue !== ''`（不把 `0` 或 `false` 误判为空）。

#### #9 `form_prefill`（P1 草稿预填，全量 Base UI 控件覆盖，绝不提交）

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["values"],
  "properties": {
    "formId": { "type": "string" },
    "values": {
      "type": "object",
      "minProperties": 1,
      "description": "字段路径到目标值的映射（支持嵌套点路径；枚举填 option.value；布尔填 true/false；远程实体填 field_lookup_values 查到的 ID）。"
    },
    "labels": {
      "type": "object",
      "additionalProperties": {
        "oneOf": [
          { "type": "string" },
          { "type": "array", "items": { "type": "string" } }
        ]
      },
      "description": "可选。针对 reference/multi_reference 字段传入可读展示名，供 EntitySelect 立即回显。"
    },
    "overwriteDirty": { "type": "boolean", "description": "默认 false，跳过用户已手工编辑的 dirtyFields。" },
    "validate": { "type": "boolean", "description": "写入后是否立即触发校验，默认 true。" }
  }
}
```

- **引擎层前置过滤**：拒接 `readOnly`/`submitting` 表单；逐路径校验拒绝 `unknown_path`/`read_only`/`disabled`/`hidden`/`sensitive`/`invalid_option`（其中 `sensitive` 优先检查显式 `FormFieldDescriptor.sensitive === true` / Manifest `confidential`，再兜底字段名正则，防止中性命名的密钥或含密模板字段遭间接提示词注入篡改）；当 `overwriteDirty !== true` 且路径位于 `dirtyFields` 时标记 `skipped('user_dirty')` 保护用户手工输入；输出恒含 `submitted: false`，绝不触发提交。
- **控件写入**：由 `@linyi/saas-ui` `FormToolHandle` 直接通过 `react-hook-form` `methods.setValue(..., { shouldDirty: true, shouldTouch: true, shouldValidate: false })` 原地更新 `SelectControl`、`EntitySelect`、`SwitchControl`、`CheckboxGroupControl`、`PercentControl`（按 `constraints.scale` 换算）、`TagsControl` 与日期控件，彻底消除 `key={generation}` 闪屏与焦点抢夺。

#### #10 `form_submit`（P2 受控提交，六道安全门禁 + Anti-TOCTOU）

**入参 Schema**：`{ formId?: string, summary?: string (maxLength: 200) }`（`additionalProperties: false`）。

```mermaid
sequenceDiagram
    participant LLM as AI 模型
    participant SDK as @linyi/prajna-chat-sdk
    participant Tool as form_submit (wow-view-engine/tools)
    participant Form as FormToolHandle (saas-ui / ActionDialog)
    participant User as 当前登录成员
    participant Server as CoSec 网关 + Wow 服务

    LLM->>SDK: 调用 form_submit({ formId, summary })
    SDK->>Tool: 门禁 1&2: confirmToolCall -> precheck()
    Tool->>Form: snapshot() + validate()
    Note over Tool: 校验: 已打开 / 在白名单 / 非 destructive<br/>无 sensitive 字段 / 非只读 / 非提交中<br/>无 requiresManualHandling / 校验通过 / canSubmit
    alt 任一预检失败
        Tool-->>SDK: { allowed: false, reason }
        SDK-->>LLM: refusedBy: host (不弹确认卡)
    else 预检通过
        Tool-->>SDK: { allowed: true }
        SDK->>Tool: 门禁 3: confirmation()
        Tool->>Form: 读取实时 snapshot()
        Note over Tool: 脏/预填字段优先生成确认行(≤30行, 单值≤200字)<br/>按 turnId#callId 缓存 Anti-TOCTOU 快照<br/>主回收: 有界 LRU(16) + TTL(10min)
        Tool-->>SDK: ConfirmationPrompt
        SDK->>User: 渲染确认卡片 (Allow 永不自动聚焦)
        alt 用户点击拒绝
            User-->>SDK: Deny
            SDK-->>LLM: refusedBy: user (快照由 LRU/TTL 自动回收)
        else 用户点击允许
            User-->>SDK: Allow (写入 confirmedAt)
            SDK->>Tool: 门禁 4: execute(args, ctx)
            Tool->>Form: 再次读取 snapshot() 校验 Anti-TOCTOU
            Note over Tool: 断言: confirmedAt 存在<br/>sessionId 未变且 fingerprint 完全一致
            alt 确认期间表单被改动或关闭
                Tool-->>SDK: { ok: false, code: stale_confirmation }
                SDK-->>LLM: 中止提交，要求重新检查并确认
            else 指纹一致
                Tool->>Form: 门禁 5: handle.submit({ signal })
                Form->>Server: 发送命令 (当前成员 JWT)
                Note over Server: 门禁 6: CoSec 鉴权 + 租户隔离 + @Access 写策略
                Server-->>Form: CommandResult 或 RFC 9457 Problem / Violation
                Form-->>Tool: FormSubmitResult (借 ./errors 与 isActionInputError 精确映射)
                Tool-->>SDK: 结构化提交结果
                SDK-->>LLM: 回传结果
            end
        end
    end
```

**快照生命周期与防泄漏**：`form_submit`、`view_run_action`、`view_manage`、`wow_command_execute`、`wow_service_route` 全部 5 个 P2 写工具共用无头 `ConfirmationSnapshotStore`：
- **复合键防跨回合碰撞（`runtime.ts:197`）**：快照统一以 **`${ctx.turnId ?? ''}#${ctx.callId}`** 作为键（替代裸 `callId`），彻底避免不同回合产生相同 `callId` 造成快照串读或覆盖；
- **有界 LRU（16 条）+ TTL（10 分钟）为主回收机制（`runtime.ts:475`）**：在 `prajna-chat-sdk` `runtime.ts:475` 中，`bounded()` 会为 `confirmation()` 创建局部 `AbortController`，并在 `confirmation()` 返回时的 `finally` 块立即解除与外层信号的转发绑定——因此用户后续在确认卡片点击「拒绝」或「停止生成」时，`confirmation()` 阶段收到的 `ctx.signal` **不会**触发 `abort`。工具层绝不依赖 `confirmation()` 的 `ctx.signal` 释放被拒快照，而是以**有界 LRU（上限 16 条）+ 过期 TTL（10 分钟）**作为主防泄漏回收机制（若传入 `ctx.signal` 仅可无害挂载 `{ once: true }` 清理监听作为辅助）。

#### #11 `view_run_action`（P2 白名单记录动作、看板移动与数据集多实体动作，默认关闭）

- **入参 Schema**：`{ targetId?: string, actionId: string, place: 'global' | 'bulk' | 'row' | 'detail', rowKeys?: (string | number)[] (maxItems: 50), moveToLane?: string }`（`additionalProperties: false`）。
- **覆盖范围**：声明式 `RecordAction`（含看板跨列移动 `moves`）、宿主 `WorkbenchActionProvider` 自定义按钮，以及 `rc.20` 原生数据集多实体引用动作 `datasetReferenceActions`（按目标实体自动分组并通过 `DatasetActionsClient.send` 或 `bindEntity` 强类型覆写执行）。
- **安全与 Anti-TOCTOU**：
  - 必须显式配置 `actionPolicy: { enabled: true, allowedActions: [...] }`；`tone === 'danger'` 默认拒绝（除非 `allowDanger: true`）；批量超过 `maxBulkCount`（默认 20）直接预检拒绝；
  - `precheck` 与 `execute` 均实时复核 `actionState` / `actionProvider`，不可用时返回精确 `disabledReason`；
  - 严格采用静态 `confirm: 'user'`，在 `confirmation()` 中以复合键 `${ctx.turnId ?? ''}#${ctx.callId}` 冻结 `{ targetId, runtimeId, actionId, place, resolvedRowKeys, moveToLane, shownAt }`（尤其在 `bulk` 省略 `rowKeys` 时冻结确认瞬间的真实勾选行，防止弹窗期间勾选变化造成误操作；由 LRU 16 + TTL 10 min 主回收）；
  - **带表单动作只开抽屉不一步提交**：命中 `hasForm === true` 时仅打开表单并返回 `{ ok: true, kind: 'opened_form', formId, title }`，后续填值与提交统一走 `form_prefill` + `form_submit`。

---

### 4.5 域 D：Wow 协议原语直调（`@ahoo-wang/wow-client/tools`，4 个工具）

域 D 位于 `@ahoo-wang/wow-client/tools`（ESM-only 独立子路径），完全不依赖 React、DOM 或 `wow-view-engine`，可在浏览器应用、Node 服务、MCP Server、CLI 工具中独立运行。

#### 统一配置入口（`@ahoo-wang/wow-client/tools`）

```ts
import type { Fetcher } from '@ahoo-wang/fetcher';
import type { Manifest, TextNumbers, WaitPlan } from '@ahoo-wang/wow-client';
import type {
  CommandFormOpener,
  ToolConfirmDecision,
  ToolJsonObject,
  ToolProfile,
  WowCatalogProvider,
  WowTool,
} from '@ahoo-wang/wow-client/dsl';

/**
 * 单个 Wow 服务的协议工具连接配置。
 *
 * @experimental
 */
export interface WowServiceConfig {
  /** 携带当前登录成员 JWT + CoSec 拦截器的 Fetcher，决定全部工具的权限边界。 */
  readonly fetcher: Fetcher;
  readonly basePath?: string;
  /**
   * 预置 Manifest（推荐在浏览器应用中注入构建期/静态裁剪后的含 `$defs` 子集，
   * 对齐 `iam/document/cosec/` 最小暴露策略）；缺省且 `allowManifestFetch !== false` 时
   * 按需拉取 `GET /wow/manifest` 并缓存（管理台 / Node / MCP / CLI 环境）。
   */
  readonly manifest?: Manifest;
  /**
   * 是否允许在未注入静态 `manifest` 时于运行时请求 `GET /wow/manifest`（默认 `true`）。
   * 浏览器业务应用（`crm-ui` / `prajna-ui`）应显式设为 `false` 配合静态裁剪 `manifest`，
   * 避免触发 CoSec 网关 403/404 并遵守最小暴露原则。
   */
  readonly allowManifestFetch?: boolean;
  /** 可选按命令名或模型名注入精确数值映射（对齐 rc.20 CommandClientOptions.textNumbers；查询与数据集自动辅以 textNumbersFromDescriptor）。 */
  readonly textNumbers?: Readonly<Record<string, TextNumbers>>;
  /** 可选自定义路由前缀（默认跟随 basePath）。 */
  readonly routesBasePath?: string;
}

/**
 * 传入 {@link CreateWowClientToolsOptions.canAccess} 的目录与目标权限主体描述。
 * 浏览器宿主可直接桥接 `@linyi/saas-ui` 的 `useCan()` 实现最小暴露过滤。
 *
 * @experimental
 */
export interface WowCatalogAccessSubject {
  readonly kind: 'aggregate' | 'command' | 'dataset' | 'route';
  readonly service: string;
  readonly context?: string;
  readonly aggregate?: string;
  readonly name: string;
  readonly id?: string;
  readonly method?: string;
}

/**
 * `catalog_discover` 在单服务或单项命中 HTTP 403/404 时记录的局部降级条目，
 * 确保单点受限不会击穿整次目录发现。
 *
 * @experimental
 */
export interface WowCatalogDegradedItem {
  readonly service: string;
  readonly scope: 'manifest' | 'datasets' | 'model_descriptor' | 'dataset_actions' | 'routes';
  readonly target?: string;
  readonly status: 403 | 404;
  readonly reason: string;
}

/**
 * 协议级命令执行策略（默认 fail-closed）。
 *
 * @experimental
 */
export interface WowCommandPolicy {
  /** 默认 false（fail-closed）：未显式开启时不注册 wow_command_execute。 */
  readonly enabled: boolean;
  /** 允许执行的完整命令名白名单（如 'crm.customer.CreateCustomer'）。 */
  readonly allowedCommands: readonly string[];
  /** 是否允许 system/DELETE/LifecycleCommands（默认 false，强烈建议保持 false）。 */
  readonly allowDestructive?: boolean;
  /** 默认等待计划（缺省 WaitPlan.DEFAULT，亦支持 WaitPlan.of(Hop.queryable()) 等）。 */
  readonly defaultWait?: WaitPlan;
  /** 宿主可选注册的表单打开器：preferForm=true 时自动合流打开 CommandDrawer 预填。 */
  readonly preferFormOpener?: CommandFormOpener;
  /** 额外宿主级命令预检（如前端角色/策略提示，终审仍在服务端 CoSec + @Access）。 */
  readonly canExecute?: (ctx: {
    readonly service: string;
    readonly command: string;
    readonly aggregateId?: string;
    readonly body?: ToolJsonObject;
  }) => ToolConfirmDecision | Promise<ToolConfirmDecision>;
}

/**
 * 协议级自定义服务路由策略（默认 fail-closed）。
 *
 * @experimental
 */
export interface WowRoutePolicy {
  /** 默认 false（fail-closed）。 */
  readonly enabled: boolean;
  /** 白名单，格式 '<context>:<routeName>'。 */
  readonly allowedRoutes: readonly string[];
  /** 允许非 GET 写路由（默认 false）。 */
  readonly allowWriteMethods?: boolean;
}

/**
 * `createWowClientTools` 的选项集合。
 *
 * @experimental
 */
export interface CreateWowClientToolsOptions {
  /** 至少配置一个服务（单服务可用 { default: { fetcher } }）。 */
  readonly services: Readonly<Record<string, WowServiceConfig>>;
  readonly defaultService?: string;
  readonly profile?: ToolProfile;
  /** 当宿主未同时接入 wow-view-engine/tools 时设为 true，额外产出协议级 catalog_discover。 */
  readonly includeCatalogTool?: boolean;
  /** 输出软字节预算（默认 24_576）。 */
  readonly maxOutputBytes?: number;
  /** 每次查询默认/最大返回行数上限（默认 default=20, max=100）。 */
  readonly queryLimits?: { readonly defaultSize?: number; readonly maxSize?: number; readonly maxTraceCommits?: number };
  /** 可选视图定义映射器：帮助 wow_aggregate 生成可直接传入 view_explore(open_ad_hoc) 的 definitionId。 */
  readonly resolveDefinitionId?: (target: { readonly kind: 'snapshot' | 'events' | 'dataset'; readonly context: string; readonly name: string }) => string | null;
  /**
   * 宿主权限前置过滤回调（如接入 `@linyi/saas-ui` 的 `useCan()`），
   * 在目录发现与单项读取阶段前置隐藏无权访问的聚合、命令、数据集与路由。
   */
  readonly canAccess?: (subject: WowCatalogAccessSubject) => boolean;
  readonly commandPolicy?: WowCommandPolicy;
  readonly routePolicy?: WowRoutePolicy;
}

/** @experimental */
export function createWowCatalogProvider(
  options: Pick<CreateWowClientToolsOptions, 'services' | 'defaultService' | 'canAccess'>,
): WowCatalogProvider;

/** @experimental */
export function createWowClientTools(
  options: CreateWowClientToolsOptions,
): readonly WowTool[];
```

#### #12 `wow_query`（P0 只读：跨聚合快照、事件流、状态追踪与数据集查询）

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["target", "mode"],
  "properties": {
    "service": { "type": "string", "description": "可选。多服务时指定服务名。" },
    "target": {
      "type": "object",
      "additionalProperties": false,
      "required": ["kind", "context", "name"],
      "properties": {
        "kind": { "type": "string", "enum": ["snapshot", "events", "dataset"] },
        "context": { "type": "string", "description": "限界上下文名（如 crm、ops、trading）。" },
        "name": { "type": "string", "description": "聚合名或数据集名。" }
      }
    },
    "mode": {
      "type": "string",
      "enum": ["single", "list", "paged", "count", "cursor", "state", "own_state", "trace", "events"],
      "description": "single/list/paged/count/cursor/events 走 QueryModelClient / EventQueryClient / DatasetClient.open; state/own_state/trace 走 StateClient/OwnStateClient 点查与事件轨迹。"
    },
    "aggregateId": { "type": "string", "description": "mode=state/trace 时必填的聚合根 ID（own_state 省略，由服务端按当前调用者推导）。" },
    "stateOptions": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "version": { "type": "integer", "minimum": 1 },
        "minVersion": { "type": "integer", "minimum": 1, "description": "rc.20 StateReadOptions 新增：要求快照版本至少达到 minVersion，避免读到陈旧副本。" },
        "at": { "type": "string", "description": "ISO-8601 时间点回溯快照（与 version / minVersion 互斥）。" },
        "fromVersion": { "type": "integer", "minimum": 1 },
        "toVersion": { "type": "integer", "minimum": 1 },
        "limit": { "type": "integer", "minimum": 1, "maximum": 100 }
      }
    },
    "filter": { "type": "object", "description": "标准 Wow V10 FilterExpression（使用 op + field + value / operands，其中 op 为小写 kebab-case 如 eq/ne/in/and/or/between/contains；TimeUnit 为小写如 days/hours），须先经 catalog_discover(model_descriptor) 核对合法字段与操作符。" },
    "sort": {
      "type": "array",
      "maxItems": 8,
      "items": {
        "type": "object",
        "additionalProperties": false,
        "required": ["field", "direction"],
        "properties": {
          "field": { "type": "string" },
          "direction": { "type": "string", "enum": ["asc", "desc"] }
        }
      }
    },
    "projection": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "include": { "type": "array", "maxItems": 50, "items": { "type": "string" } },
        "exclude": { "type": "array", "maxItems": 50, "items": { "type": "string" } }
      }
    },
    "pagination": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "index": { "type": "integer", "minimum": 1 },
        "size": { "type": "integer", "minimum": 1, "maximum": 100 },
        "cursor": { "type": ["string", "null"] },
        "totalMode": { "type": "string", "enum": ["exact", "bounded", "none"] }
      }
    },
    "deletion": { "type": "string", "enum": ["active", "deleted", "all"], "description": "可选。与 V10 DeletionState 线值一致（默认 active）；因查询 DTO 无顶层 deletion 字段，执行期由工具层自动映射合入 filter.deletion(...)（op: 'deletion'）。" }
  }
}
```

**关键校验与安全加固（对齐 `rc.20` 及实际实现）**：
- **前置 Descriptor 校验、冷缓存脱敏与自动精确数值**：数据集查询使用 `DatasetClient.open(...)`（自动绑定权威 `entry.path` 与 `withDescriptor`）；快照/事件查询拉取或命中 ETag 缓存的 `QueryModelDescriptor` 后调用 `client.withDescriptor(descriptor)` 并结合 `textNumbersFromDescriptor(descriptor)` 自动保真 `int64` / `decimal` / `exactNumber` 字段；同时校验筛选/排序/投影字段合法性、操作符集合、禁止对 `sensitivity.comparable === false` 字段做比较筛选（含 `FilterOperator.EXPRESSION`），自动将 `sensitivity.level === 'confidential'` 字段从返回中脱敏。对于 `state` / `own_state` / `trace` 模式，即便快照 Descriptor 冷缓存未命中，也通过 `loadConfidentialPaths` 回源拉取 `snapshot` Descriptor 完成首次调用脱敏（透传 `ctx.signal` 中止并在未提供 Descriptor 接口时优雅回退）；并强制截断 `size ≤ min(queryLimits.maxSize, descriptor.limits.maxPageSize)`，对 `count` 的 `pagination.size` 做 `Number.isFinite` 保护；
- **对齐 `rc.20` 返回契约与全模式 24 KB 预算**：`mode='list'` 与 `mode='events'` 消费 `ListResult<R>`（透传 `{ list, limited, returnedCount }`）；`mode='trace'` 透传 `StateTrace.next`（下一页起始版本号 `number | null`）；`mode='state'` 与 `mode='own_state'` 严格校验 `version` / `minVersion` / `at` 互斥联合体；单条返回模式（`single` / `state` / `own_state`）同样经 `fitSinglePayload` 受 24 KB 软字节预算约束，超限时裁剪并标注 `outputTruncated: true`；
- **零越权头注入**：Schema 绝不接受 `headers`、`targetScope`（`rc.20` 已将租户/属主/空间统一收口为 `TargetScope`）或 `space` 参数，彻底防止提示词注入尝试在特权会话中篡改 `Wow-Scope` / `Wow-Space`；
- **统一诊断报错**：经 `@ahoo-wang/wow-client/errors` 的 `isWowProblemError`、`problemOf`、`violationsMessage`、`httpStatusOf`、`isNotFoundProblem` 输出结构化自纠错误（携带 `QueryErrorCodes` 与 `violations`），便于模型单轮修正。

#### #13 `wow_aggregate`（P0 只读：跨聚合/跨数据集即席聚合与「问答即图表」）

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["target", "metrics"],
  "properties": {
    "service": { "type": "string" },
    "target": {
      "type": "object",
      "additionalProperties": false,
      "required": ["kind", "context", "name"],
      "properties": {
        "kind": { "type": "string", "enum": ["snapshot", "events", "dataset"] },
        "context": { "type": "string" },
        "name": { "type": "string" }
      }
    },
    "filter": { "type": "object", "description": "标准 Wow V10 FilterExpression（op + field + value / operands，小写 kebab-case）。" },
    "deletion": { "type": "string", "enum": ["active", "deleted", "all"], "description": "可选。V10 小写 DeletionState，自动折叠合入 filter.deletion(...)。" },
    "elements": { "type": "array", "maxItems": 5, "items": { "type": "object" }, "description": "数组展开链（AggregationElement[]）。" },
    "groupBy": { "type": "array", "maxItems": 8, "items": { "type": "object" }, "description": "AggregationGroup[]，type 使用 V10 小写 kebab-case 线值：'terms' | 'histogram' | 'date-histogram' | 'date-part'。" },
    "metrics": { "type": "array", "minItems": 1, "maxItems": 16, "items": { "type": "object" }, "description": "AggregationMetric[]，type 使用 V10 小写 kebab-case 线值：'count' | 'numeric' | 'distinct-count' | 'percentile' | 'any' | 'first' | 'last' | 'derived'（支持窗口 'total' | 'running' | 'previous' | 'rank'）。" },
    "having": { "type": "object", "description": "聚合后过滤 HavingExpression（rc.20 支持 number | string 精确十进制/大整数阈值）。" },
    "sort": {
      "type": "array",
      "maxItems": 8,
      "items": {
        "type": "object",
        "additionalProperties": false,
        "required": ["field", "direction"],
        "properties": {
          "field": { "type": "string" },
          "direction": { "type": "string", "enum": ["asc", "desc"] }
        }
      }
    },
    "limit": { "type": "integer", "minimum": 1, "maximum": 500, "description": "返回分组上限，默认 50。" },
    "suggestChart": { "type": "boolean", "description": "默认 true：自动推荐图表类型并输出可直接传给 view_explore(open_ad_hoc) 的 suggestedAnalysisConfig。" }
  }
}
```

**「问答即图表」合流输出**：

```ts
export interface WowAggregateOutput {
  readonly ok: true;
  readonly target: { readonly kind: 'snapshot' | 'events' | 'dataset'; readonly context: string; readonly name: string };
  readonly rowCount: number;
  readonly truncated: boolean;
  readonly rows: readonly ToolJsonObject[];
  readonly elapsedMs: number;
  /** 当存在对应 ViewEngine 定义且 suggestChart !== false 时生成，可直接交给 view_explore(open_ad_hoc) 渲染交互图表。 */
  readonly visualSuggestion?: {
    readonly definitionId: string;
    readonly recommendedChartType: string;
    readonly suggestedAnalysisConfig: ToolJsonObject;
  };
  readonly outputTruncated: boolean;
}
```

客户端先调用 `aggregation.query(...)`（对齐 `AGGREGATION_LIMITS`）并对照 `QueryModelDescriptor.analysis` 与 `FieldDescriptor.sensitivity.aggregatable` 做全路径前置校验（通过 `collectExpressionFields` 覆盖 `FilterOperator.EXPRESSION`、`elements[].filter`、`terms`/`histogram` 的 `group.expression` 与 `first`/`last` 的 `metric.orderBy`，彻底拦截受保护/敏感字段经任意表达式或排序旁路泄露），再经 `QueryModelClient.withDescriptor(descriptor).aggregate(...)`（`rc.20` 返回 `AggregationResult<ROW>` 即 `{ rows }`）执行查询并按 `textNumbersFromDescriptor` 保真精确数值；当 `suggestChart !== false` 时，自动生成包含 `kind: 'analysis'` 且将 `sort` 映射为 `{ alias, direction }[]` 的 `suggestedAnalysisConfig`，可直接传给 `view_explore(action: 'open_ad_hoc')`。

#### #14 `wow_command_execute`（P2 受控命令执行 + `preferForm` 表单合流）

**入参 JSON Schema**：

```json
{
  "type": "object",
  "additionalProperties": false,
  "required": ["command"],
  "properties": {
    "service": { "type": "string" },
    "command": { "type": "string", "description": "完整命令名（如 crm.customer.CreateCustomer），须先经 catalog_discover(command_schema) 查验入参结构。" },
    "targetAggregate": {
      "type": "object",
      "additionalProperties": false,
      "required": ["context", "name"],
      "properties": {
        "context": { "type": "string" },
        "name": { "type": "string" }
      },
      "description": "可选。当系统/生命周期命令在多个聚合上均有声明时，用于精准消歧目标聚合。"
    },
    "aggregateId": { "type": "string", "description": "修改已有聚合时必填；creation=required 或 idSource=owner 或声明 idProperty 时可省略。" },
    "body": { "type": "object", "description": "命令载荷，严格按 Manifest.$defs Schema 校验；int64/decimal 精确数值以字符串传递（TextNumbers）。" },
    "expectedVersion": { "type": "integer", "minimum": 0, "description": "可选乐观锁版本，映射为 If-Match 头防止并发覆盖。" },
    "wait": {
      "type": "string",
      "enum": ["default", "accepted", "committed", "snapshot"],
      "description": "等待阶段（映射为 V10 WaitPlan.DEFAULT / ACCEPTED / COMMITTED / SNAPSHOT，默认 default；宿主可通过 commandPolicy.defaultWait 配置 WaitPlan.of(Hop.queryable()) 等自定义计划）。"
    },
    "preferForm": {
      "type": "boolean",
      "description": "默认 true：若宿主为该命令注册了可视化 CommandDrawer，则优先打开并预填抽屉交由用户核对，而不直接裸发 HTTP 命令。"
    },
    "summary": { "type": "string", "maxLength": 200, "description": "向用户确认卡片展示的一句话执行意图。" }
  }
}
```

**核心安全机制与 V10 `rc.20` 协议准确性**：
1. **确定性安全分类与多聚合消歧（基于完整 `Manifest`）**：
   - `cmd.internal === true` → **永久不可调用**；
   - `ServiceRegistry.findCommand` 收集全部匹配项：当系统/生命周期命令在多个聚合上重名且未传 `targetAggregate: { context, name }` 时，返回 `{ status: 'ambiguous', candidates }` 拒绝盲目猜测；
   - `cmd.system === true`、`cmd.routes.some(r => r.method === 'DELETE')` 或命中 `LifecycleCommands`（`wow.lifecycle.DeleteAggregate` / `TransferOwner` / `TransferSpace` / `RestoreAggregate`）→ 归类 `destructive/system`，默认强制拒接（除非宿主显式开启 `allowDestructive: true`；若放行 `LifecycleCommands`，调用 `CommandClient.wait` 时自动附带目标 `CommandRequest.type: AggregateType`）；
   - 必须命中 `commandPolicy.allowedCommands` 白名单。
2. **`preferForm: true` 合流通道（兼容静态 `confirm: 'user'` 且防模式漂移提权）**：由于 `wow_command_execute` 在协议上统一声明静态 `confirm: 'user'`，`confirmation()` 阶段须立即解析并冻结 **`resolvedMode: 'open_form' | 'direct_execute'`、`preferForm` 与 `targetAggregateKey`** 写入 Anti-TOCTOU 快照：
   - 当 `preferForm !== false` 且 `commandPolicy.preferFormOpener?.canOpen(command)` 返回 `true` 时，冻结 `resolvedMode: 'open_form'`，生成轻量确认提示（`tone: 'default'`、明确标注“仅打开并预填命令抽屉，不会直接发送后端命令”）；进入 `execute()` 后若确认期间参数被改为 `preferForm: false` 或页面切换导致 `canOpen(command)` 变为 `false`，**绝不回退裸发 HTTP 命令**，而是立即返回 `{ ok: false, code: 'stale_confirmation' }` 中止；一致时打开对应 `CommandDrawer` 并预填 `body`，返回 `{ ok: true, mode: 'opened_form', formId, title }`；
   - 当 `resolvedMode === 'direct_execute'` 时，确认卡明确展示真实命令载荷与影响范围，走下方裸执行路径。
3. **V10 `rc.20` `CommandClient.wait` + `WaitPlan`/`Hop` + `TextNumbers`**：
   - 裸执行路径强制经静态 `confirm: 'user'` + Anti-TOCTOU 快照 `{ service, command, targetAggregateKey, aggregateId, expectedVersion, waitName, preferForm, bodyFingerprint, resolvedMode, shownAt }`，以复合键 **`${ctx.turnId ?? ''}#${ctx.callId}`** 存入 `ConfirmationSnapshotStore`（主回收机制：有界 LRU 16 条 + TTL 10 分钟，不依赖 `confirmation()` 阶段 `ctx.signal`）；
   - 调用 `commandClient.wait({ command, aggregateId, body, expectedVersion, wait: resolvedWaitPlan, signal: ctx.signal })`（严格使用 `rc.20` 的 `aggregateId` 而非旧 `id`，按 `CommandClientOptions.textNumbers` 序列化 `int64`/`decimal`，自动生成唯一 `Wow-Request-Id` 防重试重复扣减，且受内部 `AnswerBound` 有界保护）；
   - 严禁 LLM 传入 `headers`、`targetScope` 或 `space`；
   - 经 `@ahoo-wang/wow-client/errors` 精确识别 `isCommandRejectedError`、`isCommandFailedError`（`rc.20` 新增）与 `isWowProblemError`，调用 `problemOf` / `violationsMessage` 返回 `{ ok: false, code, message, violations, retry, retryAfterMs, requestId }`（`retry` 对齐 `RetryAdvice`）。

#### #15 `wow_service_route`（P2 可选：白名单自定义服务路由）

- **入参 Schema**：`{ service?: string, context: string, route: string, pathParams?: Record<string, string>, query?: Record<string, string | number | boolean>, body?: ToolJsonObject, summary?: string }`（`additionalProperties: false`）。
- **执行与安全边界**：仅当 `routePolicy.enabled === true` 且 `${context}:${route}` 命中 `routePolicy.allowedRoutes` 时开放；从完整 `Manifest` 的 `ContextManifest.routes` 查找目标路由声明，通过 `@ahoo-wang/wow-client/routes` 的 `ServiceRoutes.call(context, route, { path, query, body }, { signal, requestId })` 调用（严格对齐 `rc.20` 将 `ServiceRouteOptions` 作为**第 4 参数**传递）；工具静态声明 `safety: 'write'` + `confirm: 'user'`，默认 `allowWriteMethods: false` 仅放行 `GET` 路由（非 `GET` 路由在 `precheck` 阶段直接拒绝），开启 `allowWriteMethods: true` 后放行白名单写路由，且 Anti-TOCTOU 快照以复合键 `${ctx.turnId ?? ''}#${ctx.callId}` 冻结并核验 `method` 与 `payloadFingerprint`（由有界 LRU 16 + TTL 10 min 主回收）；绝不接受任意 URL 或自定义 `headers`。

---

## 5. Profile 预算精算、跨包适配与一行接入

### 5.1 四档预设 Profile 与 32 工具 / 64 KB 预算对照表

宿主无需手工拼装 15 个开关，只需选择最贴合业务定位的 `profile`，再按需叠加白名单策略：

> 逐工具启用勾选对照见顶部 [速查 2：四档 Profile 工具装配对照表](#速查-2四档-profile-工具装配对照表)。

| Profile | 启用的标准工具（来自 15 工具全景） | 标准工具数 | 建议保留 `page_*` | 合计工具数（≤ 32） | 估算总声明（≤ 64 KB） | 适用场景 |
|---|---|---|---|---|---|---|
| **`readonly`** | `catalog_discover`、`field_lookup_values`、`view_inspect`、`view_query`、`dashboard_control`（仅阅读态）、`wow_query`、`wow_aggregate` | **7** | 8～11（关 `page_fill`；强管控管理台可关 `page_present`） | 15～18 | ~22～24.5 KB（~36%～38%） | 客服/老板只读看板、`<QuickAnalysis>`/`<QuickTable>` 嵌入式只读报表、低风险全员开放 |
| **`analyst`** | `readonly` 全部 + `view_explore`（下钻/跨数据集下钻/即席图表/CSV 导出）+ `dashboard_control`（含草稿编排）+ 可选 `view_manage`（需 `viewManagePolicy.enabled`） | **8～9** | 9～11（关 `page_fill`，保留 `page_present`） | 17～20 | ~27～30 KB（~42%～47%） | 数据洞察（`Wow Insights` / `DatasetWorkbench` / `DatasetPlaza`）、BI 看板编排、经营分析助手 |
| **`operator`** | `readonly` 全部 + `view_explore` + `form_inspect` + `form_prefill` + 可选策略白名单 `view_manage` / `form_submit` / `view_run_action` / `wow_command_execute` / `wow_service_route`（`dashboard_control` 默认仅阅读态，可显式开 `allowDashboardDraftEdit`） | **10～15**（常见业务 12） | 9～11（关 `page_fill`，CRM 业务台**保留 `page_present`**；强管控管理后台如 `prajna-ui` 关 `page_present`） | 19～26 | ~29～38 KB（~48%～60%） | CRM、ERP（保留 `page_present` 做销售引导演示）与 PrajnaBot 强管控控制台（关 `page_present`） |
| **`full`** | 全部 4 域 15 工具（`dashboard_control` 默认开启草稿编排；全部 5 个 P2 写工具仍严格受各自 `*Policy.enabled` 与白名单 fail-closed 约束） | **10～15**（全开 15） | 8～11（关 `page_fill`，按业务台/管理台决定 `page_present`） | **18～26** | **~30～38.5 KB（~47%～60%）** | 平台级全能工作台、研发/运营超级助手（全开仍余 6～9 工具位） |

**与内置 `page_*` 的互补矩阵**：
- **默认保留（8 个）**：`page_info`、`page_read`、`page_find`、`page_show`、`page_state`、`page_wait`、`page_scroll`、`page_selection` —— 负责非视图引擎页面文本读取、视觉高亮引导与划词选区；
- **按场景保留（1～3 个）**：
  - **`page_present`**：CRM / 业务操作台（`operator`、`analyst`）**建议保留**——其仅用于引导式幻灯片/分步演示，零数据提交风险，对销售新人上手与流程导览价值极高；仅在强管控管理后台（如 `prajna-ui`）显式关闭（`page_present: false`）；
  - `page_navigate`（已配 `ViewRouter` + `destinations` 时可选保留）、`page_click`（非强可控后台可保留用于折叠面板/普通 Tab）；
- **统一关闭（1 个）**：`page_fill: false` —— 彻底阻止模型误调 DOM 填表撞死在 Base UI 控件上。

### 5.2 跨包导出规划（对齐 `rc.20` 入口与体积基线）

| 包与子路径 | 新增运行时值导出 | 新增类型导出 | 体积、格式与兼容影响（`rc.20` 基线） |
|---|---|---|---|
| `@ahoo-wang/wow-client/dsl` | **0 个**（零运行时变化） | `WowTool`、`ToolJsonValue`、`ToolJsonObject`、`ToolSafety`、`ToolProfile`、`ToolCallContext`、`ToolConfirmDecision`、`ToolPrecheckContext`、`ToolConfirmationLine`、`ToolConfirmationPrompt`、`WowCatalogProvider`、`CommandFormOpener`（全量 JSDoc + `@experimental`） | `./dsl` gzip 体积增量 **0 B**（现预算 13.7 KB）；`test/surface/dsl.txt` 维持 165 个命名不变；零 Fetcher/client 依赖 |
| `@ahoo-wang/wow-client/tools`（新无头入口，第 6 代码子路径） | `createWowCatalogProvider`、`createWowClientTools`（全量 JSDoc + `@experimental`） | `WowServiceConfig`（含 `allowManifestFetch`）、`WowCatalogAccessSubject`、`WowCatalogDegradedItem`、`WowCommandPolicy`、`WowRoutePolicy`、`CreateWowClientToolsOptions`（含 `canAccess`）、`WowQueryOutput`、`WowAggregateOutput`、`WowCommandExecuteOutput`、`WowServiceRouteOutput` | **ESM-only**（`dist/tools.es.js`、`dist/tools.d.ts`，无 `.cjs`/`.d.cts`，过 Node `require(esm)` `Object.is` 检验）；不影响 `.`（165 名 / 26.3 KB）与 `./errors`（22 名 / 5.8 KB）；预计 gzip ≤ 12 KB |
| `@ahoo-wang/wow-view-engine/tools`（新无头入口，第 9 JS 子路径） | `createViewToolRegistry`、`createViewEngineTools`（`@experimental`） | `ViewToolRegistry`、`ViewToolHostContext`、`ViewToolHostDatasetSummary`、`SurfaceKind`、`SurfaceRole`、`SurfaceToolBinding`（Record/Analysis/Dashboard）、`WorkbenchActionDescriptor`、`WorkbenchActionProvider`、`RecordDetailBridge`、`WorkbenchExploreBridge`、`FormToolHandle`、`FormSnapshot`、`FormPrefillPatch`、`FormPrefillResult`、`FormSubmitResult`、`CreateViewEngineToolsOptions`、`ViewManagePolicy`、`FormSubmitPolicy`、`ViewActionPolicy` 及工具出入参类型 | 独立无头主入口，根入口 `.` 保持 **0 改动**（锁定 **70** 值导出 / 228 KB 上限）；严守仅导入 `@ahoo-wang/wow-client/dsl`；预计 gzip ≤ 18 KB |
| `@ahoo-wang/wow-view-engine/react` | `ViewToolRegistryContext`、`useViewToolRegistry`、`useRegisterSurface`、`useRegisterWorkbench`、`useRegisterDashboard`、`useRegisterForm`、`useRegisterPendingActionForm` | 上述核心端口类型的纯类型再导出 | 轻量增量，仍在 `./react` 282 KB 上限内；与 `.` / `./tools` 值导出零交集 |
| `@ahoo-wang/wow-view-engine/ui` 及 `./ui/{embed,workbench,dashboard}` | 无新增顶层值导出（`ViewHostProps` 新增可选 `toolRegistry?: ViewToolRegistry`，七大工作台/嵌入壳层内部自动挂载） | `ViewHostProps`（增补可选属性，向后兼容） | 极小增量，不传 `toolRegistry` 时零副作用；`./ui/embed` 保持零 `react-grid-layout` 与 `embed.css` 纯净，`UI_SUB_ENTRIES` 保持 `./ui` 严格 `Object.is` 子集 |

### 5.3 `@linyi/saas-ui` 改造清单与统一组合适配器

在 `@linyi/saas-ui` 落地以下 7 项改造，同步根治 `prajna-ui/docs/saas-ui-issues.md` **#3、#4、#5**、补齐 `wow10-in-flight.md` §6 的两项遗留对齐需求，并提供一行全栈组合适配器：

1. **修复 #3（侧栏停靠避让，CSS 变量解耦）**：`.cf-drawer`、`.dt-drawer`、`.cf-dialog`、`.cf-confirm`、`.sh-gs-dialog` 消费组件库自有变量 `var(--saas-viewport-inset-inline-end, 0px)`；宿主应用在根样式做一次映射（`--saas-viewport-inset-inline-end: var(--pcs-dock-inline-end, 0px)`），避免 `@linyi/saas-ui` 硬耦合特定 chat SDK。
2. **修复 #4（暴露 `CommandFormController` 并内置 `FormToolHandle`）**：`CommandTaskDrawer` 自动调用 `useRegisterForm(handle)`；`CommandFormController.prefill(patch, options)` 原地调用 `methods.setValue` 并同步刷新 `EntitySelect` 显示缓存与 `adapt`/`visible` 联动，彻底消灭 `key={generation}` 重挂载；`EntitySelect`/`EnterpriseSelect` 的 `load(keyword)` 自动接入 `searchOptions`。
3. **修复 #5（程序化提交与结构化结果）**：`CommandFormController.submit()` 返回 `Promise<FormSubmitResult>`（规范化封装 `task.check`、`task.recover`、`onSaved` 与 `@ahoo-wang/wow-client/errors` 诊断 `isWowProblemError`/`isCommandRejectedError`/`isCommandFailedError`/`violationsMessage`），彻底删掉 DOM `.cf-drawer-foot` 按钮爬寻与 5 秒超时猜测。
4. **全工作台桥接**：`Workbench`、`DashboardWorkbench`、`DatasetWorkbench` 透传 `WorkbenchActionProvider`、`RecordDetailBridge` 与 `CommandFormOpener`（供 `wow_command_execute(preferForm: true)` 自动打开对应命令抽屉）。
5. **必填控件输出标准 `aria-required="true"`（对齐 `wow10-in-flight.md` §6）**：在 `CommandForm` 渲染的所有必填输入与 Base UI 控件上输出标准 `aria-required="true"`，保证读屏器与页面感知工具能准确识别必填约束。
6. **修复模态抽屉 `aria-hidden` 误伤与窄视口层叠冲突（对齐 `wow10-in-flight.md` §6）**：修复模态抽屉打开时将 `aria-hidden` 挂到 `@linyi/prajna-chat-sdk` 聊天宿主节点的问题（避免破坏读屏器及 `page_present` 演示覆盖层）；同时在 `z-stack.ts` 中修复窄视口下聊天浮窗面板与 `ConfirmDialog` 的 `z-index` 层叠冲突，确保确认弹窗与浮窗互不遮挡。
7. **提供 `toPrajnaClientTools` 统一组合适配器（`@linyi/saas-ui/assistant`）**：一行组合 `createWowClientTools(...)` 与 `createViewEngineTools(...)`（同名工具按后者优先去重，如视图引擎版 `catalog_discover` 自动融合协议侧目录）：

```ts
import type {
  ClientTool,
  ConfirmDecision,
  ConfirmationPrompt,
  JsonValue as SdkJsonValue,
  PrajnaChatOptions,
  ToolCallContext as SdkToolCallContext,
} from '@linyi/prajna-chat-sdk';
import type { ToolJsonObject, WowTool } from '@ahoo-wang/wow-client/dsl';

export interface PrajnaToolBridge {
  readonly tools: readonly ClientTool[];
  readonly confirmToolCall: NonNullable<PrajnaChatOptions['confirmToolCall']>;
}

/**
 * 将来自 @ahoo-wang/wow-client/tools 与 @ahoo-wang/wow-view-engine/tools 的
 * 协议中立 WowTool 列表合并去重，并映射为 @linyi/prajna-chat-sdk 的 tools + confirmToolCall。
 */
export function toPrajnaClientTools(
  wowTools: readonly WowTool[],
  extraConfirmToolCall?: PrajnaChatOptions['confirmToolCall'],
): PrajnaToolBridge {
  // 同名工具（例如 catalog_discover）保留后传入的完整融合版本
  const byName = new Map<string, WowTool>();
  for (const tool of wowTools) byName.set(tool.name, tool);
  const uniqueTools = [...byName.values()];

  const tools: ClientTool[] = uniqueTools.map((tool) => ({
    name: tool.name,
    title: tool.title,
    description: tool.description,
    parameters: tool.parameters,
    ...(tool.timeoutMs !== undefined ? { timeoutMs: tool.timeoutMs } : {}),
    ...(tool.confirm === 'user' ? { confirm: 'user' as const } : {}),
    ...(tool.confirm === 'user' && tool.confirmation
      ? {
          confirmation: async (args, ctx: SdkToolCallContext): Promise<ConfirmationPrompt> =>
            tool.confirmation!(args as ToolJsonObject, ctx),
        }
      : {}),
    handler: async (args, ctx: SdkToolCallContext): Promise<SdkJsonValue | undefined> =>
      tool.execute(args as ToolJsonObject, ctx),
  }));

  const confirmToolCall: NonNullable<PrajnaChatOptions['confirmToolCall']> = async (
    call,
    options?: { readonly signal?: AbortSignal },
  ) => {
    if (extraConfirmToolCall) {
      const outer: ConfirmDecision = await extraConfirmToolCall(call);
      if (outer === false || (typeof outer === 'object' && !outer.allowed)) return outer;
    }
    const tool = byName.get(call.name);
    if (!tool?.precheck) return true;
    // 当前 PrajnaChatOptions.confirmToolCall 仅传第 1 参数 { name, args }，
    // 待 prajna-chat-sdk 补齐回合中止透传后可通过可选第 2 参数 { signal } 接入；
    // 现阶段未传 options?.signal 时继续使用 AbortSignal.timeout(...) 作为有界兜底，
    // 若外层透传 signal 则通过 AbortSignal.any 同时遵守回合中止与超时上限。
    const timeoutSignal = AbortSignal.timeout(tool.timeoutMs ?? 30_000);
    const signal = options?.signal
      ? AbortSignal.any([options.signal, timeoutSignal])
      : timeoutSignal;
    return tool.precheck(call.args as ToolJsonObject, { signal });
  };

  return { tools, confirmToolCall };
}
```

### 5.4 三大典型场景一行接入示例

#### 场景一：CRM / 业务系统全栈接入（L2 `createWowViewApp` + 表单 + Wow 命令/查询/聚合 + 表单合流）

```tsx
import { createPrajnaChat } from '@linyi/prajna-chat-sdk';
import { toPrajnaClientTools } from '@linyi/saas-ui/assistant';
import {
  createWowCatalogProvider,
  createWowClientTools,
} from '@ahoo-wang/wow-client/tools';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '@ahoo-wang/wow-view-engine/tools';
import { ViewHost } from '@ahoo-wang/wow-view-engine/ui';
import { bindEntity, createWowViewApp } from '@ahoo-wang/wow-view-engine/ui/workbench';

export const viewToolRegistry = createViewToolRegistry();

export const viewApp = createWowViewApp({
  fetcher: crmFetcher,
  store: 'auto',
  entities: [
    bindEntity('crm.customer', {
      route: ({ id }) => `/customers/${id}`,
      detail: 'auto-state',
    }),
  ],
});

const crmServices = {
  crm: {
    fetcher: crmFetcher,
    // 浏览器业务应用主路径：注入构建期/静态裁剪版含 $defs 的 Manifest 子集，
    // 并置 allowManifestFetch: false，避免普通成员请求 GET /crm/wow/manifest 命中 CoSec 403/404。
    manifest: crmTrimmedManifest,
    allowManifestFetch: false,
  },
  analytics: {
    fetcher: analyticsFetcher,
    allowManifestFetch: false,
  },
} as const;

const wowCatalog = createWowCatalogProvider({
  services: crmServices,
  defaultService: 'crm',
  // 桥接 @linyi/saas-ui 的 useCan()，在目录发现阶段前置隐藏无权访问的聚合/命令/数据集/路由
  canAccess: crmCanAccess,
});

const bridge = toPrajnaClientTools([
  ...createWowClientTools({
    services: crmServices,
    defaultService: 'crm',
    profile: 'operator',
    canAccess: crmCanAccess,
    resolveDefinitionId: ({ context, name }) => `${context}.${name}`,
    commandPolicy: {
      enabled: true,
      allowedCommands: ['crm.customer.CreateCustomer', 'crm.followup.AddFollowUp'],
      allowDestructive: false,
      // 当页面已绑定该命令抽屉时，preferForm=true 自动打开并预填 CommandDrawer
      preferFormOpener: crmCommandFormOpener,
    },
  }),
  ...createViewEngineTools({
    registry: viewToolRegistry,
    catalogProvider: wowCatalog,
    profile: 'operator',
    submitPolicy: {
      enabled: true,
      allowedCommands: ['crm.customer.CreateCustomer', 'crm.customer.UpdateCustomer', 'crm.followup.AddFollowUp'],
      allowDestructive: false,
    },
    actionPolicy: {
      enabled: true,
      allowedActions: ['crm.customer:create', 'crm.customer:edit', 'crm.opportunity:move_stage'],
      allowDanger: false,
    },
    viewManagePolicy: {
      enabled: true,
      allowSavePersonal: true,
      allowSaveShared: false,
      allowPublishSystem: false,
      allowDelete: false,
    },
  }),
]);

export const chatHandle = createPrajnaChat({
  baseUrl: import.meta.env.VITE_PRAJNA_BASE_URL,
  channelId: import.meta.env.VITE_PRAJNA_CHANNEL_ID,
  accessToken: ({ refresh }) => authStore.getAccessToken({ refresh }),
  tools: bridge.tools,
  confirmToolCall: bridge.confirmToolCall,
  builtinTools: {
    page_fill: false,
    // CRM / operator 保留 page_present（零提交风险，适合销售新人引导式幻灯片演示）；
    // 强管控管理后台（如 prajna-ui）则显式关闭：page_present: false。
    destinations: appDestinations,
    navigate: (path) => router.navigate(path),
  },
});

// 应用根一行挂载：ViewHost 自动从 app 接入数据集/实体/本地存储，七大壳层零胶水注册
export function AppShell({ children }: { children: React.ReactNode }) {
  return (
    <ViewHost app={viewApp} router={viewRouter} rolePreset="analyst" toolRegistry={viewToolRegistry}>
      {children}
    </ViewHost>
  );
}
```

#### 场景二：数据洞察（`Wow Insights`）与 L1 轻量直连嵌入（`analyst` Profile，零业务写风险）

- **L2 数据洞察门户**：在 `ViewHost` 挂载 `createWowViewApp` + `DatasetWorkbench`（默认进入 `DatasetPlaza`）与 `DashboardWorkbench`，并将 `profile: 'analyst'` 传入 `createWowClientTools` 与 `createViewEngineTools`（不开启 `commandPolicy`/`submitPolicy`/`actionPolicy`），即可完整解锁数据广场发现、宽表指标解读、跨数据集实体下钻（`crossDatasetDrillConditions`）、问答即图表、看板跨宽表联动编排与本地视图包导出，全程零业务写风险。
- **L1 业务详情页零存储嵌入**：页面只需使用 `@ahoo-wang/wow-view-engine/ui/embed` 的 `<QuickAnalysis fetcher={fetcher} dataset="sales_overview" scope={{ customerId }} />` 或 `<QuickTable ... />`（位于 `<ViewHost toolRegistry={viewToolRegistry}>` 之内），零 `ViewStore` 配置即可自动注册为 `embed`（详情抽屉内为 `modal`）表面供 AI 感知、筛选、切图与导出。

#### 场景三：无头 Node / MCP Server / CLI 复用（零 React / 零 DOM）

在后端代理、管理台或开发者 MCP Server 中，只需单独引入 `@ahoo-wang/wow-client/tools` 并设 `includeCatalogTool: true`，即可获得 5 个协议级无头工具（`catalog_discover`、`wow_query`、`wow_aggregate`、`wow_command_execute`、`wow_service_route`），保留默认运行时 `GET /wow/manifest` 发现（`allowManifestFetch: true`），用约 30 行映射函数接到任意 MCP Server 或 CLI Agent。

---

## 6. 仓库工程落点清单、分期路线图与验收矩阵

### 6.1 双包工程触达清单（对齐 `10.0.0-rc.20` 工程门禁）

#### A. `@ahoo-wang/wow-client`（`typescript/wow-client/`）

| 类别 | 需触达文件 | 变更要点 |
|---|---|---|
| **共享纯类型契约** | `src/dsl/toolContract.ts`、`src/dsl.ts` | 仅新增带完整 JSDoc 与 `@experimental` 的 `export type`（`WowTool`、`ToolJsonValue`、`WowCatalogProvider`、`CommandFormOpener` 等），确保 `./dsl` 零运行时字节增量（165 名不变）、零 HTTP/Fetcher 污染 |
| **`./tools` 无头实现** | `src/tools/{index.ts, catalog.ts, query.ts, aggregate.ts, command.ts, route.ts, redact.ts, budget.ts, snapshots.ts, types.ts}` | 封装静态裁剪 `Manifest` 注入（`allowManifestFetch: false`）与运行时 `GET /wow/manifest` 缓存、`canAccess`（`WowCatalogAccessSubject`）最小暴露过滤、单服务/单项 403/404 局部降级（`degraded[]`）、`DatasetClient.open`/`fromEntry`、`DatasetActionsClient`、`QueryModelDescriptor` ETag 缓存、`textNumbersFromDescriptor`、`CommandClient.wait`（`aggregateId` + `WaitPlan`/`Hop` + `textNumbers`）、`ServiceRoutes.call` 4 参数、`./errors` 诊断辅助、安全分类、`preferForm` 合流（`resolvedMode` 冻结）与 `${turnId}#${callId}` 复合键 Anti-TOCTOU（LRU 16 + TTL 10 min 主回收）；全部顶层导出带完整 JSDoc 与 `@experimental` |
| **导出与打包门禁** | `package.json`（`exports["./tools"]` **ESM-only** `dist/tools.{d.ts,es.js}`）、`vite.config.ts`（`lib.entry.tools`，`formats: ['es']`）、`scripts/verify-package.mjs`（ESM-only 无 `.cjs`/`.d.cts`、Node `require(esm)` `Object.is` 检验、`SURFACE_LISTS["./tools"]`）、`scripts/api-report.mjs`（注册 `tools` 生成 `test/api/tools.api.md` 与 `symbols-tools.md`，校验零 `(undocumented)`）、`scripts/size-budget.json`（预计 `./tools` ≤ 12 KB）、`test/surface/tools.txt`、`test/publicSurface.test.ts`（覆盖 6 代码入口含 `./errors` 与 `./tools`）、`test/layerBoundaries.test.ts`、`eslint.config.js` | 严守 ESM-only、`preserveModules` tree-shaking、层边界隔离与 gzip-9 体积预算 |

#### B. `@ahoo-wang/wow-view-engine`（`typescript/wow-view-engine/`）

| 类别 | 需触达文件 | 变更要点 |
|---|---|---|
| **`./tools` 无头实现** | `src/tools/{index.ts, registry.ts, catalog.ts, lookupValues.ts, inspectView.ts, inspectAnalysis.ts, inspectDashboard.ts, queryView.ts, exploreView.ts, controlDashboard.ts, manageView.ts, inspectForm.ts, prefillForm.ts, submitForm.ts, runAction.ts, insights.ts, budget.ts, redact.ts, snapshots.ts, types.ts}` | 严格单文件 ≤ 500 行、单函数 ≤ 200 行、Apache 2.0 头、显式 `.js` 导入、`consistent-type-imports`、`no-floating-promises`、`no-console`；**仅从 `@ahoo-wang/wow-client/dsl` 导入协议类型**（不进 `allowedRootFiles`），零 React/DOM/HTTP；原生调用 `crossDatasetDrillConditions`、`sameEntityReference`、`localViewStore` 视图包与 `rc.20` 新符号 |
| **React / UI 桥接** | `src/react/toolRegistry.ts`、`src/react/index.ts`、`src/ui/ViewHost.tsx`、`src/ui/DataWorkbench.tsx`、`src/ui/DatasetWorkbench.tsx`、`src/ui/DashboardWorkbench.tsx`、`src/ui/EmbeddedView.tsx`、`src/ui/EmbeddedDashboard.tsx`、`src/ui/QuickAnalysis.tsx`、`src/ui/QuickTable.tsx`、`src/ui/workbench/RecordParts.tsx` | 注册 Hooks（严格遵守 React Compiler hygiene）、`ActionDialog`（含 `PendingAction.fieldOptions`）桥接、`ViewHost`（`app` + `toolRegistry`）级联透传、七大壳层自动注册（不改 `UI_ROOT` 文件清单、`./ui/embed` 保持零 `react-grid-layout`） |
| **架构与公开面门禁** | `package.json`（`exports["./tools"]` 第 9 JS 入口）、`vite.config.ts`、`tsconfig.headless.json`（加入 `src/tools`）、`test/architecture.test.ts`（`LAYERS`/`ALLOWED`/`HEADLESS`/`SELF_ENTRIES`/`HEADLESS_DEPENDENCIES[WOW]` 加入 `'tools'`）、`test/fixtures/exports.ts`、`test/publicSurface.test.ts`（`PRIMARY_ENTRIES` 互不相交、根入口锁定 70 值）、`scripts/verify-package.mjs`（`SURFACE_LISTS`、无 DOM 探针、`checkSizes`）、`scripts/size-budget.json`、`scripts/api-report.mjs`、`scripts/symbol-index.mjs`、`test/surface/tools.txt`、`test/api/tools.api.md`、`AGENTS.md`（`## Project Structure` 逐文件登记）、`test/docsReferences.test.ts`、`test/referenceSignatures.test.ts` | 所有门禁零退让：`pnpm lint:check`（`--max-warnings 0`）、`pnpm test`（覆盖率维持 statements ≥ 95%、branches ≥ 91%、functions ≥ 97%、lines ≥ 96%）、`pnpm test:docs`（含 `referenceSignatures.test.ts`）、`pnpm build`、`node .github/scripts/package-check.mjs`（publint + TS 6/7） |
| **包内设计文档** | `typescript/wow-view-engine/docs/design/tools.md`（随实现 PR 同步写入） | 因 `test/docsReferences.test.ts` 强制校验反引号标识符在源码中真实存在，故随源码实现同步落盘 |

### 6.2 分期演进路线图（P0 → P1 → P2 → P3）

```mermaid
flowchart LR
    M0["阶段 0: 共享契约与注册表底座<br/>wow-client/dsl 纯类型 WowTool<br/>wow-view-engine ViewToolRegistry<br/>React Hooks + ViewHost/七大壳层自动透传"] --> M1["阶段 1 (P0): 全局发现 + 视图/分析/数据洞察/协议只读<br/>catalog_discover (含 DatasetPlaza/metrics/actions)<br/>field_lookup_values / view_inspect / view_query<br/>wow_query / wow_aggregate (问答即图表)<br/>QuickAnalysis / QuickTable 自动注册 + toPrajnaClientTools"]
    M1 --> M2["阶段 2 (P1): 探索 + 跨数据集下钻 + 仪表盘 + 表单预填<br/>view_explore (下钻/crossDatasetDrillConditions/开图/CSV)<br/>dashboard_control (阅读+草稿编排+sameEntityReference)<br/>form_inspect / form_prefill + ActionDialog (fieldOptions)<br/>saas-ui 根治 #3/#4/#5"]
    M2 --> M3["阶段 3 (P2): 受控写闭环<br/>form_submit / view_run_action (含 datasetReferenceActions)<br/>view_manage (四档存储 + localViewStore 视图包)<br/>wow_command_execute (aggregateId + preferForm)<br/>wow_service_route (4 参数) + 下线 prajna-ui hack"]
    M3 --> M4["阶段 4 (P3): 开放生态与 L3 跨栈演进<br/>MCP Server 官方薄适配器与 CLI Agent 示例<br/>协同 D624 Stage 4: L3 wow-view-embed 跨 iframe 桥接<br/>企业级评审后按 D625 推进 @experimental 转正"]
```

- **阶段 1（P0，立即可用的只读、分析与数据洞察价值）**：优先打通 `catalog_discover`（融合 `DatasetPlaza`、`metrics`、`access`、`DatasetActionsClient`、`ViewStoreCapabilities`）、`field_lookup_values`、`view_inspect`（三态 + `QuickAnalysis`/`QuickTable`）、`view_query`（记录+分析）、`wow_query`、`wow_aggregate` 与 `dashboard_control` 阅读态，立即解决 CRM / 数据洞察列表查询、分析问答、看板筛选与 `disabledReason` 痛点。
- **阶段 2（P1，核心交互生产力）**：落地 `view_explore`（分析下钻、原生 `crossDatasetDrillConditions` 跨数据集实体下钻、即席开图、`to_dashboard`、CSV 导出）、`dashboard_control` 草稿编排（含 `sameEntityReference` 自动连线）、`form_inspect`、`form_prefill`（含 `ActionDialog` 动态 `fieldOptions`）与 `@linyi/saas-ui` #3/#4/#5 根治，关闭内置 `page_fill`，验收全控件识图填表与脏字段保护。
- **阶段 3（P2，受控写闭环）**：落地 `form_submit`、`view_run_action`（含原生 `datasetReferenceActions`）、`view_manage`（兼容四档存储与 `localViewStore` `exportBundle`/`importBundle`）、`wow_command_execute`（`aggregateId` + `Hop.queryable` + `preferForm: true` 合流）与 `wow_service_route`（4 参数 `ServiceRouteOptions`），全部默认 fail-closed，淘汰 `prajna-ui` 脆弱 DOM hack。
- **阶段 4（P3，开放生态与长期演进）**：沉淀 MCP Server 官方薄适配与 CLI Agent 示例；协同 [数据集、统一权限与数据洞察](2026-12-15-dataset-insights-design.md) Stage 4 推进 L3 `<wow-view>`（`@ahoo-wang/wow-view-embed`）的受控 `postMessage` 工具桥接；待全面企业级审查通过后按 D625 节奏统一摘除 `@experimental`。

### 6.3 验收测试矩阵

| 测试层次 | 核心用例与通过判据 |
|---|---|
| **无头协议工具测试（`wow-client/tools`）** | 1. 零 DOM/React 运行于纯 Node；ESM-only 输出无 `.cjs`/`.d.cts` 且通过 Node `require(esm)` `Object.is` 检查；全部顶层导出过 `api-report.mjs` JSDoc 校验；<br>2. 静态裁剪 `Manifest`（`$defs`）注入 + `allowManifestFetch: false` 零网络拉取验证、运行时 `GET /wow/manifest`、`DatasetClient.listTagged()`、`DatasetActionsClient.list()` 与 `QueryModelDescriptor` ETag 缓存生效，自动排除 `internal: true` 命令；`canAccess` 前置过滤聚合/命令/数据集/路由；单服务或单项 HTTP 403/404 优雅降级至 `degraded[]` 而不击穿 `catalog_discover(action: 'list')`；<br>3. `wow_query` 正确消费 `ListResult`、`DatasetClient.open`、`textNumbersFromDescriptor`、`StateReadOptions.minVersion` 与 `StateTrace.next`，对 `confidential` 字段脱敏、拒绝 `comparable: false` 筛选、拦截越界分页，Schema 层面无 `headers`/`targetScope`/`space` 入口；<br>4. `wow_aggregate` 消费 `AggregationResult`、经 `aggregation.query` 预检返回自纠错误、支持 `having` 精确文本数，并生成合规 `suggestedAnalysisConfig`；<br>5. `wow_command_execute` 正确传 `CommandRequest.aggregateId`、`textNumbers`、`WaitPlan`/`Hop.queryable()`、`If-Match` 乐观锁，经 `./errors` 识别 `CommandRejectedError`/`CommandFailedError`/`WowProblemError`，默认拒绝 `system`/`DELETE`/`LifecycleCommands`，验证 `preferForm: true` 的 `resolvedMode` 冻结与防漂移提权、Anti-TOCTOU 复合键 `${turnId}#${callId}` 跨回合防碰撞与有界 LRU(16)/TTL(10 min) 主回收；<br>6. `wow_service_route` 严格使用 4 参数 `ServiceRoutes.call(..., options: ServiceRouteOptions)` 与复合键 `${turnId}#${callId}` Anti-TOCTOU。 |
| **无头视图引擎测试（`wow-view-engine/tools`）** | 1. `tsconfig.headless.json` 编译通过，零 React/DOM/HTTP 导入，仅导入 `@ahoo-wang/wow-client/dsl`（`architecture.test.ts` 全绿，根入口维持 70 值导出）；<br>2. `view_inspect` 完整覆盖 `record`（`paged.reachable: number \| null` + `cursor` + `kanban` + `disabledReason` + `FieldDefinition.{description,duration,reference,sensitivity,exactNumbers}` + `access` + `refusedScopeFilter`）、`analysis`（`capability` + `approximateMetrics[].function` + `predefinedMetrics` + `fitCharts` + 结构化图表洞察且不冗余回传 `chart.points`）、`dashboard`（Tab/筛选/`PanelBinding.dashboardField`/`DestinationDashboard` 与 `panelId` 下钻），零 `\uE000...\uE001` 残留；<br>3. `view_query` 经 `validateDataConfig` 校验（含 `RecordSummary.function` 与小写 `SortDirectionName`），正确订阅 `runtime.subscribe` 等待同步 `void` 的 `apply()`/`page()` 及静默 `loadLane()`（`prevRequestId` + `prevResult`）落定，绝不修改 `scopeFilter`，脏视图切 `presetId` 走 `LeaveGuard` 返回 `blocked_dirty`；<br>4. `view_explore` 验证 `drillGroups`/`drillSpan`/`focusOn`/`splitBy`、原生 `crossDatasetDrillConditions`、即席 `open_ad_hoc`、`to_dashboard` 与遵循 `maxExportRows` 的 CSV 公式中和；<br>5. `dashboard_control` 验证阅读态绝不覆写 `fixed`/`HeldFilters` 且遵守 `DashboardFilterModes`，编排态支持 `sameEntityReference` 自动连线、`undo`/`redo`/`revert` 且 `EmbeddedDashboard` 拒绝编辑，同时对 `markdown` / `image` / `links` 内容面板强制拦截 `javascript:` / `vbscript:` / `data:text/html` / `data:image/svg+xml` 恶意 URL；<br>6. `view_manage`（`CreateInput.audience`、`addToDashboard(dashboardId, instanceId)`、`ViewRolePreset`/`ViewStoreCapabilities`、`localViewStore` `exportBundle`/`importBundle`、`WriteLedger`）/ `form_inspect` / `form_prefill` / `form_submit` / `view_run_action`（含 `datasetReferenceActions`）全部门禁、显式 `FormFieldDescriptor.sensitive: true` 优先于名称正则（覆盖中性命名字段如 `templateBody`）、脏字段保护、复合键 `${turnId}#${callId}` Anti-TOCTOU + LRU(16)/TTL(10 min) 主回收与 24 KB 软预算裁剪验证；<br>7. 覆盖率与文档测试全绿（`pnpm test` 达标、`pnpm test:docs` 含 `referenceSignatures.test.ts`、`agentsStructure.test.ts`、`verify-package.mjs`）。 |
| **React 与多表面路由测试** | 1. React 19 StrictMode 双重 mount/cleanup/remount 注册表幂等且无内存泄漏，通过 `React Compiler hygiene` 检查；<br>2. 主工作台 + 详情内嵌 `modal` + `<QuickAnalysis>`/`<QuickTable>` `embed` 并存时的角色优先级路由与平局 `ambiguous` 提示；<br>3. `<ViewHost app={viewApp} toolRegistry={registry}>` 自动透传数据集、实体绑定与本地存储，`DatasetWorkbench` 广场态与数据集态无缝衔接；<br>4. `DashboardWorkbench` 切换 Tab 后 `waiting` 面板保护与 `panelId` 寻址；<br>5. `ActionDialog`（`useRegisterPendingActionForm`）自动入栈、透传 `PendingAction.fieldOptions`、同步 `controller.confirm()` + `controller.stop()` 取消与 `isActionInputError` 字段错误映射。 |
| **跨仓库真机联调（`crm-ui` / `prajna-ui` / `Wow Insights`）** | 1. 在数据广场提问经营数据 → `catalog_discover` + `wow_aggregate` 回答准确数字，再调 `view_explore(open_ad_hoc)` 打开交互图表 → 跨数据集下钻关联订单明细 → 导出 CSV；<br>2. 客户/商品详情页 `<QuickAnalysis>` / `<QuickTable>` 零配置被 AI 感知与分析，严格锁定当前实体范围；<br>3. 仪表盘切换角色 Tab、设全局时间范围与交叉筛选，并草稿新增一个自动连线的趋势分析面板（不自动落库）；<br>4. 名片/合同识图填表 → `form_inspect` + `field_lookup_values` + `form_prefill` 一次填完所有 Base UI 控件，手工脏字段受保护，无闪屏无焦点抢夺；<br>5. 发起受控命令时 `preferForm: true` 自动冻结 `resolvedMode` 打开并预填 `CommandDrawer`，确认卡片弹出后手工改动字段再点允许 → Anti-TOCTOU 拦截；<br>6. 低权限成员越权查询/提交 → CoSec + `@Access` 返回 403/404，如实反馈无权限。 |

---

## 7. 不采用的方案（设计取舍）

### 7.1 不在 `wow-client` 或 `wow-view-engine` 中直接依赖第三方 AI / Chat / MCP SDK

- **否决理由**：`wow-view-engine/test/publicSurface.test.ts` 硬性限定外部类型仅允许 `react` 与 `@ahoo-wang/*`；直接绑定 `@linyi/prajna-chat-sdk` 或 MCP SDK 会污染开源核心依赖树并锁死消费形态。
- **取舍**：在 `@ahoo-wang/wow-client/dsl` 沉淀纯类型协议中立契约 `WowTool<Args>`，下游用约 60 行 `toPrajnaClientTools` 或 MCP 适配器零损对接。

### 7.2 不为每个领域命令、数据集、聚合或图表操作注册单独工具

- **否决理由**：真实业务系统常含几十个数据集与上百条领域命令，1:1 展开工具会瞬间突破 `prajna-chat-sdk` 的 **32 工具 / 64 KB 总声明**硬上限，且显著降低 LLM 工具选择准确率与缓存命中率。
- **取舍**：采用“渐进发现（`catalog_discover` + `field_lookup_values`）+ 多态执行（15 个高内聚工具）+ 四档场景 Profile”，在 56% 预算内完整覆盖从数据广场、看板到协议命令的全部能力。

### 7.3 不打破 `wow-view-engine/tools` 的 HTTP-free 边界去反向依赖 `wow-client` 主入口

- **否决理由**：`wow-view-engine` 的架构测试（`test/architecture.test.ts`）默认守住仅从 `@ahoo-wang/wow-client/dsl` 导入协议类型，使无头视图工具可在任意自定义数据源、测试内存源（`memorySource`）与离线环境中独立运行。若将 `src/tools` 加入 `allowedRootFiles` 并塞入 `CommandClient` / `Fetcher`，会破坏无头分层并引入冗余依赖。
- **取舍**：协议级工具归 `@ahoo-wang/wow-client/tools`，视图级工具归 `@ahoo-wang/wow-view-engine/tools`，共享纯类型放 `@ahoo-wang/wow-client/dsl`，通过 `WowCatalogProvider` 与 `CommandFormOpener` 端口组合，保持严格 DAG 无环。

### 7.4 不引入全局 `window.__WOW__` 单例或通用事件总线

- **否决理由**：全局单例破坏 SSR、无头单测隔离、微前端多实例共存与 React 19 StrictMode 生命周期确定性，也违背视图引擎“不做通用事件总线”的显式非目标。
- **取舍**：显式创建 `ViewToolRegistry` 实例，经 `<ViewHost app={viewApp} toolRegistry={registry}>` 的 React Context 向下透传。

### 7.5 不靠给 `page_fill` / `page_state` 打 DOM 补丁替代结构化工具，也不将 `CommandForm` 移入视图引擎

- **否决理由**：即便修补 `page_state` 读取按钮 `aria-describedby`（仍建议在 SDK 并行推进），DOM 仍无法读出 ECharts 分析配置、仪表盘绑定、虚拟滚动全量勾选、远程 300ms 异步 Combobox、`dirtyFields` 保护与 Anti-TOCTOU；同时 `wow-view-engine` 不应耦合 `react-hook-form` 或特定企业设计系统。
- **取舍**：`page_*` 负责通用页面读/高亮与视图引擎结构化工具互补；通过无头 `FormToolHandle` 端口实现依赖反转，由 `@linyi/saas-ui` 与引擎原生 `ActionDialog` 各自实现。

### 7.6 不允许 LLM 绕过 `Manifest` / 成员 JWT / CoSec / 确认门禁裸调接口或覆写租户作用域

- **否决理由**：模型输出具概率性与提示词注入风险，允许 LLM 传任意 URL/HTTP 头、`targetScope` 或默认无确认执行命令与删改共享视图，会直接击穿 [安全性统一讨论](2026-10-26-security-review-design.md) 与 [数据权限](2026-11-02-data-permission-design.md) 的默认拒绝安全模型。
- **取舍**：全链强制走当前登录成员的 CoSec `Fetcher`、入参禁用作用域与头覆写、所有 P2 写工具默认 fail-closed + 显式白名单 + 弹窗前预检 + 静态 `confirm: 'user'` + Anti-TOCTOU，并对已绑定表单的命令提供 `preferForm: true`（`resolvedMode` 冻结）合流通道交由人类复核。
