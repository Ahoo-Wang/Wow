---
title: 切换
description: 服务群依赖梳理、按依赖顺序准备、演练签字验收、单窗口离线与在线切换编排，以及 Go / Rollback 回退决策树。
---

# 切换

切换是在一次统一的停写窗口内，将生产流量从 9.x 服务群平稳移交至 V10。9.x 与 V10 绝不同时写入同一份数据，彼此也没有混合版本通信协议。本页聚焦完整的切换编排：梳理服务群依赖图、按依赖顺序准备、演练验收、离线/在线切换步骤以及回退决策树；`migrate-data` 的命令机制与参数详见[迁移数据](./data)。

## 推荐路径 {#the-recommended-path}

**默认采用离线方式，在同一个窗口内整体切换整个服务群。** 代码可以按服务逐个准备，但上线必须整体协同——9.x 与 V10 既不互通主题，也不能混用 api jar，HTTP 契约也已全面升级：

1. **先画清服务群与 API 依赖图**（包含循环依赖），再动手改代码（[找出服务群](#find-the-estate)）。
2. **从叶子向上准备：** 共享库 → API 类型 → domain 与契约 → server 与配置（[按依赖顺序准备](#prepare-in-dependency-order)）。
3. **契约稳定后改造前端**，并在同一切换窗口内同步发布（[前端](#front-ends)）。
4. **用生产副本演练整个服务群**（[演练必须留下什么](#what-the-rehearsal-must-leave)）。
5. **单窗口完成切换：** 停 9.x、导入并校验、待机启动 V10 并激活、发布前端、放开流量。**放开流量前**拍板继续还是回退（[一个窗口](#one-window)）。

仅当某服务的全量导入超出停写窗口时改走[在线切换](#online)；完全孤立的单服务走[没有联系的服务](#a-service-with-no-links)。

## 找出服务群 {#find-the-estate}

动代码之前，先找出所有通过事件、命令、调用或 api jar 与待迁服务相连的 9.x 服务（含环），后续全部顺序均以此图为基准。

### 为什么必须一起切换 {#why-it-moves-together}

9.x 与 V10 之间不存在运行时桥接层：

- **主题不互通：** V10 只读写 V10 发布的事件流与命令主题（不读 9.x 的 `.event`、`.state`、`.command`），且不提供 9.x 格式的 Sink。
- **HTTP 契约已变更：** V10 仅提供新路由、新请求头与 RFC 9457 错误体（[HTTP 与 TypeScript 客户端](./http-and-clients)）。
- **api jar 不可混用：** 任何模块都不能在类路径同时引入 9.x 与 V10 的 api jar，传递依赖会把上下游绑定进同一个服务群。

*（若两服务仅通过彼此手写的普通 HTTP 路由通信，且 V10 保持原样不变，则不构成耦合。）*

### 画出依赖图 {#draw-the-graph}

为每个 9.x 服务与共享库建一个节点，综合构建配置、源码、应用配置及线上 Kafka broker 补全所有边：

1. **api 模块依赖。** 分别检查 server 与 api 模块的类路径（`com.example` 为你的 group；同构建内模块显示为 `project :<name>-api`）：

   ```bash
   ./gradlew -q :order-server:dependencies --configuration runtimeClasspath | grep -o -E 'com\.example:[a-z0-9-]+-api:[^ ]+' | sort -u
   ```

   ```bash
   ./gradlew -q :order-api:dependencies --configuration runtimeClasspath | grep -o -E 'com\.example:[a-z0-9-]+-api:[^ ]+' | sort -u
   ```

   两个 api 模块直接或间接互赖即形成环。

2. **跨服务事件。** 排查所有 `@EventProcessor`、`@StatelessSaga` 与 `@ProjectionProcessor` 中消费其他服务事件或状态类的 `@OnEvent` / `@OnStateEvent`。
3. **跨服务命令与读取。** 排查经 `CommandGateway` 或 Saga 发出的外部命令、`wow-apiclient`（`@CoApi`）接口、快照查询客户端与 CoCache 缓存读取。
4. **路由与配置。** 核对网关路由、基础 URL 与服务名（如 `lb://payment-service`），与第 3 步一一对账。
5. **线上 Kafka broker。** 扫描 9.x 集群全部消费者组及订阅主题：

   ```bash
   kafka-consumer-groups --bootstrap-server kafka-9x:9092 --describe --all-groups
   ```

   内部服务消费者组用来核实第 2 步事件边；外部消费者组须在同一窗口改接 V10 发布的事件流。
6. **共享库。** 识别非 api 的共享库（ID、值对象、接口）并优先准备。若某 api 模块对外暴露了第三方库类型（如安全框架模型），就会把所有消费者锁定在那个主版本上——要么随服务群一起升级，要么停止暴露。

用表格沉淀整个服务群：

| 服务 | 消费谁的事件 | 向谁发命令或调用 | 其 api 依赖 |
| --- | --- | --- | --- |
| 订单 | 支付 | 库存 | 支付 api |
| 支付 | 订单 | 订单 | 订单 api |
| 库存 | 订单 | — | — |

上例中订单与支付成环、库存消费订单，三者连同前端、网关与外部 Kafka 消费者构成一个整体服务群。单个服务内部改写时以「聚合闭包」为最小单元（[迁移源码](./source#the-build)）。

## 按依赖顺序准备 {#prepare-in-dependency-order}

保持生产 9.x 运行的同时，从依赖图叶子向上逐层准备 V10 模块：

1. **共享库**（不应用 Wow 插件的普通库；领域事件类归属各自上下文，不应放进共享库）。
2. **API 类型**（按依赖顺序准备各服务 api 模块）。
3. **domain 与契约**（由各服务 domain 生成并随 api 模块发布契约）。
4. **server 与配置**（装配跨服务客户端与运行配置）。

基础服务先于消费方，同构建内的环一次编译完成。跨仓库成环时，先对一方 api 模块执行 `./gradlew :<api>:publish -Pwow.contract.publish=false` 发布一个排在正式版之前的纯类型预发布版本（如 `1.0.0-types` 先于 `1.0.0`），另一方据此构建后，第一方再发布含契约的正式版。引用纯类型版本的服务既不能合并 Manifest 也无法启动。

### 读取对端事件流的服务 {#a-service-that-reads-its-peers-streams}

订阅其他上下文发布事件流的下游服务，必须在类路径中拿到上游完整的 V10 契约（上游 api jar 内的 `META-INF/wow/contract.json`），否则在打开任何存储前就会直接拒绝启动：

```text
The service's contracts do not hold together:
- subscription <context>.<processor>.<function> reads context <peer>, which no Manifest declares
```

`-Pwow.contract.publish=false` 产物、`wow.peers.<context>.contract: manifest` 配置以及测试假对端均只覆盖同步调用，无法替代事件流契约。因此上游基础服务必须先发布完整 V10 api 契约，下游服务才能在本地启动。

## 前端 {#front-ends}

待上游服务契约稳定后，基于 Manifest 生成 V10 客户端开发前端（[HTTP 与 TypeScript 客户端](./http-and-clients)），并在切换窗口内、服务端验证通过之后且放开流量之前发布。旧前端无法对接 V10 服务：

| 破坏性变更 | 详见 |
| --- | --- |
| 每条命令独立路由；租户与所有者取自调用方，不再出现在路径 | [路由](./http-and-clients#routes) |
| `Wow-Wait`、`Wow-Request-Id`、`If-Match`、`Wow-Scope` 取代 `Command-*` | [请求头](./http-and-clients#headers) |
| RFC 9457 `application/problem+json` 且错误码全面重命名 | [错误](./http-and-clients#errors) |
| 聚合 ID 移至路径（`@AggregateId` 命令移至请求体），不再走请求头 | [不会产生类型错误的变化](./http-and-clients#what-changes-without-a-type-error) |
| 每个聚合统一单一查询路由（请求体 `kind` 区分操作），返回完整记录 | [路由](./http-and-clients#routes)、[客户端代码](./http-and-clients#client-code) |
| CoSec 宿主需重新登录，应用标识取自令牌 | [认证调用方](../operate/security#authenticate-callers) |

## 写入之前先盘点 {#inventory-before-any-write}

在向任何目标库写入前，书面盘点以下要素：

- 环境、负责人、数据库、限界上下文，以及 9.x / V10 精确版本号；
- 所有 9.x 源库（MongoDB 事件存储、`PrepareKey` 集合、补偿库）与 V10 目标库（日志、快照、预留、失败台账）；
- 每种聚合类型的流数量、实例数及 9.x 快照覆盖率；
- 所有 9.x 读写方及停止方式、外部 Kafka 事件消费者及目标 V10 流，以及全部 9.x 命令主题外部生产者（`wow.<context>.<aggregate>.command`，通过 ACL、client id 与源码排查：[迁移外部命令生产者](#move-the-external-command-producers)）；
- Kafka broker 与主题前缀：由于 9.x 状态主题与 V10 发布流默认同名（`wow.<context>.<aggregate>.state`），**复用 9.x broker 时务必设置 `wow.kafka.topics.prefix`**（否则 V10 订阅会在首条 9.x 记录处卡住，且回退时 9.x 会读到 V10 记录）；
- 每个 9.x 存储的备份及已演练通过的恢复流程；
- 9.x 侧前置项：事件集合 `(createTime, _id)` 追尾索引、9.x 服务运行时区与 CosId 号段状态；
- 已校验的 `migration-map.json`、V10 Manifest，以及集群内 `migrate-data` 运行拓扑（[在存储同集群内运行](./data#run-it-next-to-the-stores)）。

只要还存在未知写入方、未知负责人或未验证的备份，严禁启动写入。

## 演练必须留下什么 {#what-the-rehearsal-must-leave}

在隔离目标环境用生产规模数据副本跑完端到端演练，并沉淀六项证据：

1. 生产映射上通过的 `check` 与 `check --decode`（所有 9.x 事件可被 V10 模型正常解码；每个未读取的字段都由属性读取、在 `@Upgrade` 中移除、在它的类上用 `@JsonIgnoreProperties` 点名，或改映到组合 `lifecycle` 的 V10 领域事件之前，`check --decode` 都会失败）；
2. `import` 中断续跑无重复，且二次重跑零写入；
3. `compare` 报告中每一类差异均有合理解释并签字确认；
4. V10 服务在干净环境启动（不继承共享基础设施环境变量；若领域依赖本地时区则对齐 9.x `TZ`；全部分区顺利获取并保持）：验证对迁移聚合追加新版本、状态读取、查询、投影重建与导入的停放条目；
5. 实测耗时：离线全量 `import` + `compare` + `snapshot`，或在线终轮耗时；
6. 两条回退路径均演练通过，并附不可回退项清单。

### 演练服务群 {#rehearse-the-estate}

单服务演练全部通过后，在同一时刻截取全部服务的生产副本，于隔离目标库与隔离 broker 上合练整个服务群：

1. 并行运行各服务 `migrate-data`，端到端走完完整切换窗口并记录总停写时长与分阶段耗时。
2. 确认导入历史未误触发任何 Saga 或反应器（激活后至首条业务请求前，仅定时任务与被重试的导入停放条目会发命令）。
3. 跑通跨服务核心链路（如订单支付 → 预留库存），覆盖 Kafka 事件流与同步调用。
4. 演练两条服务群回退路径，并保留每个服务的 `export --dry-run` 判定结果。

## 不再轻易回头的那一刻 {#the-point-of-no-easy-return}

V10 产生写入后若想通过 `export` 回退，V10 写下的每条流都必须具备对应的 9.x 形态。请对照映射与 Manifest 提前梳理会关闭回退窗口的写入类型，交给切换决策人拍板：

- **超出映射 `toRevision` 的升级事件：** 例如 9.x `OrderCreated` 按修订号 `1` 导入，而 V10 按修订号 `2` 写入——V10 创建的第一笔新订单即关闭回退窗口。
- **V10 新增的事件或聚合类型**（无 9.x 对应映射），或**由多个 9.x 聚合合并而成的 V10 聚合**（多对一映射没有唯一的 9.x 导出目标）。
- **超出 BSON `Decimal128` 精确范围的小数**（超过 34 位有效数字或指数超出 `[-6176, 6111]`）：V10 JSON / PostgreSQL 可无损保存，而 9.x MongoDB `Decimal128` 无法精确表示。
- **聚合流中写入的 `wow.schedule.ScheduleSet` / `ScheduleCancelled`**（检查 Manifest 中该聚合的 `schedules`；`@OnSchedule` 任务的 `<context>.schedule` 留在 V10，不阻断 `export`）。
- **未映射的删除或恢复事件：** 若 9.x 历史上从未产生过删除/恢复，`draft-map` 不会自动生成映射，务必在导入前手动映射 `default_aggregate_deleted` 与 `default_aggregate_recovered`（`check` 对此仅报警告）。
- **与映射中已改名的 9.x 字段同名、而映射又没有把这个名字给任何 V10 字段的字段：** 映射写了 `"fields": { "oldAmount": "amount" }`，V10 事件又自带一个 `oldAmount` 字段，写回时就会覆盖由 `amount` 还原出来的那个。同一条目把另一个 9.x 字段改成了这个名字的，仍可写回（互换，或 `a` 改 `b`、`b` 改 `c` 这样的链式改名）；标了 `"tags": true` 的事件上的访问属性也可写回。但在该事件上，会还原成 `tags` 的字段不可写回。
- **9.x 的 `tags` 无法原样还原的访问属性**（标了 `"tags": true` 的事件）：事件里缺少该属性、类型不符或过长，或列表里有重复值或 `null`。该事件的载荷不是 JSON 对象时，同样不可写回。
- **9.x 修订号全被映射分给其他事件的事件：** 没写 `fromRevision` 的条目，按 9.x 存储中该事件的最新修订号写回（一个都没有时用 `0.0.1`），但跳过已有条目以相同 `fromRevision` 映射的修订号。一个都不剩时，该事件无法写回。
- **缺少映射所组合的生命周期事件的领域事件**（`"lifecycle"`）：9.x 会读出 V10 并未提交的删除、恢复或转移。
- **同一 9.x 聚合名下，两个租户或上下文的实例用了同一个 ID：** 9.x 对每个聚合名、ID 与版本只存一条流，不分租户与上下文，而 V10 分开存。9.x 里已被其他租户或上下文占用的 ID 也算在内。9.x 名称不同的两个聚合可以使用相同的 ID。重点核查以用户 ID 或其他固定名称作 ID 的聚合。
- **在映射排除的 ID（`excluded`）上写入的流**，无论哪个版本：9.x 仍保留着导入时略过的那个实例，有时还缺最初的几个版本。

要么接受从首条此类写入起切换即不可逆，要么将这些升版或新类型延后至回退窗口关闭后的下一版本发布。同时核查所有预留键命名空间：V10 仅存储键的[摘要](../guide/unique-keys#what-is-stored-of-a-key)，务必确认哪个事件或状态字段保存了键原文——无处取回原文的键在回退时无法还给 9.x。

## 一个窗口 {#one-window}

整个服务群共享一次停写窗口（离线服务在窗口内全量导入，在线服务在双跑追尾后于窗口内跑 `import --final`，总停写时长由最慢服务决定）：

1. **停止服务群全部 9.x 写入方。** 切断入口（网关、旧前端、定时任务、外部生产者），反复检查所有 9.x Kafka 消费者组 `LAG` 归零（避免 Saga 级联产生新事件），停掉所有 9.x 节点与补偿服务，记下**停止时刻**。*（V10 不会接手 9.x 未消费完的积压。）*
2. **备份全部 9.x 存储并核验可恢复性。**
3. **按 V10 日志库并行执行导入、比对与快照。** 离线跑 `check` + `import`，在线跑 `import --final`；确认每个服务 `compare` 仅含已签字差异且无未说明的未解决键或执行后运行 `snapshot`。只要**任意**一个服务未过关卡，立即中止并重启全部 9.x——此时没有任何 V10 写入（下一窗口的重跑范围见[离线切换](#the-offline-switch)第 4 步）。
4. **为发布的事件流主题预留足够保留期。** 传输 Sink 会把截至切换点的导入历史标为导入发布出去，供对端投影重建、对端 Saga/反应器自动跳过（[发布与消费事件流](../guide/published-streams#history-imported-from-9x)）。
5. **全量待机启动 V10 节点**（`wow.node.standby=true`，离线服务亦然），对照导入数据探测读取与查询接口。
6. **将外部 Kafka 消费者**从 9.x 主题切换至 V10 发布的事件流。
7. **激活全部服务的所有节点**（`POST /wow/node/activate`）。存在无环同步调用链（`SagaContext.call`、`QueryApi` 对端读取，或经 `wow.peers` 的 `CommandClient`）时，先激活被调用方再激活调用方，避免待机节点拒绝同步调用（命令主题消息会排队等待上下文激活）。
8. **等待 V10 追平并验证。** 等待[每个订阅都做完](#let-every-subscription-finish)，复核读取、查询、订阅与停放条目。*（任何探测写入命令都算 V10 写入。）*
9. **放开流量前决策：继续还是退回 9.x。** 若 V10 尚未写入，直接重启 9.x；若已有写入（定时任务、探测命令或重试了导入的停放条目），则经 `export` 回退（[回退](#roll-back)）。一旦放开流量，首条不可导出写入就会关闭回退窗口（[不再轻易回头的那一刻](#the-point-of-no-easy-return)）。
10. **发布前端、放开流量并启动 V10 外部命令生产者。** 在扩容或下一次发布之前，从每个服务的配置中移除 `wow.node.standby`（[迁移切换时的待机](../operate/topology#standby-for-a-migrations-cut-over)）。保持所有 9.x 服务停止。
11. **持续观测**各服务指标与跨服务核心业务流。

### 谁创建主题 {#who-creates-the-topics}

上下文自有主题只能由本上下文节点或运维创建，绝不由消费方创建（受 `wow.kafka.ddl` 控制，默认继承 `wow.ddl`）：

- **`auto`*（默认）*：** 节点启动时（含待机）自动创建本上下文的命令主题、回执主题与发布流主题，绝不修改已有主题。
- **`validate`：** 节点不建主题；若缺少自有主题或命令主题分区数与日志不一致则拒绝启动（`The topics of node … are not as it needs them (topic DDL validate)`），须由运维提前用 `kafka-topics --create` 建好。
- **消费方不建对端主题。** 对端主题缺失时节点照常启动并无限重试等待；激活后在等待期间 `/actuator/health/readiness` 的 `topics` 组件为 down（除非 `wow.health.topics.required: false`；待机时为 up 且标为 `standby`）。因此第 5 步全量待机启动（`auto`）或预先建表（`validate`）能保证第 7 步激活前全部主题已就绪。*（若 broker 主机名解析失败，节点会立即退出并指出 `wow.kafka.bootstrap-servers`。）*

## 在线：导入放不进窗口时 {#online}

仅当某服务实测的全量导入时长超出业务可接受停写窗口时，才选用在线模式。在线模式环节更多（持续 `tail`、待机节点、双跑与终轮两遍 `compare`/`snapshot`）；同一服务群内各服务可按各自导入时长独立选择离线或在线。

### 离线还是在线 {#offline-or-online}

依据演练实测耗时与业务停写预算决策并书面记录。在单台 runner 对 9.x 示例与视图存储（4 租户、50,000 订单含半数标签、12,500 视图）的实测中：

| 路径 | 总停写时长（9.x 停写 → V10 服务） | 分阶段耗时 |
| --- | --- | --- |
| 离线 | 136.7 s | 全量导入 43.1 s、比对 25.1 s、快照 44.1 s、双服务启动 18.0 s |
| 在线 | 102.8 s | 终轮导入 19.7 s、比对 27.8 s、快照 47.1 s、双服务激活 1.8 s |

*（上表测于 `snapshot` 新增访问属性盖章及初次 `import` 新增预扫描之前；请在你的演练中实测最新耗时。）* 离线停写随总历史增长，在线停写仅随双跑末尾之后的增量增长；全量放得进窗口的优先走离线。

### 在线切换 {#the-online-switch}

9.x 正常服务期间依次完成 `import` → `tail` → 双跑 `compare` + `snapshot`，同时以 `wow.node.standby=true` 启动 V10 节点（可读可查、以 `503 wow.node.standby` 拒写、自动建表建主题、V10 零提交）。在双跑期间完成所有差异签字，随后进入窗口：

1. **公布窗口、排空并停止 9.x 写入**（同离线）。
2. **执行最终备份并核验。**
3. **终轮增量：** 先停止 `tail` 释放租约，运行 `import --final`（若 `tail` 曾中断则改跑 `import --restart`），随后执行增量 `compare` 与增量 `snapshot`（[比对](./data#_5-compare)、[写入快照](./data#_6-write-the-snapshots)）。
4. **过关核验：** 确认终轮 `compare` 仅含已签字差异（未通过则直接重启 9.x，待机 V10 未产生任何提交）。
5. **探测待机节点**读取与查询。
6. **迁移外部 Kafka 消费者。**
7. **激活每个 V10 节点：** 在内部端口调用 `POST /wow/node/activate`（头 `Wow-Service: <服务名>`，体 `{"by": "<操作人>", "reason": "<原因>"}`；经 `GET /wow/node/standby` 核对状态）。激活即宣告停写结束。
8. **切换流量并启动 V10 外部命令生产者。** 在扩容或下一次发布之前，从配置中移除 `wow.node.standby`（[迁移切换时的待机](../operate/topology#standby-for-a-migrations-cut-over)）。保持 9.x 停止。
9. **持续观测**各项约定指标与业务信号。

## 迁移外部命令生产者 {#move-the-external-command-producers}

往 9.x 命令主题（`wow.<context>.<aggregate>.command`）发消息的外部生产者须在同一窗口随服务改造——V10 不读取 9.x 命令记录。**优先将这类生产者改为调用 HTTP 命令路由**（[路由](./http-and-clients#routes)），非 Wow JVM 应用可改用 `WowClient`（[调用其他服务](../guide/calling-services#outside-a-wow-host)），自动获得完整认证与准入保护。

确需继续直写 Kafka 的生产者须完成五项改造：

- **主题：** 每个上下文统一一条 `wow.<context>.commands`（加 `wow.kafka.topics.prefix` 前缀），分区数必须严格等于该上下文日志分区数（需开启 `wow.kafka.command-intake.enabled: true` 或按聚合路由，见[Kafka](../operate/kafka#durable-command-intake)）。
- **消息信封：** 改写为 `command` 类型信封 `{format, kind, id, type, payload, transport}`（[主题上的命令](../reference/protocols#commands-on-a-topic)）。9.x 格式记录会解码失败并停放键指向的聚合（无键则越过）。
- **键与分区器：** 键为聚合引用文本，必须使用 Wow 日志分区哈希而非 Kafka 默认分区器，确保落入分区属主节点。
- **无准入校验：** 摄入端直接信任记录中的操作人、租户与作用域（仅运行命令参数校验），务必用主题 ACL 严格限制写权限（[限制命令主题](../operate/security#restrict-the-command-topics)）。
- **访问策略：** 目标聚合启用访问策略时，记录必须携带 `caller`（主体与声明）；非 Saga 生产者切勿伪造 `causation`，或直接改走 HTTP 路由。

外部生产者按流量管理：第 1 步随 9.x 入口一并停止，贯穿导入与探测全程保持关闭，仅在切流步骤切换为 V10 版本启动（切忌提前对 V10 节点发消息，以免产生首笔 V10 写入关闭快速退路）。

## 回退 {#roll-back}

切换异常时严格按下方决策树执行，绝不混淆两条回退路径：

```mermaid
flowchart TD
    Q1["是否有任意 V10 服务已提交写入？"]
    Q1 -->|否：停在关卡或仍在待机| R1["快速回退：停 V10、切回流量、直接重启 9.x"]
    Q1 -->|是：探测、定时任务、停放重试或线上流量已写入| Q2["停 V10 入口、排空全部订阅、停 V10，运行 export --dry-run"]
    Q2 --> Q3["服务群全部上下文都允许导出？"]
    Q3 -->|是：VERDICT 全部允许| R2["导出回退：逐服务跑 export、手工对账键与补偿、启动 9.x"]
    Q3 -->|否：出现 REFUSED / CONFLICT 或窗口已关| R3["窗口已关闭：留在 V10 并向前修复"]
```

| 当前状态 | 回退动作 | 需手工对账项 |
| --- | --- | --- |
| **V10 尚无任何写入**（关卡拦截、仍处待机或首笔提交前切回） | 停 V10、切回流量、在未动过的存储上重启 9.x | 无 |
| **V10 已有写入，且全部上下文 `export --dry-run` 允许导出** | 停 V10 写入、排空订阅、运行 `export`、重启 9.x *（演练中导出并核验 16,914 条订单与 16,815 条视图命令耗时 52.9 s）* | 还原预留键、结清补偿、补齐 9.x 投影、切回外部生产者（见下） |
| **任一上下文报 `REFUSED`、`CONFLICT` 或窗口已关闭** | 无法经 `export` 完整回退；单独重启 9.x 会丢 V10 写入 | 留在 V10 并向前修复 |

**`export` 后的非事件流状态对账**（仅事件流可导出；停最后一个 V10 节点前先让 `wow.reservation` 处理完毕并了结它停放的条目，确保提交占下的键都已确认）：

1. **提取变更摘要：** 从切换后提交的日志 `key_changes` 字段取出全部键摘要及命名空间（仅取摘要，勿凭日志次序推断归属）。
2. **查清当前持有者：** 按 `key_digest` 查询 `wow_reservation__…`。那一行的 `reservation` 是一段 JSON 文本，其中的 `conf` 用 `tenantId` 和 `id` 写明现在持有该键的聚合；没有这一行表示没有人持有。如果该行没有 `conf` 但还有 `holds`，不要当作空闲（例如运维在重新预留后跳过了 `wow.reservation` 上停放的条目）：对照导出日志里的 `key_changes`（`hold` 与 `reserved`）核对每个 hold 的 `id`，凡是已被提交点名且其聚合此后未释放的 hold 仍持有该键；只有在没有任何有效 hold 时才算没有人持有。
3. **还原键原文：** 有人持有的从导出事件或聚合状态还原（按决定函数规则规范化，如 `"Contoso"` → `"contoso"`），已释放的在 9.x 存量键中查找，并核对[摘要](../guide/unique-keys#what-is-stored-of-a-key)一致。无处找回原文的已占键会在回退中丢失。
4. **写回 9.x `prepare_<name>`：** 在 9.x 放开写入前，将当前持有的键赋给 V10 持有者（覆盖旧主），并删除已释放的键。
5. **结清 9.x 补偿：** 启动 9.x 补偿服务前，在 9.x 结清 V10 中已不再停放的导入 Saga/事件处理器执行，保留投影执行供 9.x 重跑。
6. **切回外部命令生产者**至 9.x 构建与旧主题（切换彻底稳定前保留 9.x 构建产物）。9.x 快照会在下次写入或重建时刷新。

**经 `export` 回退后的二次切换：** 重新导入会把切换点推进到二次导入末尾（越过首轮导出流与新 9.x 写入）；服务自身 Saga/反应器从上次检查点续跑并跳过二次导入的 9.x 写入，投影照常重建。为回退停 V10 前务必先[让每个订阅做完](#let-every-subscription-finish)，防止首轮尚未发布的流在二次切换时被误标为导入而跳过。

### 让每个订阅做完 {#let-every-subscription-finish}

只看一次 `wow.subscription.backlog == 0` 并不保险。停止入口后，需在每个节点同时确认**三项全部成立**：

- **全部主题已加入：** 健康检查 `topics` 列出所有订阅主题且无正在加入的项（未加入主题不会上报积压指标）。
- **无 `failing`、`unread`、`unreadPartitions` 或 `paused` 订阅：** 检查健康端点 `subscriptions` 组件（源或分区不可读时，对应积压指标停留在旧值，常表现为 0）。
- **连续多次查看 `wow.subscription.backlog` 均为 `0`：** 各节点独立每 10 秒采样一次水位；新增主题分区默认需 30–60 秒才被纳入统计。

### 服务群的回退 {#roll-back-the-estate}

服务群**要么整体回退，要么不回退**：

- **全部 V10 服务均无写入：** 停全部 V10 服务、切回流量、重启全部 9.x 服务。
- **任一 V10 服务已有写入：** 切断整个服务群入口、等待[每个服务的每个订阅都做完](#let-every-subscription-finish)、停全部 V10 节点，并对每个日志库运行 `export --dry-run`。整个服务群的回退窗口以最早关闭窗口的那个服务为准（[不再轻易回头的那一刻](#the-point-of-no-easy-return)）。仅当所有判定均放行时，逐一 `export`、完成键/补偿/9.x 投影读模型手工对账（9.x 不会把导出流发往事件总线），再整体重启 9.x。

## 没有联系的服务 {#a-service-with-no-links}

不消费他方事件、不向他方发命令或发起 HTTP 调用、也不共享 api jar 的孤立 9.x 服务可独立切换：默认走下方[离线切换](#the-offline-switch)，全量导入超时则走[在线切换](#online)。

### 离线切换 {#the-offline-switch}

1. **公布窗口，停止 9.x 写入与外部生产者**，反复排空全部 9.x 消费者组 `LAG` 至 0，停止 9.x 节点与补偿服务并确认无残留写入方。*（9.x 未消费完的积压 V10 不会接手，且 `compare` 不可见。）*
2. **备份 9.x 存储并验证备份。**
3. **运行 `check`，随后运行 `import`。**
4. **关卡验证（`compare`）：** 确认仅含已签字差异且无未解释的 `UNRESOLVED` 键或执行，否则直接重启未动过的 9.x。*（下一窗口在原检查点重跑 `import` 仅补新流、不重扫键与补偿；含键或补偿的服务应规划 `import --restart`，或建好提交时间索引后走 `tail --once` + `import --final`。）*
5. **生成快照：** 运行 `snapshot`。
6. **启动 V10** 并探测对迁移聚合发命令、状态读取、查询、订阅与停放条目。
7. **迁移外部消费者**至 V10 发布的事件流。
8. **切换流量与 V10 外部命令生产者**（[迁移外部命令生产者](#move-the-external-command-producers)），随后扩容。保持 9.x 停止而非立即删除。
9. **持续观测**错误率与错误码、延迟、等待、订阅滞后、停放聚合与外部消费者。

## 删除 9.x 的键 {#delete-the-9-x-keys}

`migrate-data` 为与在线 9.x 对齐会保存 `PrepareKey` 原文（可能包含邮箱或用户名）。切换最终定案、不再运行 `import` 后，务必清理所有残留原文：

- **文件检查点：** 删除检查点文件、同目录 `<checkpoint>.reservations.jsonl` 及中断残留 `<checkpoint>.*.tmp`；
- **目标库检查点：** 删除或清空 `wow_migrate_checkpoint` 与 `wow_migrate_imported_key`；
- **工具输出日志：** 删除保存的包含未安置、已释放或差异键名的终端输出。

## 报告 {#report}

归档本次切换报告：离线/在线选型依据；服务群依赖图、环、耦合边与停止时刻；模块准备顺序；完整盘点表；演练证据（每条命令退出码与计数）；已签字的差异种类；不可回退类型与决策；窗口各阶段实测耗时；以及实际执行的切换清单。*数据已导入*、*V10 已服务*、*消费者已迁移*、*回退已演练* 是四个独立事实，互不替代。
