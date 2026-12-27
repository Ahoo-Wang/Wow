---
title: 配置服务
description: "服务的配置怎样生效：Spring Boot 的配置来源与宽松命名、map 的键、时长、哪些必须在各节点间一致、开发环境的默认值，以及发现拼错键的检查。"
outline: deep
---

# 配置服务

Wow 服务采用标准的 Spring Boot 配置方式（`application.yaml`、profile、环境变量与命令行参数），所有框架项位于 `wow` 前缀下。**绝大多数键已自带生产安全默认值**；而且与普通 Spring Boot 不同，Wow 会在启动期对任何未知的 `wow.*` 键、不存在的订阅/聚合名或缺失的持久化存储**快速失败**，防止拼写错误悄无声息地回退到默认值。完整键清单见[配置项](../reference/configuration)。

## 生产最小配置

大多数生产服务只需指定数据库、锁定 DDL 校验、在首次上线前定好 `wow.log.partitions`、按需接入 Kafka，并开启 CoSec 网关模式：

```yaml
spring:
  application:
    name: ordering-service
  datasource:
    url: jdbc:postgresql://postgres:5432/ordering
    username: ordering
    password: ${SPRING_DATASOURCE_PASSWORD}
server:
  request:
    header:
      forwarded:
        strategy: web-server
wow:
  ddl: validate
  log:
    partitions: 64
  kafka:
    bootstrap-servers: kafka:9092
    ddl: validate
  cosec:
    mode: gateway
```

其余大多数参数——状态缓存大小、自适应查询并发上限、内部端口绑定地址、对等节点 DNS 发现与快照落盘位置——都会由节点[自动推导](#what-wow-derives)。

## 值从哪里来 {#where-the-values-come-from}

宿主读取 Spring Boot 的环境，所以 Spring Boot 认识的每种来源都有效，并按它的优先级生效：命令行参数优先于环境变量，环境变量优先于 profile 专属的文件，后者又优先于 `application.yaml`。名字按宽松规则绑定：`wow.log.max-poll-interval`、`wow.log.maxPollInterval` 和环境变量 `WOW_LOG_MAXPOLLINTERVAL` 是同一个键。

不要把密钥写进文件。部署时由它的密钥存储把每个密钥设成环境变量，例如数据库密码 `SPRING_DATASOURCE_PASSWORD`，eShop 的 Kubernetes 清单从一个 Secret 取得它。

## 怎样写值 {#write-the-values}

| 值 | 写法 |
| --- | --- |
| 时长 | `500ms`、`30s`、`5m`，或 ISO-8601 的 `PT30S` |
| 列表 | YAML 列表，或者来自环境变量的逗号分隔字符串：`WOW_HTTP_REQUESTFACTS=X-Region,X-Channel` |
| 包含点的 map 的键 | 放在方括号里：`wow.aggregates.[eshop-ordering.order].tenant`、`wow.subscriptions.[eshop-ordering.OrderSummaryProjection.onEvent].start` |

在 YAML 中，给带方括号的键加上引号，让方括号保留为键的一部分：

```yaml
wow:
  subscriptions:
    "[eshop-ordering.ShipmentNotifier.onOrderShipped]":
      retry:
        max-attempts: 8
```

## 名字会被检查 {#names-are-checked}

对于与它所提供的任何东西都不匹配的名字，宿主不会忽略，而是拒绝启动：`wow.subscriptions` 下没有对应处理函数的订阅、`wow.aggregates` 下节点不提供的聚合类型、`wow.contexts` 下不在任何类路径上的上下文、没有任何东西提供的 ID 生成器。

会启动却什么也不做的设置同样拒绝启动：`wow.http.errors` 中框架不会回答的 `wow.` 下的错误码，`wow.http.request-facts` 中的标准请求事实（`app_id`、`user_agent`、`remote_ip`），不是上下文名称的 `wow.ops.publish.context`，对只有 `TENANT` 任务使用的名字设置的 `wow.schedules.<name>.enabled: false`，高于 `ceiling` 的自适应查询 `floor`，高于主题创建时 `replication-factor` 的 Kafka `min-insync-replicas`。`wow.http.errors` 中应用自己的错误码，若服务的 Manifest 和类路径上的对等方契约都没有声明它，则以一条警告启动：它仍可能是对的，比如没有 `@ErrorCode` 声明的领域拒绝错误码、`ProblemMapper` 的错误码，或契约不在类路径上的对等方的错误码。

这类失败，以及宿主无法据以启动的其他取值，都是 `WowConfigurationException`。Spring Boot 在日志末尾把它报告为一份失败分析，而不是一堆 Bean 创建错误：哪里不对、哪个键及其取值、该怎么改。

## 配置键级别 {#key-levels}

[配置项](../reference/configuration)与[模块配置项](../reference/module-configuration)中的每个 `wow.*` 键在 10.x 内都属于以下三个兼容级别之一：

| 级别 | 10.x 内的承诺 |
| --- | --- |
| **承诺** | 整个 10.x 内保持名称、含义与默认值不变（除非安全修复或缺陷修复在发布说明中明确记载变更）。涵盖指定位置、身份、凭据或持久化值的键、运维决定的开关与策略，以及调用方、处理函数或停机 Pod 会感知的界限。 |
| **调优** | 内部性能、轮询、批处理或队列容量参数。10.x 次版本可改名、移除或更改其默认值，并在发布说明中列出每一项改动。移除调优键的次版本在启动时仅记录告警而不拒绝启动，因此同一份配置文件在滚动升级期间仍可同时启动相邻的两个次版本。 |
| **实验性** | 归属于在 10.0 以实验性或孵化状态发布的特性或模块（如 `wow-cosec`、基于文件的数据集定义或分析目录）。在去掉实验性标记之前，10.x 次版本可改名、移除或更改其默认值，并在发布说明中列出每一项改动。移除实验性键的次版本会将其登记为已退役，在启动时仅记录告警而不拒绝启动，因此同一份配置文件在滚动升级期间仍可同时启动相邻的两个次版本。 |

## 键会被检查 {#keys-are-checked}

Spring 会忽略没有属性绑定的键，所以拼错的键会一声不响地保留默认值。宿主在启动时，按它随后绑定的方式，绑定类路径上配置元数据里的每个 `wow.*` 键和提供者声明的每个选项；`wow` 之下这次绑定没有读到的键都会阻止启动，无论键的根怎样书写：Spring 把 `Wow.cluster.forward-timeout` 读作 `wow.cluster.forward-timeout`，所以 `Wow.cluster.forward-timout` 和 `wow.cluster.forward-timout` 一样会被拒绝。Spring 读到 `wow` 之外的键（`wowza.region`）不受检查，根本身拼错的键（`wwo.cluster.forward-timeout`）也不受检查：Spring 不把它读作 Wow 的键，检查也无法把它和其他库的键区分开。在 `wow` 之下：

- 未知的键会阻止启动，并指明它；它所属的模块不在类路径上时给出那个模块；消息还指向迁移指南的配置页，那里列出更早版本的键对应的现在的键。
- 一个按单值读取的键之下的键是未知的。`wow.kafka.bootstrap-servers` 是一个逗号分隔的字符串，所以 `wow.kafka.bootstrap-servers[0]` 会被拒绝，而不是让 Kafka 处于未配置状态。
- 在设置的映射之下（`wow.aggregates`、`wow.stores`、`wow.subscriptions`、`wow.schedules`、`wow.callers`、`wow.peers`、`wow.http.errors`），每一项自己的键会一直检查到叶子：否则拼错的 `commands` 会让一个服务可以调用每条领域命令。store 的设置只在有 `type` 的 store 之下才会被读取。
- 留空的键（文件里的 `wow.cluster.forward-timeout:`、`WOW_WAIT_MAXTIMEOUT=`、`wow.ddl: ${DDL:}`）算作已读取，使用它的默认值。
- 设置映射中被写成空值的一项（`wow.callers` 之下的 `basket: {}`，或冒号后什么也没写的 `basket:`）会按默认设置绑定，Spring 随后不再从任何来源读取这一项之下的键：与它并存的 `WOW_CALLERS_BASKET_COMMANDS_0` 会被丢掉。这样的键会在 `Wow configuration keys under an entry given an empty value` 下阻止启动，指明这一项以及给它空值的属性源；这一项读取它之后，才会检查它的拼写。键能写出这一项的名字时，删除这个空值：其他来源在这一项之下给出的键随后会设置它。变量写不出含连字符、点或大写字母的名字（`ordering-service`）：删除空值后，`WOW_CALLERS_ORDERINGSERVICE_COMMANDS_0` 会生成另一项 `orderingservice`，而 `ordering-service` 没有它的列表。这样的项要保留，在应用的文件里给它一个自己的键来代替空值（`commands: []`），变量再以旧形式（`WOW_CALLERS_ORDERING_SERVICE_COMMANDS_0`）覆盖它。
- 被写成空值的设置分组（冒号后什么也没写的 `wow.cluster:`）会在 `Wow configuration groups given an empty value` 下阻止启动，并指明属性源。没有任何东西读取这样的值，而它可能让所有来源中这个分组的键都不被读取：Spring 把被写成空值的设置绑定为默认设置，与它并存的 `WOW_CLUSTER_FORWARDTIMEOUT` 因此被丢掉。删除它。
- 在该写设置的位置写了单个值会阻止启动，无论其下有没有键：`WOW_PEERS_ORDERING=http://x` 与文件里的 `wow.peers.ordering.timeout` 并存时，Spring 会用 timeout 构建这个 peer，把这个值略过。
- `wow` 本身上的值（`wow: x`），只要任何来源以键的形式给出它（变量从不算在内，`WOW` 不受检查），就会在 `A value at wow itself, which nothing reads` 下阻止启动，并指明它的来源：Wow 的设置是它之下的键，所以删除这个值。空的 `wow:` 或 `wow: {}` 不隐藏任何东西，会被接受。

键接受不了的值也会阻止启动。Spring Boot 在检查运行之前就绑定宿主的设置，无论是否延迟初始化，所以对 `wow.peers.ordering.timeout: soon`，日志里是绑定的失败分析 `Failed to bind properties under 'wow.peers.ordering.timeout' to java.time.Duration`，给出属性和设置它的位置。`wow.*` 的键由 Wow 代替 Spring Boot 报告：只有当键接受数字、布尔值、枚举值、时长、周期或数据大小时，才给出值以及会重复这个值的转换原因，因为 URL 或其他文本可能带有凭据（例如写成 `http://user:password@…` 的 `wow.peers.<context>.url`）。检查之前没有任何绑定遇到的值，例如在该写映射或嵌套设置的位置写的单个值，由检查在 `Wow configuration values that cannot be read` 下拒绝：它指明键和设置它的属性源，并说明该键接受什么（它的类型、枚举的取值，或应写在其下的键），从不打印值，因为值可能是密钥。

Wow 的设置在所有地方都只用 Spring Boot 自己的转换读取——宿主的四个属性 bean（`WowProperties`、`QueryProperties`、`ObservabilityProperties` 和 `QueryStateProperties`）、条件、环境后处理器和配置键检查皆然：应用的转换器（`@ConfigurationPropertiesBinding` bean）永远到不了它们。只有这种转换器才读得懂的值会阻止启动：由 Spring Boot 的失败分析拒绝，或由检查在 `Wow configuration values that cannot be read` 下拒绝，并说明 Wow 只用 Spring Boot 的转换读取它的设置。请按 Spring Boot 读取的写法写每个值：时长写成 `30s` 或 `PT30S`，大小写成 `10MB`。

以 Wow 分组命名的环境变量（`WOW_KAFKA_…`、`WOW_CLUSTER_…`：键的第一个词），无论大小写，也这样检查：Spring 也读取 `wow_cluster_forwardtimeout`，所以 `wow_cluster_forwardtimout` 和 `WOW_CLUSTER_FORWARDTIMOUT` 一样会被拒绝。Spring 按它的两种形式之一把它读作某个键时，它就是已知的：下划线视为点、省略连字符（`WOW_COSEC_TENANTLEVEL_ROLES`），或者旧形式，把连字符也写成下划线（`WOW_COSEC_TENANT_LEVEL_ROLES`）。所以拼错的 `WOW_CLUSTER_FORWARDTIMOUT` 和 `wow.cluster.forward-timout` 一样会拒绝启动；你自己的变量请起在这些分组之外的名字。两种形式都不是的变量，即有的连字符省略、有的写成下划线（`wow.log.max-poll-interval` 写作 `WOW_LOG_MAX_POLLINTERVAL`），什么也读不到，会被拒绝。第一个词不是分组的变量不受检查，无论后面的词和大小写是什么（`WOW_APP_KAFKA_URL`、`wow_pg_password`）。

环境变量写不出映射项名字里的连字符或点，因为 Spring 把映射之后的第一个词当作那一项：

- 名字带点的项（`wow.aggregates.[shop.cart]`、订阅、带点的错误码）只能在配置中设置。为它写的变量（`WOW_AGGREGATES_SHOP_CART_TENANT`）会被拒绝。
- 名字带连字符的项（`wow.peers.eshop-ordering`）在应用的配置文件中定义。之后变量可以用旧形式覆盖它的设置，把键的每个连字符都写成下划线，项名里的和设置名里的都是（`wow.peers.eshop-ordering.public-url` 写作 `WOW_PEERS_ESHOP_ORDERING_PUBLIC_URL`）。没有这一项时，变量什么也读不到，会被拒绝，并说明原因。
- 写在 chart 的 `settings` 下时，这一项以 `SPRING_APPLICATION_JSON` 给出，它覆盖所有变量：与它并存时，变量只能补上树里没有的设置。
- 省略连字符写成的变量（`WOW_PEERS_ESHOPORDERING_URL`）会在配置的那一项之外给映射添加第二项 `eshopordering`；在 `wow.stores` 下就是第二个 store。它会被拒绝，并给出应当改写成的变量。单独出现时，它给映射添加一项 `eshopordering`，任何名为 `eshop-ordering` 的 peer 都不会匹配它。
- 同一映射中被 Spring 视为同一个名字的两项，无论写在哪里，都会这样被拒绝。Spring 比较名字时不计连字符、下划线和大小写，只有方括号里的名字按原样比较：`wow.stores.main_store` 与 `wow.stores.main-store` 并存会被拒绝，并指明应保留连字符最多的那一项；`wow.peers.Ordering` 与 `wow.peers.ordering` 并存会被拒绝，并指明这两项。

Kubernetes 为名为 `wow-<分组>` 的 Service 给 pod 的变量不受检查（[Kubernetes](./kubernetes#service-links)）。

## 哪些必须在各节点间一致 {#what-must-match-across-nodes}

一个服务的节点组成一个集群，所以有些设置必须在每个节点上相同：

- 服务的名字：`spring.application.name`，设置了 `wow.service` 时则是 `wow.service`。它就是服务的构建给它的名字（`wow { service }`）：用 Wow 的 Gradle 插件构建的节点以别的名字运行时拒绝启动，并指明要改的键。服务在它的存储上启动过一次之后，名字就固定不变，哪怕还没有事件：检查点和停放的聚合都存在这个名字下。以别的名字启动的节点找不到自己的检查点，会拒绝启动，并指明订阅组和持有它们的服务；在配置和构建里都保留旧名字。不用这个插件构建的节点不带构建的名字，也就没有名字可比较（[在已有服务中引入 Wow](../start/existing-project)）。
- `wow.log.partitions`：能整除 4,096 的 2 的幂（默认 64），日志在服务首次启动建成之后就固定不变，哪怕还没有条目。在首次部署之前选定。
- 存储以及每个聚合类型的放置：`wow.backend`、`wow.stores`、`wow.log.store`、`wow.snapshot.*`、`wow.aggregates.*.log`，只按[配置参考](../reference/configuration)所说的方式改变。

## Wow 推导出的值 {#what-wow-derives}

节点从它的环境推导出下面这些值，所以大多数服务一个都不用设置。列出的键会覆盖推导出的值：

| 值 | 推导自 | 键 |
| --- | --- | --- |
| 服务名，须与构建的一致 | `spring.application.name` | `wow.service` |
| 节点 ID | 每次启动新生成一个 | `wow.node.id` |
| 节点对外公布的地址，以及内部端口绑定的地址 | 开发 profile 中是 `127.0.0.1`；否则是本机名字解析到的地址，它是公网地址时拒绝启动 | `wow.node.address`、`wow.internal.host` |
| 状态缓存 | 最大堆的十分之一，由节点的各上下文分摊 | `wow.state-cache.capacity` |
| 在节点的 Sink 中等待写出的提交可占用的内存 | 最大堆的十分之一，由各个 Sink 平均分摊；每个写入目标为它写的每个聚合类型各有一个 Sink。大状态首次成批到来（同时至多 16 个），或单个状态大于份额时，Sink 会短暂超出它的份额 | 无：随堆的大小而定 |
| 一个存储同时运行的查询数 | 它的连接池：与追加共用的连接池的四分之一（至少 2），如 MongoDB，或没有 `query-data-source` 的 PostgreSQL；查询自己的连接池（如 PostgreSQL 的 `query-data-source`）的全部；连接池不说明大小时为 16 | `wow.query.max-concurrent` |
| 主题的分区、副本数和 `min.insync.replicas` | 日志的分区数；broker 的默认值 | `wow.log.partitions`、`wow.kafka.topics.*` |
| 后端 | 应用的 `DataSource` 或 `MongoClient` | `wow.backend` |
| 主题传输 | 设置了 `wow.kafka.bootstrap-servers` 时为 Kafka；开发中为 JVM 内的主题 | `wow.transport` |
| 快照保存在哪里，以及类型的查询读取的存储 | 日志所在的存储；类型自己的存储 | `wow.snapshot.store`、`wow.aggregates.[<context>.<aggregate>].snapshot.store` 和 `.query.snapshot.store` |
| 对端的节点 | 按其契约声明的服务命名的 DNS SRV 记录（[配置对端](../guide/calling-services#configure-a-peer-over-http)），或 Spring Cloud 的注册中心（[Spring Cloud 服务发现](./spring-cloud)） | `wow.peer.discovery`、`wow.peers.<context>.url` |
| 网关之后的客户端地址 | 连接的对端地址（`server.request.header.forwarded.strategy: none`）；受信网关之后设为 `web-server` | `server.request.header.forwarded.strategy`（或已弃用的 `server.forward-headers-strategy`，不能两个都设） |

## 开发与生产 {#development-and-production}

在开发 profile（`dev` 或 `local`，即 `wow.dev-profiles`）中，而且只在其中，有几个默认值会放宽。名为 `test` 或 `demo` 的 profile 不算开发 profile，除非 `wow.dev-profiles` 列出了它：这类 profile 常属于共享环境，而共享环境不能从请求头取得调用方，也不能把数据留在内存中。地址不表示开发模式：`wow.internal.host` 或 `wow.node.address` 是回环地址的节点，或者本机名字解析到回环地址的节点（Debian 的 `/etc/hosts` 给出 `127.0.1.1`），没有这种 profile 时都是生产节点。

| 没有 | 开发环境中 | 生产环境中 |
| --- | --- | --- |
| `DataSource` 或 `MongoClient` | 在内存中运行，并发出警告 | 拒绝启动 |
| `wow.internal.host` | 内部端口绑定 `127.0.0.1` | 内部端口绑定本机名字解析到的地址，拒绝公网地址 |
| 公开端口的命令、读取或服务路由由谁授权的说明 | 没有授权器的那一类放行，Wow 的运维命令除外 | 拒绝启动，除非由 CoSec 决定请求（[说明由谁授权](./security#say-who-authorizes)） |

所以笔记本上不需要数据库，而生产节点没有数据库就无法启动。`wow.ddl: validate` 防止生产节点建表（[PostgreSQL](./postgresql#manage-the-schema)）。

## 查看节点采用了什么 {#see-what-the-node-took}

应用暴露了 Spring Boot Actuator 的 `configprops` 和 `env` 端点时，它们会显示每个键绑定的值。只在管理端口上暴露它们：它们展示的是节点的配置。没有设置的键，[Wow 推导](#what-wow-derives)出的值大多不在其中。
