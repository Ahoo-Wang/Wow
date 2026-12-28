---
title: 部署模型
description: Wow 系统在运行时由什么组成：服务、节点、它们的两个端口、需要的存储和消息中间件，以及部署必须满足的前提。
---

# 部署模型

::: tip 为什么 Wow 的集群模型更简单
- **无需 ZooKeeper、独立协调集群或 Kafka 消费者组：** 同一服务的各节点通过自有 PostgreSQL 或 MongoDB 中的轻量租约互相发现并划分日志分区（每节点仅约 1.3 次存储操作/秒）。
- **普通轮询负载均衡即可工作：** 任意节点均可接收命令并经内部通道转发给分区属主，无需会话粘性或一致性哈希网关。
- **清晰的公私双端口边界：** 公开 HTTP API 流量走 `server.port`；集群转发、等待信号与跨服务调用隔离在私有 `wow.internal.port` 上。
:::

本页说明运行 Wow 时你运行的是什么：服务和它们的节点、节点怎样互相发现并分担工作、每个服务需要哪些基础设施，以及设计对网络做了哪些假设。规划部署之前先读这一页。

## 服务与节点 {#services-and-nodes}

**服务**是一个可部署的应用。它承载一个或多个限界上下文：它们的聚合、处理器和 HTTP API。**节点**是服务的一个运行实例。一个服务按需要运行任意多个节点，同一服务的每个节点运行相同的代码。

```mermaid
flowchart LR
    subgraph Cluster[一个集群]
        subgraph Ordering[ordering 服务]
            O1[节点 1]
            O2[节点 2]
        end
        subgraph Inventory[inventory 服务]
            I1[节点 1]
            I2[节点 2]
        end
        OPS[ops 服务]
    end
    CLIENT[客户端] -- 公开端口 --> O1 & O2
    O1 <-. 内部端口 .-> O2
    I1 <-. 内部端口 .-> I2
    O1 & O2 -. 调用、信号 .-> I1 & I2
    PG[(PostgreSQL 或 MongoDB)]
    KAFKA[(Kafka)]
    O1 & O2 & I1 & I2 --> PG
    O1 & O2 & I1 & I2 & OPS <--> KAFKA
```

服务的节点通过**分区**分担工作。每个上下文的日志有固定数量的分区，默认 64 个，每个分区同一时刻只有一个属主。归属是保存在服务自己存储里的租约：没有 ZooKeeper，没有 Kafka 消费组，也没有注册中心。每个节点都根据存活成员的列表算出同样的分配，并据此获取或释放租约。节点加入或离开时，大约 N 分之一的分区会移动。

每个节点在每个服务里只保留一条成员记录，记录里列出它参与的上下文与主题；它对所有这些只读一次服务的成员列表，只有租约按上下文划分。所以这种协调给存储带来的工作量随节点数增长，租约部分再随每个节点运行的上下文数增长：默认配置下，每个节点每秒约 1.3 次操作，再加上它运行的每个上下文每秒约 1.3 次（10 个节点各运行 15 个上下文：每秒约 210 次），与命令流量无关。

分区的属主执行该分区内聚合的命令，并运行该分区上的每个订阅。到达其他节点的命令会被转发给属主。找不到属主时，例如分区正在易手，收到命令的节点自己执行这条命令，聚合的版本保证结果正确。规则见[写：从准入到追加](../concepts/write-path#routing)。

## 两个端口 {#two-ports}

每个节点监听两个端口：

| 端口 | 承载 | 谁访问它 |
| --- | --- | --- |
| 公开（`server.port`） | HTTP API：命令、查询、状态读取、Manifest、OpenAPI；Actuator 的健康端点 | `networkPolicy.public.from` 放行的对象，默认是网关：客户端和 Ingress 经由网关访问，或者被加进这个列表 |
| 内部（`wow.internal.port`，默认 9090；chart 按 `ports.internal`（默认 9093）在 Pod 上设置它） | 服务自己的节点之间的集群通道；来自任何服务的等待信号；来自其他服务的同步调用和读 | 只有系统里的节点 |

内部端口使用明文 HTTP/1.1 与 HTTP/2（h2c）。绝不能让平台外部访问到它：不能有公网负载均衡、Ingress 或端口映射指向它，并用网络策略只让平台自己的 Pod 访问它。它不用令牌：发往它的每个请求都在 `Wow-Service` 请求头里声明自己来自哪个服务，网络是它的边界（[保护部署](./security#close-the-internal-port)）。

每个节点公布其他节点访问它内部端口所用的地址：

- `wow.node.id` 是节点在服务成员中的名字；不设置时每次启动生成一个新的。
- `wow.internal.host` 是内部端口绑定的网卡。把它绑定到节点的内网地址。不设置时，开发 profile 中的节点绑定 `127.0.0.1`，其他节点绑定本机名字解析到的地址；这个地址是公网地址时节点拒绝启动，因为这个端口不要求任何凭据。你指定的地址按原样使用。
- `wow.node.address` 是其他节点使用的 `host:port`。默认是绑定的地址加内部端口（端口绑定所有网卡时是本机地址）；只有同伴要通过别的地址访问节点时才设置它，例如在 NAT 之后、有多块网卡的主机上，或 Pod 有稳定 DNS 名字的 StatefulSet 里。它要写明端口（1 到 65535），IPv6 主机放在方括号里（`[fd00::7]:9090`）；没有端口、端口为 0 或超过 65535、或不带方括号的 IPv6 字面量，都会拒绝启动。

在 Kubernetes 上，eShop 的 ordering 清单从 Pod 取得节点 ID 和绑定的地址，并公布这个地址，即 Pod 的 IP：

<!-- sample: deploy/helm/wow-service/templates/deployment.yaml#node -->

```yaml
env:
  - name: POD_NAME
    valueFrom:
      fieldRef:
        fieldPath: metadata.name
  - name: POD_IP
    valueFrom:
      fieldRef:
        fieldPath: status.podIP
  # The ports the Services and the probes name: the chart's, whatever the image's configuration says.
  - name: SERVER_PORT
    value: {{ .Values.ports.http | quote }}
  - name: WOW_INTERNAL_PORT
    value: {{ .Values.ports.internal | quote }}
  # The node id is the pod's name: a replaced pod is a new member.
  - name: WOW_NODE_ID
    value: $(POD_NAME)
  # The internal port binds the pod's private address only, and the node advertises that address: a
  # Deployment's pods have no DNS name of their own.
  - name: WOW_INTERNAL_HOST
    value: $(POD_IP)
  # The namespace a peer's SRV name is in, unless wow.peer.dns.namespaces places the peer elsewhere.
  - name: WOW_PEER_DNS_NAMESPACE
    valueFrom:
      fieldRef:
        fieldPath: metadata.namespace
  {{- with .Values.env }}
  {{- toYaml . | nindent 12 }}
  {{- end }}
```

Deployment 的 Pod 没有属于自己的 DNS 名字（headless Service 只为设置了 `spec.hostname` 的 Pod 发布 `<pod>.<service>`），所以节点公布它的 IP。headless Service 以服务的名字命名，即 `eshop-ordering-service-cluster`：它的 SRV 记录列出每个节点的地址，包括尚未就绪的节点，其他服务只凭服务名就在那里找到它的节点。Wow 的 chart（[Kubernetes](./kubernetes)）渲染出这一切，[eShop ordering 的 values](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/eshop-ordering) 是一个服务的完整模板。

## 服务需要什么 {#what-a-service-needs}

| 组件 | 什么时候需要 | 用来做什么 |
| --- | --- | --- |
| PostgreSQL 或 MongoDB | 生产环境中总是需要 | 日志、快照、检查点、租约、失败台账、预留键和定时器。MongoDB 必须是副本集。 |
| Kafka | 事件或命令跨上下文时，或者某个聚合类型的命令经 Kafka 路由时 | 发布的事件流、命令主题、回执。见 [Kafka](./kafka)。 |
| ClickHouse | 服务写数仓或提供数据集时 | ClickHouse Sink 和数据集查询。 |
| Elasticsearch | 可选 | 快照和事件流的副本，用于全文检索。它从不保存日志。 |

### 选择后端 {#choose-a-backend}

节点把它的日志、快照、检查点、租约、失败台账、预留键和定时器放在同一个后端里，由 `wow.backend` 选择：

| 后端 | 模块 | 应用提供 |
| --- | --- | --- |
| `postgres` | `wow-postgres` | 一个 `javax.sql.DataSource`：宿主用 `spring.datasource.url` 建的（需要 HikariCP），或应用自己的 Bean |
| `mongo` | `wow-mongo` | 一个连接副本集的 `com.mongodb.client.MongoClient`：宿主用 `spring.mongodb.uri` 建的，或应用自己的 Bean；数据库由 `wow.mongo.database` 指定 |
| `memory` | 无 | 什么都不用：一个节点，数据不会比它活得更久 |

默认的 `auto` 按应用提供的 Bean 选择 PostgreSQL 或 MongoDB。两者都没有时节点拒绝启动，除非处于开发 profile；这时它在内存中运行，并说明这一点。eShop 的 ordering 服务用它的 `postgres` profile 切换到 PostgreSQL：

<!-- sample: examples/eshop/ordering/ordering-server/src/main/resources/application.yaml#postgres -->

```yaml
spring:
  config:
    activate:
      on-profile: postgres
  datasource:
    url: jdbc:postgresql://localhost:5432/eshop_ordering
    username: postgres
    password: postgres
```

除非 `wow.ddl` 设为 `validate` 或 `none`，宿主在启动时创建它的表和集合。日志和快照按聚合类型存储（`wow_log__<context>__<aggregate>`、`wow_snapshot__<context>__<aggregate>`）。命名的存储 `wow.stores` 改为按聚合拆分数据：一个聚合的日志在 PostgreSQL 上，另一个聚合的快照在 Elasticsearch 上。

一个系统通常还运行平台服务，它们本身也是 Wow 服务：**ops 服务**汇集每个服务停放的聚合，并给运维人员一个控制台（[ops 服务与控制台](./ops-console)）；**视图存储**保存用户保存的视图；**分析目录**定义和发布数据集。

## 前提 {#assumptions}

设计依赖几条关于环境的前提。违反其中一条的部署，就会失去相应的保证。

- **一个集群。** 一个系统的所有服务运行在同一个集群里，可以直接访问彼此的内部端口。跨进另一个服务的等待，由那个服务的节点直接向命令来自的节点发信号。
- **时钟同步。** 租约按节点的时钟过期。节点之间的时钟偏差必须远小于租约的存活时间，默认 10 秒。
- **一个租户空间。** 一个系统的所有上下文共用一套租户 ID。租户 ID 原样跨服务传递，出现在命令、发布的事件流、回执和定时器里，所以每个服务都必须以同样的方式解析调用方的租户。
- **相邻版本。** 滚动升级期间，一个服务的节点可以运行同一主版本中相邻的两个次版本，范围不能更宽；超出此范围的节点在启动或激活时会拒绝加入（[两个版本并行](./upgrades#two-versions-side-by-side)）。主版本升级是一次蓝绿切换。
- **固定的分区数。** 上下文的日志一旦建成，它的分区数就不能再改。分区数必须是能整除 4,096 的 2 的幂。在首次部署之前选定；64 适合大多数服务。

## 启动与停止 {#starting-and-stopping}

节点只在启动完成后才打开公开端口：后端已就绪、内部端口已绑定、已加入成员。它按相反的顺序停止：

1. 就绪探针报告节点拒绝流量，公开服务器不再接收请求。仍未结束的等待在 `wow.wait.max-timeout`（60 秒）之内完成。此后 2 秒仍未结束的请求（请求体或读取方停滞的请求）会被切断：服务器关闭它的连接。查询流会立即以 `node-stopping` 结束，被切断的查询流则没有 `end` 事件就结束：无论哪种，客户端都用 `Last-Event-ID` 恢复它。
2. 节点不再接收其分区的命令，在 `wow.cluster.drain-timeout`（10 秒）之内执行完在途的命令，在 `wow.subscription.stop-timeout`（10 秒）之内停止订阅，保存它们的检查点并释放租约。其他节点接管这些分区。所有分区同时交接，所以无论节点拥有多少分区，这些时限对整个节点都成立；释放租约最多同时进行 `wow.cluster.lease-parallelism`（16）个。
3. 内部端口最后关闭，连同其上仍未关闭的连接。

除非设置了 `spring.lifecycle.timeout-per-shutdown-phase`，宿主会把 Spring Boot 的关闭阶段设为节点的停止上限：`max(wait.max-timeout, 2 × subscription.stop-timeout + cluster.drain-timeout) + 3 × cluster.drain-timeout`，默认 90 秒。应用设置的更短的阶段会被保留，节点启动时给出警告。公开服务器的优雅关闭在它之前，是一个单独的阶段，持续到它最长的请求结束，最长为 `wow.wait.max-timeout` 再加 2 秒；随后服务器的停止会切断仍未结束的请求，在 Reactor Netty 的 3 秒之内完成。平台的终止宽限期至少要给 `preStop` 停顿、这段等待与节点的阶段之和，并为这几秒留出余量；Wow 的 chart 正是这样推导它，余量 15 秒，默认 170 秒（[Kubernetes](./kubernetes#graceful-shutdown)）。

类路径上有 Spring Boot Actuator 时，宿主把节点的健康状况加入就绪和存活分组：

<!-- sample: deploy/helm/wow-service/templates/deployment.yaml#probes -->

```yaml
startupProbe:
  httpGet:
    path: /actuator/health/liveness
    port: http
  periodSeconds: {{ .Values.probes.startup.periodSeconds }}
  timeoutSeconds: {{ .Values.probes.startup.timeoutSeconds }}
  failureThreshold: {{ .Values.probes.startup.failureThreshold }}
readinessProbe:
  httpGet:
    path: /actuator/health/readiness
    port: http
  periodSeconds: {{ .Values.probes.readiness.periodSeconds }}
  timeoutSeconds: {{ .Values.probes.readiness.timeoutSeconds }}
  failureThreshold: {{ .Values.probes.readiness.failureThreshold }}
livenessProbe:
  httpGet:
    path: /actuator/health/liveness
    port: http
  periodSeconds: {{ .Values.probes.liveness.periodSeconds }}
  timeoutSeconds: {{ .Values.probes.liveness.timeoutSeconds }}
  failureThreshold: {{ .Values.probes.liveness.failureThreshold }}
```

- **就绪**在以下情况失败：节点尚未运行、它的日志存储、写入需要的某个存储（某个聚合类型自己的快照存储）或租约存储不可用、交接宽限期过后它仍没有拥有应得的任何分区，或者它读取的某个主题仍在加入中。
- **存活**只在节点卡住时失败：它的存储有响应，但它的调度器或命令没有进展。它从不因存储故障而失败，节点排空期间也不会失败，所以一次故障不会让所有节点同时重启。

## 迁移切换时的待机 {#standby-for-a-migrations-cut-over}

在 [9.x 在线切换](../migrate/data#online-cut-over-for-large-systems)的双轨运行窗口里，`migrate-data tail` 导入 9.x 仍在写入的数据，V10 服务则提供读取。让它的节点以 `wow.node.standby: true` 启动：

- 它们为追尾导入的数据提供状态读取和查询。
- 它们报告为就绪（`/actuator/health/readiness` 为 `UP`，其租约组与主题标为 `standby`），所以负载均衡会把这些读请求发给它们。
- 它们以 `wow.node.standby`（503）拒绝每条命令，所以切换之前 V10 不提交任何自己的东西。
- 它们不加入任何租约组：没有订阅处理任何东西，没有停放条目被重试，也没有任务或定时运行。从流末尾开始的 Saga 或反应器，在激活时从流的末尾开始，所以永远不会对导入的 9.x 历史采取行动。

切换时，在 9.x 停止、并且最后一次遍历、`compare` 和 `snapshot` 都已运行之后，在每个节点的内部端口上激活它，并在 `Wow-Service` 里写明节点的服务。请求体写明由谁激活、为什么激活，供审计：

```bash
curl -X POST "http://<node>:9090/wow/node/activate" \
  -H "Wow-Service: <节点的服务>" -H "Content-Type: application/json" \
  -d '{"by": "<operator>", "reason": "cut-over <ticket>"}'
```

节点加入它的租约组，启动订阅、停放条目的重试、任务和快照维护。它从开始加入时就接收命令，与启动中的节点一样：它尚未拥有的分区的命令，去往任何节点的这类命令所去之处，所以它自己的处理器不会在其分区启动时被拒绝。它返回自己的待机状态：`standby: false`、`activatedAt`、`activatedBy` 和 `reason`，并以 `WARN` 级别记录同样的内容。

`GET /wow/node/standby`（带同样的请求头）随时返回这个状态。激活一个不在待机的节点不会改变任何东西，只返回它是何时被激活的。这两条路由只接受节点自己的服务：没有这个请求头时返回 401，来自另一个服务时返回 403。要激活服务的每个节点：仍处于待机的节点会继续拒绝命令，也不接管任何分区。

激活只保存在进程内存里：只要配置中还留着 `wow.node.standby: true`，之后新启动的节点会再次进入待机——报告就绪、拒绝每条命令、不接管任何分区。所有节点都激活后，在扩容或下一次发布之前，将 `wow.node.standby` 从配置中移除。

## 弹性与容错内部机制

### 卡在调和里的节点 {#a-node-stuck-in-its-reconcile}

节点每秒调和一次它的分区：交出不再属于它的分区，接手属于它的分区。如果一次调和在 `wow.cluster.reconcile-timeout`（1 分钟）内没有完成任何一步（既没有接手、也没有交出一个分区），节点就是卡住了，通常卡在一个停不下来的订阅或一个起不来的分区上。这时它**隔离**该上下文的分区：

- 它退出成员表，其他节点接手它的那一份。
- 它的分区立即不再接收命令。仍发给它的命令被转发给分区的下一个属主。
- 每个分区已经在执行的命令执行完，或者 `wow.cluster.drain-timeout`（10 秒）到了，节点才停止续租这个分区的租约。它不发释放：租约在 `wow.cluster.lease-ttl`（10 秒）内过期，另一个节点在下一次调和时接手该分区。按默认值，隔离之后大约 21 秒分区就归另一个节点，任何时刻都不会有两个节点同时持有同一个分区。
- 它停掉这些分区的定时器。

被隔离的节点仍然读取它的命令主题，并把读到的命令转发出去。它的订阅在交出的分区上继续运行，因为停掉它们往往正是它卡住的地方。所以订阅的效果（投影的一次写入、一条通知）可能在新属主之外重复出现，直到调和重新推进，或者存活检查重启节点（`wow.health.liveness.stall-timeout`，3 分钟）。这与调和繁忙时丢失一个租约的情形是同样的风险。调和一旦重新推进，节点就重新成为成员，停掉它交出的分区，再接回它的那一份。

隔离会以 `WARN` 记录日志，写明上下文和多久没有完成任何一步，并由 `wow.cluster.fence.notices`（`wow.kind=fenced`）计数，恢复也一样（`recovered`），所以运维会先于存活检查看到它。一次很长但一直在完成步骤的调和（比如从一个慢存储接手很多分区）不算卡住。`wow.cluster.reconcile-timeout` 必须长于 `wow.cluster.lease-ttl` 和 `wow.cluster.drain-timeout`，否则节点不启动。

节点从启动时的第一次调和起就受监视。第一次调和没有完成任何一步的启动同样会被隔离，所以其他节点会接手它声称的那一份。启动本身会等待：它卡住的调用无法取消。就绪检查保持 `DOWN`，和任何未运行的节点一样，其 `ownership` 详情把该组标记为 `fenced`。调和在 `wow.health.liveness.stall-timeout`（3 分钟）内没有完成任何一步时，节点的存活检查也会变为 `DOWN`，详情为 `stalled: reconcile` 和该组，于是编排器会重启它。失败的存储调用不算卡住：启动会带着存储的错误失败。

### 租约存储失败时 {#while-the-lease-store-fails}

租约存储无法应答时（没有多数派的 MongoDB 副本集，或不回复的 PostgreSQL 主库），每次租约写入都要等到超时。节点的续约不再成功，一个租约在 `wow.cluster.lease-ttl` 减去 `wow.cluster.renew-interval`（7 秒）内没有续上，它的分区就会停下，以免它在别处过期。如果每次调和都重新请求每一个这样的分区，每个上下文、每个节点都会有这么多写入挂在存储上，让已经降级的存储一直处在极限。所以存储一旦失败，节点就**暂缓**它在这个存储上的**获取**：

- 第一个迹象开启暂缓：一次失败的获取、续约或心跳，或者超过这个余量仍未续上的租约。节点在同一个存储上的每个上下文和主题共用它：任何一个先遇到的失败，都会暂缓所有的获取。
- 暂缓期间，节点在一个窗口内不请求任何获取：窗口从 `wow.cluster.reconcile-interval` 开始，每次失败翻倍，最多到 `wow.cluster.lease-ttl`，在这个上限以下随机取值，免得各节点同步请求。之后一次只请求一个。
- 那一次获取（探测）得到应答就结束暂缓，无论它拿到租约还是另一个节点持有它，下一次调和接手每个缺失的分区。其间存储应答的心跳或续约只结束当前窗口，让探测在下一次调和时发出：存储慢到获取超时、却仍应答心跳时，节点也一次只请求一个获取，绝不在每次心跳之后请求每个缺失的分区。
- 节点没有缺失分区时，单次失败的续约或心跳由存储应答的下一次调用结束暂缓，因为不会有探测到来。

每次租约调用最多也只用它被给定的 TTL：获取和续约用租约的（`wow.cluster.lease-ttl`，10 秒），心跳用成员的（`wow.cluster.member-ttl`），都不超过存储自己的超时（`wow.mongo.operation-timeout`、`wow.postgres.operation-timeout`）。租约的过期时间在调用开始时就算好了，更晚回来的租约本来就已经过期；在 PostgreSQL 上，租约存储一次只执行一个调用，续约也不会排在一个被卡住更久的获取后面。节点这一侧放弃的调用并不会在存储上撤销，存储仍可能执行它的写入：于是存储里（`wow_lease`）可能出现一个没有任何节点认为自己持有的租约。无需处理：没有节点续它，它会在 TTL 内自行过期，下一次调和会获取它。

崩溃的节点会留下它的成员记录（`wow_lease_member`），重启的节点会写一条新记录，因为它的 id 每次启动都会变。心跳会删除它在所属服务中那一个成员关系（服务本身的，或更窄的，如某个状态修订号的）下过期超过十个成员 TTL（默认 `wow.cluster.member-ttl` 下为 100 秒）的记录，每个成员 TTL 最多删一次，并且在写完节点自己的记录之后才删；删除失败或在 TTL 的四分之一内没有应答就放弃，心跳照常完成。无论如何，读取都会跳过过期记录，所以等待删除的记录不影响任何东西。

续约和心跳从不暂缓：它们每轮各一次调用，保住节点仍持有的租约，并在存储恢复应答时告知节点。接手宕掉节点分区的节点也不会被暂缓：它的获取发现租约仍被持有、直到过期，存储都应答了。存储恢复之后，分区大约在一个窗口加一次调和内回来：比没有暂缓时最多多 `wow.cluster.lease-ttl`。节点在暂缓开始和结束时各记录一次日志（[故障排查](./troubleshooting#the-lease-store-fails)）。
