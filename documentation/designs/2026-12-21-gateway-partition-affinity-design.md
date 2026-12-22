# 网关分区亲和性设计：Passive Mismatch Hint 与三系统边界（CoSec / Wow 10 / Urda）

日期：2026-12-21。基线：`main` `0689c41575`。状态：已采纳，实施中（[D654](decisions.md)）：§8 的 Phase 1 已落地（#10274），Phase 2 的 ①（服务端的 `Wow-Route-Hint`）与 ②（孵化模块 `:gateway-affinity`，不发布）已落地（#10281）；③ 属 CoSec 仓库，④ 的联合压测尚无报告。上位文档：[00 目标架构](00-architecture.md)、[02 写平面](02-write-path.md)、[05 读平面与契约](05-read-and-contract.md)、[06 模块与目录](06-modules.md)、[安全性统一讨论](2026-10-26-security-review-design.md)、[决策台账](decisions.md)。相关决定：D6、D69、D70～D72、D78、D223、D295～D300、D418。

> **核心范式**：**Passive Mismatch Hint（被动错配自学习，与 Urda `NotLeader` / Redis `MOVED` 同构）+ Spring Cloud Gateway 5.1.0 原生 `ReactorServiceInstanceLoadBalancer`**。  
> **设计底线**：CoSec 业务源码零改动、零新增公网拓扑端点、99.99% 稳态命中路径 0 字节额外响应头 / 0 ns 本地分支 / 0 后台轮询、绝不跨仓冻结控制面调度算法（`Hrw.kt` 永久留 `@InternalWowApi`）、K8s 网关零 `pods` RBAC。

---

## 1. 起因、物理依据与场景边界

### 1.1 实测性能账本（GCP `gcp-snapshot.md` 同提交 `826f205a09` & Urda Gate #5）

Wow 10 默认启用集群内 `PartitionedRouter`（D6、H2），单写者汇聚保证了稳态下写侧 `LruStateCache` 与热点微批（D273）命中率接近 100%，但入口盲轮询（Round-Robin）会使 $(N-1)/N$ 的写命令先在接收节点完成准入、等待登记与 `ForwardCommand` 序列化，再转发给分区属主二次解码执行，并在默认 `WaitPlan.SNAPSHOT`（D69）下多出一次属主回传发起节点的跨节点 `WaitSignal`（下面的 E1、E3 数据不含这一次：它们不等快照）。

GCP 实测数据（`c3-standard-8` 8-vCPU Wow 节点 × 1/2/3 对 `c3-standard-22-lssd` PG 17 + Kafka，单 AZ VPC RTT ~0.22 ms；E1 等待 `committed`，E3 等待 `committed > handled(TransferSaga.onPrepared) > committed`，都不是默认的 `SNAPSHOT`；`Partition-Aware` 由压测端自己计算属主、把每条客户端命令直发，是上界：E1 没有转发；E3 只有转账的第一条命令直发，Saga 派生的 `Entry` 与 `Confirm` 在分区归别的节点时仍要转发）：

| 规模与场景 | Blind Round-Robin（0-err 峰值） | Partition-Aware（0-err 峰值） | 亲和收益 / 盲轮询损失 |
| :--- | ---: | ---: | :--- |
| `1N E1`（单聚合写基线） | 50,259/s（1.00×） | 50,259/s（1.00×） | 0-hop 基线 |
| **`2N E1`** | 61,658/s（1.23×） | **93,914/s（1.87×）** | **+52.3%**（盲轮询损失 34.3%） |
| **`3N E1`** | 81,136/s（1.61×） | **132,089/s（2.63×）** | **+62.8%**（盲轮询损失 38.6%） |
| **`2N E3`**（2 聚合 Saga） | 17,694/s（1.01×） | **21,447/s（1.23×）** | **+21.2%** |
| **`3N E3`** | 21,444/s（1.23×） | **31,585/s（1.81×）** | **+47.3%** |
| **开放环 App 资源消耗** | 3N RR 10k/s，Kafka 开（`#9635`）：`0.908 ms/op`、`79.7 KiB/op` | 1N 0-hop 6,650/s，Kafka **关**（`#9635`）：`0.508 ms/op`、`41.8 KiB/op`；3N PA 25k/s，Kafka 开（`#9644`）：`0.358 ms/op`、`41.0 KiB/op` | **不可直接相比**：三次运行的速率、节点数、Kafka 开关或构建不同，得不出转发一跳的 CPU 与分配 |

最后一行不能用来算转发的代价：3N RR 开着 Kafka、集群合计 10,000/s，1N 那次（`s1-1n-none-e1-6650`）是一个节点、关着 Kafka、6,650/s；每次操作的 CPU 还随速率变化（3N PA 在 25k、50k、70k/s 下依次为 `0.358`、`0.230`、`0.190 ms/op`）。同一构建、只差路由方式的开环对照还没有测过，能同条件比较的只有上面各行的峰值（均为 `826f205a09`，3N E1 为 +62.8%；两侧都用 `--http-clients=24` 时为 +61.7%）。

按 Amdahl 模型，设单次本地执行 App CPU 为 $C_{\text{exec}}$，一次跨节点转发在发送方与接收方产生的总 CPU 税为 $C_{\text{fwd}} = \alpha C_{\text{exec}}$：

$$C_{\text{RR}}(N) = C_{\text{exec}} \left(1 + \frac{N-1}{N}\alpha\right)$$

若峰值处两种路由都以 App CPU 为瓶颈，由 E1 的 2N/3N 峰值比反演得 **$\alpha_{\text{CPU}} \approx 0.94\text{–}1.05$**。这是由峰值推出的估计，不是实测的每次操作 CPU；堆分配没有同条件的数据，不给出 $\alpha_{\text{alloc}}$。

在 `Wow + Urda`（Local NVMe，3 节点 RF=3 写可达 113k–200k ops/s，`p50 ≈ 1.0–1.5 ms`）联合架构下，**Wow JVM CPU 是首要瓶颈（占单命令预算 ~66%，单 22c 节点 66k/s 封顶）**。多节点 Wow 横向扩容喂饱高速存储时，消除 $(N-1)/N$ 的内部代理税与 `maxInFlightPerNode = 1024`（`ClusterOptions.kt:89`）拥塞墙，是将 App 算力转化为线性吞吐的关键抓手。

### 1.2 真瓶颈 vs 伪瓶颈判定边界

- **真短板场景（Opt-in 目标）**：≥ 3 节点写密集且存储未先打满（如 Urda Local NVMe 或高配 PG/分片 Mongo）、默认 `SNAPSHOT` 等待或命令 SSE 长连接、跨 AZ 部署（2 跳叠加 2–4 ms RTT）、中大型集群（缓解 $O(N^2)$ 内部连接池与 `maxInFlightPerNode` 429）。
- **非短板场景（不启用或强制回退 RR）**：
  - **全部读/查询/状态回放与查询 SSE**：`StateReads.kt` 与 `QueryHandler.kt` 直连存储或查询引擎，严格 **0 跳集群转发**，绝不可经网关亲和聚到单节点；
  - **存储先达上限的场景**（如单 PG 写墙先于 App CPU 打满）或 1–2 节点低 QPS 集群；
  - **Kafka 路由命令**（`TopicRouter` 直接按 `Partitioner` 投递分区，无节点间转发）。

### 1.3 为什么普通 L7 一致性哈希（Envoy RingHash / Maglev）对 Wow 写路径无效

外部哑网关仅按 URL/Header 对 Pod IP 做通用一致性哈希，其哈希环与 Wow 内部 `Partitioner("{context}.{aggregate}/{tenantId}/{id}") -> slot -> LeaseStore` 归属**统计独立**：

1. 命中 Wow 真实分区属主的概率依然是 $1/N$，无法消除集群内转发；
2. Wow 10 的 `tenantId` 来自经认证的主体（`CoSec-Identity`）而非 URL 路径（D295、`05-read-and-contract.md` §3），哑网关在不解耦安全上下文的情况下无法获取可信 `tenantId`；
3. 若强行把同一聚合固定打到非属主 Pod，反而可能在热点或滚动升级时劣化弹性吸收。

---

## 2. 架构范式选型：为什么「被动错配 Hint」经对抗式盲审完胜

围绕「网关如何获知分区属主」，经过两轮独立冷启动盲审（逐行核对 Wow 10 / Urda 源码与 SCG 5.1.0 字节码），对三套范式进行对比裁决：

| 维度 | 方案 1：网关本地复刻 `BoundedHrw`（已否决） | 方案 2：主动轮询 `/wow/routing` 快照（已否决） | **方案 3：被动错配 Hint（最终胜出）** |
| :--- | :--- | :--- | :--- |
| **99.99% 稳态性能** | `O(1)` 查表，但每次发版重算 `O(PN \log PN)` | 持续 $G \times S / T$ 后台轮询 QPS；常驻 `Array[4096]`（32 KiB）挤占 L1d Cache | **0 额外响应头、0 ns 本地分支、0 后台轮询**；`Array[P]`（`P=64` 仅 **256–512 B**，常驻 L1d） |
| **故障/切主收敛** | 40–100 s（`preStop 5s + graceful 60s + LB 缓存 35s`） | 1–3 s 静态盲窗（60k RPS 下 2 s 偏流 ~40k 请求，易撞 `maxInFlightPerNode` 返 429） | **~1 RTT（`< 2 ms`）单请求即收敛**（快 500–1500×） |
| **冷启动预热** | 即时（但成员视图常偏） | 1 次拉取（随机落旧视图 Pod 需 epoch 防回退） | `P=64` 仅需 64 个分散写（60k RPS 下 **~1 ms**） |
| **公网攻击面 & 冻结协议** | 零新端点，但污染 `:spi` 与静态 Helm Annotation | **无解鉴权两难**（免鉴权泄 IP/拓扑；加鉴权逼网关伪造 `CoSec-Identity` 或引新密钥）且撞破 `FrozenHttpRoutesGuardTest` / OpenAPI | **零新公网端点、零 IP 外泄、零 OpenAPI/冻结路由改动**；响应头经 `HttpHeadersFilter(RESPONSE)` 全局无条件剥离 |
| **Standby / Fenced / 固定租户** | **现状即破**：Standby 报 `UP`（`NodeHealth.kt:404-407`）导致确定性 503 黑洞；固定租户 100% 算错 | 免疫（直读 `LeaseStore`），但新增控制面暴露 | **100% 免疫**：权威源即 `PartitionedRouter` 转发时的 `LeaseStore` `peer.node`；`hint.context == attempt.context && hint.slot == attempt.slot` 自检根除固定租户与跨上下文槽位碰撞投毒；`503 + state=unavailable` 短期冷却防 Standby 死循环 |
| **罕见在线 2× 分裂 & 5 年演进** | 静态 Annotation 必过期；跨仓锁死 `Hrw.kt` 控制面调度演进 | 可适应，但维护常驻控制面 | **Hint 中 `m` 单调递增触发 `Array[P] → Array[2P]` CAS 原子扩容**；控制面调度算法 100% 演进自由 |

**核心裁决理由**：

- **否决方案 1（本地 HRW 复刻）**：网关看到的 K8s `EndpointSlice` / 注册中心实例列表与 Wow 内部 `LeaseStore` 成员集在 `Standby`（健康检查报 `UP`）、`steppedOut`/`GroupFence`、子集上下文部署与滚动升级期间天然错位，且迫使 `Hrw.kt` 下沉为跨仓冻结公开契约，锁死未来负载感知调度演进。
- **否决方案 2（主动轮询 `/wow/routing`）**：内部端口 9093 受 L4 `NetworkPolicy` 隔离（D298、`networkpolicy.yaml:36-41`）不可对网关开放；若放到公网端口，既面临「免鉴权泄露内部拓扑/IP vs 加鉴权迫使网关自签身份」的无解安全两难（`WowRoutes.kt:104-105`、`CoSecIdentity.kt:39`），又破坏 `FrozenHttpRoutesGuardTest` / `http-routes.json` 冻结面，仅为 0.01% 罕见分裂引入常驻后台轮询得不偿失。
- **采用方案 3（Passive Mismatch Hint）**：与 Urda `NotLeader { leader_hint }` 及 Redis Cluster `MOVED` 同构——仅当后端因未命中而走跨节点转发慢路径时，顺带回传一条紧凑的逻辑提示头，网关消费后立即剥离并原位纠正路由表。

---

## 3. 跨仓极小冻结面（CoSec + Wow + Urda 最优融合边界）

### 3.1 永久冻结的 3 项数据层/边界契约

1. **`Partitioner` 4096 槽位数学内核（已存在，跨语言唯一真相）**：
   - 原始未转义 UTF-8 `"{context}.{aggregate}/{tenantId}/{id}"`（及无 ID 请求 `"{context}.{aggregate}/{tenantId}?{requestId}"`）→ 64-bit 无符号 FNV-1a + MurmurHash3 `fmix64` → `mixed & 0x0FFF`，Wow（`core/spi/.../Partitioner.kt`）与 Urda（`crates/urda-core/src/partitioner.rs`）共同受 `testdata/partitioner-golden.json` 守门。
   - **仅在 `:spi` 补零分配 4 参重载**：
     - `Partitioner.slotOf(context: String, aggregate: String, tenantId: String, aggregateId: String): Int`
     - `Partitioner.slotOfRequest(context: String, aggregate: String, tenantId: String, requestId: String): Int`
     - 逐段流式 UTF-8 哈希，零中间 `String` / `AggregateRef` 堆分配，原 `AggregateRef`/`AggregateType` 重载共用同一零分配内核，ABI 仅加法 `+` 变更。
2. **CoSec 身份与策略契约（CoSec 源码 0 业务改动）**：
   - `CoSec-Identity` v1 线协议、`SnapshotView` 编译态无 IO IR、`PipelineGatewayFilter` 严格早于 SCG `10150` 运行并在 `ServerWebExchange` 写入 `ServerWebExchanges.securityContextOrNull()`。
3. **单条内部消费即剥离的慢路径响应头**：
   - 转发成功（`200 OK`）：`Wow-Route-Hint: c=<context>;s=<slot>;m=<modulus>;o=<ownerNode>`（仅含逻辑字段：权威上下文 `c`、权威槽位 `s ∈ [0, 4095]`、当前分区模数 `m`（2 的幂）、权威属主节点逻辑 ID `o`，均不得含 `;` 或 `=`，**严禁包含 IP、Port、租户明文或聚合 ID**）。
   - 节点生命周期不可用（`503 Service Unavailable`，涵盖 `wow.node.standby` / `starting` / `closing`）：`Wow-Route-Hint: state=unavailable`（与瞬态存储 503 精确区分）。

### 3.2 坚决不冻结的边界（保留 100% 控制面演进自由）

- **`Hrw.kt` 永久保留为 `@InternalWowApi`**：绝不下沉 `:spi`，绝不跨仓冻结 `hrw-golden.json`，且 Phase 1 不对 `Hrw.kt` 做任何跨语言过渡性改动（v3 已确立 `Hrw` 永不跨语言复刻，保持绝对清洁）。
- **不改 `EventLog` SPI 加默认方法**：严守 `#8429` 装饰器铁律与 Urda `ADR-008 §3.9 Q6`（Wow 10 始终只看均匀 2 的幂分区，单热点分裂由 Urda 侧 `SlotLut` 内部消化）。
- **不加静态 Helm `wow.ahoo.me/partitions` Annotation**：无双真值源、无分裂后静态配置过期风险。

---

## 4. Wow 服务端慢路径机制（稳态命中路径 0 ns 开销）

1. **零侵入慢路径发射点**：
   - `CommandRouter.kt:155` 本地命中分支（`ownership.runIfAccepting(partition)`，99.99% 稳态）**完全不触碰 Hint，0 ns 额外分支、0 对象分配、0 额外响应头**。
   - 仅当 `CommandRouter.kt:158-176` 进入跨节点转发慢路径（已确切掌握权威 `slot`、`ownership.partitions` 与 `LeaseStore` 中的 `peer.node`）且服务端开启网关亲和提示（Opt-in 开关或 `onlyGateway` 模式）时，将 `(slot, ownership.partitions, peer.node)` 写入请求级 `@InternalWowApi` `RoutingHintSlot`。
2. **零改动公开 `CommandResult` API**：
   - 在 `FastCommandHandler` / `CommandHandler` 挂请求级 `RoutingHintSlot`，并在 `WaitCoordinator.kt:678`（`settleCommittedOnly`）与 `settle()` 启动执行协程 `executions.launch(...)` 时随 `traceContext` 一并透传；
   - `COMMITTED` 与 `SNAPSHOT` 两种模式（`WaitCoordinator.kt:386`）均在写 HTTP 响应头之前完成 `settle()`，响应写回时顺手附带 `Wow-Route-Hint`；
   - `ACCEPTED`-only（202，`WaitCoordinator.kt:445-454`）与 SSE（`WaitCoordinator.kt:393-402` 先写 200 响应头）直接跳过附带 Hint，不影响普通写请求毫秒级填满 `P` 槽位。

---

## 5. 网关侧设计（SCG 5.1.0 原生 `ReactorServiceInstanceLoadBalancer` + 铁壁防线）

### 5.1 原生挂载点：告别 `10140` Hack，直接实现 `ReactorServiceInstanceLoadBalancer`

- 经 SCG 5.1.0 字节码实证：`ReactiveLoadBalancerClientFilter`（Order `10150`）构造 `RequestData(exchange.getRequest(), exchange.getAttributes())` 时**已传入完整 `exchange.attributes`**（含 CoSec 写入的 `SecurityContext`、`GATEWAY_ROUTE_ATTR`、`GATEWAY_REQUEST_URL_ATTR`、`retry_iteration`）。
- 网关插件 `wow-gateway-affinity` 直接以 **`WowPartitionAffinityLoadBalancer : ReactorServiceInstanceLoadBalancer`** 包装默认 `RoundRobinLoadBalancer`：
  - **执行顺序**：`CoSec PipelineGatewayFilter`（Order < 0，认证与 Deny-Wins 鉴权，401/403/429 立即短路）→ `RouteToRequestUrlFilter`（Order `10000`）→ `ReactiveLoadBalancerClientFilter`（Order `10150`，调用 `WowPartitionAffinityLoadBalancer`）→ `NettyRoutingFilter`。
  - **原生保全全部 SCG 语义**：天然正确处理 `DelegatingServiceInstance`、`lb:https://` / `GATEWAY_SCHEME_PREFIX_ATTR`、`LoadBalancerUriTools.reconstructURI`、`Retry` 重试恢复（`retry_iteration > 0` 自动走排除黑名单的 RR，绝不死磕故障 Pod）、`LoadBalancerLifecycle` 指标/熔断回调与 SSE `onCancel` 清理，彻底消除手写 `10140` 过滤器覆写 URL 导致的重试死循环与生命周期泄漏。
  - **非 CoSec 扩展性**：提供 `GatewayTenantResolver` SPI（默认 `CoSecGatewayTenantResolver` 沿用 `WowSpringCloudAutoConfiguration` 惯例，以纯 Spring `@Conditional(Condition)` + `ClassUtils.isPresent` 自动装配，严守 `ONLY_HOST_USES_SPRING_BOOT`，直读内存 `SecurityContext`），严禁任何默认实现从未经验证的客户端原始 Header 读取 `tenantId`。

### 5.2 请求键提取优先级与安全铁律（零读 Body）

提取顺序：**可选 `Wow-Partition-Key` 请求头（优先级最高）→ `GATEWAY_REQUEST_URL_ATTR.rawPath` 路径兜底 → 回退 RR**。

1. **`Wow-Partition-Key` 确定性左向右语法（防 `/` 与 `?` 歧义）**：
   - 利用 Wow `NameRules` 保证 `context` 与 `aggregate` 严守 `[A-Za-z][A-Za-z0-9_-]*`（不含 `.`、`/`、`?`）不变量：找首个 `.` 得 `context`，从 `.` 后找**最早出现的 `/` 或 `?`** 唯一区分 `<ctx>.<agg>/<id>`（剩余整串为 `id`，允许含 `?`）与 `<ctx>.<agg>?<requestId>`（剩余整串为 `requestId`，允许含 `/`）。
   - **安全与 CORS 铁律**：
     - SDK（`edge/client` / `typescript/wow-client`）发送该头必须为 **显式 Opt-in（默认 `false`）**，防止存量跨域浏览器前端触发额外 CORS 预检断服；
     - 仅接受 printable ASCII（`0x21..0x7E`）、长度上限 `768 B`，超长或非法字符直接跳过回退 RR；
     - **严禁包含或覆盖 `tenantId`**（永远取自已验证 `SecurityContext`，且校验 `principal.authenticated && principal.id.isNotBlank()`；携带 `Wow-Scope` 头的跨作用域请求强制回退 RR）；
     - **仅限 `POST`/`DELETE` 写命令生效**（排除 `*/query` 与 `/wow/*`，`GET` 与查询请求强制忽略，杜绝查询定向单节点 DoS）；
     - 客户端仅在 `creation != NONE && idSource != OWNER` 时发送 `?requestId`（仅对支持 `nextIn` 槽位瞄准的生成器如 UUIDv7 命中）；
     - **网关消费后默认剥离 `Wow-Partition-Key`**（零老节点 400 风险、零修改 `PublicRequests.KNOWN` / `FrozenHttpRoutesGuardTest` / `http-routes.json`）；
     - 严禁将头值或解析字段写入 Metric Label 或默认日志（仅输出低基数枚举 `outcome=hit|miss|fallback`）。
2. **路径兜底规则（零 Body 解析、零正则分配）**：
   - 必须解析 **`GATEWAY_REQUEST_URL_ATTR.rawPath`**（而非入站 `request.path`，兼容 `StripPrefix` / `RewritePath`）；遇 `%`、`//`、`.`、`..`、`;`（矩阵参数）直接 Fail-Safe 回退 RR，防止与 Wow `FastCommandHandler` 及原始 UTF-8 `Partitioner` 语义漂移；
   - 仅命中 **4 段 `POST /{ctx}/{agg}/{id}/{cmd}`**（`ctx != "wow"`、末段非 `query`/`state`/`trace`）与 **3 段 `DELETE /{ctx}/{agg}/{id}`**（`ctx != "wow"`）；
   - 提供 `exclude-path-patterns` 排除偶发 4 段 `@ServiceRoute`，并提供 `sse-enabled` 开关按需控制命令 SSE 长连接亲和。

### 5.3 被动路由表防投毒、防外泄、防 SSRF、K8s 最小 RBAC 与 Standby 自愈

1. **极致紧凑的数据结构（常驻 L1d Cache，零内存泄漏）**：
   - 按 `(serviceId, context)` 维护单槽 `AtomicReference<PassiveRouteTable>`，内部为 `AtomicReferenceArray<String>(modulus)`：`P = 64` 时仅占 **256–512 B**，常驻 CPU L1d Cache；
   - 在线 2× 分裂时，收到更大 2 的幂 `hint.m > modulus` 触发 CAS 原子扩容 `Array[P] → Array[2P]`；并发在途旧模数提示（`hint.m < modulus`）直接丢弃，避免陈旧包误扩容，始终保持 `Array[P]` 常驻 L1d Cache。
2. **防缓存投毒与防跳过集 DoS（根治固定租户 / 默认租户 / 跨上下文碰撞 / 客户端伪造头）**：
   - 响应拦截器仅在 **`status == 200` 且存在单条 `Wow-Route-Hint`** 时解析，并强制自检：**仅当 `hint.context == attempt.context && hint.slot == attempt.slot` 时，才更新 `table[mySlot & (m - 1)] = hint.owner`**；
   - 若上下文或槽位失配，**立即丢弃 Hint**；且**仅当路由键来自纯 URL `rawPath`（非客户端自报 `Wow-Partition-Key` 头）时**才将 `(serviceId, ctx, agg)` 记入有界短 TTL 跳过集，杜绝恶意客户端伪造 `Wow-Partition-Key` 迫使正常聚合失去亲和性的跳过集 DoS。
3. **防内部信息外泄**：
   - 注册 SCG 全局 `HttpHeadersFilter`（`Type.RESPONSE`，在 `NettyWriteResponseFilter` Order `-1` 写回响应前执行），**无论该路由是否开启亲和或状态码为何，均全局无条件剥离 `Wow-Route-Hint`**。
4. **防 SSRF & K8s 最小只读 RBAC**：
   - `hint.owner` **绝不用于直接拨号**，仅作为 key 在网关自有 `ServiceInstance` 列表中按 `wow-node`（CoSky/Consul）或 K8s `EndpointSlice.targetRef.name`（注意 `deploy/helm/wow-service/templates/deployment.yaml:156` 已默认将 `WOW_NODE_ID = $(POD_NAME)`，无需改 `StatefulSet` 也无需打破 `publicService.type: ClusterIP` 与 `onlyGateway` 校验）做白名单匹配，查无则自动回退 RR（并对持续无法解析的映射按每 `serviceId` 限频记录低基数 `WARN` 提示排查 `ServiceInstanceNodeIdResolver`）。
   - K8s 网关 Pod 严格锁定最小只读 RBAC：**仅授予 `discovery.k8s.io/endpointslices` 与 `""/services` 的 `get, list, watch` 权限，严禁授予 `pods`、`secrets`、`configmaps` 任何权限**。
   - Wow 业务侧 `NetworkPolicy`（`deploy/helm/wow-service/templates/networkpolicy.yaml`）**零变动**（现有 `<name>-public` 已按 `app.kubernetes.io/component: gateway` 标签放行网关直连 Pod 公开端口）。
5. **`Standby` / 生命周期不可用 503 自愈**：
   - 响应拦截器**仅当实例返回 `503` 且携带 `Wow-Route-Hint: state=unavailable`**（`wow.node.standby` / `starting` / `closing`）时，不写路由表并将该实例置入 **5–10 s 短期写冷却黑名单**（普通存储/瞬态 503 不误拉黑健康节点）；配合 `retry_iteration > 0` 跳过黑名单走 RR（并持续追踪重试命中的其他不可用节点）落入活跃节点，经首包转发 Hint 即自动学习正确属主。

---

## 6. CoSec 零改动边界与 `cosec-gateway-server` 装配方案

CoSec 8（`8.0.1`）的长期核心护城河是**多租户声明式零信任安全模型（Platform/App/Tenant/Space 分层 + Deny-Wins + 静态 Condition AST + ~2 µs 纯函数引擎）与跨栈一致体验**，而非造 HTTP 反向代理轮子。三层变动严格隔离：

1. **CoSec 源码层（`cosec-core` / `cosec-webflux` / `cosec-gateway`）**：**0 行 Wow 业务/路由代码改动**，仅冻结 `CoSec-Identity` v1、`SnapshotView` IR 与 `PipelineGatewayFilter` 先于 SCG `10150` 且暴露 `ServerWebExchanges.securityContextOrNull()` 的公开契约。
2. **`cosec-gateway-server` 打包与镜像层**：官方镜像 `ghcr.io/ahoo-wang/cosec-gateway:8.0.1` 采用 Gradle `installDist` 布局（`/opt/cosec-gateway-server/{bin,lib,config}`），天然不含 `wow-gateway-affinity`。支持两条路径（均不污染 CoSec 源码）：
   - **路径 A**：用户侧二次装配自定义网关工程/镜像，引入 `cosec-gateway` + `wow-gateway-affinity` + `spring-cloud-starter-loadbalancer` + 对应 Discovery Starter；
   - **路径 B（推荐 Phase 2 通用增强）**：在 `cosec-gateway-server` 启动脚本/Dockerfile 中开放 **100% 通用的外部插件目录**（`CLASSPATH` 追加 `/opt/cosec-gateway-server/plugins/*`），不仅服务 `wow-gateway-affinity`，亦服务企业自定义审计/灰度/发现插件，K8s 下通过 `initContainer` 挂载即插即用。
3. **运行时部署配置层（Opt-in）**：网关路由 `uri: http://<svc>` 改为 `lb://<svc>`，保留 `metadata: { cosec-identity: true }` 并加 `wow-affinity: true`，开启 `EndpointSlice` 或 CoSky/Consul Discovery，并按 §5.3 配置最小只读 RBAC。

---

## 7. 与 Urda（`ADR-006` / `ADR-008 Q6`）的前向兼容对齐

1. **两层亲和正交解耦**：Layer 1（Gateway → Wow Owner，消除 Wow JVM 内部转发税）与 Layer 2（Wow Owner → Urda Partition Leader，由 Urda JVM 客户端 `leaderRoutes` + `NotLeader` 1-RTT 重定向完成）解耦运行；沿用 Urda `ADR-006` Kill List #4，严禁让 Wow `LeaseStore` 去追随 Urda Raft Leader。
2. **跨语言单一分区事实源**：Wow 与 Urda 共享经 `testdata/partitioner-golden.json` 校验的 4096-slot `Partitioner` 算法。
3. **对齐 `ADR-008 §3.9 Q6` 单热点分裂**：Urda 单热点分区 50/50 在线分裂通过其内部 4096 槽 `SlotLut` 透明消化，对 Wow 10 与 `EventLog` SPI 始终呈现均匀 2 的幂分区；若未来 Wow 控制面本身执行 2× 在线分裂，网关侧 `Wow-Route-Hint`（`c=<context>;s=<slot>;m=<modulus>;o=<ownerNode>`）无需更改线协议即可无缝扩容至 `Array[2P]` 并自动丢弃并发在途旧模数提示。

---

## 8. 三套系统统筹演进路线（Phase 1 / 2 / 3 与 3–5 年战略边界）

| 阶段 | 动作清单 | 严守红线 |
| :--- | :--- | :--- |
| **Phase 1（Wow 10.0 GA 前）** | ① 落盘本设计文档与 [D654](decisions.md)；② `:spi` 新增 `Partitioner` 零分配 4 参 `slotOf` / `slotOfRequest` 重载（纯加法 ABI） | **不阻塞 Wow 10.0 GA**；不动 `Hrw.kt`；不改 `EventLog` SPI；不改 `PublicRequests.KNOWN` / `http-routes.json`；不将 `:gateway-affinity` 过早冻结入 `abiProjects` / `wow-bom`；不动 CoSec 业务源码 |
| **Phase 2（GA 后 → Urda Beta 联合压测）** | ① Wow 服务端实现慢路径 `RoutingHintSlot` + `Wow-Route-Hint`；② 孵化版 `wow-gateway-affinity`（SCG 5.1.0 `ReactorServiceInstanceLoadBalancer`，严守 `ONLY_HOST_USES_SPRING_BOOT`、`SurfaceRules` 禁公开 `data class` 与 `ConfigurationReadersTest`）；③ `cosec-gateway-server` 开放通用 `/opt/cosec-gateway-server/plugins/*` 目录加载；④ 完成 **3–6N Wow + 3N Urda Local NVMe** 零跳压测标杆 | 网关严禁 `pods` RBAC；SDK `Wow-Partition-Key` 默认 `false`（显式 Opt-in）；保留现有 ClusterIP 默认部署零侵入 |
| **Phase 3（长期 18–36 月，仅在硬阈值触发后启动）** | ① **先榨干 JVM**：消除 CoSec 远程 Redis 同步 IO + JDK 25 分代 ZGC + BoringSSL，必要时在 JVM 内剥离 SCG/WebFlux 代理壳直连 Reactor Netty；② 当持续流量 **> 300k–500k RPS**、并发 SSE **> 100k–200k** 或存在 **< 50 MiB** 轻量化跨语言 Sidecar/Ingress 刚需，且标准宿主（如 Envoy Dynamic Modules LB ABI）稳定 GA 后，沉淀**唯一权威安全引擎 `cosec-engine-rs`**（JVM 经 JDK 25 FFM 复用，根除双实现语义漂移 CVE），并直接复用 `urda-core::partitioner` + 512 B 被动查表数组 | **永不自研全功能 Rust 反向代理网关**（避免在 HTTP/2/3、WAF、ACME、Gateway API 生态泥潭中分散 Wow + Urda 主战场精力）；**永不维护两套并行演进的安全策略引擎实现** |
