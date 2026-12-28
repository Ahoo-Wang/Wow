# 11 平台的服务

分析目录、数据洞察、视图存储与运维四个平台服务的职责、控制台与中继边界及取舍。数据集与宽表怎样定义、发布与查询见[数据集](11-datasets-and-platform.md)，AI 助手的工具见[AI 工具](11-ai-tools.md)。

## 平台的服务

它们是 Wow 应用，只依赖公开模块，见[模块](06-modules.md)。视图引擎是库：有数据集的查询接口就能嵌进应用，不必先部署下列服务。

| 服务 | 给谁 | 管什么 |
|---|---|---|
| 分析目录 `platform/analytics/catalog` | 平台租户的分析师与审批人 | 宽表的生产：登记来源、审保护、定义、发布 |
| 数据洞察 `platform/analytics/insights` | 业务租户的用户 | 宽表的消费：找宽表、探索、看板、取嵌入代码 |
| 视图存储 `platform/view-store` | 用视图引擎的应用 | 个人、共享与系统视图，偏好，数据集的措辞，见[它的设计](../../typescript/wow-view-engine/docs/design/view-store-backend.md) |
| 运维 `platform/ops` | 平台的运维人员 | 汇总各服务停放的条目，把处理发回拥有它的服务，见[订阅](04-subscriptions.md)；各上下文的拓扑 |

三座控制台共用 `platform/console-kit` 与 `platform/console-relay` 视图中继（未接存浏览器）。视图中继与数据洞察的 BFF 走同一个中继：只转用户凭据不判权，内部 `Wow-` 头 403，客户端不发的 `Wow-` 头与矩阵参数 400，应答均附安全头，默认不转不信的 `CoSec-Identity`。

## 为什么这样

### 分析目录与数据洞察是两个服务

目录持数仓建删视图账号且治理命令仅收平台角色；洞察面向业务租户，无库无元数据权限，数据集与权限取自上游服务、视图存视图存储。

- 没取：一个控制台、两种视角：业务用户进了持有数仓账号的服务，各租户的视图也只能寄在平台治理台
- 守住：`AnalyticsInsightsServerTest`
- 来历：D623

### 框架不提供数据集行上的动作

通用动作接口须先定发送授权（目标限可见行、租户限本人）；现由应用视图声明并用自有命令客户端发给属主服务判定。目录控制台的 `DatasetReferenceActions` 仅转发属主 Manifest 命令，不属框架。

- 没取：留着路由与客户端调用等宿主接通（做过，无宿主接过，已删）：发送的授权没有设计，接通也不能用
- 来历：D647 #9770

### 运维从各服务拉取 Manifest，不让服务启动时推送

运维服务的拓扑由运维节点按 `wow.peers.<context>`（`contract: manifest` 加内部端口 `url`）每五分钟拉取各对端 `GET /wow/manifest`（失败每分钟重试），加上自身持有的 Manifest，再发进程内 `SyncTopology` 记录。拉取失败保留旧拓扑，健康项 `opsTopology` 报 `DEGRADED` 并列出失败上下文，只读路由 `GET /ops/topology-reads` 给出本节点内存里的最近成功时间与失败码；重启后首次拉取前时间未知，多副本答案可不同，不落库。对端滚动更新期间两次拉取落在新旧副本上会多几条事件。

- 没取：服务用运维客户端在启动时推送（运维成了每个服务的对端，否则又得手写命令体）；经运维命令主题发（不是每个服务都有 Kafka）
- 守住：`OpsTopologyTest` `TopologyReaderTest` `TopologyContextsTest`
- 来历：#10487
