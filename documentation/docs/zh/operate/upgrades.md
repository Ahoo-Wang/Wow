---
title: 升级部署
description: 用滚动更新升级服务，哪些可以并行运行，格式、状态修订号、事件和 Manifest 怎样让升级保持安全，以及主版本会改变什么。
outline: deep
---

# 升级部署

服务通过滚动更新升级：新节点在旧节点旁边启动，分区移到它们上面，然后旧节点停止。有一段时间，两个版本同时运行，面对同一个数据库和同样的主题。本页说明是什么让这件事保持安全，无论是升级 Wow 还是升级你自己的代码。从 10.0.0 预发布版迁移不是滚动更新：它的节点停止，本版本的节点在空的存储上启动（[从 10.0.0 预发布版升级](#from-a-10-0-0-pre-release)）。

## 两个版本并行 {#two-versions-side-by-side}

在同一主版本内，一个服务的相邻次版本节点（`10.N` 与 `10.N+1`）可以在滚动更新期间并行运行，不同服务的相邻次版本之间也可以互相调用；同一次版本的修订版（patch）互通。节点间的线上协议保持内部（`@InternalWowApi`，不是公开 API），与存储格式一样按增量演进：

- **存储格式**按结构而不是按行做版本：每张日志、快照和定时器表都在 `wow_format` 中记录它的格式（Elasticsearch 索引记录在 `_meta.wow_index` / `_meta.wow_format`）。即使在 `ddl: none` 下，各存储仍会在接触已有结构时检查 `wow_format`，拒绝本版本读不懂的格式号。同一格式内，读者忽略不认识的字段，新增的列或字段必须可空或带默认值（绝不向非空基本类型写入 `null`，`access` 属性仅限 `String`、`Long`、`Boolean` 及其标量数组），且加在旧节点会整块回写的子文档（`holds`、`retry_spec`、定时器、快照）上的新字段在混跑完成前必须能容忍被旧节点覆盖。同一格式内新增的列或字段，在今天会这样做的存储里就地加上：PostgreSQL 的增量列（`ADD COLUMN IF NOT EXISTS`）、ClickHouse 的 `_state`（[状态 schema 变化时](./clickhouse#when-the-state-schema-changes)）和 Elasticsearch 的映射（[后来映射的字段](./elasticsearch#field-mapped-later)）。任何破坏性结构变化（删除、改名或收窄列、收紧约束、改变存储语义）都必须递增 `wow_format` 并分两个次版本滚动：第一个次版本先同时读新旧两种格式并继续写旧格式，等所有节点都升级完成后，下一个次版本再切换为写新格式。
- **线上形式**（内部端口的转发、信号、成员与备机路由，以及 Kafka 信封、命令、回执、等待信号和 `Wow-Call`）也带着它们的格式并按增量演进：新增成员必须可选（旧读者忽略它，新读者定义它缺失时的行为）；带默认值的成员绝不写成 `null`；删除成员或改变含义分两个次版本（先读者，下一个次版本再写者）；转发的拒绝（`refused`）始终表示“未执行”；内部路由和 `Wow-` 请求头名在 10.x 内只增不删（内部端口与服务间调用路由忽略不认识的 `Wow-` 请求头）。
- **枚举的新值**（例如结果的状态、跳的阶段、Manifest 的 `creation`）遵循同样的顺序：先读者，后写者。封闭的存储枚举（`Recoverable`、`SnapshotFill`）在 10.x 内绝不新增存储值。比写者旧的读者会宽容地读取开放枚举中不认识的值：Wow 的客户端和节点把未知的状态、阶段或函数种类读作 `UNKNOWN`（在节点侧，未知的结果状态绝不当作成功或终态拒绝：各运行时源按 `wow.command.unknown` 以同一请求 ID 重试，HTTP 与进程内应答同两种客户端一样答 503 `wow.command.unknown`；未知的等待跳阶段会被丢弃，于是等待新阶段的请求在所有节点都认识它之前会安全超时，绝不给出错误结果），旧节点对不认识的 `LedgerRequest` 保留原值并跳过自动调度和重试，等待已升级的属主节点处理；Manifest 的读者略去未知值所属的部分（未知 `creation` 的命令、未知 `ownership` 的聚合、未知种类或 start 的订阅、未知 `retry` 的错误条目），并记录日志。TypeScript 生成器同样略去这样的错误码：在用更新的 `@ahoo-wang/wow-generator` 重新生成客户端之前，它没有常量。较旧的视图存储前端会把后续版本新增种类的视图列作分析视图并拒绝打开，已存储的视图原样保留。服务端仍会拒绝请求中的未知值。
- **对端读按闭失败（fail closed）。** 对端读请求若带有目标节点不认识的查询成员、查询参数或 `Wow-Reveal` 取值，会返回 400 拒绝，绝不忽略后作答；新的查询特性需要两端都升级。
- **定时规则与定时器状态不宽容读取。** 定时规则的种类、cron 规则的 `misfire` 和定时器的状态都先能读、后能写：旧节点遇到不认识的定时规则会按单条隔离跳过（快照回退日志重放、定时器延后跳过）而不拖垮整批或整分区，因此在所有节点都能读取之前启用写入会让受影响的调度在旧节点持有分区期间处于停滞。所以新的取值分两个次版本到来：第一个让每个节点都能读，下一个才让应用写。相邻的两个次版本并存，以及回退一个次版本，都读得了任何一方写下的值（[协议](../reference/protocols#format-versions)）。
- **只有较新节点读得懂的 cron 规则**（某个次版本新增的 cron 语法，或较新 JDK 带来的时区数据）在拥有该分区的较旧节点上，会让定时器的尝试在时间槽发送之前失败，定时器在退避之后重试：尝试次数用尽之前（`wow.timers.max-attempts`，按默认配置退避合计约八分半钟：停放时账本写入失败、或目标繁忙而再试时更长；定时器已有发送失败时更短：发送失败计入同一个尝试次数）拥有该分区的较新节点会自行触发它。尝试次数先用尽的定时器停放在 `wow.timers.sends` 下，不会自动重试：发布完成之后重试这个条目。无论是在尝试次数之内被触发，还是从条目重试，它的时间槽都会被发送，或按它的 `misfire` 并入之后的时间槽，即使这个时间槽已经比 `wow.timers.expires-after` 更旧：过期从重试到期的时间算起，而不是从时间槽自己的时间算起。它并入的之后的时间槽从它自己的时间算起，比 `wow.timers.expires-after` 更旧时会过期。
- **改变自身某部分含义的 Manifest** 在 `requires` 中列出一个标记。不理解该标记的读者会拒绝这份 Manifest，而不是误读它。
- **不兼容的改变**要等下一个主版本，由它的迁移来处理。

### 滚动更新期间的共享存储 {#shared-stores-during-a-rolling-update}

`10.N` 与 `10.N+1` 节点在滚动更新期间共用同一后端时，各存储遵循以下规则：

- **PostgreSQL**：同一格式内新增的列必须可空或带默认值（`ALTER TABLE ... ADD COLUMN IF NOT EXISTS`）；既有列的类型、排序规则、`NOT NULL`/`CHECK` 约束以及 `PRIMARY KEY`/`UNIQUE` 键在同一格式内不变。新增非唯一索引使用不冲突的新名称（在线表上使用 `CONCURRENTLY` 创建），不得重命名、修改或删除旧节点启动时校验的既有索引。
- **MongoDB**：新增索引必须使用新名称，不得修改既有同名索引的键定义、选项或部分过滤条件；日志的分区计数块协议（`counters.blocks`）与唯一键结构在同一格式内冻结。**混跑升级期间严禁在旧次版本节点上执行 `POST /wow/ops/query-indexes/drop-unplanned`**：必须等所有节点都运行新版本之后再清理，以免旧节点删掉新次版本计划的索引。
- **Kafka**：每条 Wow 记录都携带 `wow-format` 与 `wow-kind` 请求头以及合法的 `AggregateRef` 消息键，以便旧节点将不可解码或更高格式的记录按聚合停放而不阻塞整分区。向已有命令新增属性必须先升级接收方再由发送方写入（[为命令新增属性时的发布顺序](#your-code-the-contract)），新增的命令或回执元信息在被旧节点中继省略时必须能安全降级。状态主题的分区数必须保持整除 `4096` 的 2 的幂（且不少于日志分区数）；命令主题的分区数与日志分区数一致，并在集群生命周期内不可变更。
- **Elasticsearch**：映射仅按增量追加顶层属性与 `dynamic_templates` 项（保持既有模板的相对顺序）；既有字段的类型、分词器、`ignore_above`、`_meta.wow_index` 及别名写入语义在同一格式内不变。旧节点替换快照文档时，不会保留它不认识的顶层字段；为事件文档盖章时，则让这些字段保持原样。
- **CoCache（共享状态视图）**：`wow.<context>.<aggregate>` 缓存保存脱敏后的原始状态 JSON，由各读者在本地投影为视图，因此混跑期间新增的可选状态字段天然保留、不会被旧节点截断写回。后续次版本可能新增常量的领域枚举应提供 `@JsonEnumDefaultValue`（或可空回退）；否则——以及新增 `@JsonSubTypes` 子类型时——须先升级消费方再由属主写入新值。为既有字段新增 `@Sensitive` 脱敏会改变状态的 `schemaFingerprint`（旧节点的 Sink 会驱逐条目而不写入未脱敏的值）；新脱敏上线后应清理升级前残留的旧缓存条目。

所以一次只升一个次版本，并让每次发布完成之后再开始下一次。这条规则从 10.0.0 起适用：预发布版不与本版本并行运行（[从 10.0.0 预发布版升级](#from-a-10-0-0-pre-release)）。

## 你的代码：事件 {#your-code-events}

事件的类在你服务的两个版本之间可能改变，而发布期间两个版本都会读取日志：

- 新增一个带默认值的可选字段，什么都不需要；给 Jackson 不是照常读取的类新增的除外。发布完成之前，旧节点会在略过该字段的情况下计算并发布状态。新节点不从旧节点这样写的快照开始，并会自行从日志重写它们，在接下来的几轮维护里，或在缓存之外加载了这个聚合之后：列表、计数与聚合随即恢复正确，CoCache 的 `getAll` 最多再晚十秒。在此期间，这个类型的查询带上 `Wow-Rebuilding: true`；全部回滚之后会一直如此，直到又有新节点运行，或者在 `@JsonIgnoreProperties` 里点名这个字段。状态也新增了字段则是另一回事：在那之前写下的快照，要等各自的聚合提交或被加载才有这个字段，或者提高 `stateRevision`，预先全部重建（[改变状态的结构](../guide/event-evolution#change-the-state-s-structure)）。ClickHouse 当前状态行、状态主题记录和据此产出的投影只随聚合的下次提交更新：在那之前没有什么会重写它们，因为 Sink 的检查点已越过那次提交，重填 ClickHouse 须调高 Sink 代数（[重建数仓](./clickhouse#rebuild-the-warehouse)）。要避免这种情况，就提高事件的修订号并写一个原样返回记录的升级函数；要在发布后按 `schemaFingerprint` 查出受影响的行，见[旧节点怎样对待新字段](../guide/event-evolution#what-an-older-node-does-with-a-new-field)。
- 其他任何改变都要提高事件的修订号，并提供一个从旧修订号开始的升级函数（[演进事件](../guide/event-evolution)）。标了 `@Revision(n + 1)` 的类既读取也写入它（停在 `n` 的类不接受从 `n` 开始的升级函数），所以提高修订号没有先部署读取方的版本：滚动升级结束之前，旧节点遇到修订号 `n + 1` 会让这个聚合的命令失败，它的订阅会停放这个聚合。不能接受这一点时，改用新的事件类型。
- 新的事件类型先部署读取的一方。节点要读取它不认识的事件时会失败：这个聚合在该节点上的命令会失败，该节点的订阅会停放这个聚合。所以先部署一个聚合已有这个事件的类和演化函数的版本，再部署提交它的版本。
- 让事件退役需要分两个发布：先部署一个停止产生该事件的版本（保留其类和演化函数），等这次滚动升级完成后，再在之后的发布中把它列入 `@AggregateRoot(retiredEvents = [...])`（[让事件退役](../guide/event-evolution#retire-an-event)）。如果在一个发布里退役了上一个版本仍在产生的事件，滚动期间旧节点提交的该事件会被新节点从发布的事件流中略去，也会在新节点加载聚合状态时被跳过，既不报错也不记日志。
- 另一个服务中的消费者，在它的 api 升级之前，接收整个事件流的处理函数把新修订号读成 `PublishedEvent`，接收这个事件类的处理函数则在它上面失败，并停放聚合（[发布与消费事件流](../guide/published-streams#events-the-subscriber-has-no-class-for)）。所以先升级消费者：换上新 api 的类型化处理函数也能读较早的修订号，靠的是写在事件类上的升级函数，你的节点滚动升级期间什么都不挂起。要让升级函数到达它们，就把它写在那里，即事件的伴生对象里（[随类而行的升级函数](../guide/event-evolution#an-upgrade-that-travels)）。

### 把升级函数移到事件的类上 {#move-an-upgrade-to-the-event-s-class}

写在领域模块里的升级函数只升级服务自己的日志；它的消费者会在较早修订号的记录处挂起，除非它们晚于服务部署。要让它们读这些记录，就把已发布事件的每个升级函数移到 api 模块中事件的伴生对象里，一次剪切粘贴即可：函数的代码不变，两处都留着会让构建失败。一条链可以只移一部分：消费者从其后每个升级函数都在类上的最早修订号起读取。用 `expectUpgradesReadPublishedRecords` 对照发布的记录检查每个移过去的升级函数，发布 api，并让消费者在下一次提高修订号之前换上它。对类在 api 模块中的事件，无论其升级函数是否已经移过去，`checkWowManifest` 都不让消费者能读到的最早修订号升高：新修订号的升级函数不在类上，或把升级函数移回领域模块，都会在兼容线内失败（[兼容检查](../guide/manifest#the-compatibility-check)）。

## 你的代码：状态 {#your-code-state}

状态结构的改变要提高 `@AggregateRoot(stateRevision = n)`。发布期间，新节点以新修订号声明快照表并原地重建它，而旧节点继续以旧修订号写入；存储会阻止旧节点覆盖已重建的快照，并将该快照标记为过时（stale）。旧节点在收到这类拒绝后、推进快照订阅检查点之前，会先在已声明的修订号上把快照表标记为待重建，因此即使旧节点在拒绝后立即崩溃，要么待重建标记已经持久化，要么接管分区的新节点会从尚未推进的检查点重放该条目。回滚时，只有在不再剩下任何更高修订号的节点之后，才会把声明降回去（[重建与重放](./replay#snapshots-raise-the-state-revision)）。

数仓的展平视图遵循同样的规则：写入者只会用更新的定义替换它，所以重启的旧节点不会撤销新节点的视图（[ClickHouse](./clickhouse#schema-management)）。

## 你的代码：访问属性 {#your-code-access-attributes}

就存储而言，新增或删除访问属性不需要手工迁移：上一版本的最后一个节点停下之后，节点会自动遍历历史。就服务契约而言，新增属性是增量变化，而删除、重命名或修改属性类型/多值性会被 Manifest 兼容性门禁报告为破坏性改变（因为引用它的策略或调用方会被破坏），因此删除属性需要等待下一个兼容线（主版本）或显式按破坏性改变更新基线（[Manifest 与兼容](../guide/manifest#the-compatibility-check)）。在 Elasticsearch 上用 `ddl: validate` 时，先在每个快照索引上映射新属性：有快照索引缺少它时节点拒绝启动。在 `auto` 下也一样，改了类型的属性若在快照索引中仍以先前的类型映射，节点拒绝启动，直到重建该索引（[Elasticsearch](./elasticsearch#field-mapped-later)）。一个属性改用另一种方式派生，而名字、类型和是否多值都不变，就要提高 `@AggregateRoot(accessRevision = n)`，它以同样的方式遍历历史；回滚会再遍历一次（[重建与重放](./replay#access-attributes)）。Wow 看不出派生方式变了：不提高修订号，历史就一直保留先前的值，直到每个聚合再次提交。

## 你的代码：契约 {#your-code-the-contract}

服务暴露的命令、事件、状态和错误，是它与客户端和对端之间的契约。Gradle 插件把每次构建的 Manifest 与提交的基线比较，会让破坏客户端的改变失败：删除命令或事件、新增必填字段、删除字段或改变字段类型。用 `updateWowManifestBaseline` 记录有意的改变，并与代码一起评审（[测试服务](../guide/testing-services#check-the-contract)）。在基线的兼容线（服务的主版本号）之内，更新会拒绝破坏性改变：它需要服务的下一个主版本（同时记录这次破坏和新的兼容线），或者在旧命令旁边新增一条命令。

**Java record 命令的聚合 ID。** 当 `@JsonProperty` 或 `@JsonNaming` 为记录的 `@AggregateId` 组件改名时，Manifest 的 `idProperty` 现在是这个名称，即 Jackson 读取的字段；此前它是组件的名称。由 Manifest 生成的客户端按 `idProperty` 指明聚合 ID：请重新生成。此前记录的基线写的是组件的名称，因此比较 `idProperty` 的检查会把聚合 ID 读作改由另一个字段给出，这是破坏性的改变。

**从这个版本起检查读法不同的改变。** 命令的聚合 ID 改由命令体的另一个字段给出，或不再由命令体给出（`idProperty`），会像删除字段一样让检查失败：客户端用这个字段指明聚合。与其他破坏性改变一样，它需要服务的下一个主版本，或者在旧命令旁边新增一条命令。检查不再把以下改变报告为破坏性的：重命名命令或事件并把旧名称（简单名或全名）保留为别名（新增性的）；把别名在简单名和全名之间改写（没有改变）；把多态字段改为可选（新增性的）。备选项有重叠且保持原样的 `anyOf` 或 `oneOf` 没有改变，而此前会把其中一个备选项报告为新增或破坏性的。Wow 预发布版记录的基线（其中包括以组件名称写着 Java record 命令聚合 ID 的基线，见上一段：这个版本改为按 Jackson 写出的名称）要重新记录（[Manifest 与构建](#the-manifest-and-the-build)），其差异中会出现新的 `idProperty`。

**与契约成员同名的聚合。** 名称的帕斯卡命名形式为 `NAME`、`Errors` 或 `Wait` 的聚合，在其上下文生成的契约中是 `<Name>Aggregate`，Kotlin 与 TypeScript 一致：名为 `errors` 的聚合是 `ErrorsAggregate`，名为 `wait` 的聚合是 `WaitAggregate`。聚合 `wait` 的 TypeScript 客户端读取 `<Context>Contract.WaitAggregate`，此前读取 `<Context>Contract.Wait`；在没有共享错误码的上下文中，聚合 `errors` 的 Kotlin 对端读取 `<Context>Contract.ErrorsAggregate`，此前读取 `<Context>Contract.Errors`：重新生成客户端，或重新构建 api 模块，并按编译器报告的位置改名。

**为命令新增属性时的发布顺序。** 无论命令从外部的哪里到达，服务都会拒绝给出其命令没有的属性的请求体（`unknown-property`）：它的端口、对等服务的调用、它的命令主题以及它自己节点之间的转发都一样。因此服务的节点要先于任何发送新属性的一方升级；调用另一个服务或写入其命令主题的服务，要在被调用的服务之后升级。同一服务内也是如此：旧版本的节点会拒绝新节点转发的、或来自主题的给出该属性的命令，以 `wow.command.malformed` 和 `unknown-property` violation 回答给命令的等待和它的 saga 的 `@OnRejected` 处理器，绝不会去掉该属性后提交。因此，新增属性并在同一服务内发送它的发布（saga 派生该命令），要到下一个发布、所有节点都能读取它之后才发送。调度是设置它的上下文自己存储的数据：针对本上下文命令的调度，在之后的发布移除了该命令的某个属性时，会去掉该属性后照常执行，就像读取它存储的事件一样；针对另一个上下文命令的调度，到期时被发送到那个上下文，如果那个上下文不再声明它的某个属性，就会被那个上下文的命令入口以 `wow.command.malformed` 拒绝。

**新节点设置、旧节点触发的定时。** 针对本上下文命令的定时，其命令按存储的数据宽松地读回，与读取存储的事件一样；而存储的命令不带修订号：触发它的节点分不出一个属性是之后的发布新增的，还是自己的类在定时设置之后去掉的。因此在滚动升级期间，旧版本的节点触发新节点存下的定时时，会在没有新类所加的那个值的情况下决策该命令，命令照常提交。只有这一条路径不拒绝节点不认识的属性：同一条命令经转发、从命令主题读到或由对端转交时都会被拒绝（`unknown-property`，见上文）。这里既不停放，也不记日志，所以要等滚动升级结束，再定时带新属性的命令；或者在一个发布里新增属性，从下一个发布起再带着它定时。反过来，新节点触发旧节点存下的定时时，读到的命令没有该属性：可空的或带默认值的属性取其默认值；必需的属性，或 Java 创建者接收的基本类型，读取失败，定时器先重试，然后停放（[Java 创建者接收的基本类型](#a-primitive-a-java-creator-takes)）。

## 发布期间的订阅 {#subscriptions-during-a-rollout}

分区连同它的检查点移到新节点上，新节点的订阅从那里继续。新版本中新增的处理函数按它的种类开始（[订阅](../concepts/subscriptions#replay-and-backfill)）：投影从开头开始；读取自己上下文日志的反应器或 Saga 从末尾开始；反应器或 Saga 读取另一个上下文事件流的处理函数，从它的服务加入这条流的地方开始，服务里还没有别的订阅读过它时从开头开始，否则从末尾开始。`@OnEvent(start = ...)` 或 `wow.subscriptions.[<context>.<processor.function>].start` 可以覆盖它。

订阅的名字就是它的身份，所以上线前要检查改名：

- **改了名的处理器或处理函数是一个新订阅。** 它按同样的规则开始，就像新的一样：Saga 或反应器从末尾开始，跳过旧名字还没处理到的内容；投影从开头开始，重建它的读模型。旧名字的检查点和停放条目留在原处，不再有人读取。
- **要保留位置，就钉住旧名字**：在改了名的类或函数上用 `@Name`。
- **新节点在首次启动时警告**已没有订阅的名字下的检查点；`GET /wow/ops/subscriptions` 会列出它们（[ops 服务与控制台](./ops-console#rename-and-rewind)）。
- **换一个名字是唯一的回卷**：检查点从不往回设。用新名字和更早的 `start` 部署处理函数，就是再读一次流的办法。

## 节点离开时的调用 {#calls-while-a-node-goes}

发布停止的节点是有通知地离开的：它在内部端口仍然应答的时候移交分区、排空在途工作，然后关闭连接。这期间到达它的 saga 调用会得到回答；之后来的调用连接失败，在同一次尝试中转到服务的下一个节点，付出的至多是连接超时（`wow.peer.connect-timeout`，2 秒）。

没有通知就失去的节点代价更高，例如被强制删除的 pod 或消失的机器：在通向它的连接上发出的调用得不到回答，在它的等待加一段宽限后结束（默认 12 秒），然后由它的订阅重试。在服务的节点列表重新读取之前（至多 30 秒），这个节点的地址仍在其中，所以落到通向它的另一个连接上的调用付出同样的代价。

## 跨服务的固定租户 {#a-fixed-tenant-across-services}

类型的固定租户（`wow.aggregates.[<context>.<aggregate>].tenant`）是它所在服务自己的配置。发往另一个服务的命令（saga 的、定时器的，或经命令主题转发的调用方的）会带上发送方代行的租户（`actingTenant`，见[主题上的命令](../reference/protocols#commands-on-a-topic)），目标服务据此决定自己类型的租户（见[固定的租户](../guide/ownership#a-fixed-tenant)）。10.0.0-beta.12 及更早的版本不带这个字段，它们的命令入口也不应用固定租户。

**ACCEPTED 与 COMMITTED 的 ref。** 经命令主题转发的命令，由发送它的节点回答 `ACCEPTED`，带着发送方给出的 ref，即发送方的租户。它的 `COMMITTED` 由目标的命令入口发出信号，指名目标决定的租户。客户端如果只等待发往另一个服务的固定类型的命令的 `ACCEPTED`，读到的是发送方的租户；要读到命令落在哪里，就等待 `COMMITTED`。

## 发布的事件流里的敏感值 {#sensitive-values-on-a-published-stream}

10.0.0-beta.14 及更早版本按提交时的样子发布每个值，`@Sensitive` 的也一样。之后的版本在写入时脱敏，每个 `DISPLAY` 值也脱敏，除非属主声明这个事件流揭示它们（[敏感值](../guide/published-streams#sensitive-values)）。

- **之前发布的记录**保留写入时的每个值。它们在预发布版的主题上，本版本不保留这些主题（[从 10.0.0 预发布版升级](#from-a-10-0-0-pre-release)）：删除这些主题时，或主题的保留期删掉它们时，它们才消失。
- **需要 `DISPLAY` 原值的消费者**在属主升级后拿到的是掩码，除非属主声明这个事件流揭示它们。在属主开始遮盖它们的那个版本里一并声明，消费者就永远看不到掩码。

## 更长的聚合 ID {#longer-aggregate-ids}

10.0.0-beta.16 及更早的版本拒绝百分号编码后长于 256 个字符的聚合 ID，也就是 28 个中文、日文或韩文字符。之后的版本接受 UTF-8 编码后至多 512 字节的 ID，也就是 170 个这样的字符（[聚合 ID](../reference/http#aggregate-ids)）。与之相关的有三件事：

- **先升级网关。** CoSec 8.0.0-beta.5 及更早的版本拒绝按收到时（编码后）长于 256 个字符的路径段，在服务收到请求之前就回答 400。先把网关升级到 CoSec 8.0.0-beta.6 或更新的版本（它按解码后计数路径段），再升级服务。
- **路由。** Manifest 里按 ID 的路由除 ID 之外长于 512 个字符，或有一段长于 256 个字符时，构建会拒绝它，并指出这条路由和要缩短的名字。
- **Elasticsearch。** UTF-8 编码后至多 512 字节时，文档的 ID 由租户和聚合 ID 组成；更长的（长租户之后的长 ID）由它的前缀加上整体的 SHA-256 组成。

## 跨上下文 Saga 拒绝的停放归属 {#cross-context-saga-rejections}

来自另一个上下文、没有 `@OnRejected` 处理函数接收或处理函数未接受其错误码（`rejected.accept(...)`）的拒绝回执，现在会将源聚合停放在派生处理函数的订阅下（从那次执行的版本起），而不再停放在 `wow.receipts.<context>` 下。它的自动重试会再次运行派生处理函数（并以相同的 ID 重跑该聚合之后的提交），与 Saga 自身上下文内的拒绝一致（[处理函数之间的顺序](../guide/sagas#order-between-handlers)）。仍然停放在 `wow.receipts.<context>` 下的拒绝——补偿命令的拒绝，以及派生处理函数已移除、不再接收源聚合、所读来源不能按版本重读的拒绝——现在会标记为 `UNRECOVERABLE`，不再自动重试，由运维跳过或新版本结束。此前只监控 `wow.receipts.<context>` 来发现未处理跨上下文拒绝的告警、看板或运维手册，请改为关注对应的派生 Saga 订阅。

## 不能改变的设置 {#settings-that-must-not-change}

`wow.log.partitions` 在日志建成之后就固定了，一个服务的节点共用它们的存储布局（[配置服务](./configuration#what-must-match-across-nodes)）。

## Jackson {#jackson}

Wow 的 JSON 运行在 Jackson 3.1 和 3.2 上，也就是它的测试运行的两个次版本。3.1 是 Spring Boot 4.2 管理的版本，在 Boot parent 之下的 Maven 构建和使用 Spring 依赖管理插件的 Gradle 构建解析到它。3.2 是用 `platform(...)` 引入 Boot BOM 的 Gradle 构建在类路径上有 springdoc 时原本会被抬升到的版本，因为 swagger-core 3 要求它。

在使用 `me.ahoo.wow` 或 `me.ahoo.wow.service` 的 Gradle 构建里，插件默认（`wow { alignJackson = true }`）在非发布的依赖作用域（`wowJacksonPlatform`）中把该模块每条 JVM 编译与运行时类路径上的 Jackson 3 对齐到其 Spring Boot BOM 管理的版本：发布的 POM 和 Gradle 元数据里不会出现 enforced platform，升级 Spring Boot 时 Jackson 随之升级。应用了 `io.spring.dependency-management`、模块显式声明了 `tools.jackson:jackson-bom` 或带版本号的 `tools.jackson.core:jackson-databind`，或者设置了 `wow { alignJackson = false }`（例如需要让 springdoc 把模块抬升到 Jackson 3.2）时，插件不干预解析。

在其他 Jackson 上，Wow 在第一次读取之前就说明要改什么：

- **构建时。** `checkWowJackson` 属于 `check`：当 `jackson-core`、`jackson-databind` 或 `jackson-module-kotlin` 解析到 Wow 的 JSON 没有验证过的次版本，或分属两个次版本时，它会失败，写明各版本、是谁要求的，以及要改什么。它检查领域模块的测试类路径（`me.ahoo.wow`），以及服务的运行时与测试类路径（`me.ahoo.wow.service`）。
- **启动时。** Spring Boot 宿主在这样的 Jackson 上不会启动，并写明它找到的版本和要改什么。这覆盖 Maven 构建，以及不使用 Wow Gradle 插件的构建。宿主从每个模块的 jar 自带的 Maven 元数据（`META-INF/maven/.../pom.properties`）读取其版本，所以重新打包时去掉了这些元数据的 jar（shaded 或精简过的 jar）不会被看到：这样的构建依靠构建时的检查，或自己保证。

只有应用自己使用的 Jackson 模块（数据格式、数据类型）由应用自己保持一致：Wow 检查的是它自己的 JSON 运行所用的模块。

在未使用 Wow Gradle 插件的 Gradle 9 构建中，要在每条类路径上只保留一个 Jackson（即 Spring Boot 的那个），就把 Jackson 的 BOM 放进一个依赖作用域（dependency scope），让每个可解析的配置都继承它，版本从 Boot 的 BOM 读出，而不是抄写：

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

依赖作用域永远不会被发布，所以模块的 POM 和 Gradle 元数据里不会出现 enforced platform。版本随 `bootBom` 变化，所以升级 Spring Boot 的那次更新会同时升级 Jackson。如果改为声明在 `implementation` 上，enforced platform 会随模块发布，Gradle 拒绝写出含有它的发布元数据；声明在 `testRuntimeClasspath` 上则立刻被拒绝，因为不能在可解析的配置上声明依赖。

### Java 创建者接收的基本类型 {#a-primitive-a-java-creator-takes}

Java record 的组件或 `@JsonCreator` 参数接收的基本类型（`int`、`long`、`boolean` 等），请求体省略它时，Wow 的 JSON 拒绝该请求体，与给它 `null` 时一样，在 Jackson 3.1 和 3.2 上都如此，在任何深度都如此：嵌套的值里、列表的元素里。schema 一直说这样的基本类型是必需的，3.1 一直拒绝它；3.2 在这个版本之前把它读作 `0` 或 `false`。构建解析到 3.2 的应用（类路径上有 springdoc 的 Gradle 构建）现在看到的与 3.1 上的应用相同：

- **请求体**省略它时，回答 400 `wow.command.malformed`，违规项指明该属性（`wrong-kind`，"A value is required, given none."），此前命令以 `0` 被决策。从其他节点转发来的命令、从命令主题读到的命令也一样。在 3.1 上调用方得到的 problem 与之前相同。那里 Jackson 的异常现在是 `InvalidNullException`，它是 `MismatchedInputException` 的子类，所以唯一的变化是：存储的记录缺少该值时，停放条目的原因里写的异常名。
- **record 接收该基本类型之前存储的事件**，修订号未变时，会使其聚合无法加载（`UnreadableEventException`），与 3.1 上一样。
- **命令类接收该基本类型之前存储的定时器命令**在触发时失败：定时器重试 `wow.timers.max-attempts` 次，然后在 `wow.timers.sends` 下停放，结果写明异常和属性（`tools.jackson.databind.exc.InvalidNullException: cannot read 'quantity' as int`），与 3.1 上一样。
- **状态的快照**写入之后状态才接收基本类型的，不会被使用；照旧重放日志，两个版本都如此。

升级之前要知道是否受影响，运行 `checkWowManifest`：它把 Java 创建者新增的基本类型报告为新增的必需字段，这对事件或状态的 schema（服务读回的记录）是破坏性的，对命令的 schema 也是，因为较早的调用方和已存储的调度都省略它。要继续读取已存储的内容，给事件一个新的修订号，并用升级写入该值（[演进事件](../guide/event-evolution#raise-the-revision)），或者把事件或命令中的该属性声明为装箱类型（`Integer`）或可空。期间停放的定时器等待运维人员处理：跳过它，或者部署能读取其已存储命令的类后重试它（[停放的聚合](../guide/failures#parked-aggregates)）。

## 主版本 {#a-major-version}

新的主版本可能改变格式和协议。它的节点不会与上一个主版本的节点并行运行：它附带一次迁移，在切换之前或切换期间运行，就像 V10 从 9.x 迁移那样（[从 9.x 迁移](../migrate/)）。

## 从 10.0.0 预发布版升级 {#from-a-10-0-0-pre-release}

10.0.0 的预发布版（`alpha`、`beta`、`rc`）对它存储的数据、它发送的内容与它的 API 都不做兼容承诺。从任何 10.0.0 预发布版迁到 10.0.0 正式版的部署都遵循两条规则：

- **预发布版存储的一切都不保留，任何后端都一样，它的主题也一个都不保留。** 预发布版与正式版一样将存储记为格式 1，因此格式检查不会拒绝它们，但预发布演进期间分区哈希、索引与约束名以及存储文档结构都发生过变化。请让每个服务（包括 ops 服务和分析目录）在空的 PostgreSQL、MongoDB、Elasticsearch 与 ClickHouse 存储上启动，一并清空由预发布版投影填充的自定义读模型，并重新创建所有 Kafka 主题（[主题](./kafka#topics)）。没有任何工具转换预发布版数据；历史来自 9.x 的服务，请从 9.x 存储重新导入空的正式版存储（[迁移数据](../migrate/data)）。
- **预发布版的节点与 10.0.0 正式版的节点不能并行运行**，同一个服务内不行，互相调用的两个服务之间也不行。请先停止预发布版的全部节点，再启动 10.0.0 节点（不要从预发布版做滚动升级；使用 `wow-service` Helm chart 时，先停掉预发布版的 Pod 再启动正式版 Pod）。从 10.0.0 起，相邻次版本的节点可以并行运行，部署一次升级一个次版本（[两个版本并行](#two-versions-side-by-side)）。

`alpha`、`beta` 与 `rc` 各预发布版之间具体的 API、线上格式与配置变更明细，见各标签对应的 GitHub Release 说明。从 9.x 迁移的服务请按[从 9.x 迁移](../migrate/)进行。

### 存储与格式 {#stores-and-formats}

清空每个后端并让 10.0.0 干净地创建或校验 schema：

- **Schema 校验严格执行。** 在 `ddl: auto` 与 `validate` 下，PostgreSQL、MongoDB、Elasticsearch 与 ClickHouse 都会把表键、列定义、索引定义和映射与 10.0.0 schema 比对，不符即在启动时拒绝。在 Elasticsearch 上，启动前先删除预发布版索引，避免与别名重名冲突（[PostgreSQL](./postgresql#manage-the-schema)、[MongoDB](./mongodb#the-collections)、[Elasticsearch](./elasticsearch#indices-and-aliases)、[ClickHouse](./clickhouse#schema-management)）。
- **预留键保存成摘要。** 预发布版以原文保存了[预留键](../guide/unique-keys#what-is-stored-of-a-key)的预留会被拒绝：PostgreSQL 按表的列判断；MongoDB 在某个聚合类型第一次预留、确认或查找键时判断，因为其中的键按摘要一个也找不到。
- **查询索引在后台构建。** 在 `wow.ddl: auto` 下，节点立即启动并在后台构建查询索引，索引建好之前保持未就绪；新版本不再计划的索引在不再有旧节点运行后，由运维调用 `POST /wow/ops/query-indexes/drop-unplanned` 显式删除（[ops 服务与控制台](./ops-console#query-indexes)）。
- **重新创建 Kafka 主题。** 在首次启动正式版之前删除预发布版的状态主题、命令主题与回执主题，并按日志分区数重新创建（[创建主题](./kafka#creating-topics)）。

### Manifest 与构建 {#the-manifest-and-the-build}

基于 10.0.0 重新构建所有模块并刷新全部生成的契约产物：

- **重新记录 `manifest/baseline.json`。** 升级到 10.0.0 后运行 `updateWowManifestBaseline`，使基线匹配正式版的生成器修订号、schema 形状与 `idProperty` 规则，并复核变更差异。生成器修订号现在是 2，因为 schema 写明了 Jackson 怎样读取每个类，以及映射的键是什么（`propertyNames`），所以每个服务都会在 `checkWowManifest` 处停下一次，记录基线后即通过；不需要任何标志，此后若改变键而使存储的键不再能读，就会被拒绝。较早的发布在同一修订号下删除或重命名的事件字段，即基线列在 `eventTombstones` 下的，同样被拒绝，直到它的类放弃它，或唯一一个同类型的新属性接管它（`@JsonAlias`），或事件有了新的修订号（[演进事件](../guide/event-evolution#a-field-given-up-or-renamed)）。如果包含该字段的属性现在由类计算得出，被要求放弃的是这个计算属性的名字，因为较早的基线没有写明它以前是否存储过；从未存储过的，放弃它的名字（`allowGetters = true`）不会改变任何事。如果它下面没有记录过任何字段，构建就分辨不出来，也不会要求：记录基线之前，请自己查一遍事件里有没有较早的发布存储过、现在由类计算得出的属性，并放弃它的名字。没有标志能记录被拒绝的变更（[Manifest 与兼容](../guide/manifest#the-compatibility-check)）。
- **重新生成客户端与 OpenAPI。** 使用匹配版本的 `@ahoo-wang/wow-generator` 重新生成所有 TypeScript 客户端，并重新构建对端 api 模块，在编译期捕获契约变化（例如保留的聚合名或结果包装形状）。
- **按编译与测试提示调整。** 对照 10.0.0 参考文档修复 Kotlin 或测试 DSL（`wow-test`）中的编译错误（[注解](../reference/annotations)、[API 级别](../reference/api-levels)、[TypeScript 参考](../reference/typescript/)）。

### 分析目录 {#the-analytics-catalog}

分析目录与每个服务一样，在空的存储上启动：停掉预发布版之前，先抄下它的源与数据集的定义，之后重新起草、审核、发布和固定。10.0.0 按源现在要求的保护、以及发布时源列的类型来约束数据集（[源改变时](../data/datasets#when-a-source-changes)）。升级之前先查看：

- **由访问策略决定行的表。** `SELECT database, table, writer, argMax(access, written_at) AS says FROM <database>.wow_catalog GROUP BY database, table, writer HAVING says != 'default'` 找出分析人员的源不能描述的表。`says` 为空说明写入的节点没有查询引擎：每个其 Sink 为分析目录供数的节点都要运行查询引擎（[wow_catalog](./clickhouse#wow-catalog)）。
- **保留下来的存储。** 分析目录如果仍在预发布版的存储上启动，就不提供其中的任何数据集：每个都以 409 `wow.query.dataset-unavailable` 回答，直到你重新发布它，不读取任何 Wow 表的数据集也一样。现在每个版本都记录它读取的源列的类型，没有这份记录的版本不提供给任何人。等它的数仓表重新填满之后，逐个发布（`PublishDataset`，[重建数仓](./clickhouse#rebuild-the-warehouse)）；本版本拒绝其定义的，先按拒绝给出的原因修订。控制台列出全部这样的数据集：读取的源改变之前在 _Published_ 下，之后在 _Needs revision_ 下；分析目录启动时的日志只写明它自己的节点本应在 `stable` 上提供的那些。
- **你自己的视图。** 分析人员建在 Wow 表上的视图保留着建视图时表中各列的类型，分析目录发现不了它。等表重新填满之后，请重新创建这个视图，并先转换其中的小数，再发布读取它的数据集（[重建数仓](./clickhouse#rebuild-the-warehouse)）。
- **敏感的租户、所有者和空间列。** 如果数据集主体的源把它的租户、所有者或空间列标记为敏感，数据集从下一个版本起以脱敏的形式提供该列（[保护级别](../data/datasets#define-a-dataset)）。此后任何查询都不能按该列过滤、排序或分组；如果该列是租户列，数据集不能用游标读取，它的流也不能续传。升级后重新发布即得到该版本；以敏感租户关联的数据集与它的每次发布一样，需要审批人。
- **固定的版本。** 通道或应用固定到预发布版发布的版本时，同样以 409 回答；重新发布数据集时，固定移到数据集正在提供的版本：较早的版本没有记录它读取的源列的类型，不论它的保护如何。要再次固定较早的定义，先把数据集切回它（`RollbackDataset`），再固定由此得到的版本。
- **由 CoSec 决定时的角色。** 目录的控制台只向令牌写明[文档所列角色](./analytics-catalog-console)的调用者提供控件，由 CoSec 的策略决定命令时也一样；预发布版在这种部署中提供所有控件。除了策略之外，还要在令牌中授予该角色；共享视图与系统视图需要 `view-store.shared-writer` 和 `view-store.system-writer`。没有角色时，控制台把控件显示为禁用，而 API 仍按策略的决定回答。

### 客户端、配置与部署 {#clients-configuration-and-deployment}

- **客户端与服务一起升级。** 将 Kotlin（`wow-client`）、TypeScript（`@ahoo-wang/wow-client`）与对端调用方与被调用服务同步升级，确保 HTTP problem 格式、请求头与查询响应一致（[HTTP API](../reference/http)、[安全](./security)）。
- **核对配置项。** 未知的 `wow.*` 键会在启动时快速失败；请对照[配置项](../reference/configuration)与 [Kubernetes](./kubernetes) 更新 `application.yaml`、Helm chart 配置值与环境变量。
- **对齐 CoSec 与网关版本。** 确认 CoSec 以及 Wow 前置网关满足 10.0.0 的要求（[保护部署安全](./security)、[更长的聚合 ID](#longer-aggregate-ids)）。
