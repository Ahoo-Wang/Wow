---
title: 数据目录控制台
description: 部署分析目录的控制台，让数据负责人登录，并用它审查数据源、发布数据集、审批需要审批的变更，以及对数据集的行执行操作。
---

# 数据目录控制台

分析目录（控制台中名为「Wow 数据目录」）是分析平台的控制面：它把仓库中的表当作数据源，把数据集定义为基于它们的宽表，并把数据集的每个版本发布为一个 ClickHouse 视图，由它的节点和订阅它的服务提供（[平台服务](../migrate/platform#dataset-registry-→-analytics-catalog)）。它的控制台是数据负责人做这些工作的地方：审查数据源、起草与发布数据集、审批需要审批的变更，以及读取每个已提供数据集的数据行。本页说明控制台怎样协作、怎样部署、谁能做什么，以及怎样使用它。分析目录还在孵化中：每次发布都带上它服务端的镜像，但它的模块不作为 Maven 制品发布。

## 它们怎样协作 {#how-it-fits-together}

- **由目录提供控制台。** 控制台是一个单页应用，由目录服务从其发行包的 `ui/` 文件夹以静态文件提供。浏览器只与目录通信：目录自己的路由（`/analytics-catalog/…`），以及它的数据集路由（`/wow/dataset/…`）。
- **目录决定，控制台只是提供。** 每个变更都是目录的一条命令，由目录授权并检查。控制台先读取目录的设置（见下文），只提供这个目录支持的操作，并说明某个操作为什么不可用；它从不允许目录不允许的事。
- **数据集的行属于数据面。** 控制台像任何读取者一样，经节点的查询策略读取它们：每个调用者读取自己租户、所有者与空间的行，每个值按其数据源的说明脱敏。读取数据行不需要任何目录角色。
- **对某一行的操作发往拥有该聚合的服务。** 行的引用字段存放着一个聚合的 ID；控制台提供该聚合的命令，目录以数据负责人的名义把选中的命令转发给它的所属服务，由那个服务而不是目录来授权。那个服务的内部命令（`@InternalCommand`）既不提供也不转发：直接调用它在该服务的公开端口上是 `404`，目录以 `wow.command.unhandled` 拒绝它。目录只经由其 Manifest 描述的对端客户端到达一个上下文（`wow.peers.<context>`，带 `contract: manifest`，并用 `mode: user` 发送数据负责人自己的凭证）；没有这样客户端的上下文不提供操作。目录按 `wow.peer.mode`（默认 `service`）读取所属服务的 Manifest，与 Kotlin 对端一样：从该服务的内部端口读取（`wow.peers.<context>.url`，或对端的 DNS 发现），所以所属服务无需在公开端口上多提供任何东西，公开端口的 Manifest 是关闭的（`wow.http.manifest.enabled`）；设置 `wow.peer.mode: user` 时，目录从公开端口读取，所属服务就要设置 `wow.http.manifest.enabled: true`。`wow-service` chart 的内部 NetworkPolicy 允许 release 所在命名空间中同一平台的 Pod 访问；位于其他命名空间的目录，需要每个所属服务的 release 把目录的 Pod 加入 `networkPolicy.internal.from`（一个 `namespaceSelector` 和一个按其标签选择的 `podSelector`）。

## 部署 {#deploy-it}

[`deploy/analytics-catalog`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/analytics-catalog) 里是它用于 Wow chart 的 values，两个节点，基于 MongoDB（或用 `values-postgres.yaml` 改用 PostgreSQL），沿用与 eShop 服务相同的选择（[Kubernetes](./kubernetes)）：

1. 先构建控制台，再构建服务端的发行包（它会把控制台的构建复制进 `ui/` 文件夹），然后构建镜像。
2. 提供 MongoDB，以及各服务的 Sink 写入的 ClickHouse 仓库。目录不在 ClickHouse 中建表；它的账户需要在数据集的库 `wow_datasets` 上拥有 `CREATE DATABASE`、`CREATE VIEW` 与 `DROP VIEW` 权限，以及对视图读取的源表的 `SELECT` 权限。在它读取的每个库中，能建表或改表的账户可以造一张 `wow_catalog`，让其中的行写上任何写入者：目录会拒绝 `writer` 不是 `MATERIALIZED currentUser()`、引擎不是 `ReplacingMergeTree` 的 `wow_catalog`，但一次 `ALTER` 可以把普通的 `writer` 改成物化列，而已插入的行保持原值。只把这些库上的 `CREATE TABLE` 和 `ALTER` 权限授予你当作写入者信任的账户（`wow.analytics.catalog.trusted-writers`）。`wow_catalog` 上的 `INSERT` 权限同样意味着信任，只属于各 Sink 的账户。目录在启动时以及此后每五分钟检查哪些配置的库已有 `wow_catalog` 表；一旦至少有一个库建出了该表，就读取服务器的授权，若有 `trusted-writers` 之外的账户持有这张表的 `INSERT` 权限（经由角色持有的也算），就在日志中警告并列出这些账户；它不会因此拒绝任何东西，设置 `wow.analytics.catalog.watch.enabled: false` 时也照常查看。管理员账户的这项权限也应收回：`REVOKE INSERT ON <db>.wow_catalog FROM <account>`。为此它的账户需要 `system.grants` 与 `system.role_grants` 的 `SELECT` 权限（`GRANT SELECT ON system.grants TO <account>` 与 `GRANT SELECT ON system.role_grants TO <account>`）：没有这些权限时**什么都不检查**，日志会在已有 `wow_catalog` 表后说明一次。若授权或收回所用的名字是这张表或其所在库名字的开头部分，它可能是通配授权，而服务器的列表看不出来：这样的账户会单独列出。在集群上只读取目录所连接的那台服务器；没有受信任的写入者时，没有什么需要检查。
3. 以 `cosec` profile 运行节点，放在 CoSec 网关之后：网关验证每个数据负责人的访问令牌，并转发它验证过的身份（`CoSec-Identity`），服务读取这个身份，自己不持有任何密钥。服务信任这个请求头，所以只有网关能到达它的 HTTP 端口；清单中的网络策略就是这样设置的（[保护部署](./security#put-the-gateway-in-front)）。

控制台使用 hash 路由（`/#/sources`、`/#/datasets`），所以服务端不需要为它的页面设置回退。

## 谁能做什么 {#who-may-do-what}

数据负责人粘贴一个 CoSec 访问令牌登录控制台，控制台在每个请求中带上它（`Authorization: Bearer`）。网关在令牌签发给的应用（它的 `aud`）中决定请求；路由指明了应用（`cosec-app-id`）时，只接受这个应用的令牌：没有请求头指明应用，控制台也不发送 `CoSec-App-Id`，CoSec 8 本就不读取它。被网关或服务拒绝的令牌（401）会让控制台退出登录，登录页说明原因：已过期，或被拒绝。目录的调用者属于平台租户，没有所有者；目录从身份中读取它们的角色：

| 角色 | 可以 |
| --- | --- |
| `analytics.catalog.viewer` | 查看数据源与数据集 |
| `analytics.catalog.editor` | 分析师的工作：起草、修订数据源并审查它们的保护；起草、修订、发布、回滚与下线数据集 |
| `analytics.catalog.approver` | 把数据源标记为已审查；审批降低的保护；审批数据源供数据集使用；批准或拒绝发布 |
| `analytics.catalog.admin` | 编辑者能做的一切，以及把数据源标记为已审查 |

- **查看目录**需要这四个角色之一。四个都没有的调用者什么也读不到：它对数据源与数据集的查询以 403 `wow.auth.forbidden` 拒绝，控制台会说明。这保护的是控制面，即定义、列、保护与血缘，而不是数据集的行。
- **这四个是平台角色。** 它们只对平台租户 `(platform)` 的主体有效：别的租户的主体持有其中一个时，它的每个请求都答 403 `wow.auth.forbidden`，并说明这条规则（[平台角色](./security#platform-roles)）。在 `(platform)` 中签发目录的账号。
- **目录自己的命令是内部命令**（[只在内部受理的命令](../guide/aggregates#keep-a-command-internal)）：同步数据源（`SyncSource`）、重新编译数据集（`RecompileDataset`）、删除已下线数据集的视图（`DropDatasetViews`）。它们由目录的监视器、数据源变化或数据集发布后的重新编译和下线时安排的定时发送，公开端口对它们的路由答 `404`，对管理员也一样。监视器每隔 `wow.analytics.catalog.refresh-interval`（30 秒）同步清单有变化的每张表，节点启动时同步每张表，也同步目录持有数据源、而仓库已不再列出的每张表（目录停机期间被删除的表此时标记为缺失），所以要手动同步整个目录，就重启一个节点。
- **审批只属于审批者。** 管理员不能审批降低的保护、数据源或发布：这些是特权审查，与管理目录的人分开。
- **由 CoSec 决定时**（`wow.cosec.authorizer.enabled: true`），它的策略决定每条命令，目录的角色什么也不决定。控制台无法预先读取策略，所以仍按上表的角色提供操作：调用者的令牌没有写明所需角色时，操作以禁用状态提供，并写明该角色。策略允许的人也要授予文档所列的角色，或者通过 API 发送命令。策略拒绝的命令以服务的回答 `wow.auth.forbidden` 返回。

## 审批 {#approvals}

两个开关决定什么需要审批者，默认都关闭：

| 设置 | 开启时 |
| --- | --- |
| `wow.analytics.catalog.require-source-approval` | 数据集只读取审批者已审批供数据集使用的数据源，而不只是已审查或已采纳的 |
| `wow.analytics.catalog.require-publication-approval` | 每次发布都要等审批者批准，查询才读取它 |

有些变更不论开关如何都需要审批者：

- **读取敏感值却不是放入为其脱敏的列、以不带访问策略的方式关联源（`REFERENCE_ONLY`）、或降低保护的发布**要等审批者批准；数据集的详情会说明它为什么在等待。
- **Wow 表的值降低保护**（其 `wow_catalog` 行现在要求如此）只有在审批者接受后才生效。除此之外，Wow 表的保护只能收紧。
- **分析师的数据源变为已审查**只能由审批者（或管理员）完成，前提是已声明它的租户列（或它是共享维度），并且每个字符串列的保护都已审查。

**决定只对读到的那条记录有效。** 对数据源或数据集的每个操作和每次编辑都带着作出决定时那条记录的版本；审批降低的保护时，只点名那条记录当时待审批的值。记录在此期间变了（编辑者请求发布另一份定义，数仓又降低了另一个值），目录以冲突拒绝该命令，控制台重新读取记录：查看后再作决定。确认框说明决定的是什么：审批降低保护的是哪些值，以及请求的发布为什么需要审批。

等待中的发布在「待审批」里，审批者批准它（这会编译并发布它）或拒绝它。被拒绝或等待中的发布不会改变查询读取的内容：正在提供的版本继续提供。

## 它读取的设置 {#the-settings-it-reads}

`GET /analytics-catalog/settings` 回答控制台需要知道的这个目录的情况，任何调用者读到的都一样：

```json
{
  "connection": "default",
  "requireSourceApproval": false,
  "requirePublicationApproval": false,
  "rolesDecide": true
}
```

- `connection` 是数据源 ID 开头的仓库连接（`<connection>:<database>:<table>`），即 `wow.analytics.catalog.connection`。控制台起草数据源时使用它，除非另外输入一个。
- `requireSourceApproval` 与 `requirePublicationApproval` 就是上面的两个开关。只有第一个开启时，控制台才为数据源显示「待审批」；第二个开启时，控制台在发布前就说明每次发布都要等待审批。
- `rolesDecide` 表示命令是否由目录的角色决定：没有 CoSec 的授权器时为 true，由 CoSec 的策略决定时为 false。两种情况下，调用者的令牌没有写明所需角色的操作与编辑表单都以禁用状态提供，并写明需要的角色；记录本身不允许的操作也以禁用状态提供，并说明原因。共享视图或仪表盘、为数据集的字段改写名称需要 `view-store.shared-writer`，写入系统视图需要 `view-store.system-writer`。

控制台在调用者确定之后读取一次这些设置。

## 使用控制台 {#work-with-the-console}

- **数据源**（首页）。仓库中的表与视图：「全部」、「待审查」（草稿）、「待审批」（仅当数据源需要审批时）、「Wow 表」、「分析师的表」、「表已不在」与「按状态统计」。数据源的详情显示它的连接、表、状态与作用域、Wow 表的 `wow_catalog` 行、待审批的降低保护（同时列出当前生效的保护与降低后的保护），以及被拒绝的目录行。对分析师的表，它编辑作用域（租户、所有者与空间列，或共享维度）与引用（`列=上下文.聚合`）；对每个数据源，它编辑各列的保护。它的操作：标记已审查、审批供数据集使用、审批降低的保护。
- **数据集。** 「全部」、「需要修订」（并显示每个是否仍在提供它已发布的版本）、「待审批」、「已发布」、「草稿」、「已下线」与「按状态统计」。数据集的详情说明它为什么需要修订或审批，编辑它的定义（JSON，错误按行与列指出）与标题，并列出已发布的版本，正在提供的排在最前，每个都带有它的视图、数据源、字段与 DDL。它的操作：发布、批准或拒绝发布、回滚到更早的版本（不能是正在提供的版本，也不能是从未发布的版本）、下线。
- **数据行。** 一个已提供数据集的行，与它的任何读取者读到的一样。引用字段提供它所存 ID 的聚合的命令，每个都带有其请求体的表单；请求体的计算属性由它的服务计算、从不读取，表单中没有它的字段。整数 ID 按其数字文本读取和发送，所以超过 2^53 的 ID 也会到达它自己的聚合；行中这样的 ID 若已是被舍入的数字，则不提供操作，并说明原因。没有数据集查询后端的节点（例如以内存后端本地运行时）不提供数据集，页面会说明。
- **仪表盘。** 由面板并排组成，每个面板是任一已提供数据集的视图。默认情况下（`wow.console.view-store.enabled: false`），保存的视图与仪表盘只留在这个浏览器里：别人看不到。在目录服务上开启 `wow.console.view-store.enabled: true`，即可改为在 `view-store-service` 中保存视图、偏好与数据集措辞（见下文）。
- **起草。** 按连接、库与表把分析师的表起草为数据源，以及从定义起草数据集；起草后各自在自己的页面打开，在那里审查与发布。

每个操作都要求确认，可以作用于一条记录或一组选中的记录，等待记录的快照（`Wow-Wait: snapshot`），并报告结果。拒绝以服务的原话和错误码说明：`analytics.catalog.incomplete`、`analytics.catalog.definition-invalid`、`wow.auth.forbidden` 等。列表每 15 秒以及每次操作之后重新读取：目录不推送它的快照变更。

控制台支持英文与中文，按浏览器语言中它支持的第一个选择，直到右上角的菜单另选一种。

要在不同浏览器之间通过 `view-store-service` 共享保存的视图、偏好与数据集措辞，请在目录服务上设置 `wow.console.view-store.enabled: true`（浏览器从 `GET /console-config.json` 读取该配置）：既可以通过网关将 `/view-store/**`（可选地挂在同源前缀 `wow.console.view-store.base-path` 下）路由到 `view-store-service`，也可以设置 `wow.console.view-store.upstream-url` 开启服务端 `/view-store/**` 转发（超时由 `wow.console.view-store.timeout` 控制，默认 15 秒）。

## 本地运行 {#run-it-locally}

不使用 `cosec` profile 时，以开发 profile（`dev`）运行的目录节点从请求头而不是 CoSec 读取调用者：`Wow-User`、`Wow-Tenant` 与 `Wow-Roles`。控制台的登录页可以指定这样的调用者，并保存在这个浏览器里。部署会拒绝以这种方式给出的调用者，控制台随即退出登录并说明原因。构建控制台、让它对接本地目录运行，以及运行其端到端测试的命令，见控制台的 [README](https://github.com/Ahoo-Wang/Wow/tree/main/platform/analytics/catalog/console)。
