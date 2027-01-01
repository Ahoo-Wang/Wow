---
title: 升级部署
description: 用滚动更新升级服务，哪些可以并行运行，格式、状态修订号、事件和 Manifest 怎样让升级保持安全，以及主版本会改变什么。
outline: deep
---

# 升级部署

Wow 原生支持**相邻 10.x 次版本（`10.N` → `10.N+1`）的零停机滚动升级**：新节点在旧节点旁平滑启动并接管分区，构建期 Manifest 兼容性门禁（`checkWowManifest`）在上线前拦截破坏性变更，状态结构升级则自动在后台原地重建快照，全程不中断业务流量。

| 变更类型 | 推荐发布方式 | 内置安全保障 |
| --- | --- | --- |
| **Wow 次版本（`10.N` → `10.N+1`）** | 逐次版本标准滚动更新 | `wow_format` 结构版本号、增量兼容线上协议、对端读闭失败（fail-closed） |
| **事件结构演进** | 新增可选字段、提升 `@Revision` + `@Upgrade`，或新增事件类型（先升消费方） | `checkWowManifest` 校验历史事件可读性与消费方升级链 |
| **状态结构变更** | 提高 `@AggregateRoot(stateRevision = n)` 并滚动发布 | 后台原地重建快照，存储层阻止旧节点覆盖已重建的新快照 |
| **访问属性变更** | 新增属性（或提高 `accessRevision`）并滚动发布 | 旧节点全部下线后自动后台遍历补章；`checkWowManifest` 拦截破坏性删除 |
| **破坏性契约变更** | 升级服务主版本，或在旧命令旁新增命令 | `checkWowManifest` 对比 `manifest/baseline.json` 并在构建期阻断 |

> [!NOTE]
> 从 **10.0.0 预发布版**（`alpha`、`beta`、`rc`）升级到 10.0.0 正式版**不能**做滚动更新：需先停止预发布版节点，再在空存储上启动 10.0.0（[从 10.0.0 预发布版升级](#from-a-10-0-0-pre-release)）。

## 两个版本并行 {#two-versions-side-by-side}

在同一主版本内，单个服务的相邻次版本节点（`10.N` 与 `10.N+1`）可在滚动更新期间安全混跑，不同服务的相邻次版本亦可正常互调；同一次版本内的修订版（patch）完全互通。节点间内部通信协议（`@InternalWowApi`，非公开 API）与存储格式同步按增量演进：

- **存储格式（`wow_format`）。** 格式按表/集合结构而非按行记录版本：每张日志、快照与定时器表都在 `wow_format` 中登记格式号（Elasticsearch 索引记在 `_meta.wow_index` / `_meta.wow_format`）。即便在 `ddl: none` 下，各存储仍会校验已有结构的 `wow_format`，拒绝本版本读不懂的格式。
  - 同一格式内：读方忽略未知字段；新增列/字段必须可空或带默认值（绝不向非空基本类型写入 `null`，`access` 属性仅限 `String`、`Long`、`Boolean` 及其数组）；加在旧节点会整块回写的子文档（`holds`、`retry_spec`、定时器、快照）上的新字段需容忍混跑期间被旧节点覆盖。
  - 支持的增量结构变更会就地生效：PostgreSQL（`ADD COLUMN IF NOT EXISTS`）、ClickHouse `_state`（[状态 schema 变化时](./clickhouse#when-the-state-schema-changes)）与 Elasticsearch 映射（[后来映射的字段](./elasticsearch#field-mapped-later)）。
  - 破坏性结构变更（删列、改名、收窄类型、收紧约束、改变存储语义）会递增 `wow_format` 并跨两个次版本完成：首个次版本先同时读新旧格式但只写旧格式，待全量升级后再由下一版本切换为写新格式。
- **线上协议格式。** 内部端口的转发、信号、成员与备机路由，以及 Kafka 信封、命令、回执、等待信号与 `Wow-Call` 均携带格式号并按增量演进：新成员必须可选，带默认值成员绝不写成 `null`，删除或语义变更跨两个次版本（先读者后写者），转发拒绝（`refused`）始终表示“未执行”，10.x 内内部路由与 `Wow-` 请求头只增不删（不认识的 `Wow-` 请求头会被忽略）。
- **枚举演进。** 新增枚举值（结果状态、等待跳阶段、Manifest `creation` 等）同样先发布读方再发布写方。封闭存储枚举（`Recoverable`、`SnapshotFill`）在 10.x 内永不新增值。
  - 旧读方宽容解析开放枚举中的未知值为 `UNKNOWN`：节点绝不把未知命令状态当作成功或终态拒绝（各运行时源按同一请求 ID 以 `wow.command.unknown` 重试，HTTP、进程内调用与客户端统一返回 503 `wow.command.unknown`）；未知等待跳阶段会被丢弃，让等待安全超时而非返回错误结论。
  - 旧节点对不认识的 `LedgerRequest` 保持原样并跳过自动重试，等待已升级的分区属主接手处理。
  - Manifest 读方忽略含未知枚举值的条目（命令 `creation`、聚合 `ownership`、订阅类型/起点、错误 `retry`）并记日志；`@ahoo-wang/wow-generator` 在重新生成前同样省略未知错误码。旧版视图存储前端会把新增视图类型列为分析视图并拒绝打开，但保留原始存储数据。服务端对入站请求中的未知枚举值依然严格拒绝。
- **对端读按闭失败（fail-closed）。** 对端读请求若包含目标节点不认识的查询成员、查询参数或 `Wow-Reveal` 取值，直接返回 `400` 拒绝，绝不静默忽略；使用新查询特性需两端同步升级。
- **定时规则与定时器状态严格校验。** 定时规则种类、cron `misfire` 模式与定时器状态不做宽容解析。旧节点遇到不认识的定时规则会按条隔离跳过（快照回退日志重放、定时器延后）而非拖垮整批或整分区，因此新增规则或状态需跨两个次版本（先全节点可读，下版本再写入；见[协议](../reference/protocols#format-versions)）。
- **新版 cron 语法或 JDK 时区数据。** 混跑期间若旧节点持有分区，定时器在发送时间槽前即失败并按退避重试（`wow.timers.max-attempts`，默认退避累计约 8 分半钟——若停放写台账失败或目标繁忙则更长，若此前已有发送失败占用次数则更短）。尝试耗尽前若分区切到新节点，新节点会自动触发；若先耗尽次数，则停放在 `wow.timers.sends` 下待发布完成后手动重试。过期阈值（`wow.timers.expires-after`）按重试到期时间判定，而非原时间槽时间；合并后的后续时间槽则按自身时间判定。
- **Manifest `requires` 标记。** 若 Manifest 改变了既有段语义，会在 `requires` 中声明标记；不认识该标记的读方直接拒绝解析，避免误读。
- **配置键。** 承诺键在整个 10.x 内保持名称、含义与默认值不变（[配置键级别](./configuration#key-levels)）。在[配置项](../reference/configuration)与[模块配置项](../reference/module-configuration)中标为**调优**或**实验性**的键，可在 10.x 次版本中改名、移除或更改默认值，并在发布说明中列出；移除调优或实验性键的次版本在启动时仅告警而不拒绝启动，因此同一份配置文件在滚动升级期间仍可同时启动相邻的两个次版本。
- **不兼容变更**一律留待下一个主版本，并配套迁移工具。

### 滚动更新期间的共享存储 {#shared-stores-during-a-rolling-update}

`10.N` 与 `10.N+1` 节点混跑共用后端时，各存储遵循以下兼容约束：

- **PostgreSQL：** 同一格式内新增列须可空或带默认值（`ALTER TABLE ... ADD COLUMN IF NOT EXISTS`）；既有列的类型、排序规则、`NOT NULL`/`CHECK` 及 `PRIMARY KEY`/`UNIQUE` 约束不变。新增非唯一索引使用全新名称（在线表用 `CONCURRENTLY` 创建），不得修改或删除旧节点启动校验的索引。
- **MongoDB：** 新增索引使用新名称，不改动既有同名索引的键、选项或部分过滤条件；日志分区计数块协议（`counters.blocks`）与唯一键布局在同一格式内固定。**混跑期间严禁在旧次版本节点上调用 `POST /wow/ops/query-indexes/drop-unplanned`**：必须待全部节点完成升级后再执行，避免旧节点误删新版本计划的索引。
- **Kafka：** 每条 Wow 记录携带 `wow-format`、`wow-kind` 请求头与合法的 `AggregateRef` 消息键，旧节点遇到不可解码或更高格式记录时仅按单个聚合停放，不阻塞整分区。为命令新增属性前必须先升级接收方（[为命令新增属性时的发布顺序](#your-code-the-contract)），自 10.0.0 正式版起新增命令或回执元数据须容忍旧中继节点省略（更早的 10.0.0 预发布版写入的命令不含 `replyTo.partition`，新版本不会读取——请按[从 10.0.0 预发布版升级](#from-a-10-0-0-pre-release)清空并重建 Kafka 主题）。状态主题分区数须为整除 `4096` 的 2 的幂（不少于日志分区数）；回执主题分区数不少于日志，不足时在升级前补齐；命令主题分区数与日志一致且终身不可变更。
- **Elasticsearch：** 映射仅按增量追加顶层属性与 `dynamic_templates` 项（保持既有模板顺序）；既有字段类型、分词器、`ignore_above`、`_meta.wow_index` 及别名写入语义不变。旧节点覆盖快照文档时不会保留未知顶层字段，但为事件文档盖章时会保留它们。
- **CoCache（共享状态视图）：** `wow.<context>.<aggregate>` 缓存存储脱敏后的原始状态 JSON 并由读方本地投影，混跑时新增可选状态字段天然保留不截断。未来可能新增常量的领域枚举应配置 `@JsonEnumDefaultValue`（或可空回退）；否则——以及新增 `@JsonSubTypes` 子类型时——须先升级消费方再由属主写入新值。给既有字段新增、移除或修改 `@Sensitive` 不改变状态的 `schemaFingerprint`，只改变 `sensitivityFingerprint`。两个版本的属主节点同时写入该缓存期间，所有属主都只驱逐条目而不写入，因此旧版本不会再把新标为敏感的值未经脱敏地存进去；每个属主在分区启动时和写入时把自己的指纹写进共享缓存，每次有效 30 秒，并最多每 5 秒查看一次其他属主的指纹（每个节点记一条 WARN，结束时记一条 INFO）。状态类声明的敏感值与本节点 Manifest 不一致时，Sink 同样驱逐条目。两者都不改变已缓存的内容：旧版本在新版本启动之前写入的状态，或在新版本属主 30 秒未写入该类型期间写入的状态，会保持未脱敏，直到其聚合再次提交或 `wow.cocache.ttl` 到期；由旧版本属主应答的未命中读取，在其 10 秒的填充期内仍按旧版本的规则脱敏。因此请在最后一个旧版本节点停止后清理该缓存的条目。

因此请始终**一次只升级一个次版本**，待滚动完全结束后再进行下一次升级。该保障自 10.0.0 正式版起生效（[从 10.0.0 预发布版升级](#from-a-10-0-0-pre-release)）。

节点启动时会核对这一点，备机节点在激活时核对：同一服务里若有存活节点属于另一个主版本，或次版本相差超过一（更旧或更新），它就拒绝，并写明那个节点和它的版本。运行中的节点从不因此停止。预发布版和快照版算作它的次版本，所以这项检查发现不了 10.0.0 预发布版与 10.0.0 并行。版本缺失或无法解析时只告警并放行。被强制终止的节点在最后一次心跳之后，最多 `wow.cluster.member-ttl`（10 秒）内仍算存活；因它而被拒绝的启动，等其过期后重试即可成功。

**回退两个或更多次版本不是滚动更新。** 先停止该服务的全部节点，再启动旧版本。旧版本仍会拒绝它读不懂的存储格式，所以能逐个次版本回退时就逐个回退。

## 你的代码：事件 {#your-code-events}

滚动更新期间新旧节点会并发读取同一事件日志，事件类演进应选用以下四种安全模式之一：

- **新增带默认值的可选字段：** 无需提高修订号（Jackson 非标准反序列化类除外）。发布完成前，旧节点会在忽略该字段的前提下计算并发布状态；新节点识别后会在后续维护轮次或缓存外加载时自动从日志重写这些快照，列表、计数与聚合随即恢复准确（CoCache `getAll` 最多滞后 10 秒）。期间查询响应会附带 `Wow-Freshness: rebuilding`（若全量回滚，则会持续到再次运行新节点或在 `@JsonIgnoreProperties` 中声明该字段）。
  - 若**状态**也同步新增了字段而未提高 `stateRevision`，历史快照只会在后续提交/加载时按需补齐，期间快照查询会持续报告 `Wow-Freshness: behind`（启动时及每小时检查），直至所有旧形态快照全部重写（对启用快照的聚合，只要 `state.fingerprint` 在 `stateRevision` 未变时发生变动，`checkWowManifest` 与 `updateWowManifestBaseline` 就会点名下一个 `stateRevision`：由字段级重写提示给出，没有这类提示时由 `Wow-Freshness: behind` 形态提示给出）；提高 `stateRevision`（同一次发布内的多次改动合升一次即可）可一次性预重建并恢复 `current`（[改变状态的结构](../guide/event-evolution#change-the-state-s-structure)）。
  - ClickHouse `_state` 行、状态主题记录及其下游投影仅随聚合下次提交更新（如需立即全量刷新 ClickHouse，请提高 Sink 代数：[重建数仓](./clickhouse#rebuild-the-warehouse)）。若希望彻底避免混跑偏差，可提高事件 `@Revision` 并附带原样返回记录的 `@Upgrade`；发布后按 `schemaFingerprint` 排查受影响行见[旧节点怎样对待新字段](../guide/event-evolution#what-an-older-node-does-with-a-new-field)。
- **其他结构变更（提高 `@Revision`）：** 提高 `@Revision(n + 1)` 并编写从 `n` 开始的 `@Upgrade`（[演进事件](../guide/event-evolution)）。由于 `@Revision(n + 1)` 同时读写新修订号，不存在“先读后写”过渡版本：旧节点下线前遇到 `n + 1` 会让该聚合命令失败并在订阅中停放。若业务不能接受混跑停放，请改用新增事件类型。
- **新增事件类型（先升读方）：** 节点遇到未知事件类型会让命令失败并停放订阅。请先发布包含新事件类与溯源函数的版本，待全量上线后再发布产生该事件的版本。
- **退役事件类型（分两步）：** 先发布停止产生该事件的版本（保留其类与溯源函数）；待滚动完成后，再在下一版本列入 `@AggregateRoot(retiredEvents = [...])`（[让事件退役](../guide/event-evolution#retire-an-event)）。若在旧版本仍在产出时就将其退役，新节点会在发布流中静默略去该事件并在加载状态时跳过它。
- **跨服务消费者：** 未升级 API 依赖前，订阅整条流的消费方会将新修订号作为 `PublishedEvent` 读入，而按事件类声明的类型化处理函数会失败并停放聚合（[发布与消费事件流](../guide/published-streams#events-the-subscriber-has-no-class-for)）。请**先升级消费者**，使用伴生对象中已携带 `@Upgrade` 的新版 API，这样类型化处理函数即可平滑兼容新旧修订号（[随类而行的升级函数](../guide/event-evolution#an-upgrade-that-travels)）。

### 把升级函数移到事件的类上 {#move-an-upgrade-to-the-event-s-class}

写在领域模块中的 `@Upgrade` 只服务于本服务自身日志；跨服务消费者遇到旧修订号记录时会停放（除非晚于生产者部署）。要让消费者也能升级已发布历史记录，只需将已发布事件的 `@Upgrade` 原样剪切到 `api` 模块对应事件的伴生对象中（两处同时保留会导致构建失败）：

- 支持分步迁移：消费者从“其后所有升级函数都已位于事件类上”的最早修订号起可读。
- 使用 `expectUpgradesReadPublishedRecords` 对照真实发布记录验证迁移后的升级函数，发布 `api` 模块，待消费者升级后再提高下一个修订号。
- 对 `api` 模块中的事件，`checkWowManifest` 禁止兼容线内消费方可读的最早修订号升高：缺少类上升级函数或将升级函数移回领域模块均会阻断构建（[兼容检查](../guide/manifest#the-compatibility-check)）。

## 你的代码：状态 {#your-code-state}

状态结构变更时，提高 `@AggregateRoot(stateRevision = n)` 并直接滚动发布：

- 新节点以修订号 `n` 声明快照表，并在后台原地重建快照。
- 旧节点继续按旧修订号写入，存储层会阻止其覆盖已重建的新快照并将对应快照标为陈旧（stale）。
- 旧节点收到此类拒绝后、推进快照订阅检查点之前，会先在已声明的修订号上把快照表标为待重建——即便旧节点随即崩溃，要么重建标记已持久化，要么新接管分区的节点会从旧检查点重放该条目。
- 若发生回滚，只有当所有更高修订号节点全部下线后，声明才会降回旧版本（[重建与重放](./replay#snapshots-raise-the-state-revision)）。

ClickHouse 展平视图遵循同样的单调规则：写入者只会用更新的定义替换视图，重启的旧节点不会回退新视图（[ClickHouse](./clickhouse#schema-management)）。

## 你的代码：访问属性 {#your-code-access-attributes}

- **存储层：** 新增或删除访问属性无需手工迁移，旧版本最后一个节点停止后，节点会自动在后台遍历历史补章。
- **契约门禁：** 新增属性属于增量变更；删除、重命名或修改类型/多值性会被 `checkWowManifest` 判定为破坏性变更（引用该属性的策略或调用方会失效），需留待下一个兼容线（主版本）或显式按破坏性变更更新基线（[Manifest 与兼容](../guide/manifest#the-compatibility-check)）。
- **Elasticsearch：** 在 `ddl: validate` 下须先为每个快照索引添加新属性映射，否则节点拒绝启动；即使在 `ddl: auto` 下，修改已有属性的映射类型也会在启动时被拒绝，直至重建该索引（[Elasticsearch](./elasticsearch#field-mapped-later)）。
- **ClickHouse：** 在 `ddl: validate` 下须先为 `_state` 添加新计算列（并更新 `_state_flat`）再滚动节点，否则节点拒绝启动；即使在 `ddl: auto` 下，修改属性或访问属性的计算列类型也会在启动时被拒绝，直至删表重建（[ClickHouse](./clickhouse#when-the-state-schema-changes)）。
- **修改派生逻辑：** 若属性的名称、类型与多值性均未变化，只是派生公式改变，请提高 `@AggregateRoot(accessRevision = n)` 以触发后台历史遍历（回滚后同样会再遍历一次，见[重建与重放](./replay#access-attributes)）。不提高修订号时，Wow 无法感知派生公式变更，历史记录会沿用旧值直至各聚合再次提交。
- **由新增事件字段派生的属性：** 在新增该字段的版本中同时提高 `accessRevision`。旧节点停止前，计算这类聚合的状态时缺少该字段，因此不会写入它的任何访问属性：旧节点提交的流不带属性（访问策略下的事件查询不返回它），旧节点不会给它的历史盖章，写出的快照也只带末条流上已有的属性，没有则为空（在新节点重写之前，访问策略下的快照查询不返回它）。凡含有这类事件的聚合都是如此，即使属性并不依赖该字段。`wow.access` 需要在旧节点上盖章的聚合会停放，留给新节点；访问遍历也会等待新节点（[重建与重放](./replay#access-attributes)）。最后一个旧节点停止后，提高 `accessRevision` 触发的遍历会补齐全部聚合。
- **移除事件字段：** 请在事件类的 `@JsonIgnoreProperties` 中列出它。类既不认识也未列出的字段会被视为更新版本写入的字段，因此在声明了访问属性的类型上，凡含有这类事件的聚合都会持续提交不带属性的流。

## 你的代码：契约 {#your-code-the-contract}

服务暴露的命令、事件、状态与错误码共同构成对外契约。每次构建时，`checkWowManifest` 会将生成的 Manifest 与 `manifest/baseline.json` 对比，拦截破坏客户端的变更（删除命令或事件、新增必填字段、删改字段类型等）。确认有意变更后，通过 `updateWowManifestBaseline` 更新基线并与代码一同评审（[测试服务](../guide/testing-services#check-the-contract)）。同一兼容线（服务主版本）内拒绝破坏性变更，需升级服务主版本或在旧命令旁新增命令。

**需要重点留意的契约与发布顺序规则：**

- **Java record 命令的 `@AggregateId` 命名：** 当 `@JsonProperty` 或 `@JsonNaming` 重命名了 Java record 的 `@AggregateId` 组件时，Manifest 中的 `idProperty` 取 Jackson 序列化后的字段名而非原始组件名。请重新生成客户端；此前按组件名记录的基线会被识别为 `idProperty` 迁移（破坏性变更），需重新记录基线。
- **Manifest 差异判定规则：** 移动或移除命令的 `idProperty` 属于破坏性变更。重命名命令/事件并将旧简单名或全名保留为别名属于增量变更；别名在简单名与全名间切换视为无变更；多态字段改为可选属于增量变更；未改动且备选项有重叠的 `anyOf`/`oneOf` 不再误报变更。
- **与契约成员重名的聚合（`NAME`、`Errors`、`Wait`）：** 帕斯卡命名撞名的聚合在 Kotlin 与 TypeScript 生成契约中统一命名为 `<Name>Aggregate`（例如 `errors` → `ErrorsAggregate`，`wait` → `WaitAggregate`）。重新生成客户端或重建 `api` 模块后按编译器提示更新引用即可。
- **为命令新增属性时的发布顺序：** 任何外部入口传入未知命令属性都会被服务拒绝（返回 `wow.command.malformed` 及 `unknown-property` 违规项），包括 HTTP 端口、对端调用、命令主题与节点间转发。
  - 始终先升级**接收方**节点，再升级发送新属性的调用方、对端服务或命令主题生产者。
  - 同一服务内部亦如此：旧节点会拒绝新节点转发或从主题读到的含新属性命令（并将 `wow.command.malformed` 返回给等待方及 Saga 的 `@OnRejected` 处理器，除非该命令在命令主题重试时已经提交）。若同服务内 Saga 需要派生该命令，请在版本 1 新增属性，待全量上线后在版本 2 再填充发送。
  - 本上下文的定时命令按存储事件方式宽松读取（之后的发布放弃的属性会被略去）；而发布若不声明就去掉属性，`checkWowManifest` 会拒绝：由命令的类在 `@JsonIgnoreProperties` 里点名它，或由唯一一个同类型的新属性接管它（`@JsonAlias`），或者为新的结构使用一个新命令（[Manifest 与兼容](../guide/manifest#the-compatibility-check)）；跨上下文定时命令到期时发送到目标入口，若目标已移除某属性则会被目标拒绝为 `wow.command.malformed`。
- **新节点预约、旧节点设定或触发的定时命令：** 本上下文定时命令因宽松反序列化且不带修订号，混跑期间旧节点设定或触发新节点带新字段的定时命令时，会丢弃自己的类不认识的属性并静默提交（不停放、不记日志；由定时器直接发往另一上下文旧节点时会被目标入口拒绝，而跨上下文 Saga 发往目标的 `SetSchedule` 仍由目标按宽松模式解码并丢弃该字段）。当本服务 Manifest 调度的命令体新增字段时，`updateWowManifestBaseline` 会在 `manifest-baseline.txt` 与控制台打印一条滚动升级提醒且不因增量更新失败，`checkWowManifest` 也会在 `manifest-compatibility.txt` 与控制台的基线差异或破坏性报错旁打印该提醒，直到更新基线。仅由其他服务 Saga 调度的命令，目标服务构建时不会打印该提醒。请等滚动完成后再定时带新属性的命令，或提前一个版本新增属性。反之，新节点触发旧节点存下的定时命令时，可空或带默认值的属性取默认值，而必填属性或 Java 创建者基本类型会读取失败、重试并停放（[Java 创建者接收的基本类型](#a-primitive-a-java-creator-takes)）。

## 发布期间的订阅 {#subscriptions-during-a-rollout}

分区迁移到新节点时会连同检查点一起移交，订阅从原位置无缝继续。新版本新增的处理函数按类型决定起始位置（[订阅](../concepts/subscriptions#replay-and-backfill)）：投影从头开始；本上下文的 Reactor/Saga 从末尾开始；跨上下文 Reactor/Saga 在本服务首次消费该流时从头开始，否则从末尾开始。可通过 `@OnEvent(start = ...)` 或 `wow.subscriptions.[<context>.<processor.function>].start` 显式覆盖。

订阅名称即其身份标识，上线前务必核查改名：

- **重命名处理器或处理函数会创建一个全新订阅。** Saga 与 Reactor 会从末尾开始（跳过未处理事件），投影会从头重建读模型；旧名称下的检查点与停放条目会变成孤儿滞留。
- **用 `@Name` 钉住旧名称**，改名类或函数即可无缝延续原有检查点。
- **留意启动告警。** 新节点首次启动时会对孤儿检查点打印警告，并可在 `GET /wow/ops/subscriptions` 中查看（[ops 服务与控制台](./ops-console#rename-and-rewind)）。
- **回卷唯一方式是换用新名称。** 检查点只进不退；需要从更早位置重跑流时，用新名称搭配更早的 `start` 位置部署。

### 跨上下文 Saga 拒绝的停放归属 {#cross-context-saga-rejections}

当跨上下文拒绝回执没有匹配的 `@OnRejected` 处理器（或处理器未通过 `rejected.accept(...)` 接受该错误码）时，Wow 会将源聚合停放在**派生处理函数的订阅**下（位于该次执行版本），而不再停放在 `wow.receipts.<context>` 下。自动重试会重跑派生处理函数（并以相同 ID 重跑该聚合后续提交），与本上下文内 Saga 拒绝保持一致（[处理函数之间的顺序](../guide/sagas#order-between-handlers)）。

仍停放在 `wow.receipts.<context>` 下的拒绝——补偿命令拒绝，或派生处理函数已删除、不再匹配源聚合、所读来源无法按版本重读——会标记为 `UNRECOVERABLE`（不自动重试，需运维跳过或发版解决）。此前仅监控 `wow.receipts.<context>` 的告警、看板与值班手册，请改为关注对应的派生 Saga 订阅。

## 节点离开时的调用 {#calls-while-a-node-goes}

- **优雅停机（滚动更新）：** 离开节点在内部端口保持响应的前提下移交分区、排空在途请求，再关闭连接。随后到达的调用连接失败，在同一次尝试中立即切往下一节点，最多只多花一次连接超时（`wow.peer.connect-timeout`，默认 2 秒）。
- **异常失联（强删 Pod 或主机宕机）：** 已发往失效连接的调用需等到等待超时加宽限期（默认 12 秒）后由订阅重试。故障节点在下次节点列表刷新（最多 30 秒）前仍留在缓存中，落到其其他连接上的调用同样承担该耗时。

## 不能改变的设置 {#settings-that-must-not-change}

`wow.log.partitions` 在日志创建后即永久固定，同一服务的所有节点必须保持一致的存储布局（[配置服务](./configuration#what-must-match-across-nodes)）。

## Jackson {#jackson}

Wow 的 JSON 引擎已在 **Jackson 3.1 与 3.2** 上通过完整测试。Spring Boot 4.2 默认管理 3.1（使用 Boot parent 的 Maven 构建以及使用 `io.spring.dependency-management` 的 Gradle 构建均默认解析 3.1）；若 Gradle 构建用 `platform(...)` 引入 Boot BOM 且类路径带有 `springdoc`，`swagger-core` 3 会将其抬升至 3.2。

在应用了 `me.ahoo.wow` 或 `me.ahoo.wow.service` 插件的 Gradle 构建中，插件默认（`wow { alignJackson = true }`）在非发布依赖作用域 `wowJacksonPlatform` 中将所有 JVM 编译与运行类路径的 Jackson 3 对齐到 Spring Boot BOM 版本——发布的 POM 与 Gradle 元数据不携带 enforced platform，升级 Spring Boot 时 Jackson 随之升级。若项目已应用 `io.spring.dependency-management`、显式声明了 `tools.jackson:jackson-bom` 或带版本号的 `tools.jackson.core:jackson-databind`，或设置了 `wow { alignJackson = false }`（例如需要让 `springdoc` 抬升到 3.2），插件会自动退出干预。

遇到未验证或混用的 Jackson 版本时，Wow 会在首次读取前快速失败：

- **构建期（`checkWowJackson`）：** 随 `check` 自动执行，检查领域模块测试类路径（`me.ahoo.wow`）与服务运行时/测试类路径（`me.ahoo.wow.service`）。若 `jackson-core`、`jackson-databind` 或 `jackson-module-kotlin` 解析到未验证次版本或跨次版本混用，立即报错并列出版本、引入方与修复方法。
- **启动期：** Spring Boot 宿主拒绝在未验证或混用的 Jackson 版本上启动并给出修复建议（覆盖 Maven 及未用 Wow 插件的 Gradle 构建）。宿主通过 jar 内 `META-INF/maven/.../pom.properties` 读取版本，若使用了 stripped/shaded jar，请依靠构建期检查兜底。

仅应用自身使用的扩展 Jackson 模块（额外数据格式或数据类型）由应用自行维护版本一致；Wow 仅校验其 JSON 引擎依赖的核心模块。

在**未使用** Wow Gradle 插件的 Gradle 9 构建中，可通过非发布依赖作用域将所有可解析配置统一锁定到 Spring Boot 管理的 Jackson 版本：

```kotlin
// One Jackson, Spring Boot's, on every class path this build resolves. A dependency scope: nothing is published.
val bootBom = "org.springframework.boot:spring-boot-dependencies:4.2.1"
val jacksonPlatform = configurations.dependencyScope("jacksonPlatform") {
    withDependencies {
        val databind = "tools.jackson.core:jackson-databind"
        val bootJackson = project.configurations
            .detachedConfiguration(project.dependencies.platform(bootBom), project.dependencies.create(databind))
            .incoming.resolutionResult.allComponents.mapNotNull { it.moduleVersion }
            .single { "${it.group}:${it.name}" == databind }.version
        add(project.dependencies.enforcedPlatform("tools.jackson:jackson-bom:$bootJackson"))
    }
}
configurations.matching { it.isCanBeResolved && !it.isCanBeConsumed && it.name != jacksonPlatform.name }
    .configureEach { extendsFrom(jacksonPlatform.get()) }
```

依赖作用域不会被发布（既避免 Gradle 拒绝在 `implementation` 上发布 enforced platform，也避免非法声明在 `testRuntimeClasspath` 等可解析配置上），且版本随 `bootBom` 自动联动。

### Java 创建者接收的基本类型 {#a-primitive-a-java-creator-takes}

在 Jackson 3.1 与 3.2 上，只要请求体省略（或传入 `null`）了 Java record 组件或 `@JsonCreator` 参数所需的任意基本类型（`int`、`long`、`boolean` 等），无论嵌套多深（含列表元素），Wow 都会统一拒绝。此前 3.2 会将缺失基本类型静默解析为 `0` 或 `false`，现在解析到 3.2 的应用（如带 `springdoc` 的 Gradle 构建）行为与 3.1 完全一致：

- **入站/转发/主题命令：** 缺失基本类型返回 `400 wow.command.malformed`（`wrong-kind`，`"A value is required, given none."`）。底层抛出 `InvalidNullException`（`MismatchedInputException` 子类），因此存储记录缺值停放时的异常类名也变为该类型。
- **历史事件：** 在同修订号下于添加基本类型之前写入的历史事件，会阻塞聚合加载（`UnreadableEventException`）。
- **历史定时命令：** 触发时失败，重试 `wow.timers.max-attempts` 次后停放在 `wow.timers.sends` 下（`tools.jackson.databind.exc.InvalidNullException: cannot read 'quantity' as int`）。
- **状态快照：** 无法反序列化的旧快照会自动回退日志重放。

升级前请运行 `checkWowManifest`：它会将 Java 创建者新增的基本类型标为破坏性必填字段。保持向后兼容的做法是提高事件 `@Revision` 并用 `@Upgrade` 填充默认值（[演进事件](../guide/event-evolution#raise-the-revision)），或在事件/命令中改用装箱类型（`Integer`）或可空类型。已停放的定时器可由运维跳过，或部署兼容类后重试（[停放的聚合](../guide/failures#parked-aggregates)）。

## 最低支持环境 {#minimum-supported-environment}

在 10.x 内，次版本（`10.Y.0`）不抬高对运行环境的最低要求——涵盖各数据库及其客户端、JDK、Kotlin 与 Spring Boot——**自 10.0.0 起仅有一项例外**：上游已停止发布安全修复的版本，可在次版本中停止支持，且至少提前一个次版本在发布说明中告知。

| 组件 | 10.0.0 最低版本 | 测试版本 |
| --- | --- | --- |
| **PostgreSQL** | 15+（[PostgreSQL](./postgresql#connect-a-service)） | PostgreSQL 15 与 17 |
| **MongoDB** | 7.0+（[MongoDB](./mongodb#connect-a-service)） | MongoDB 7.0 与 8.0 |
| **Apache Kafka** | 3.4+（[Kafka](./kafka#when-a-service-needs-kafka)） | Confluent Platform 7.4（Apache Kafka 3.4） |
| **Elasticsearch** | 9.5+（`9.x`；[Elasticsearch](./elasticsearch)） | Elasticsearch 9.5.6 |
| **ClickHouse** | 25.3+（搭配由 Wow 管理的 ClickHouse `client-v2`；[ClickHouse](./clickhouse#connect-a-service)） | ClickHouse 25.3 |
| **JDK** | 构建与运行 JDK 21+；生产推荐 JDK 25（[JDK](./kubernetes#the-jdk)） | JDK 21 与 JDK 25 |
| **Kotlin** | 2.3+ | Kotlin 2.3 与 2.4 |
| **Spring Boot** | 4.2+（及其管理的各后端客户端） | Spring Boot 4.2 |

## 主版本 {#a-major-version}

新的主版本可能引入不兼容的存储格式与线上协议，不同主版本节点不能并行运行。主版本升级需在切换前或切换期间执行配套迁移，例如从 9.x 迁移到 V10（[从 9.x 迁移](../migrate/)）。

## 从 10.0.0 预发布版升级 {#from-a-10-0-0-pre-release}

10.0.0 预发布版（`alpha`、`beta`、`rc`）对存储格式、线上协议与 API 均不做兼容承诺。从任意预发布版升至 10.0.0 正式版必须清库重建，而非滚动升级：

- **使用全新空存储与空主题。** 预发布版与正式版一样写入格式号 `1`，`wow_format` 检查不会拦截预发布演进期间改动的分区哈希、索引名或文档布局。请清空所有服务（含 ops 与分析目录）的 PostgreSQL、MongoDB、Elasticsearch、ClickHouse 及自定义投影读模型，并重建全部 Kafka 主题（[主题](./kafka#topics)）。由 9.x 导入的历史数据请重新从 9.x 存储导入空的正式版存储（[迁移数据](../migrate/data)）。
- **先停掉所有预发布节点，再启动 10.0.0 正式版节点。** 切勿在同服务内或跨服务间混跑预发布版与正式版。自 10.0.0 正式版起，相邻次版本全面支持零停机滚动升级（[两个版本并行](#two-versions-side-by-side)）。

各预发布标签间的明细变更见 GitHub Release 说明；从 9.x 升级请直接按[从 9.x 迁移](../migrate/)执行。

### 存储与格式 {#stores-and-formats}

- **严格校验 schema：** 在 `ddl: auto` 与 `validate` 下，四大后端均在启动时严格比对表键、列定义、索引与映射，不符即拒启。Elasticsearch 需先删除预发布索引，避免与别名冲突（[PostgreSQL](./postgresql#manage-the-schema)、[MongoDB](./mongodb#the-collections)、[Elasticsearch](./elasticsearch#indices-and-aliases)、[ClickHouse](./clickhouse#schema-management)）。
- **预留键改存摘要：** 预发布版明文保存的[预留键](../guide/unique-keys#what-is-stored-of-a-key)会被拒绝（PostgreSQL 按表列检查；MongoDB 在首次预留、确认或查找时拒绝）。
- **查询索引后台构建：** `wow.ddl: auto` 下节点立即启动并在后台建索引，建完前保持未就绪；旧节点全下线后，运维可通过 `POST /wow/ops/query-indexes/drop-unplanned` 清理废弃索引（[ops 服务与控制台](./ops-console#query-indexes)）。
- **重建 Kafka 主题：** 首次启动正式版前删除预发布状态、命令与回执主题，并按 `wow.log.partitions` 重建（[创建主题](./kafka#creating-topics)）。

### Manifest 与构建 {#the-manifest-and-the-build}

- **重新记录 `manifest/baseline.json`：** 升至 10.0.0 正式版后运行 `updateWowManifestBaseline`（生成器修订号已升至 `2`，补充了 Jackson 读取方式与 Map 键 `propertyNames` 检查）并评审差异。较早版本留下的、仍带旧式 `eventTombstones` 或 `storedCommands` 字段结构（`fields` / `$defs`）的基线会被 `checkWowManifest` 与 `updateWowManifestBaseline` 拒绝，并列出全部记录过的字段及分步迁移说明：（1）若某字段已由单个同类型属性通过 `@JsonAlias` 接管则保持不动，否则在曾持有该字段的类中用 `@JsonIgnoreProperties` 显式放弃（现改为计算属性时加上 `allowGetters = true`），或提升事件 `@Revision` 并编写 `@Upgrade`（[演进事件](../guide/event-evolution#a-field-given-up-or-renamed)、[Manifest 与兼容](../guide/manifest#the-compatibility-check)）；若字段属于现已整支移除的子类型，请手工写入 `manifest/baseline.json` 的 `"lostNames": { "subtypes": { "<类型类名，属性级联合为 <最近外层类名>#<路径>>": { "<类型标识>": ["<字段名>"] } } }`（若该类型现已降为普通类，则直接在该普通类的 `@JsonIgnoreProperties` 中点名；未匹配到任何有效目标的 `lostNames` 条目会被拒绝）；（2）手工删除 `eventTombstones` 以及 `storedCommands` 条目中的 `fields` 与 `$defs`，各 `storedCommands` 条目保留为 `{}`；（3）运行 `updateWowManifestBaseline`，评审差异后提交 `manifest/baseline.json`。在其余构建无变更时，可用 `updateWowManifestBaseline -Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory` 代替第 2 步，但注意这两个标志同时会记录其他破坏性或未钉死的不可读变更，也不会自动补写已移除子类型的 `lostNames.subtypes`。记录基线前，也请一并排查事件和定时器持有的命令中是否存在较早版本存储过、现由类计算得出的属性，并以 `allowGetters = true` 放弃其名字。
- **重新生成客户端与对端 API：** 使用匹配版本的 `@ahoo-wang/wow-generator` 重新生成 TypeScript 客户端并重建对端 `api` 模块，在编译期捕获契约变动。
- **按编译与测试提示调整：** 对照 [注解](../reference/annotations)、[API 级别](../reference/api-levels) 与 [TypeScript 参考](../reference/typescript/) 修复 Kotlin 或 `wow-test` 编译错误。

### 分析目录 {#the-analytics-catalog}

停用预发布分析目录前先备份现有数据源与数据集定义，在空存储上启动后重新起草、审查、发布并固定版本。10.0.0 正式版强制校验当前数据源保护级别，并在每个发布版本中记录所读源列类型（[源改变时](../data/datasets#when-a-source-changes)）：

- **排查受访问策略保护的表：** 执行 `SELECT database, table, writer, argMax(access, written_at) AS says FROM <database>.wow_catalog GROUP BY database, table, writer HAVING says != 'default'` 找出分析师源不可描述的表（`says` 为空表示写入节点未运行查询引擎，见 [wow_catalog](./clickhouse#wow-catalog)）。
- **沿用预发布存储的后果：** 预发布版发布的数据集因缺少源列类型记录，会全部返回 `409 wow.query.dataset-unavailable`，须在数仓表重新填满后逐一重新发布（`PublishDataset`，见[重建数仓](./clickhouse#rebuild-the-warehouse)）；不满足正式版校验的定义需先修订（源变化前显示在 _已发布_，之后转入 _需要修订_）。
- **重建自定义分析视图：** 数仓表重填后，重建分析师建在 Wow 表上的自定义视图（完成小数类型转换），再发布依赖数据集（[重建数仓](./clickhouse#rebuild-the-warehouse)）。
- **敏感租户/所有者/空间列：** 重新发布后，若主体源将租户、所有者或空间列标为敏感，数据集会对其脱敏（[保护级别](../data/datasets#define-a-dataset)）：禁止按该列过滤、排序或分组，且敏感租户列不支持游标与流续传；按敏感租户关联需经审批人批准。
- **固定版本：** 固定在预发布版本的通道或应用同样返回 `409`，重新发布数据集后会自动指向新版本（如需固定旧定义，先 `RollbackDataset` 再固定产出版本）。
- **为每个配置库授予 `wow_catalog` 的 `SELECT` 权限：** 对 `wow.analytics.catalog.databases` 中的每个数据库（含没有 `wow_catalog` 表的库）执行 `GRANT SELECT ON <db>.wow_catalog TO <catalog-account>`。缺少该授权时，该库的同步与写入权限审计会以 `ClickHouseCatalogHiddenException` 拒绝而非将其当作无 `wow_catalog`（其余配置库照常同步）。
- **CoSec 授权下的控制台角色：** 即使由 CoSec 策略决策命令，控制台界面也只向令牌具备[文档所列角色](./analytics-catalog-console)（共享/系统视图另需 `view-store.shared-writer` 与 `view-store.system-writer`）的用户启用按钮；缺少角色时按钮禁用，但直接调用 API 仍遵循 CoSec 策略。
- **审批须携带 `If-Match` 与显式 `keys`：** 五项审批命令（`MarkSourceReviewed`、`ApproveSource`、`ApproveSensitivityChange`、`ApproveDatasetPublication`、`RefuseDatasetPublication`）现均要求 `If-Match` 指明记录版本（缺失或 `*` 返回 `428 analytics.catalog.version-required`，版本过期返回 `412`），且 `ApproveSensitivityChange` 须提供非空 `keys` 列表（省略返回 `400 wow.command.malformed`，空列表返回 `400 analytics.catalog.invalid`）。控制台已默认携带；直接调用这些路由的脚本或客户端需同步更新。
- **发布流游标分页（先升分析目录）：** `GET /analytics-catalog/publications` 现改为通过 `limit`（`1..100`）与 `after` 查询参数分页，且响应始终包含 `next` 游标字段（末页为 `null`），不保留无分页回退。请**先升级分析目录服务端**，再升级订阅服务：新版订阅端要求每个响应信封都包含 `next`；而新版目录对同时省略 `limit` 与 `after` 的请求在读取不超过 100 条数据集快照（目标筛选前）时整页返回、超出时返回 `400` 拒绝，避免旧版订阅端误把第 1 页当成全量对账而撤回其余数据集。`LkgSnapshot` 保持 `schemaVersion = 1` 不变。

### 客户端、配置与部署 {#clients-configuration-and-deployment}

- **客户端与服务同步升级：** 同步升级 `wow-client`、`@ahoo-wang/wow-client` 与对端调用方，保持 HTTP problem 格式、请求头与查询响应一致（[HTTP API](../reference/http)、[安全](./security)）。
- **核查 `wow.*` 配置项：** 未知 `wow.*` 键会在启动时快速失败；请对照[配置项](../reference/configuration)与 [Kubernetes](./kubernetes) 更新 `application.yaml`、Helm 配置值与环境变量。
- **对齐 CoSec 与网关版本：** 确认 CoSec 与前置网关满足 10.0.0 正式版要求（[保护部署安全](./security)、[更长的聚合 ID](#longer-aggregate-ids)）。
- **显式设置 `server.request.header.forwarded.strategy`：** 自 `10.0.0-rc.33` 起（`10.0.0-rc.32` 及之前默认为 `web-server`），宿主将 `server.request.header.forwarded.strategy` 默认为 `none`；在开发模式之外且开启客户端事实时，若应用既未配置 `server.request.header.forwarded.strategy` 也未配置已弃用的 `server.forward-headers-strategy`，启动时会输出 `WARN` 日志。部署在会覆盖 `X-Forwarded-For` 的受信网关之后的服务必须显式设置 `server.request.header.forwarded.strategy: web-server`（不要使用 CoSec 拒绝的 `framework`），避免追加式事件日志永久记录网关 IP 作为 `remote_ip`；直接对外提供服务的节点请显式设置 `server.request.header.forwarded.strategy: none` 以消除告警（[记录客户端地址](./security#record-the-client-address)）。

### 跨服务的固定租户 {#a-fixed-tenant-across-services}

类型的固定租户（`wow.aggregates.[<context>.<aggregate>].tenant`）由所属服务自行配置。跨服务命令（Saga、定时器或经命令主题转发的调用）携带发送方的 `actingTenant`（[主题上的命令](../reference/protocols#commands-on-a-topic)），目标服务据此判定自身类型的租户（[固定的租户](../guide/ownership#a-fixed-tenant)）。*（预发布注：`10.0.0-beta.12` 及更早版本不发送 `actingTenant`，命令入口也不应用固定租户。）*

**`ACCEPTED` 与 `COMMITTED` 的 ref 差异：** 经命令主题转发给另一服务固定租户聚合的命令，发送方节点返回的 `ACCEPTED` 携带发送方租户 ref，目标服务入口发出的 `COMMITTED` 才携带目标最终判定的租户。需要确认落点租户时，请等待 `COMMITTED`。

**为已有提交的类型固定租户：** 该类型的日志里还有其他租户的提交时，启动会被拒绝；除非用 `wow.aggregates.[<context>.<aggregate>].allow-other-tenants: true` 声明有意把它们留在原处，此时每次启动都会警告。在加上该配置的滚动更新期间，仍使用旧配置的节点可能在新节点检查之后继续提交到调用方的租户，下一次启动会因此被拒绝：请先停掉这些节点，再启动第一个新节点（[固定的租户](../guide/ownership#a-fixed-tenant)）。

### 发布的事件流里的敏感值 {#sensitive-values-on-a-published-stream}

Wow 在写入发布事件流时会自动脱敏所有 `@Sensitive` 字段（含 `DISPLAY` 字段，除非属主显式声明该流揭示它们；见[敏感值](../guide/published-streams#sensitive-values)）。*（预发布注：`10.0.0-beta.14` 及更早版本按原值发布；请按[从 10.0.0 预发布版升级](#from-a-10-0-0-pre-release)清理旧主题，若消费方确需 `DISPLAY` 原值，请在属主发版时一并声明揭示。）*

### 更长的聚合 ID {#longer-aggregate-ids}

Wow 支持最长 **512 UTF-8 字节**的聚合 ID（约 170 个中日韩字符；见[聚合 ID](../reference/http#aggregate-ids)）。*（预发布注：`10.0.0-beta.16` 及更早版本上限为百分号编码后 256 字符。）* 运维需同步留意三点：

- **先升网关：** 请先将 CoSec 网关升至 `8.0.0-beta.6` 及以上（按解码后长度校验路径段）；更早网关会对编码后超过 256 字符的路径段直接返回 `400`。
- **路由长度校验：** 构建会拒绝除 ID 外超过 512 字符或单段超过 256 字符的按 ID 路由。
- **Elasticsearch 文档 ID：** 组合长度不超过 512 UTF-8 字节时直接使用 `<tenant>` + `<aggregateId>`；更长组合自动转为前缀加整体 SHA-256 摘要。
