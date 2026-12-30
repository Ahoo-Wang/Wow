---
title: Wow Insights 与联邦数据集
description: 用 Wow Insights 为业务租户提供自助式数据消费门户，并用联邦数据集 BFF 将多个 Wow 服务的数据集聚合在同一域名下。
---

# Wow Insights 与联邦数据集

分析平台服务于两类截然不同的角色：**平台数据治理者**负责登记数仓表、审核敏感级别并发布 ClickHouse 视图；而各业务租户的**业务与分析人员**只需发现数据集、自由探索、搭建仪表盘，以及获取嵌入代码放进自己的业务应用。

Wow 将这两类职责拆成两个独立服务（10.0 中均处于孵化阶段），避免业务租户接触持有数仓建视图账号的治理服务：

| 服务 | 模块 | 面向人群 | 职责与状态 |
| --- | --- | --- | --- |
| **分析目录（Analytics Catalog）** | `platform/analytics/catalog` | 平台租户（`(platform)`）的分析师与审批人 | 来源治理、宽表定义、审批流、ClickHouse 视图 DDL（见[数据集与分析目录](./datasets)） |
| **数据洞察（Wow Insights）** | `platform/analytics/insights` | 业务租户的分析师、运营与产品团队 | **无独立数据库、无自有元数据、无自有权限表。** 仅组合联邦数据集 BFF、Insights 前端门户与视图存储中继 |

```mermaid
flowchart TB
    SvcA["订单服务<br>/wow/dataset"] --> BFF["联邦数据集 BFF<br>wow.bff.datasets.*"]
    SvcB["商品服务<br>/wow/dataset"] --> BFF
    Cat["分析目录<br>/wow/dataset"] --> BFF
    BFF --> SPA["Wow Insights 门户<br>数据广场 · 探索 · 仪表盘 · 嵌入中心"]
    SPA --> Relay["视图存储中继<br>wow.console.view-store.*"]
    Relay --> VS["视图存储服务<br>platform/view-store"]
```

## Wow Insights 提供哪些开箱即用的能力 {#what-business-users-get-in-wow-insights}

接入上游 Wow 服务后，Wow Insights（`platform/analytics/insights`）基于 `@ahoo-wang/wow-view-engine` 为每个业务租户提供四个即用页面：

- **数据广场（`/plaza`）** — 浏览并搜索当前登录用户在所有上游服务中可见的数据集，支持收藏与实时可用性提示。
- **数据探索（`/explore`）** — 直接在交互式[工作台](./workbench)中打开任意数据集：筛选、排序、汇总、切换图表、下钻原始记录，并保存个人或共享视图。
- **仪表盘（`/dashboards`）** — 将多个数据集的保存视图与即席分析组合到多标签页的 24 列网格中，并配置跨面板联动筛选。
- **嵌入中心（`/embed`）** — 选定数据集后实时预览（静态或交互、浅色或深色），并一键复制四种集成档位的 React 代码片段：
  - `<QuickAnalysis />` 与 `<QuickTable />`（`@ahoo-wang/wow-view-engine/ui/embed` + `embed.css`）——零 `ViewStore`、零 `instanceId`。
  - `<ViewHost>` 搭配 `<DataWorkbench />` 或 `<DatasetWorkbench />`（`@ahoo-wang/wow-view-engine/ui/workbench`）——基于 `createWowViewApp` 的完整工作台。

所有查询都会将登录用户的凭据转发给拥有该数据集的上游服务。租户隔离、行级 `AccessPolicy` 与 `@Sensitive` 脱敏完全由上游服务裁决，门户本身不重复实现权限逻辑。

## 联邦数据集 BFF（`wow.bff.datasets.*`） {#federated-dataset-bff}

真实系统的数据集通常分散在多处：各领域服务声明自己的本地数据集（`META-INF/wow/dataset/`），分析目录则发布跨服务宽表。浏览器不应维护十几个服务域名，也不该为每个服务单独处理跨域。

Wow Insights（`platform/analytics/insights/server`）内置**联邦数据集 BFF**，将多家上游的 `GET /wow/dataset` 合并为一份目录，并在同一个同源前缀下代理全部 `/wow/dataset/**` 请求：

```yaml
wow:
  bff:
    datasets:
      prefix: /api/datasets
      connect-timeout: 5s
      timeout: 30s
      upstreams:
        catalog: http://analytics-catalog-service:8080
        ordering: http://ordering-service:8080
        inventory: http://inventory-service:8080
```

BFF 的合并与转发规则：

- **统一目录（`GET /wow/dataset`）** — 并行拉取所有上游目录并合并，将每条记录的查询路径改写为 `{prefix}/{upstream}/wow/dataset/...`。使用 `DatasetClient.fromEntry(entry)` 或 `<QuickTable />` 的前端会自动沿该路径请求。
- **确定性优先级** — 若多家上游提供同名的 `<context>.<dataset>`，在成功应答的上游中，按 `wow.bff.datasets.upstreams` 配置顺序排在最前面的胜出。
- **诚实汇报部分故障** — 若某家上游不可达或超时，BFF 仍返回其余上游的数据集，同时在响应的 `missing` 数组中列出失败的上游名（且不附带 `ETag`，防止客户端缓存不完整的目录）。明确拒绝调用方（`401` / `403`）的上游不会写进 `missing`。若没有任何上游返回目录：所有上游都拒绝了调用方且其中有 `403` 时，BFF 返回 `403`；否则只要有上游返回 `401`，就返回 `401`，因为无论其他上游如何应答，调用方都得重新登录；其余情况返回 `503 wow.peer.unavailable`，既不伪装成空列表，也不拿一家的 `403` 替出故障的上游作答。
- **不破坏权限边界** — BFF 不自行鉴权，把调用方凭据转发给上游裁决。请求头只按固定清单转发：客户端可发送的 `Wow-` 请求头、`Authorization`、`CoSec-Device-Id`、`CoSec-Space-Id`、`CoSec-Request-Id`、`Accept`、`Content-Type`、`If-None-Match`、`Last-Event-ID`、`traceparent` 与 `tracestate`。其他请求头（如 `Cookie`、`X-Real-IP`、`X-Original-URL`）一律不会到达上游，因此上游无法凭 cookie 认证门户的调用方。门户 BFF 与视图存储中继共用 `platform/console-relay`，默认剥离本服务不信任的 `CoSec-Identity` 请求头。两个中继都会流式转发 `POST`/`PUT`/`PATCH` 请求体与上游响应；显式声明请求体的 `DELETE` 请求上限为 256 KiB（超出返回 `413`）。

全部 BFF 配置项见[模块配置项](../reference/module-configuration#wow-bff-datasets)。

## 通过 `console-relay` 持久化视图 {#persisting-views-with-console-relay}

默认情况下（`wow.console.view-store.enabled: false`），Wow Insights（以及运维控制台和分析目录控制台）保存的视图与仪表盘留在浏览器 `localStorage` 中。如需跨浏览器、跨成员共享视图、仪表盘、偏好与租户级数据集措辞，配置 `wow.console.view-store.*` 接入 `platform/view-store`：

```yaml
wow:
  console:
    view-store:
      enabled: true
      # 方案 A：启用服务端中继，转发到内部视图存储服务
      upstream-url: http://view-store-service:8080
      timeout: 15s
      # 方案 B：留空 upstream-url，由网关将 /view-store/** 挂在同一域名下
      # base-path: /api
```

- Insights 前端在启动时从 `GET /console-config.json` 读取该配置。门户前方的网关须允许匿名访问 `GET /console-config.json`：除 `404` 外的任何读取失败都会阻止控制台启动。
- 设置 `upstream-url` 会启用 `platform/console-relay`，同源代理 `/view-store/**` 到 `view-store-service`，无需将视图存储直接暴露给浏览器。
- 若网关已将 `/view-store/**` 路由在同一域名下，留空 `upstream-url` 并按需配置 `base-path` 即可。

全部中继配置项见[模块配置项](../reference/module-configuration)。

## 部署 Wow Insights {#deploy-wow-insights}

`platform/analytics/insights/server` 是无状态的 Spring Boot WebFlux 服务，发行包的 `ui/` 目录内嵌了 Insights 前端静态资源：

1. 先构建前端（`pnpm --filter 'wow-analytics-insights-console...' build`），再构建服务端发行包（`:analytics-insights-server:installDist` 或其容器镜像）。
2. 在 `wow.bff.datasets.upstreams.*` 中配置各领域服务与分析目录的内部地址，按需配置 `wow.console.view-store.*` 开启共享视图存储。
3. 启用 `cosec` Spring Profile（`wow.cosec.mode: gateway`）并部署在 CoSec 网关之后，由网关验签并传入调用方身份。
4. 通过 CoSec 网关路由打开门户，并使用 CoSec 签发的访问令牌登录（同浏览器中已由 CoSec 单点登录写入的令牌也会自动生效）。每个读取数据集的页面都需要已登录的调用方（仅靠 Cookie 鉴权的网关配置会停在登录表单且无法跳过）；令牌过期或被拒绝（`401`）时，门户会退出登录并回到登录表单说明原因。保存在浏览器中的视图与看板按租户和用户隔离（此前候选版本保存在未分用户的 `wow-insights` 键下的本地看板不再沿用）。

## 接下来读什么 {#where-to-go-next}

| 目标 | 阅读 |
| --- | --- |
| 在 ClickHouse 上定义、审核并发布跨服务宽表 | [数据集与分析目录](./datasets) |
| 在自己的 React 应用中嵌入 `<QuickTable />` 或 `<QuickAnalysis />` | [视图引擎核心概念](../typescript/view-engine/) |
| 部署与使用分析目录治理台 | [分析目录控制台](../operate/analytics-catalog-console) |
| 将保存的视图接入 `platform/view-store` | [保存的视图](../typescript/view-engine/storage) |
