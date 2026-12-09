---
title: 升级部署
description: 用滚动更新升级服务，哪些可以并行运行，格式、状态修订号、事件和 Manifest 怎样让升级保持安全，以及主版本会改变什么。
outline: deep
---

# 升级部署

服务通过滚动更新升级：新节点在旧节点旁边启动，分区移到它们上面，然后旧节点停止。有一段时间，两个版本同时运行，面对同一个数据库和同样的主题。本页说明是什么让这件事保持安全，无论是升级 Wow 还是升级你自己的代码。

## 两个版本并行 {#two-versions-side-by-side}

在同一主版本内，一个服务的相邻次版本节点（`10.N` 与 `10.N+1`）可以在滚动更新期间并行运行，不同服务的相邻次版本之间也可以互相调用；同一次版本的修订版（patch）互通。节点间的线上协议保持内部（`@InternalWowApi`，不是公开 API），与存储格式一样按增量演进：

- **存储格式**按结构而不是按行做版本：每张日志、快照和定时器表都在 `wow_format` 中记录它的格式。在同一主版本内格式不变，读者忽略它们不认识的东西。同一格式内新增的列或字段，在今天会这样做的存储里就地加上：ClickHouse 的 `_state`（[状态 schema 变化时](./clickhouse#when-the-state-schema-changes)）和 Elasticsearch 的映射（[后来映射的字段](./elasticsearch#field-mapped-later)）。
- **线上形式**（内部端口的转发、信号、成员与备机路由，以及 Kafka 信封、命令、回执、等待信号和 `Wow-Call`）也带着它们的格式并按增量演进：新增成员必须可选（旧读者忽略它，新读者定义它缺失时的行为）；带默认值的成员绝不写成 `null`；删除成员或改变含义分两个次版本（先读者，下一个次版本再写者）；转发的拒绝（`refused`）始终表示“未执行”；内部路由和 `Wow-` 请求头名在 10.x 内只增不删（内部端口与服务间调用路由忽略不认识的 `Wow-` 请求头）。
- **枚举的新值**（例如结果的状态、跳的阶段、Manifest 的 `creation`）遵循同样的顺序：先读者，后写者。比写者旧的读者会宽容地读取它不认识的值：Wow 的客户端和节点把未知的状态、阶段或函数种类读作 `UNKNOWN`（在节点侧，未知的结果状态绝不当作成功或终态拒绝：各运行时源按 `wow.command.unknown` 以同一请求 ID 重试，HTTP 与进程内应答返回不可重试的 502；未知的等待跳阶段会被丢弃，于是等待新阶段的请求在所有节点都认识它之前会安全超时，绝不给出错误结果），Manifest 的读者略去未知值所属的部分（未知 `creation` 的命令、未知 `ownership` 的聚合、未知种类或 start 的订阅、未知 `retry` 的错误条目），并记录日志。TypeScript 生成器同样略去这样的错误码：在用更新的 `@ahoo-wang/wow-generator` 重新生成客户端之前，它没有常量。服务端仍会拒绝请求中的未知值。
- **对端读按闭失败（fail closed）。** 对端读请求若带有目标节点不认识的查询成员、查询参数或 `Wow-Reveal` 取值，会返回 400 拒绝，绝不忽略后作答；新的查询特性需要两端都升级。
- **定时规则与定时器状态不宽容读取。** 定时规则的种类、cron 规则的 `misfire` 和定时器的状态都先能读、后能写：读不懂其中之一的节点加载不了这个定时所属的聚合。所以新的取值分两个次版本到来：第一个让每个节点都能读，下一个才让应用写。相邻的两个次版本并存，以及回退一个次版本，都读得了任何一方写下的值（[协议](../reference/protocols#format-versions)）。
- **只有较新节点读得懂的 cron 规则**（某个次版本新增的 cron 语法，或较新 JDK 带来的时区数据）在拥有该分区的较旧节点上，会让定时器的尝试在时间槽发送之前失败，定时器在退避之后重试：尝试次数用尽之前（`wow.timers.max-attempts`，按默认配置退避合计约八分半钟：停放时账本写入失败、或目标繁忙而再试时更长；定时器已有发送失败时更短：发送失败计入同一个尝试次数）拥有该分区的较新节点会自行触发它。尝试次数先用尽的定时器停放在 `wow.timers.sends` 下，不会自动重试：发布完成之后重试这个条目。无论是在尝试次数之内被触发，还是从条目重试，它的时间槽都会被发送，或按它的 `misfire` 并入之后的时间槽，即使这个时间槽已经比 `wow.timers.expires-after` 更旧：过期从重试到期的时间算起，而不是从时间槽自己的时间算起。它并入的之后的时间槽从它自己的时间算起，比 `wow.timers.expires-after` 更旧时会过期。
- **改变自身某部分含义的 Manifest** 在 `requires` 中列出一个标记。不理解该标记的读者会拒绝这份 Manifest，而不是误读它。
- **不兼容的改变**要等下一个主版本，由它的迁移来处理。

所以一次只升一个次版本，并让每次发布完成之后再开始下一次。

## 你的代码：事件 {#your-code-events}

事件的类在你服务的两个版本之间可能改变，而发布期间两个版本都会读取日志：

- 新增一个带默认值的可选字段，什么都不需要。
- 其他任何改变都要提高事件的修订号，并提供一个从旧修订号开始的升级函数（[演进事件](../guide/event-evolution)）。先部署读取的一方：每个节点都能读修订号 `n + 1` 之后，再部署写入它的代码。否则旧节点可能读到一条它没有升级函数的记录。
- 让事件退役需要分两个发布：先部署一个停止产生该事件的版本（保留其类和演化函数），等这次滚动升级完成后，再在之后的发布中把它列入 `@AggregateRoot(retiredEvents = [...])`（[让事件退役](../guide/event-evolution#retire-an-event)）。如果在一个发布里退役了上一个版本仍在产生的事件，滚动期间旧节点提交的该事件会被新节点从发布的事件流中略去，也会在新节点加载聚合状态时被跳过，既不报错也不记日志。
- 另一个服务中的消费者，在它的 api 升级之前，会把新修订号读成 `PublishedEvent`，也不会为它调用接收这个事件类的处理函数（[发布与消费事件流](../guide/published-streams#events-the-subscriber-has-no-class-for)）。

## 你的代码：状态 {#your-code-state}

状态结构的改变要提高 `@AggregateRoot(stateRevision = n)`。发布期间，新节点以新修订号声明快照表并原地重建它，而旧节点继续以旧修订号写入；存储会阻止旧节点覆盖已重建的快照。回滚时，只有在不再剩下任何更高修订号的节点之后，才会把声明降回去（[重建与重放](./replay#snapshots-raise-the-state-revision)）。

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

类型的固定租户（`wow.aggregates.[<context>.<aggregate>].tenant`）是它所在服务自己的配置。发往另一个服务的命令（saga 的、定时器的，或经命令主题转发的调用方的）会带上发送方代行的租户（`actingTenant`，见[主题上的命令](../reference/protocols#commands-on-a-topic)），目标服务据此决定自己类型的租户（见[固定的租户](../guide/ownership#a-fixed-tenant)）。10.0.0-beta.12 及更早的版本不带这个字段，它们的命令入口也不应用固定租户。所以只要这类命令的任何一端还有这些版本的节点在运行：

- **发送方旧、目标新。** 命令没有代行租户，它的 ref 里的租户就算指名：发往目标固定在另一个租户的类型的命令，会以 `wow.command.malformed` 被拒绝。saga 的 `@OnRejected` 处理器会收到它，没有处理器时，订阅会挂起派生它的聚合；不会有命令落到固定租户之外。等发送方的节点全部升级后，重试挂起的条目：命令会带着代行租户重新派生，并落在固定租户。
- **发送方新、目标旧。** 旧的命令入口读不到代行租户，也不应用固定租户：它在 ref 指名的租户里执行命令，目标服务的其他节点不会去那里找它。先升级固定了某个类型租户的服务，再升级向这个类型发送命令的服务。
- **在同一个服务内**，旧节点停止之前，仍按以前的方式在执行所在的租户里派生、触发它的命令。

**ACCEPTED 与 COMMITTED 的 ref。** 经命令主题转发的命令，由发送它的节点回答 `ACCEPTED`，带着发送方给出的 ref，即发送方的租户。它的 `COMMITTED` 由目标的命令入口发出信号，指名目标决定的租户。客户端如果只等待发往另一个服务的固定类型的命令的 `ACCEPTED`，读到的是发送方的租户；要读到命令落在哪里，就等待 `COMMITTED`。

## 发布的事件流里的敏感值 {#sensitive-values-on-a-published-stream}

10.0.0-beta.14 及更早版本按提交时的样子发布每个值，`@Sensitive` 的也一样。之后的版本在写入时脱敏，每个 `DISPLAY` 值也脱敏，除非属主声明这个事件流揭示它们（[敏感值](../guide/published-streams#sensitive-values)）。之前发布的内容仍然留着：

- **主题上。** 旧节点写的记录保留它们的值，直到主题的保留期删掉它们；transport sink 不会重新发布它们。要更早清掉，就新建一个主题（`@AggregateRoot(topic)`，这是契约的破坏性变更），等消费者都读新主题后删掉旧的。新主题只带从那以后发布的内容，所以从它开头重建的投影也从那时开始。
- **发布期间。** 属主的旧节点在停下之前一直发布原值，所以这段时间消费者可能同时收到原值和掩码的记录。
- **需要 `DISPLAY` 原值的消费者**在属主升级后拿到的是掩码，除非属主声明这个事件流揭示它们。在属主开始遮盖它们的那个版本里一并声明，消费者就永远看不到掩码。

## 更长的聚合 ID {#longer-aggregate-ids}

10.0.0-beta.16 及更早的版本拒绝百分号编码后长于 256 个字符的聚合 ID，也就是 28 个中文、日文或韩文字符。之后的版本接受 UTF-8 编码后至多 512 字节的 ID，也就是 170 个这样的字符（[聚合 ID](../reference/http#aggregate-ids)）。只有两端都接受时，ID 才能比以前更长：

- **先升级网关。** CoSec 8.0.0-beta.5 及更早的版本拒绝按收到时（编码后）长于 256 个字符的路径段，在服务收到请求之前就回答 400。先把网关升级到 CoSec 8.0.0-beta.6 或更新的版本（它按解码后计数路径段），再升级服务。
- **再升级每个节点。** 服务还有旧节点在运行时，旧节点以 `wow.command.malformed` 拒绝更长的 ID，转发调用的旧对端也一样。新节点接受的创建之后，发给这个聚合的命令可能被旧节点拒绝。Saga 发给旧目标的命令也同样被拒绝。在这个服务、以及向它发送命令的每个服务的每个节点都运行新版本之前，不要让客户端或 Saga 以更长的 ID 创建聚合。
- **路由。** Manifest 里按 ID 的路由除 ID 之外长于 512 个字符，或有一段长于 256 个字符时，构建会拒绝它，并指出这条路由和要缩短的名字。
- **Elasticsearch。** 文档的 ID 由租户和聚合 ID 组成。UTF-8 编码后至多 512 字节时，它保持原样，所以索引不需要重建。更长的（长租户之后的长 ID，以前的版本写不进去）由它的前缀加上整体的 SHA-256 组成。

## 不能改变的设置 {#settings-that-must-not-change}

`wow.log.partitions` 在日志有了条目之后就固定了，一个服务的节点共用它们的存储布局（[配置服务](./configuration#what-must-match-across-nodes)）。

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
val bootBom = "org.springframework.boot:spring-boot-dependencies:4.2.0"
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

10.0.0 的预发布版（`alpha`、`beta`、`rc`）对它存储的数据与它的 API 都不做兼容承诺。它的存储不会带过来：请在空的存储上启动本版本。预发布版写入的 MongoDB 数据库什么都不能保留（[存储与格式](#stores-and-formats)）。Elasticsearch 上的检索存储也在这些存储之列：预发布版创建的索引 `[<prefix>_]wow_snapshot__<context>__<aggregate>` 或 `[<prefix>_]wow_events__<context>__<aggregate>` 是一个具体索引，而本版本把这个名字留作别名，存储会拒绝它并指出它的名字（[索引及其别名](./elasticsearch#indices-and-aliases)）。请在本版本启动之前删除这些索引。仍然沿用了日志的部署从日志把它们重新填上：快照副本靠提高该类型的快照代数并重启节点（[存储与格式](#stores-and-formats)），事件索引靠它的 Sink 的新一代，即 `wow.stores.<name>.sink.generation`（[重建](./elasticsearch#rebuild)）。从 9.x 迁移的服务请按 [从 9.x 迁移](../migrate/) 进行。

### 滚动升级之前 {#before-the-rollout}

从预发布版滚动升级时，它的节点会与本版本的节点并存一段时间。每个服务升级之前：

- **让它的 Saga、反应器和定时器追上。** 每个读取自己上下文日志的 Saga 与反应器的 `wow.subscription.backlog` 为 0，`wow.subscription.parked.aggregates` 为 0，升级期间也没有到期的定时器。读取另一个上下文主题的 Saga 或反应器不会从它到达的检查点继续：它按起点读取重新创建的主题（[Kafka 上发布的事件流](#published-streams-on-kafka)）。Wow 为处理函数发出的命令、决策函数的调用和定时器派生的请求 ID 在本版本中变了，Wow 给自己的命令的 ID 也以 `wow:` 开头：升级前处理过、升级后又被处理一次的提交或定时器，会以目标认不出的 ID 把它的命令再发一次。
- **先升级被调用的服务，再升级调用方。** 节点先于它的客户端升级，而通过公开端口以用户模式调用另一个服务的服务就是它的客户端（[HTTP API](../reference/http)）。内部端口仍能读取下一个次版本的对端发来的内容。
- **ops 服务与向它发布的服务一起升级。** 停放条目最近一次自动重试改名为 `lastRetryAt`，改名前后双方互相拒绝对方的记录；双方都运行本版本之后，服务会重新发布它的条目（[存储与格式](#stores-and-formats)）。预发布版的台账还会发布到默认租户 `(0)`，本版本的 ops 服务拒绝这样的记录（[安全](#security)）。
- **预发布版的节点与本版本的节点之间不会转发。** 节点拒绝它读不了的格式的转发（`refused: "unknown-format"`）以及根本读不了的转发（`refused: "malformed"`，原先答 400），于是发送方自己执行命令。它对另一种格式的等待信号和 `Wow-Call` 答 400（`wow.command.malformed`），并把另一种格式的转发回复读作结果未知。集群通道的转发与回复用 `format` 指明格式，原先是 `v`，`Wow-Call` 也带上格式。因过大被拒绝的一批等待信号会对半拆开重发，而不是丢弃。所有结构都是格式 1，所以本版本的节点之间没有任何变化。
- **Kafka。** 发布或读取状态主题、或从命令主题接收命令的服务，按[Kafka 上发布的事件流](#published-streams-on-kafka)去做。

### 存储与格式 {#stores-and-formats}

**分区哈希改以 MurmurHash3 的 `fmix64` 收尾。** 每个聚合的槽位与分区、以及每个创建请求的分区都会改变：预发布版写下的存储（日志、定时器、失败账本、检查点）以及命令主题和状态主题都不能沿用——请在空的存储与主题上启动本版本。向命令主题写入的外部生产者把它的分区哈希更新为在 64 位 FNV-1a 之后加上 `fmix64`（[主题上的命令](../reference/protocols#commands-on-a-topic)）。

`ddl: validate` 或 `ddl: none` 下的存储（`wow.ddl`，或某个存储的 `wow.stores.<name>.ddl`）会把每个日志或定时器的表或集合记录在登记表 `wow_log_aggregate` 或 `wow_timer_aggregate` 中，缺少这条记录就不再继续。在 PostgreSQL 上，`validate` 下账户无权插入缺失记录的节点被拒绝，并指明表、登记表和那一行：存储为其提供事件查询的类型在启动时，其他类型在第一次追加或读取时；`none` 下，这张表第一次追加、读取或定时时同样被拒绝。在 MongoDB 上，这样的集合第一次追加或第一次定时会失败，并指明要插入的文档。预发布版则照常启动并丢失投递：别的节点的尾部读不到这张表，它的定时器也永远不会到期。为存储的账户授予两个登记表的 `INSERT`，或者插入拒绝信息指明的每条记录。在 MongoDB 上，存储先读登记表再写：账号对两个登记表需要 `find`，只有写入缺失的记录才需要 `insert`，每当日志有访问遍历要做时还需要对 `wow_log_aggregate` 和日志集合（`wow_log__<context>__<aggregate>`，每次访问盖章都会更新其中的事件流）的 `update`；由 `ddl: auto` 创建的 schema 已经有这些记录（[PostgreSQL](./postgresql#manage-the-schema)、[MongoDB](./mongodb#the-collections)）。MongoDB 存储还会在 `ddl: validate` 和 `ddl: auto` 下，把每个与 Wow 的索引同名的索引（`version_key`、`request_key`、`timer_due` 等）与本版本创建的定义比较：手工或由工具建立、键或键的顺序不同、缺少 `unique`、稀疏、部分过滤条件不同或带排序规则的索引会让启动失败，并指明每处差异。删掉它并以 `ddl: auto` 启动一次，或者按消息给出的定义创建它；删掉一个并不唯一的唯一键之前，先检查集合中被它放进来的重复项。

**PostgreSQL：启动时检查 Wow 各表的键。** 在 `wow.ddl: auto` 与 `validate` 下，PostgreSQL 存储拒绝缺少 Wow schema 中唯一键的表（日志表的版本键或请求键、任何表的主键），并指出表和键；在 `validate` 下也拒绝缺少 Wow schema 中索引的表，并指出该索引。由 Wow 创建的 schema 照常通过；手工应用的 schema 必须保留 Wow 语句中的每个 `PRIMARY KEY` 与 `UNIQUE`。

**PostgreSQL、Elasticsearch 与 ClickHouse：与 Wow 的 schema 不同的表会被拒绝。** 在 `ddl: auto` 和 `validate` 下，存储现在会把它们的表与这个版本所建的 schema 比较，而不只比较键和格式记录。PostgreSQL 存储在声明的列类型、排序规则或可空性不同、缺少声明的列、缺少 `CHECK`，或索引定义不同时拒绝启动，并逐一指出它和 Wow 的 schema 所建的样子；存储的账户需要数据库上的 `TEMPORARY` 权限（默认已授予）。Elasticsearch 存储在索引以另一种方式映射某个声明的参数时拒绝，并指出其路径。ClickHouse Sink 拒绝另一种引擎、`ORDER BY` 或 `PARTITION BY` 的表，并在 `auto` 下把修改后的 `wow.aggregates.[<context>.<aggregate>].clickhouse.history.ttl` 应用到已有的历史表（`MODIFY TTL` 或 `REMOVE TTL`），`validate` 则给出这些语句。由 Wow 自己的语句建立的 schema 照常通过。

**PostgreSQL 存储需要重建。** 预发布版的布局不会被读取：请从空数据库开始。日志把事件数据存为 `events[].body`，它的分区计数器是表 `wow_log_partition__<context>`，过去是 `wow_log__<context>__partition`；定时器与预留以 `aggregate_tenant_id`/`aggregate_id` 指明其聚合，定时器的作用域与操作者是扁平的列；快照的 `operator` 与 `first_operator` JSONB 对象使用 `snake_case` 键（`id`、`tenant_id`、`acted_elsewhere`）；`wow_lease_member` 以 `service`、`membership` 与 `node` 为键，并记录每个节点的 Wow 版本（`wow_version`）；失败台账使用 `aggregate` 与 `last_retry_at`；存储的枚举值是它们的小写连字符名称。之后 Wow 在同一格式内新增的列，由 `ddl: auto` 添加，`validate` 会指名拒绝。

**MongoDB 存储需要重建。** 预发布版的布局不会被读取：请从空数据库开始。日志把事件数据存为 `events[].body`，它的分区计数器是集合 `wow_log_partition__<context>`（日志的分区数是 `wow_log_aggregate` 中的文档 `wow_log_partition__<context>#partitions`），过去是 `wow_log__<context>__partition`；定时器与预留以 `aggregate: {tenant_id, id}` 指明其聚合；`operator` 与 `first_operator` 子文档使用 `snake_case` 键（`id`、`tenant_id`、`acted_elsewhere`），快照的空访问属性标记为 `access_null`；`wow_lease_member` 以 `service`、`membership` 与 `node` 为键，并记录每个节点的 Wow 版本（`wow_version`）；失败台账使用 `aggregate`；存储的枚举值是它们的小写连字符名称；定时器值为 null 的字段不写入文档。

**10.0 预发布版留下的存储，其检查点表与租约表要重建。** `wow_checkpoint` 以服务、组和主题的世代为检查点的键，每一项各占一列（`service`、`lease_group`、`incarnation`），`wow_lease` 以服务和组为租约的键（`service`、`lease_group`）；`wow_lease_member` 以服务、成员关系和节点为成员的键（`service`、`membership`、`node`），并按节点所属服务内的名字列出它服务的组。主题的读取方遇到过的世代是 `wow_topic_incarnation` 中的行，不再是检查点；上下文的命令摄入把检查点保存在它自己的组 `intake:<context>` 里。预发布版的存储不做转换。在这个版本第一次启动之前，停下服务的所有节点，删除 `wow_checkpoint`、`wow_lease` 与 `wow_lease_member`（在 MongoDB 上删除这些集合）；在 `ddl: auto` 下，这次启动会重新创建它们，并一同创建 `wow_topic_incarnation`。之后每个订阅按它的起点策略开始（`wow.subscriptions.[<context>.<name>].start`）：从头开始的订阅会重新读取它的流，每一条记录都再读一遍；从末尾开始的订阅不会读取旧检查点与末尾之间的内容。摄入也从它的起点、即开头读取命令主题（只取账本命令的节点则从末尾读取）：主题保留的每条命令都会再取一次，其中已提交的每一条都按重复的请求应答。

**10.0 预发布版留下的存储，还有这些要重建。** 这个版本不会把预发布版建的表、集合或索引补齐到它自己的布局：在 PostgreSQL、Elasticsearch 与 ClickHouse 上，存储会拒绝与之不同的表（见上文）。除了检查点表与租约表（见上文），留下来的存储还需要：

- **PostgreSQL 上的预留。** 删除每个 `wow_reservation__<context>__<aggregate>` 表，Wow 会在首次使用时重新创建。原有的键不会保留，待定的预留也在其中。
- **PostgreSQL 上的日志表。** 请求的作废记录是它的日志表中的一行，流的各列都是 `NULL`，并由一个 `CHECK` 约束这一行的形状（[PostgreSQL](./postgresql)）。预发布版留下的日志表，流的各列仍为 `NOT NULL`，也没有形状检查：`ddl: auto` 或 `validate` 下的存储在启动时拒绝它，`ddl: none` 下写入作废记录会失败。删除该上下文的日志表，连同旧名字的分区计数器 `wow_log__<context>__partition`，或重建存储。
- **PostgreSQL 上的快照表。** 快照的 `operator` 与 `first_operator` 以 `snake_case` 键存储（见上文），预发布版写下的、带 `tenantId` 与 `actedElsewhere` 的行读取会失败：删除每个 `wow_snapshot__<context>__<aggregate>` 表。
- **PostgreSQL 上另外两张表**：缺少 `from_incarnation` 的失败台账（`wow_failure_ledger`），以及缺少 `removed` 和 `generation` 的 `wow_snapshot_table`。
- **在 Elasticsearch 上**，每个事件索引与快照索引：它们文档的字段现在是 `snake_case`（见下文）。
- **在 ClickHouse 上**，缺少 `declared_paths` 的 `wow_catalog`，分析目录不再读取它（[查询](#queries)）。
- **在 MongoDB 上，全部。** 日志、快照与定时器的文档把操作者存为 `{id, tenant_id, acted_elsewhere}`（见上文），预发布版写下的、带操作者 `{id, tenantId, actedElsewhere}` 的文档无法读取：请让 MongoDB 从空数据库开始。

**查询索引按定义命名，在启动路径之外构建，由运维删除。** 在 PostgreSQL 和 MongoDB 上，查询索引现在命名为 `<前缀>__wq_<16 位十六进制数字>`，这些数字是其定义的指纹。在 PostgreSQL 上，前缀完整保留声明的名字（只有它本身超过 42 个字符时才截断），前面是 42 个字符里剩下的位置能容下的表名部分；在 MongoDB 上，前缀就是声明的名字。定义改了，就是另一个名字下的另一个索引，建在它所替换的索引旁边；被替换的索引继续服务，原样保留。不要给自己的索引起以 `__wq_` 加 16 位十六进制数字结尾的名字。

**节点在查询索引建好之前就启动。** 在 `wow.ddl: auto` 下，节点启动时不再等待它的查询索引：它立即启动，在后台建索引，在索引都存在之前不会就绪，就绪检查的 `queryIndexes` 部分会指出缺失或正在构建的索引。因此，在大表上新增或修改索引的滚动发布会等待构建：构建结束之前新 Pod 不会就绪，而旧 Pod 继续服务；部署的进度期限或 `helm --wait` 可能需要放宽。chart 的启动探针现在读取存活检查。`wow.ddl: validate` 的行为不变：请先以新名字建好这些索引（在 `auto` 下运行一次即可）。

**新版本不再计划的索引由运维删除。** 新版本不再计划的索引会一直保留，直到运维删除它：在 `wow.http.ops.enabled` 时调用 `POST /wow/ops/query-indexes/drop-unplanned`，请求体为 `{"aggregate": "<context>.<aggregate>"}`，按运维动作 `wow.query.DropUnplannedIndexes` 授权（[ops 服务与控制台](./ops-console#query-indexes)）。请在不再有早先版本的节点运行之后再调用它。

**PostgreSQL：同一个角色。** 一个服务的所有节点请用同一个数据库角色运行：节点从 `pg_stat_progress_create_index` 读取另一个节点的构建，而这个视图只向 `pg_read_all_stats` 的成员显示其他角色的会话。早先名字的查询索引建在预发布版留下的存储要删除的快照表与日志表上（见上文），随它们一起删除。

**MongoDB：不受 Wow 管理的索引，以及运维的事务。** Wow 从不删除名字不受它管理的索引：运维在计划的索引旁边建的索引会一直保留，直到运维用 `db.<collection>.dropIndex("<name>")` 删除它。MongoDB 视为与计划的索引相同、但带有别的选项（隐藏、过期时间）的索引会被拒绝，并指出它：在 `auto` 下，节点在它被删掉或改成与计划完全相同之前不会就绪；在 `validate` 下，启动被拒绝。在副本集上，遇到运维打开的事务时，建索引每次尝试最多拖住集合的写入一秒；经由 mongos 时，它会拖住写入直到那个事务结束，最多 `transactionLifetimeLimitSeconds`：新版本建索引期间，请避免在 Wow 的集合上运行长的多文档事务。

**MongoDB：创建认领保存 `claimed_at`，首次从末尾启动可能略早于末尾。** MongoDB 的创建认领（`wow_claim__<context>__<aggregate>`）现在保存 `claimed_at`，即该请求第一次认领的时间，运维可以据此清理旧认领；MongoDB 和 Elasticsearch 的运维页说明了认领和事件索引如何增长、各自如何清理（[MongoDB](./mongodb#the-collections)、[Elasticsearch](./elasticsearch#event-search)）。在 MongoDB 上，当有追加在途时首次从末尾启动的 saga 或 reactor，也可能处理在它启动前刚提交的几个条目。

**快照表登记以线上名称记录由谁填充。** 每个快照存储里 `fill` 都是 `subscription` 或 `backfill`，预发布版写的是 `SUBSCRIPTION`/`BACKFILL`；10.0 预发布版写的存储随升级重建，与它的其他存储一样。**10.0 预发布版创建的 Elasticsearch 索引随升级重建。** 存储的快照与事件文档使用 `snake_case` 字段名（含 `operator`、`first_operator`、`access_present` 与 `access_null`）；查询记录保持 camelCase 字段名。快照表登记索引的映射改为 `dynamic: false`，与快照索引和事件索引一致，之后版本给记录新增的字段会被存下（不建索引）而不是拒绝；已存在的登记索引保持创建时的映射。节点在它读到的记录之上写入记录，所以认领、标记、续期和删除标记都保留它的版本不认识的字段，与 PostgreSQL 和 MongoDB 保留写入未提及的列或字段一致。快照文档必须带 `state_revision`，带访问属性的事件文档必须带它们所属的 `access_version`：缺少这些字段的预发布版文档会被拒绝，而不是按默认值读取。

**`wow_catalog` 以小写名称记录其取值并保留不认识的敏感级别，ClickHouse Sink 会拒绝表里没有位置的插入。** `ownership` 为 `owner` 或 `tenant`，敏感值的 `level` 为 `display` 或 `confidential`，`access` 为 `policy` 或 `default`；自行读取 `wow_catalog` 的工具应读取这些名称。节点不认识的敏感级别（更新版本的）会按原样保存在 `wow_catalog` 中，并按 `CONFIDENTIAL` 脱敏，绝不更少。Sink 的每次插入在任何 `ddl` 模式下都会拒绝表里没有对应列或元组元素的字段，而以前 ClickHouse 会把它丢掉：在 `ddl: none` 下保留的预发布版表会让聚合被搁置，直到重建（删掉它并提高 Sink 的代数）。搁置条目的原因写明 ClickHouse 的错误码，节点搁置时的警告日志写明字段。

**ClickHouse Sink 的表把事件数据命名为 `body`。** `_state_events.events` 是 `Array(Tuple(name, revision, body))`，`_events` 有 `body` 列，原来都叫 `payload`；数据集与查询读取 `body`，目录中的敏感路径是 `events.body.<path>` 与 `body.<path>`。10.0 预发布版写的表随升级重建，与它的其他存储一样：Sink 会拒绝它们并指出列；删掉它们并提高 Sink 的代数，由新一代从日志重新填充。表里可以有运维自己的列，Sink 不会改动它们。

**ClickHouse Sink 的表把状态的指纹命名为 `schema_fingerprint`，把事件在所属提交中的位置命名为 `event_index`。** `_state_events` 与 `_state` 有 `schema_fingerprint` 列，`_events` 有 `event_index` 列，以前分别是 `state_fingerprint` 与 `sequence`；读取它们的数据集或查询改用新列名。10.0 预发布版写下的表随升级重建。在 `ddl: auto` 与 `ddl: validate` 下，Sink 在第一次写入之前拒绝这些表，并指出每一列；在 `ddl: none` 下，ClickHouse 拒绝它的插入。无论哪种情况，聚合都会停放，直到表被重建。先把每个节点滚动更新到本版本，并把 `wow.clickhouse.sink.generation` 加一。然后删除 Sink 的表与视图（[表](./clickhouse#the-tables)），新的一代会从日志重新填充它们；其间停放的条目由自动重试重试，或由运维人员在运维控制台中重试。**只有在前一版本的最后一个节点退出之后才能删除 Sink 的表：** 在 `ddl: auto` 下，前一版本的节点会在下一次检查表时（每分钟一次）按它自己的布局重新创建缺失的表，而本版本的 Sink 会拒绝那张表。Kotlin 中，`ClickHouseSinkProvider.SINK_GENERATION` 改为 `GENERATION`。

Elasticsearch 上的事件索引或 ClickHouse 数仓，由其 Sink 的新一代从日志重新填满：清空它（删除具体索引 `<name>--1`，或删掉 Sink 的表），把 `wow.stores.<name>.sink.generation`（Elasticsearch）或 `wow.clickhouse.sink.generation`（ClickHouse）加一，再滚动重启节点。这项配置默认 1，保持 Sink 原有的名字；只能调高。旧一代的检查点和停放条目留着，ops 服务把它们列为 `orphans`，启动时也会告警；跳过它的停放条目。

**Sink 加高后的一代以 `@<n>` 命名。** 加高到第 n 代的 Sink，其订阅命名为 `<processor>@<n>.<aggregate>`（`wow.clickhouse-sink@2.order`、`wow.elasticsearch-sink@2.order`），与快照表的回填（`…#order@2`）一致，以前命名为 `<processor>-g<n>.<aggregate>`。第 1 代（默认）的 Sink 名称不变。在本版本之前加高过代数的 Sink 以新名称作为新的订阅运行。它从日志开头把它的流再次写入同样的表或索引，这些表或索引对每个提交只保留一份：Elasticsearch 中答以 409 的 `create` 视为已写入，ClickHouse 的 `ReplacingMergeTree` 会把重放的行合并掉。旧名称留下的检查点与停放条目既不会在启动时告警，也不会列为孤儿：预发布版留下的存储会随 `wow_checkpoint` 与失败台账一起删除它们（见上文）。

停放条目最近一次自动重试的开始时刻改名为 `lastRetryAt`，与 `nextRetryAt` 并列：SPI（`ParkedAggregate`、`ParkedAmendment.Restate`）、服务发给 ops 的记录、运维路由的 JSON 与 ops 控制台都随之改名。失败台账把它存为 `last_retry_at`，MongoDB 与 PostgreSQL都一样。预发布版本的存储不带过来。

删除了快照表（Elasticsearch 的索引、PostgreSQL 的表、MongoDB 的集合）而保留它在 `wow_snapshot_table` 里的记录时，这张表不再被重新建出并当作已追平来提供服务。存储把它记为已移除；该类型的快照查询回答 409 `wow.query.dataset-unavailable`，并写明类型与存储；它的命令与状态读取照常从日志进行；不再向它写入，也不会有聚合因此被搁置。预发布版本写下的存储不沿用。针对更早的 `wow-spi` 编译的第三方快照存储需要重新编译。

**在记录之下被删除的快照表，通过提高它的代数重新填充。**每张快照表都记录一个代数，首次认领时为 1。要重新填充节点报告为在记录之下被删除的表（或被原地清空的表），删除它或让它保持删除，把 `wow.aggregates.[<context>.<aggregate>].snapshot.generation`（查询副本用 `.query.snapshot.generation`）提高到错误中写明的代数之上，再逐个重启节点：第一个以提高后的代数启动的节点会重新建出这张表，由名为 `…#<aggregate>@<n>` 的回填从日志开头填充它，在追上之前它的查询回答 `rebuilding`。只能提高它：降低的配置项会被警告，记录中的代数仍然有效。在 PostgreSQL 与 Elasticsearch 上，登记表原地取得 `generation`，没有它的记录取 1；在 MongoDB 上，没有它的记录会被拒绝，并写明该记录与字段（预发布版本的存储不会被沿用）。

预发布版本拒绝把 Elasticsearch 存储作为聚合类型自己的快照存储；这个版本接受它（[Elasticsearch](./elasticsearch#only-snapshot-store)）。快照留在数据库、在 Elasticsearch 上另有副本的部署无需改动。想让类型的状态只存一份的部署，在类型的 `snapshot.store` 中指定 Elasticsearch 存储。这个存储随后从日志回填，期间该类型答 `rebuilding`（[重建与重放](./replay)）。

失败账本的停放条目改用有界的形式命名和访问，所以任何可能存在的聚合的条目，ops 服务都记录得下，运维人员也都能经网关访问到（[运维控制台](./ops-console)）：

- **ops 服务的 `parked` 聚合以哈希命名。** 条目的 id 是 `p` 加 32 位十六进制数字，即它的服务、订阅与聚合 SHA-256 的前 128 位，原先这些字段是拼接起来的。服务、订阅、租户与 id 仍是条目的字段，与以前一样。ops 服务只在字段算出的那个 id 之下记录条目。本版本的 ops 服务从空库开始，和预发布版本的所有存储一样：记录在旧 id 之下的条目会一直未决，因为服务之后的记录都去了新 id。各服务自己的账本保留着条目，下一次扫描会重新发布它们。
- **服务的运维路由在请求体里指明条目。** 每条都是 `/wow/ops/parked` 之下、路径不含数据的 `POST`：`list`（请求体里是 `subscription`、`after`、`limit`）、`entry`、`retry`、`skip`、`mark-recoverable` 与 `apply-retry-spec`，条目由 `subscription`、`context`、`aggregate`、`tenantId` 与 `id` 指明。拼过 `GET /wow/ops/parked?…`、`GET /wow/ops/parked/{subscription}/{context}/{aggregate}/{tenant}/{id}` 或其 `POST …/retry` 路径的脚本、Webhook 接收方或网关策略，都改用这些路由。
- **`Ledger.parkedId` 返回哈希**，签名不变；解析过它旧形式的代码，改读条目的字段。

所属服务按操作所指的那一次停放答复运维人员的操作：对它已不再持有的停放所做的重试、跳过、标记或重试规格，只对那一次停放发布为已解决，所以 ops 服务让更晚的停放保持未解决。让条目保持原样的答复（例如再次应用未变的重试规格）现在会结束 ops 控制台显示为待处理的请求。修复在两端：仍在旧运行时上的服务会发布不带日期的解决结果，并复用条目的请求 ID，所以除了 ops 服务，也要升级发布台账的各个服务（[ops 服务与控制台](./ops-console)）。

**ops 服务记录的运维请求指明它们的停放。** 通过 ops 服务跳过（`POST /ops/parked/{id}/skip`）要指明它丢弃的那次停放，即条目显示的 `{"failedAt": <纪元毫秒>}`，没有它的跳过以 400 `wow.command.malformed` 拒绝；重试、标记与重试规格仍可不带它，作用于条目当前的停放。ops 控制台总是发送它；通过 ops 服务跳过的脚本也要发送。`parked` 聚合记录的四种请求，`RetryRequested`、`SkipRequested`、`MarkRecoverableRequested` 与 `ApplyRetrySpecRequested`，都以必填字段携带 `failedAt`。10.0.0-alpha.1 到 alpha.5 记录的跳过请求没有它，alpha.1 到 beta.1 记录的标记与重试规格请求也没有；这些版本的重试请求是 `ResumeRequested`，之后的版本都不再读取它。按上文升级的 ops 服务从空库开始（自 beta.17 起，条目以哈希命名），所以不会持有这些事件。仍保留了这些版本的 ops 存储时，这样的条目无法重放。运维人员对它的操作以 500 `wow.command.failed` 答复，什么也不提交。所属服务对它的下一条记录在 ops 服务的命令入口失败，入口把条目停放在 ops 服务自己的停放条目里（`ops.wow.commands`），条目从此不再跟随所属服务。它的历史仍按存储的原样读取。让 ops 服务从空库开始：各服务在下一次扫描（`wow.ops.publish.interval`，默认 30 秒）时重新发布它的账本持有的每个条目，连同条目上待处理的请求，控制台随之重新列出它们。ops 存储里已解决条目和过往请求的历史不会重建。

### 配置 {#configuration}

节点的端口监听在哪里、何时运行于开发模式，取决于你写下的配置，而不是机器（[配置服务](./configuration#development-and-production)）：

- **在开发 profile 中**（`wow.dev-profiles`），内部端口绑定 `127.0.0.1`，除非 `wow.internal.host` 或 `wow.node.address` 指定了地址。公开端口不变：它监听在 `server.address` 指定的地址上；从请求头读取调用方的节点，在这个地址不是回环网卡时会在启动时说明。在 Spring Boot 没有检测到云平台时把内部端口绑定到回环网卡的 profile（`spring.config.activate.on-cloud-platform: none` 加 `wow.internal.host: 127.0.0.1`）可以删去。需要从别的机器访问的开发节点要指定它的地址。
- **在开发 profile 之外**，内部端口和以前一样绑定本机名字解析到的地址，但这个地址是公网地址时节点拒绝启动：这个端口不要求任何凭据。用 `wow.internal.host` 指定内网地址；你指定的地址按原样使用。
- **本机名字解析到回环地址**（Debian 的 `/etc/hosts` 给出 `127.0.1.1`）不再使节点处于开发模式。这样的节点不在开发 profile 中就是部署：没有持久后端或没有 `CallerResolver` 时，它拒绝启动，而以前它会在内存中运行并以匿名调用方提供服务。指定 `wow.internal.host`，并给它后端和解析器，或者有意激活一个开发 profile。

节点只在 `wow.dev-profiles` 中的某个 profile（默认是 `dev` 与 `local`）中才运行于开发模式。`test` 或 `demo` profile 不再算：依赖它的节点会作为部署拒绝启动，所以要把这个 profile 列入 `wow.dev-profiles`，或者改用 `dev`。回环的 `wow.internal.host` 或 `wow.node.address` 不再让节点成为开发节点：这样的节点在没有 `CallerResolver` 时把公开端口上的每个请求都当作匿名调用方处理，没有数据库时退回内存，绑定在回环上、位于 sidecar 之后的部署也是如此。没有开发 profile 时，它现在拒绝任何部署都会拒绝的东西：没有持久后端、没有 `CallerResolver`、主题在内存中。依赖回环内部端口的本地运行改为激活 `dev`；部署要给节点提供数据库和 `CallerResolver`（或 CoSec）。没有开发 profile 的 `wowServer` 测试同样会被拒绝：给它 `"dev"`（`wowServer<App>("dev")`），或者部署需要的东西（显式指定 `wow.backend=memory`、一个 `CallerResolver`）。`wowServer(…, topics = …)` 需要开发 profile。

列出了快照存储的预发布版，要在启动本版本之前修改配置。配置项 `wow.snapshot.stores`、`wow.snapshot.primary`，以及聚合的 `snapshot.stores` 和 `snapshot.primary` 已经移除，每一个都会拒绝启动，并指出它自己。用 `wow.snapshot.store` 或聚合的 `snapshot.store` 为每个类型指定它唯一的存储。保留了检索副本的部署（`snapshot.stores: [main, search]` 加 `query.snapshot.store: search`）去掉 `snapshot.stores`、保留 `query.snapshot.store`：副本的订阅名不变，仍是 `wow.snapshot:search`，所以它的索引和检查点都保留，也不会重新读取任何东西。

提供者的选项，无论在 `wow.<type>` 下（`wow.kafka.*`、`wow.mongo.*`、对等发现的、数据集后端的），还是在 `wow.stores.<name>` 下属于某个存储自己的，现在都按 Spring 绑定的每一种写法读取，与配置键检查的读法一致：环境变量（`WOW_KAFKA_COMMANDINTAKE_ENABLED`）或驼峰写法（`commandIntake.enabled`）与短横线写法的键含义相同，两者同时出现时按环境的顺序决定。预发布版本只按某个文件中的短横线键读取提供者的选项：没有文件设置其短横线写法的环境变量或驼峰键能通过启动检查，却不会被读取。这样的设置现在会生效；请检查部署以这种方式设置了什么。Wow 自带的 eShop 支付服务的 chart 设置了 `WOW_KAFKA_COMMANDINTAKE_ENABLED: "true"`，预发布版本忽略了它：它的命令接收现在会运行。`deploy/` 中 eShop 的购物车、库存、订单、支付服务与 ops 服务的 values 设置了 `WOW_KAFKA_DDL: validate`，预发布版本按 `auto` 运行：本版本的节点不创建主题，缺少主题时不启动，正如这些 README 所说，所以请先创建主题。

`spring.codec.max-in-memory-size` 不再设置内部端口的消息上限：Spring Boot 4 只绑定 `spring.http.codecs.max-in-memory-size`，两个端口都遵循它。

预发布版启动时接受的两个设置，现在会拒绝启动，并说出其配置项和界限。`wow.health.liveness.stall-timeout` 必须长于 `wow.cluster.reconcile-timeout`（默认 `1m`），这样卡住的节点会在其存活检查失败之前离开成员：*wow.health.liveness.stall-timeout is 1m, not longer than wow.cluster.reconcile-timeout.* `wow.query.dataset.max-concurrent` 必须为 `0` 或更大，而预发布版把负值当作不设界限运行：不设界限请设为 `0`（*wow.query.dataset.max-concurrent is -1, below 0.*）。

**PostgreSQL 与 Elasticsearch：操作超时必须有上限。** 存储的 `operation-timeout`（`wow.postgres.operation-timeout`、`wow.elasticsearch.operation-timeout`、`wow.stores.<name>.operation-timeout`）为零或负数时，现在拒绝启动并指出该键，与 MongoDB 一致；PostgreSQL 上超过约 24.8 天也拒绝。此前 PostgreSQL 的超时为零时每次调用都没有上限，为负数时每次调用都失败。

**`wow.node.address` 必须写明端口。** 没有端口、端口为 0 或超过 65535 的地址现在拒绝启动并指出该键：其他节点此前会在 80 端口访问这样的节点，或根本无法访问。写成 `host:port`，IPv6 主机放在方括号里。

**节点的内部地址只是主机与端口。** 此前能启动节点的三种设置现在拒绝启动，各自指出它的键：

- 带路径、查询、片段或用户信息的 `wow.node.address`（`10.0.0.5:9191/`）：写成 `host:port`。
- 不是 DNS 名或 IP 字面量的 `wow.internal.host`（带下划线的名字，较早的 Docker Compose 容器名就是这样）：写明节点的对端访问它所用的主机名或内网 IP 地址。
- 两者都没有设置、不在开发 profile 中，而本机名字解析到的 IPv6 地址的作用域是名字带 `-` 或空格的网卡（`fe80::1%br-1a2b3c`）：推导出的地址以 `wow.internal.host` 的名义被拒绝；设置它，或设置 `wow.node.address`。开发 profile 发布 `127.0.0.1`，不受影响。

其他节点的客户端读不了的主机（下划线、这样的作用域）只能让单个节点运行，端口后的路径让内部端口的每条路由都失效；主机前的用户信息会按其后的主机连接。其他节点现在把它们都作为对端解析出的地址拒绝，它们的客户端也不连接其中任何一个。

**`wow.aggregates` 的每个条目都必须指向所服务的聚合类型。** `wow.aggregates.[<context>.<aggregate>]` 中指向节点不服务的聚合类型的条目，无论其中设置了什么，现在都拒绝启动；此前它的 `query.events.unpinned` 与 ClickHouse 历史设置会被悄无声息地忽略。

**主机无法启动的设置会指出它的键。** `wow.node`、`wow.internal`、`wow.health`、`wow.ops`、`wow.peer`、`wow.log`、`wow.http`、`wow.query` 下或存储、传输选项中越界的值，现在以 Wow 的失败分析拒绝启动并指出键或其所在的组，不再是一串 bean 的堆栈；空的 `wow.tenant.default` 在任何情况下都拒绝启动。

**配置键与取值改名。** `wow.timers.claim-timeout` 改为 `wow.timers.claim-ttl`，`wow.kafka.topics.partition-refresh` 改为 `wow.kafka.topics.partition-refresh-interval`，`wow.subscription.read-retry.error-after` 改为 `wow.subscription.read-retry.error-after-attempts`，`wow.wait.unknown-contexts: reject` 改为 `refuse`；旧名称会拒绝启动。`0` 关闭所有可以关闭的上限：`wow.timers.expires-after`、`wow.timers.max-fire-rate` 和各重试的 `timeout` 接受 `0`，`reindex-requests-per-second` 以 `0` 而不再以 `-1` 表示不限速。存储或传输的时长与主机的键读法相同（`5S`、`500ms`、`PT5S`）；`1m 30s` 与 `1.5s` 会被拒绝。

**两个缓存的键改用同类的用词。** `wow.query.count-cache.max-entries` 改为 `wow.query.count-cache.capacity`，与其他缓存按数量命名其上限一致；`wow.shared-states.max-age` 改为 `wow.shared-states.ttl`；对应的环境变量是 `WOW_QUERY_COUNTCACHE_CAPACITY` 与 `WOW_SHAREDSTATES_TTL`。在本版本的节点上，旧名称作为未知键拒绝启动；在前一版本的节点上，新名称同样拒绝启动。所以键要与镜像在同一次滚动更新中修改：任一版本的节点带着另一版本的键重启都无法启动。Kotlin 中的选项按键命名：`QueryCountCacheOptions.maxEntries` 改为 `capacity`（`DEFAULT_CAPACITY`），`SharedStateOptions.maxAge` 改为 `ttl`（`DEFAULT_TTL`）。

**会什么也不做的设置拒绝启动。** `wow.http.errors` 中框架不会回答的 `wow.` 下的错误码、`wow.http.request-facts` 中的 `app_id`、`user_agent` 或 `remote_ip`、不是上下文名称的 `wow.ops.publish.context`、高于其存储 `ceiling` 的自适应查询 `floor`，以及高于 `topics.replication-factor` 的 Kafka `topics.min-insync-replicas`，现在都会拒绝启动并指出键；此前它们都被忽略。类路径上没有任何 Manifest 声明的应用 `wow.http.errors` 错误码以一条警告启动。

**每个被拒绝的设置都指出它的键。** 越界的 `wow.log.partitions` 与 `wow.memory.topic-retention`、存储自己的查询设置、`wow.subscriptions` 条目的重试与停放设置，以及 `wow.query.budgets.in-process.default-list-size`，现在拒绝启动时指出所设置的键；此前有的指向另一个键、错误的组，或者不指出任何键。

`wow.query.require-explicit-entry` 与 `wow.query.require-authenticated-scope` 已移除，删掉它们：节点启动时会把它们当作未知配置项拒绝。每个查询都说明了自己的来源，而且每个查询本来就限定在服务从请求解析出的调用方的租户内：第二个配置项的检查读的是查询路由从不设置的范围，打开它会拒绝每个查内置模型的 HTTP 查询，关着它，移除它什么都不变。代码里 `QueryEntry.UNSPECIFIED` 与 `QueryCaller.UNSPECIFIED` 已去掉：`QueryCaller` 除非另行说明，都在进程内运行（`QueryCaller.IN_PROCESS`），查询错误码 `explicit-entry-required` 也随之去掉。

开启 `spring.main.lazy-initialization=true` 时，被拒绝的 `wow.health` 配置（`parked-degraded-at` 超过 `wow.node.max-parked`、存活检测的停滞超时不长于集群的 reconcile 超时）现在会让节点启动失败，与不开懒加载时一样，而不是等到第一次健康探测才失败。

`wow.peers` 中本节点所服务上下文的条目一律忽略，缺少 `url` 也不例外：同一份对端文件可以列出每个服务的上下文并交给每个服务使用。以前因此被拒绝的启动现在照常进行。

订阅为停放之后被跳过的条目（或主题再次投递的副本）留下的 `handle` 或 `process` Span，结束时的 `wow.outcome` 现在是 `skipped` 而不是 `ok`。把这些 Span 上的 `ok` 当作「已处理」的看板或告警不再把这些跳过计入。参考 › 可观测性列出了这些 Span 的结果取值。

**处理函数的一次尝试和命令的一次决策都有时间上限。** 本就需要运行更久的，设置自己的上限：

- **订阅处理函数的一次尝试**现在默认最多运行 5 分钟（`wow.subscription.retry.timeout`）；此前没有上限，内置订阅与定时任务同样适用。超时的尝试会被取消并计为一次失败的尝试，是它的聚合自身的失败：在该聚合的预算内重试，然后聚合被停放，无论多少个聚合超时都不会暂停分区。`wow.subscription.paused.partitions` 上的告警不再因挂起的处理函数触发；请改看 `wow.subscription.stalled` 与 `wow.subscription.parked.aggregates`。
- **确实需要运行更久的处理函数**（例如批处理任务）请设置自己的超时，或设为 `0` 表示不限：`@Retry(timeout = "20m")`、`wow.subscriptions.[<context>.<name>].retry.timeout`，任务用 `wow.schedules.<job>.retry.timeout`（[失败与重试](../guide/failures#give-a-handler-its-own-budget)）。`@Retry(timeout = "0")` 现在表示不限，与配置中的 `0` 一致。`wow.clickhouse.sink.insert-interval` 超过 2 分 30 秒的 ClickHouse Sink 需要至少两倍于该间隔的超时。
- **处理函数调用的下游如果可能挂起**超过处理函数的超时，而你希望它的故障暂停分区、而不是停放聚合，就要给它一个比处理函数超时更短的自身时限，并把它分类为系统性（把它的异常列进处理函数的 `@Retry(systemic)`，或用 `FailureClassifier`）。
- **做 I/O 的决策函数或 after 钩子**（`suspend`、`@Blocking`，或返回 Reactor 类型的）现在每次尝试最多运行 2 分钟（`wow.executor.decide-timeout`）。超过之后，命令以 `wow.command.decide-timeout`（504）应答，什么都没有提交；用同一个请求 ID 重试是安全的。决策本就需要运行更久的聚合类型设置 `wow.aggregates.[<context>.<aggregate>].decide-timeout`，或设为 `0` 表示不限。
- **`@Blocking` 函数的线程会被中断**：在它的上限处，以及节点停止时，处理函数如此，决策函数和 after 钩子也如此。在途的 JDBC 语句或 HTTP 调用会失败，被中断的事务不会提交，调用正在使用的 `FileChannel` 会被关闭。

**运行过久的尝试会被报告为停滞。** 订阅的一次处理运行 1 分钟及以上时，其分区现在会被报告为停滞：指标 `wow.subscription.stalled` 显示它，健康的 `subscriptions` 组件变为 DEGRADED 并在 `stalled` 下列出该分区，节点在停滞开始时记一行 WARN、解除时记一行 INFO。就绪状态不受影响。本就运行更久的处理器（例如批处理作业）在其超时旁边一并调高阈值：`wow.subscriptions.[<context>.<name>].stalled-after`，作业用 `wow.schedules.<job>.stalled-after`；`wow.subscription.stalled-after` 对全部生效。

**没有系统性失败支撑的暂停会到期。** 已暂停的订阅分区，若其探测在一分钟内既没有处理成功、也没有失败被分类为系统性（例如因十秒内三个聚合失败而暂停的分区），现在会恢复（`wow.subscription.systemic.max-inferred-pause`），失败的聚合被停放，处理函数的缺陷因此出现在失败台账中，而不再使分区停住。可能更长时间不可用的下游应通过 `@Retry(systemic)` 或 `FailureClassifier` 分类为系统性，以便继续不受时间限制地暂停。

### 安全 {#security}

Wow 的运维命令（定时作业的命令、快照重建、对停放条目的操作及其读取）只有在某个授权器决定它们时，才在公开端口和运维路由上被允许（[授权命令](./security#authorize-commands)）。应用自己的 `CommandAuthorizer` 若是因为不反对而放行了它们，或在 `action.isOperational` 的 `when` 分支里裁决它们，现在会被拒绝（403 `wow.auth.forbidden`），宿主在启动时会说明。把这条规则移到它自己的 Bean：`CommandAuthorizer.operational { caller, action -> … }`，它只被问到这些命令；裁决它们的授权器类把 `decidesOperational` 覆写为 `true`。由 CoSec 决定运维人员的服务（`wow.cosec.authorizer.enabled`）无需改动。调用方的角色是 `caller.roles` 和 `caller.hasRole(…)`：`DevelopmentHeaders.ROLES_ATTRIBUTE` 和 `CoSecCallerResolver.ROLES` 已移除，由 `Caller.ROLES` 代替，测试中的调用方用 `Caller.of(…, roles = listOf(…))` 给出角色。`CommandGateway.authorizes` 改为 `decidesOperational`。

在由 CoSec 自己决定请求的服务中（`cosec.pipeline.mode` 为 `enforce`）设置了 `wow.cosec.authorizer.enabled: true` 的，CoSec 的授权器现在真正参与授权：预发布版本一个也没有注册，因为它们的条件在 CoSec 的管道定义检查器之前就查找它。从这个版本起，CoSec 的策略以请求的主体身份决定每条命令和每次服务路由调用（在受理时，无论它经哪条路到达命令网关），以及 Wow 的运维命令；ops 服务和数据目录的角色为它们让路，正如它们的页面所写（[ops 服务与控制台](./ops-console)、[数据目录控制台](./analytics-catalog-console)）。动作没有任何策略授予的命令或调用会被拒绝（403 `wow.auth.forbidden`），只靠角色放行而没有策略授予的运维人员同样会被拒绝。升级之前，在 CoSec 的文档中授予它们所需的动作（[动作名称](./security#action-names)）：命令的 `<context>:<command>`，作用于 `<aggregate>/<id>`；服务路由的 `<context>:<route>`，作用于 `route/<route>`；定时作业的 `<context>:wow.schedule.EnableJob` 及其他作业命令，作用于 `schedule/<job>`；快照重建的 `<context>:wow.snapshot.RebuildSnapshot`，作用于 `snapshot/<aggregate>`；以及 ops 服务的 `ops:Retry`、`ops:Skip`、`ops:MarkRecoverable` 和 `ops:ApplyRetrySpec`，作用于 `parked/<id>`，连同其查询路由的读取。位于 CoSec 网关之后的服务（`wow.cosec.mode: gateway`）没有 CoSec 检查器，不受影响；未打开该开关的服务也不受影响。

服务身份只在内部端口上被接受。应用自己的 `CallerResolver` 若为公开端口的请求返回了服务身份（`Caller.ofService` 或 `service = true`），这个请求现在在公开路由、运维路由和订阅路由上被拒绝（403 `wow.auth.forbidden`），而以前它会被当作服务信任：访问策略、运维授权器和揭示原值的读取都信任它。改为返回带角色的普通调用方（`Caller.of(subject = …, roles = listOf(…))`）；调用另一个服务的服务经它的内部端口访问，在那里声明自己（[关闭内部端口](./security#close-the-internal-port)）。

打开 `wow.cosec.authorizer.enabled` 时，如果调用方不是 CoSec 为该请求认证的主体，CoSec 的授权器现在拒绝它的命令（包括 Wow 的运维命令）和服务路由调用。这样的调用方来自三种情况：你自己的 `CallerResolver` 把 CoSec 的主体映射成另一个主体或租户，或者为匿名请求给出调用方；你的代码在处理请求时以另一个调用方发出命令。它们原来被放行，现在得到 `403 wow.auth.forbidden`。请以请求的调用方发出这样的命令，或者不用这个开关，改用你自己的 `CommandAuthorizer` 决定这类调用方。不由请求携带的命令（Saga、定时器、定时任务、内部端口）不变。在 CoSec 不在服务内做决定的地方（CoSec 网关之后、`wow.cosec.mode: gateway`，CoSec 关闭，或者没有 wow-cosec）打开这个开关，现在会拒绝启动并说明原因。请在那里去掉它，那些请求由网关授权。

**转发的调用方请求由提供服务授权。** 一个服务经另一个服务的命令主题转发到那个服务类型的调用方请求，现在还会由提供服务的命令授权器在接收处、准入调用方之后、读取命令体之前再授权一次；转发服务的授权器照旧先决定。提供服务的授权器被告知这个调用方是调用服务为之担保的（`CommandAction.vouched`，和服务模式请求一样），带着转发服务解析出的属性和角色，所在的租户和作用域由提供服务决定。拒绝以它的码和文字经命令的等待返回；只等到 `ACCEPTED` 的等待看不到它，命令不会执行。提供服务打开了 `wow.cosec.authorizer.enabled` 时，CoSec 拒绝每个这样的请求，`403 wow.auth.forbidden`，而以前它会执行。升级这样的服务之前，请让这些调用方带着凭据以用户模式调用它，或者不用这个开关，改用你自己的 `CommandAuthorizer` 决定它们。你自己的授权器现在也会被询问这些调用方。授权器出错时只让这个请求失败：`FAILED`，存储不可用时为 `wow.storage.unavailable`，和在端口上一样；其他失败为 `wow.command.failed`，而端口把它当作意外错误回答，即不带 Wow 码的 500（或应用自己的映射）；不会因此重试、暂停或停放任何东西。计划止于 `ACCEPTED` 的转发请求，在授权器出错期间不会执行，并留下一行 WARN，和被拒绝时一样。只有订阅自己为 `wow.commands` 设置的单次尝试超时（如果设置了）会因授权器而重试并停放一个条目，针对卡住的授权器；节点停止时，条目留待再次投递。一条请求已答复 `FAILED` 的记录被再次投递时，会再次询问授权器，并可能提交。应用自己的 `FailureClassifier` 对接收处授权器的失败没有发言权。转发服务以自己身份发出的命令、saga 和定时器的命令，以及服务自己按主题路由的命令，在接收处不授权。滚动升级期间，不论先升级哪一方，在两个服务都运行本版本之前不会新增拒绝：上一版本的转发服务不把记录标为调用方请求，上一版本的提供服务不读这个标记，所以接收处照旧不授权。提供服务的节点新旧混合时，转发的请求在接收处是否授权，取决于拥有它所在分区的节点的版本。

**转发的调用方所持的平台角色由提供服务拒绝。** 一个服务经另一个服务的命令主题转发到那个服务类型的调用方请求，现在在提供服务的接收处按提供服务的平台角色判定，与它的端口上一样：`(platform)` 以外租户的调用方持有其中之一时，以 `403 wow.auth.forbidden` 和端口的详情拒绝，在提供服务准入这个调用方、询问它的授权器之前；而以前它的授权器或访问策略凭这个角色放行了请求。拒绝经命令的等待返回；只等到 `ACCEPTED` 的等待看不到它，命令不会执行。受影响的是声明了平台角色（它的 `PlatformRoles` bean，CoSec 的跨作用域角色也在其中）、并接收由未声明同样角色的服务转发来的调用方请求的服务，那个转发服务的边缘放过了这样的调用方。升级它之前，请在身份服务中把持有这些角色的账号移到 `(platform)`，与边缘的规则一样（[平台角色](./security#platform-roles)），或者不再把属于租户自己的名称声明为平台角色。接收处只判定转发服务标为调用方请求的记录，所以滚动升级期间，请求到达本版本的提供服务节点之前不会新增拒绝；服务自己按主题路由的命令在那里不按这些角色判定。

**命令主题上其他服务发出的命令受 `wow.callers` 约束。** 携带其他服务身份（`caller.service = true`，非提供服务自己的 `service:<name>`）的非转发命令记录，现在在提供服务的命令接收处、读取命令体之前按 `wow.callers.<service>.commands` 检查，与内部端口一致：未列入该服务允许列表的命令（`@InternalCommand` 或领域命令）、拼写不匹配的条目，或未列出的 `wow.*` 系统命令，会经命令的等待（或拒绝回执）以 `wow.call.command-forbidden` 拒绝，而以前它们会执行。升级提供服务之前，请把其他服务以自己身份发往其命令主题的每条领域命令、`@InternalCommand` 和 `wow.*` 系统命令列入 `wow.callers.<service>.commands`（[关上内部端口](./security#close-the-internal-port)）。Saga 派生的命令、定时器的命令（`caller = null`）以及提供服务自己的身份不受影响。

**模型的描述先询问读取授权器。** 查询路由与数据集的 `GET` 现在对服务的 `ReadAuthorizer` Bean 拒绝的调用方答以授权器的拒绝（除非它指明别的码，否则是 `403 wow.auth.forbidden`），和对这个模型的查询一样。授权器被告知的操作是 `QueryType.DESCRIBE`：只允许部分操作的授权器也要对描述作出决定，于是向授权器放行的用户展示模型字段的客户端照常工作。

CoSec 的设备 ID `CoSec-Device-Id` 不再记入命令的请求事实，除非服务把它列在 `wow.http.request-facts` 里：它是不可删除的日志会保存的个人数据，只有应用要求时 Wow 才记录。关闭 CoSec 的服务（`wow.cosec.mode: disabled`）不读 CoSec 的任何头，`CoSec-Request-Id` 也不读：客户端发送 `Wow-Request-Id`。

不带 ID 的创建命令在 `<aggregate>/(none)` 上授权和校验：原先匹配节点为它生成的 ID 的 `CommandAuthorizer`、校验器或 CoSec 策略需要随之修改（[动作名称](./security#action-names)）。

在 CoSec 自己决策请求的服务里（`cosec.pipeline.mode` 为 `enforce`），挂载命令的路由现在按命令的动作 `<context>:<command>`、在 `<aggregate>` 与 `<aggregate>/<id>` 上决策，此前按 `http:POST` 在其路径上决策：这类路由需要一条按命令名写、同时写出 `<aggregate>` 与 `<aggregate>/*` 的策略，`http:` 策略不再作用于它：宽泛的 `http:POST` 允许不再放行它，`http:` 上的拒绝也不再拦住它（[动作名称](./security#action-names)）。

以系统所有者身份调用视图存储的调用方（`Wow-Scope` 指定租户 `(platform)` 和所有者 `(system)`，任何调用方都可以指定）按 ID 只能读取系统视图。平台租户共享（`(shared)`）的视图，现在对它回答 `view-store.not-found`，除非有同 ID 的系统视图。以 `(shared)` 以外的保留所有者身份进行的任何调用（跨作用域或开发环境下在任意租户中指定 `(system)` 的调用方）同样如此：按 ID 读取不到共享视图。

当某个类型的事件查询要由无法让历史访问属性保持最新的存储提供时，节点现在拒绝启动，并点名类型、存储和所缺的能力。Wow 自带的后端都能保持它们最新，所以基于这些后端的部署不受影响。Wow 之外写的日志在 10.0 中做不到，所以它的存储不提供事件查询：事件模型要由它提供的节点不会启动。

**访问属性绝不是敏感值。** `@Access` 成员本身是 `@Sensitive`、覆盖了一个 `@Sensitive` 成员（包括带 `@Sensitive` 的 Java 方法）、是 Jackson 与一个 `@Sensitive` 字段连在一起的 getter（字段 `phone` 的 `getPhone()`，Java 状态的访问属性就是这样读取字段的），或者它的值属于 `@Sensitive` 类型时，编译器拒绝并点名该成员：访问属性按原样出现在状态的每一次读取和它的发布事件流里，查询还能比较、分组它。去掉这样的成员上的 `@Access`，或者从不敏感的值推出访问属性。其他计算出来的成员从哪个敏感字段推出，编译器看不到：请从不敏感的值推出访问属性。

**访问属性绝不是只写值。** `@Access` 成员被标为只写（`@JsonProperty(access = WRITE_ONLY)` 标在字段、getter、setter 或状态主构造函数的参数上，或者由捆绑这个标记的注解标出；编译器只读这些标记）、覆盖了这样标出的成员，或者是 Jackson 与这样的字段连在一起的 getter 时，编译器拒绝并点名该成员。生成 Manifest（`generateWowManifestFragment`，在领域模块的构建中、编译之后运行）按 Jackson 对编译后的状态类的读法，连同它的 `@JsonIgnoreProperties` 和 `@JsonIncludeProperties`，拒绝 Wow 的 JSON 读取其值、却不以它的任何一个名字写出的 `@Access` 成员，不论有没有标记：例如被忽略的 getter 旁边带名字的 setter、Jackson 检测不到的 getter、次构造函数或工厂方法的 `WRITE_ONLY` 参数，或者 `@JsonIgnoreProperties(allowSetters = true)`。以它的另一个名字写出的成员不会被拒绝，例如 `internal val` 的 `region$<模块>`。它在一次失败中列出模块中所有这样的成员，每个都带上它的状态，除非生成过程中更早的检查先失败。只写属性不由任何读取答出，也不在任何发布事件流里，而访问属性按原样出现在状态的每一次读取和它的发布事件流里，查询还能比较、分组它。去掉这样的成员上的 `@Access`，或者从 Wow 的 JSON 会写出的值推出访问属性。编译器不拒绝 Wow 的 JSON 不采纳的标记，例如 `READ_WRITE` getter 下的 `WRITE_ONLY` 字段；生成 Manifest 时会拒绝这个状态（见下文）。去掉属性会改变聚合的访问模式；以原来的名字改用另一种方式派生，要提高 `@AggregateRoot(accessRevision)`。两种情况下，访问遍历都会在上一版本的最后一个节点停下之后为历史重新盖章，只写的值从日志的事件流和快照中去掉；ClickHouse Sink 的行保留它，直到重建数仓（[重建与重放](./replay#access-attributes)），已经发布出去的事件流所携带的则不在节点所及之内。

**schema 把 Wow 的 JSON 读取而不写出的属性标为只写，Wow 的 JSON 不采纳的只写标记会让构建停下。** 状态、事件和命令的 schema 现在按 Jackson 自己对这个类的读取把属性标为 `writeOnly`：Wow 的 JSON 从请求体读取它，却一点也不写出它（[Manifest 与兼容](../guide/manifest)）。此前生成器自己读取标记，在两个方向上都与 Jackson 不一致：

- 现在标记了，而存储的载荷从未持有它的值。例如：`@JsonProperty(access = WRITE_ONLY)` 标在属性所覆盖的接口或父类的 getter 上、标在覆盖父类 setter 的 setter 上、对父类声明的属性标在这个类自己的构造参数上，或者在声明于改名之后的打包注解里；被忽略的 getter 旁边带名字的 setter；Kotlin 的 `private val` 构造属性；没有 getter 的 Java setter。每个节点按名字从它答出和发布的内容中移除这样的属性，而这些内容从未持有它，查询也不再能命名它。状态在构建拒绝只写属性的位置（联合类型之下、递归类型之中）持有这样的属性时，构建会停下。对照此前记录的基线，`checkWowManifest` 把状态的每个这样的属性报告为 `field made write-only: its readers no longer get it`，属于破坏性变更：它的读者从未得到过值，所以请重新记录基线。命令的请求体不受影响。事件的类通过 Jackson 留给属性的构造参数、setter 或字段读取 Wow 的 JSON 不写出的值时，构建会拒绝它：现在也包括类体中 getter 被标为只写的 `val`，Jackson 通过它的私有字段读取它。
- 不再答出了，而存储的载荷持有它的值：在 Jackson 对这个类的描述仍持有标记的地方，Wow 的 JSON 不采纳的只写标记现在会让构建停下，状态、事件、命令以及它们持有的每个类都一样，并指明属性和标记所在的位置；Jackson 在描述这个类之前已经丢掉的标记看不到（[Manifest 与兼容](../guide/manifest)给出了例子）。也就是 Wow 的 JSON 会写出、而 Jackson 为它持有的某个成员是 `WRITE_ONLY` 的属性（`READ_WRITE` 或 `READ_ONLY` getter 下的 `WRITE_ONLY` 字段、`READ_WRITE` 或 `READ_ONLY` getter 下的 `WRITE_ONLY` setter、`READ_WRITE` 字段旁的 `WRITE_ONLY` 参数），或者某个父类型凭这样的标记当作只写的属性（父类被标记的构造参数，那个构造函数不是这个类的创建器；这个类重新声明的、父类被标记的字段）。Wow 的 JSON 一直把这些值写进日志、快照、发布的事件和数仓，schema 标记了其中一部分，所以每个节点按名字移除它们；现在构建会在任何节点答出它们之前停下。如果这个值是秘密，就在 Jackson 采纳的地方（它的 getter，或这个类自己的构造参数）只留一个只写标记，并且属性上没有别的访问标记与之相反：Wow 的 JSON 随后不再写出它，schema 标记它，每个节点从它答出和发布的内容中移除它，包括此前写入的值；存储仍保留这些值。如果不是，就去掉标记。
- 不再标记了，而存储的载荷从未持有它的值：此前标为只写、而 Wow 的 JSON 既不读取也不写出的属性（`READ_ONLY` setter 或创建器参数旁的 `WRITE_ONLY` getter 或字段）现在不加标记。`checkWowManifest` 报告它 `field no longer write-only: its readers get it`，属于增量变更；对于发布的事件流中修订号不变的事件，报告 `a write-only mark removed`，属于破坏性变更：请提升事件的 `@Revision`。

**节点不认识的事件答为 `null`。** 事件查询与进程内的 `QueryApi` 对节点的 Manifest 没有列出的事件（名字不认识，或修订更新）把它的正文答为 `null`，名字与修订照存储的给出；对没有任何 Manifest 列出其类型的定时命令，把 `command` 答为 `null`：节点无法判断这样的正文里哪些是敏感的。滚动升级期间读到更新的节点写入的事件、以及没有事件类对应的事件（例如导入的 9.x 事件流里的）时就会这样。要继续读取，就保留它的声明：聚合的一个事件类，或者用 `@Alias` 把它列为某个事件类的旧名。已退役的事件照旧不出现。

**写成数组的密封类型会被脱敏，位于查询路径无法指明的名字下的敏感值会让构建停下。** 以 `include = WRAPPER_ARRAY` 写出的密封类型（`["Shape$Pin", {"code": "1234"}]`）中子类型的 `@Sensitive` 值，原先按存储的样子返回和发布：现在每次读取、发布流和状态视图缓存都会脱敏它，快照查询的描述符和审计会列出它，数据仓库的目录也会列出它，因此建立在持有它的文档列上的 `lineage: source` 数据集会被拒绝，与任何含受保护路径的列一样。位于查询路径无法指明的属性名下的 `@Sensitive` 值，包括嵌套类的 `WRAPPER_OBJECT` 类型标识（`Shape$Pin`）或 `use = CLASS` 的类型标识，原先能通过构建，却让其状态或事件的每次脱敏读取以及发布流失败：现在构建会在此停下，并指明所在的载荷和路径。请给属性取字母或 `_` 开头、后跟字母、数字、`_` 和 `-` 的名字，给每个子类型取这样的类型标识（`@JsonTypeName`），或者把类型标识写成属性（`include = PROPERTY`）（[Manifest](../guide/manifest)）。

**调度的命令在数据仓库中受保护。** 调度事件（`wow.schedule.ScheduleSet`）完整地持有它将发送的命令，ClickHouse Sink 按原样存储它。对于状态和事件都不含敏感值的聚合，Sink 的 `wow_catalog` 行原先没有为它列出任何内容，所以建立在 `_events.body` 或 `_state_events.events` 上的 `lineage: source` 数据集会原样返回调度命令中的 `@Sensitive` 值，分析目录中取自 `body` 的数据集列也是如此。任何决策都可以调度任何命令，包括其他上下文的命令，因此现在每个聚合的行都把 `body.command`（`events.body.command`）标为 `confidential`。读取这些文档列之一的服务数据集会被拒绝，节点不会启动，并指明数据集和列；之后才加入的数据集在加入时被拒绝。分析目录把取自 `body` 或 `body.command` 下某个值的列按 `confidential` 保护。Sink 在升级后的第一次检查时重写它的行，这个标记也覆盖数据仓库中已有的行。要读取事件中的值，请在自己的视图中选出它们，并以 `"lineage": "none"` 在该视图上声明数据集（[数据集](../guide/datasets#protection)）。

**递归类型不持有敏感值。** 值按路径脱敏，而没有路径能到达递归引用之下的值：持有递归类型（`children` 也是树的树，或其分支又持有表达式的密封表达式）且其中有 `@Sensitive` 值的状态、事件或命令，原先在每次读取、发布流和状态视图缓存中，除第一层外的每一层都会原样返回这个值。现在构建会在这样的类型上停下，并指明载荷、类型的环和那个值；节点自己的 fragment 由其他构建写出、在状态或事件中持有这样的类型时，节点拒绝启动，并指明 fragment、载荷和位置；此类命令（节点自己的或 peer 的）在持有它的调度事件中，读取和发布时都答为 `null`，与节点没有其 schema 的命令一样：读取不会失败，节点的启动也不会。请把树扁平地持有（节点放在列表或按 id 为键的映射里，每个节点指明它的父节点），或者把敏感值移出递归类型（[查询](../guide/queries#where-masking-stops)）。

**脱敏读取只应答 schema 声明的内容。** 状态读取、快照查询、事件查询的事件体以及定时的命令，不再应答节点 schema 没有声明的类属性：
- 滚动升级期间新版本新增的属性，旧节点现在不再应答；
- 类已经删除、但早先的快照和事件里仍保留的属性。

映射的条目和自由对象的属性按存储的样子应答，各 sink 发布的内容不变。新版本新标为 `@Sensitive`、而旧版本已经声明的字段，在旧节点全部下线之前，仍按旧节点的 schema 应答（[脱敏止步之处](../guide/queries#where-masking-stops)）。带 `@JsonAnyGetter` 或 `@JsonAppend` 的类描述为开放（`additionalProperties: true`）。重新记录 Manifest 基线（`updateWowManifestBaseline`）：兼容性检查看不到破坏性变更，生成的 TypeScript 类型多出一个索引签名。手写 schema 所描述的值，若其序列化器写出的内容多于 `properties`，要加上 `additionalProperties`（[Manifest 格式](../reference/manifest)）。

视图存储服务拒绝没有 `view-store.shared-writer` 的用户共享个人视图（`ShareView`），答以 `403 wow.auth.forbidden`；过去它接受任何用户的共享，并把视图发布到租户的共享列表（[存储](../typescript/view-engine/storage)）。创建共享视图和认领共享视图原本就需要这个角色。把它授予要共享视图的人，并按它回答前端的 `permissions.changeAudience`，如 `@ahoo-wang/wow-view-store` 的 README 所说。

**`ViewStoreContext.APP_ID_HEADER` 已删除。** 这个常量是 `CoSec-App-Id`，即 CoSec 7 的客户端用来声明自己应用的请求头。CoSec 8 不读取它，视图存储也从未从它取得应用：应用是调用方 CoSec 作用域的应用。删除对这个常量的引用，并且不要再发送这个请求头。

**数据集要与它读取的 sink 表一致。** 基于 ClickHouse sink 所写的表或视图的数据集文件，若与该表矛盾，启动时会被拒绝，并指出应声明什么：

- 声明 `"tenantless": true`，或指明 `tenant_id` 以外的租户列；
- 在保存了状态标为 `@Sensitive` 的值的表上声明 `"lineage": "none"`；
- 用 `aggregate_id` 以外的 id 列绑定该表的聚合；
- 基于按访问策略读取的聚合（服务的策略中有它的策略，或其 Manifest 声明了访问属性）的表，却没有 `scope.access` 或绑定到别的聚合。

请声明租户列，声明 `"lineage": "source"`（默认值），并以 `"id": "aggregate_id"` 绑定该表的聚合，由承载该聚合的节点提供。只有当数据集后端从 Manifest 读取 sink 的表时，节点才会检查：没有 Manifest，或使用应用自己的数据集绑定时，节点会记录一次日志，说明这样的数据集按声明提供而未经检查。基于其他表的数据集不受影响。

**节点写不了的回执会停放它的命令。** 上下文的节点把每条回执写到命令记录指明的上下文的回执主题。代理仍在应答节点、而那个主题缺失、拒绝节点写入或某个分区不接受写入时，命令接收处现在会先重试这条命令，再把它停放在 `wow.commands` 下，原因写明该主题；该聚合在主题上的后续命令排在它后面等待，分区里的其他聚合继续处理。预发布版本会暂停分区：主题缺失或被拒绝时，直到有人创建主题或授予写权限；分区没有 leader 或同步副本太少时，直到它重新接受写入，这种情况会自行恢复。现在这类命令会被停放，它们的自动重试会在主题能接收回执后处理它们。请给每个上下文的主体授予给它发命令的那些上下文的回执主题的 `Write` 权限（[限制命令主题](./security#restrict-the-command-topics)），并在主题能接收回执后重试这样停放的命令。

**ops 的角色是平台角色，停放条目在 `(platform)` 中。** 各服务的台账把每个租户的停放条目发布到平台租户 `(platform)`，此前发布到默认租户 `(0)`；ops 服务把它的 `ops.parked` 类型固定在那里。`ops.operator` 与 `ops.viewer` 是平台角色：别的租户的主体持有其中之一时，它在每个路由上都被以 403 `wow.auth.forbidden` 拒绝（[平台角色](./security#platform-roles)）。CoSec 自己决定 ops 服务的请求时（`wow.cosec.authorizer.enabled: true`），条目的读者除了要被 CoSec 对查询路由的策略放行，现在还须持有 `ops.viewer` 或 `ops.operator`；此前只由这些策略决定。把运维人员和查看者的账号移到 `(platform)`，在 CoSec 或签发它们的任何身份服务中；把 ops 的策略绑定在 `(platform)` 的租户文档中（不是 CoSec 的平台文档）；并把 ops 服务与向它发布的服务一起升级。ops 存储在 `(0)` 中保存的内容不会被带过来：每个服务的台账在下一次扫描时重新发布仍在停放的条目，各自开始新的历史；已解决的条目和此前记录的全部历史留在 `(0)` 中，没有读者看得到。

**等待的来源只写明它的服务和节点，从不写内部地址。** 等待的来源（`WaitContext.origin`）在日志行的 `transport`、发布记录的 `transport.wait`、转发以及 `Wow-Call` 中只有 `{"service", "node"}`，过去还带着节点的内部地址（`address`）。给等待发信号的节点自己找出来源的内部 `host:port`：同一服务内，从它的租约存储中活着的成员里找；另一个服务的，从发现的实例元数据中找（若元数据写明节点，例如 Spring Cloud 的 `wow-node`），否则向那个服务的一个节点请求 `GET /wow/internal/members`，这个节点经 `wow.peer.services.<service>`、它某个上下文的 `wow.peers` 条目或 `wow.peer.discovery` 找到。找不到来源的信号不会发出。不在 Kubernetes 上、也没有 Spring Cloud 的发现时，若一个服务要向它未在 `wow.peers` 中列出的另一个服务回传等待信号，请在它上面设置 `wow.peer.services.<service>=http://<host>:<port>`。在 Kotlin 中，`Origin.of(service, node)` 不再接收地址，`Origin.address` 已移除。预发布版写下的记录写着地址；它的存储与主题不会带过来（见上文）。

**Kotlin 客户端在作用域旁保留自己的租户，不带租户的保留目标也能认出。** Kotlin 命令客户端（节点的 `CommandClient`，以及用户模式与服务模式下的 `HttpCommandClient`）在目标写了作用域时，现在一并发送调用方自己的租户，与命令路由和查询客户端已有的读法一致；只写调用方自己租户的目标仍然什么也不发送。类型固定在另一个租户时，下面四种请求现在被拒绝为 `wow.command.malformed`：

- 跨作用域的调用方从 Kotlin 客户端在另一个作用域旁写出自己的租户（`TargetScope.of(ownTenant, Scope("bob"))`），与命令路由对同一个 `Wow-Scope` 已有的回答一样：去掉租户（`TargetScope.of(scope = Scope("bob"))`），就在固定的租户里行事。服务路由的处理函数在一次调用中发送命令，而这次调用的 `Wow-Scope` 在作用域旁写出调用方自己的租户（`tenant="acme", owner="bob"`）时，也同样被拒绝：从这次调用的 `Wow-Scope` 中去掉租户；
- 自己的位置（租户与作用域）不是它的调用方不带租户写出的保留目标（`owner="(team)"`，保留的是 `tenant="acme", owner="(team)"`）：对可以跨作用域行事的调用方，原先所有路径（命令路由也在内）都把它放行进固定的租户（不可以的调用方被拒绝为 403），现在所有路径都拒绝它，读取被拒绝为 `wow.query.malformed`：写明固定的租户（`tenant="warehouse", owner="(team)"`），就作为跨作用域目标在那里以所有者 `(team)` 行事；
- Kotlin 客户端为自己的位置（租户与作用域）不是它的调用方，把不带租户的保留目标与调用方自己的租户一起写出（`TargetScope.of(ownTenant, Scope("(shared)"))`），命令路由原先已经拒绝它（对不可跨作用域行事的调用方答以 403 `wow.auth.forbidden`）：去掉租户（`owner="(shared)"`）；
- 自己的位置就是写明租户的保留目标的调用方（自己的所有者是 `(team)`，保留的是 `tenant="acme", owner="(team)"`），从 Kotlin 客户端（`TargetScope.of(ownTenant, Scope("(team)"))`）或在服务路由的一次调用中完全按保留形式写出它：它现在是目标，与命令路由原先的读法一样，所以对没有固定租户的类型，它被记录为在别处行事，租户与作用域不变。只写所有者（`owner="(team)"`），即调用方自己的位置，就在固定的租户里行事，并像以前一样记录为调用方自己的请求。

反过来，只以另一种形式保留的调用方自己的位置，从 Kotlin 客户端写全时（自己的所有者是 `(shared)` 的调用方写 `TargetScope.of(ownTenant, Scope("(shared)"))`，以及在视图库中带着自己的租户写出 `(shared)` 的共享写入者），现在不是目标，租户与作用域不变，记录为调用方自己的请求；原先客户端丢掉租户，使它成了完全按保留形式写出的目标，记录为在别处行事。

不带租户（即调用方自己的租户）指明的保留目标（`(platform)` 的调用方写 `owner="(system)"`），原先被拒绝为 403，现在放行。请先升级节点再升级客户端：预发布版本的节点会以 403 拒绝本版本客户端带着调用方自己租户发出的不带租户的保留目标，例如视图库的 `(shared)`。

**指明别的租户的保留目标，只开放受其所有者限制的聚合。** 指明的租户不是调用方自己租户的保留目标（`ReservedTargets`），现在只开放受其所有者限制的聚合（调用方此时处在目标的作用域里）：不受访问策略约束的 `Ownership.OWNER` 聚合，或其策略要求该所有者的受约束聚合（`ownerAndSpace(caller)`，单独出现或作为合取项）。在它之下对其他类型的读取和命令一律答 403 `wow.auth.forbidden`，`Ownership.TENANT` 的聚合也在其中。

- 只按声明判定的策略需加上 `ownerAndSpace(caller)`，否则就不要再保留该目标。如果服务的调用方依赖通过保留目标读写别的租户里属于租户的聚合，请改为给这些调用方跨作用域的权限。
- 保留了指明租户却未指明所有者的目标的服务不再能启动：请指明目标保留的所有者，或不指明租户。
- 构造内部 `QueryTargets`、`ScopeQueryPolicy` 或 `CommandGateway` 的代码，需传入所有权（`QueryOwnership.of(manifest)`）、保留目标开放什么（`AccessPolicies.ownerRestrictions`，或 `OwnerRestrictions.BY_OWNERSHIP`）以及节点的 `WritePolicies`。

### HTTP 与 problem {#http-and-problems}

服务路由的请求体是 JSON，按命令请求体的读法读取（[JSON 值](../reference/json-values)），路由在其处理函数运行之前检查请求的类型（[服务路由](../guide/service-routes#bodies)）。以 `application/json` 或 `application/<name>+json` 之外的类型发送的请求体，例如 `text/plain`，答以 `415`，不指明 `Content-Type` 的请求体同样如此。请求体中某个属性给了两次，或给了路由请求类型没有的属性，答以 `400 wow.route.malformed`，以前保留最后一个值或忽略该属性。`Accept` 不接受 JSON 的请求，例如只有 `text/html`，答以 `406`；通配符照旧以 JSON 答复。请检查各路由的客户端：最可能受影响的是把整个表单对象连同请求类型没有的字段一起提交的前端。让它只发送请求的属性，或者给请求类型加上它发送的属性。

命令的服务端推送事件流（`Accept: text/event-stream`）在命令被接受后即以 `200` 回答，计划中列出的每一跳一到达就是一个事件（[HTTP API](../reference/http)）。被接受之前的拒绝仍是原来的 problem。被接受之后，在计划列出的第一跳之前超时的等待不再答以 `504 wow.wait.timeout`：它是流的最后一个事件，以 `wow.wait.timeout` 在到达的最后一跳上 FAILED，命令尚未落定时是 `accepted`。被接受之后执行失败不再是 `503` 或 `500` 的 problem，也不再是已发出事件后被切断的连接：它是在 `committed` 上 FAILED 的最后一个事件，带 `wow.storage.unavailable` 或 `wow.command.unknown`，以同一个 `Wow-Request-Id` 重试是安全的。把 `200` 之外的状态码当作流的结果的客户端，改为读取最后一个事件的结果。流还会立即写出一条注释 `: keep-alive`，之后每 15 秒写一条，服务端推送事件的读取方会跳过它；最后一个结果之后，流以另一个事件 `end` `{"reason":"complete","resumable":false}` 结束，与流式 `list` 的 `end` 形状相同：把每个事件都当作结果的读取方要跳过 `end`，并把没有它就结束的流当作结果未知。服务和它命令流的读取方要一起升级：更早版本的客户端会把 `end` 读成结果（Kotlin 客户端把这个流作为 `wow.command.unknown` 失败，TypeScript 客户端把它作为最后一个结果交出），而这个版本的客户端对着更早的服务收不到 `end`，会把每个流都作为 `wow.command.unknown` 结束。OpenAPI 文档把 `end` 列为这个流的事件之一，并把聚合引用的 `id` 写成字符串或 null：在准入选定 ID 之前就被拒绝的创建命令，其结果中的 `id` 为 null。

**不带 `Content-Type` 的请求体答 415。** 命令、查询、接收请求体的服务路由与运营路由原先把不带 `Content-Type` 的请求体当作 JSON 读取；现在像拒绝其他类型一样以 `415` 拒绝它，因为浏览器不经预检发送的跨站请求体除了简单类型，也可以不带类型。每个请求体都带上 `Content-Type: application/json`：Wow 的 Kotlin 与 TypeScript 客户端都会带，`curl` 加上 `-H 'Content-Type: application/json'` 即可。没有请求体的请求不需要它，但发往命令或服务路由的 `POST` 除外，它没有请求体也要带这个类型（[跨站请求](./security#cross-site-requests)）。

命令路由现在拒绝任何查询参数，公共端口和内部端口都一样：返回 `400 wow.request.malformed` 并指明该参数，命令不会执行。命令只读取请求体和请求头；以前多出的参数会被悄悄丢掉。最可能遇到这一点的，是在命令 URL 后附加自己参数的客户端或服务前面的代理，例如防缓存参数或请求签名。改为用请求头发送这个值，或者让网关在转发请求之前去掉它。服务路由同样拒绝它没有声明的查询参数，以及给了两次的已声明参数：返回 `400 wow.route.malformed` 并指明该参数；以前会读第一个值，其余的丢掉。

以单独的 `;` 结尾的路径段（`c-1;`）答 `400 wow.request.malformed`，原先它被路由到 `c-1`。长于 4,096 个字符的 `Wow-Wait` 计划在读取任何一跳之前就被拒绝；32 跳原本就是它的上限。

内部端口的调用路由现在与公共端口一样，拒绝带矩阵参数的路径：对 `/shop/cart/c-1;x=1/add-item` 的调用会得到 400 `wow.request.malformed`。Wow 的客户端不受影响。

无法解析的 `Wow-Scope` 请求头（同一个成员给出两次、成员没有值、在查询以外的路由上指明多个租户）现在在每个路由上都回答 `400 wow.request.malformed`。之前，命令上是 `wow.command.malformed`，读取或数据集路由上是 `wow.query.malformed`，服务路由上是 `wow.route.malformed`。格式正确的 `Wow-Scope` 指明了类型拒绝的内容时，仍保留所在路由的码。按旧码识别这个请求头的客户端，改为匹配 `wow.request.malformed`。

Wow 给自己的命令的请求 ID 以 `wow:` 开头：定时器的（`wow:<timer>#<slot>`）、Saga 派生的命令和补偿、决策函数发出的调用，以及台账的记录。调用方的请求 ID 都不能以它开头：以 `wow:` 开头的 `Wow-Request-Id`（或 `CoSec-Request-Id`，或进程内的 `CommandRequest.requestId`）会以 `400 wow.command.malformed` 拒绝。否则任何人都能抢先以框架将要发送的 ID 提交，使框架自己的命令被当作已处理。新的 ID 对升级有什么要求，见[滚动升级之前](#before-the-rollout)。

停顿的请求体，即连续 30 秒没有任何内容到达，现在会得到 `408` 回答，连接随之关闭，公共端口和内部端口都是如此。请求已被回答（`401`、`404`）之后仍在到达、并停顿同样久的请求体也一样。`wow.http.read-timeout` 设置这个上限。它计时的是两次读取之间的间隔，而不是整个请求：持续发送的上传无论多久都不会被切断，回答、查询流和等待也不会。确实需要让请求体停顿更久的客户端，在服务上调高这个配置项。它计时的是请求体没有被读取的时间，不论是谁停止了读取：应用自己的路由如果以流的方式读取请求体、并在 30 秒里不再请求任何内容（晚订阅，或在两段之间暂停），也会得到 `408`，即使客户端仍在发送；这时应调高这个配置项，或者不停顿地读取请求体。在请求中途断开的客户端，不再被记录为意外错误。在 HTTP/1.1 上，写出 `408` 时仍在发送的客户端读到的是它，而不是连接重置：服务端先关闭连接上自己的一侧，读取并丢弃客户端仍在发送的内容，最多 5 秒，然后关闭连接，与 `413` 之后的做法相同。

**公开端口默认不再提供 Manifest。** 除非设置 `wow.http.manifest.enabled: true`，公开端口上的 `GET /wow/manifest` 返回 404；内部端口仍像以前一样把它提供给集群中的服务，`GET /wow/openapi` 保持开启。分析目录从所属服务的内部端口读取它们的 Manifest（`wow.peer.mode: service`，默认值；设为 `user` 时，每个所属服务要打开这个键）。没有给定 Manifest 的 TypeScript `CommandClient`，以及指向服务 URL 的生成器，仍读取 `GET /wow/manifest`：请交给它们生成的 Manifest 或 `manifest/baseline.json`，或者在服务上打开这个键。eShop 的端到端测试工具读取内部端口。

状态读取，以及查询模型或数据集的描述符，即 Wow 带 `ETag` 的应答，现在都带 `Cache-Control: private, no-cache`，它们的 304 也带。服务前面的共享缓存（CDN、缓存代理）不再存储其中任何一个，因为每一个都取决于调用方。客户端自己的缓存可以保留它们，并用 `If-None-Match` 重新验证，没有变化时得到 304。在网关上缓存状态读取的部署不再缓存它们：那样做会把一个调用方的应答给了另一个调用方。

拒绝或服务路由拒绝的扩展，如果与问题的成员同名（`type`、`title`、`status`、`detail`、`code`、`retry`、`violations`、`result`、`version`、`instance`），一律不会写出，即使问题没有那个成员。名为 `requestId`、`traceId` 或 `errors` 的扩展也不会写出，这些名字由 Wow 留给自己的成员。用了这些名字的领域需要给扩展改名。命令的 `result` 仍然按原样携带它。

运维停放条目路由（`/wow/ops/parked/…`）和内部端口的对端读取上的 `wow.storage.unavailable` problem，标题现在是“Storage unavailable”，与这个错误码在其他地方的标题相同，原来是“Service Unavailable”。它的错误码、状态、detail 和 `Retry-After` 不变，客户端按错误码判断。OpenAPI 文档现在在每个操作上列出 414 和 431（服务器对超过上限的请求行或请求头的拒绝），并声明服务路由所带的 `<context>` 标签：由它生成的客户端多出这两个应答。

运行中的服务提供的 OpenAPI 文档，现在会列出宿主给路由添加的内容：

- `wow.http.request-facts` 指定的请求头，以及集成在 `Wow-Request-Id` 之外读取的请求 id 头（`CoSec-Request-Id`），作为每条命令的参数；
- 开着 CoSec 时，在每个操作上列出它的 429 `wow.request.rate-limited` 和 503 `wow.auth.unavailable`。

基于这份文档生成的客户端能看到这些请求头和状态码。构建时写出的文档不变。`OpenApiOptions` 用 `OpenApiOptions.of(...)` 创建：它的构造函数是 Wow 内部的。

**任务命令的路由以其系统名结尾。** 上下文的任务命令从 `POST /<context>/wow.schedule/{id}/enable-job`（以及 `reschedule-job`、`disable-job`）改为 `POST /<context>/schedule/{id}/wow.schedule.enable-job`、`.../wow.schedule.reschedule-job` 和 `.../wow.schedule.disable-job`，与聚合的生命周期命令以 `wow.lifecycle.*` 结尾一致。旧路径与任何没有路由的路径一样应答 `404`。按 Manifest 的路由发送它们的客户端无需改动；生成的 TypeScript 客户端需重新生成，手写的路径需改正。匹配 `/<context>/wow.schedule/**` 的网关或授权规则现在什么也匹配不到：改为匹配最后一段 `wow.schedule.*`。CoSec 策略不变，因为它的动作指明的是命令。上下文有任务的服务在重新记录 Manifest 基线时记录这三条移动的路由（[Manifest 与构建](#the-manifest-and-the-build)），并且不能再声明首段为 `schedule` 的服务路由。

**分片任务按名称寻址，`EnableJob` 不再带分区。** `wow.schedule.EnableJob` 里的 `partition` 已移除：带上它的请求体 `{"job": "…", "partition": …}` 会被拒绝，答 `400 wow.command.malformed`，请发送 `{"job": "…", "rule": …}`。在 Kotlin 里，`EnableJob.of(job, rule)` 不带分区：去掉这个参数并重新编译。任务的路由不再接受分片的 id：`POST /<context>/schedule/<job>~<partition>~<n>/wow.schedule.*` 会被拒绝，答 `400 wow.schedule.job-invalid`。请在 `default` 租户里按声明的任务名寻址分片任务，即 `POST /<context>/schedule/<job>/wow.schedule.*`：宿主会把启用、重新调度和停用应用到每个分区的实例上。

分析目录不再转发数据集行所引用服务的内部命令（`@InternalCommand`）：行不提供任何内部命令，发送内部命令的请求答以 `400 wow.command.unhandled`，以前目录会把它发往该服务的内部端口并被执行。直接调用内部命令在该服务的公开端口上是 `404`，转发也绕不过这一点。经由目录发送过内部命令的控制台或脚本，改为从拥有该命令的服务发送，或者把该命令改为公开命令。

**停放 webhook 的 `at` 是纪元毫秒。** Wow 的 JSON（`wow.ops.webhook.format: generic`）把 `at`（条目停放或重试用尽的时间）写成纪元毫秒数，与 `entry` 中的每个时间一样，以前写的是 ISO-8601 字符串（`"2023-11-14T22:13:20Z"`）。读取 `at` 的接收方读一个数；服务的节点滚动更新期间它会收到两种形状，所以在前一版本的最后一个节点退出之前两种都要接受。Markdown 摘要 `text` 和企业微信格式仍把时间写给人读。

**订阅所在的组按它的各部分给出。** 运维路由和停放 webhook 的 JSON（`wow.ops.webhook.format: generic`）把订阅运行所在的组写成 `service`、`group`（它在服务内的名字）和 `incarnation`（它读取的主题的世代，不读主题时省略），过去 `group` 是组拼接后的键。指标的标签 `wow.group` 只是组的名字（`sales-service/sales` 变为 `sales`），订阅的指标新增 `wow.incarnation`：匹配拼接值的仪表盘或告警改为匹配这些部分。上下文的命令摄入运行在它自己的组 `intake:<context>` 里（[存储与格式](#stores-and-formats)）。在代码里构建的 `WebhookNotifier` 不再接收 `service`。

**列表、聚合、数据集列表和系统视图的应答是对象。** 它们此前都是裸的 JSON 数组：

- `POST /<context>/<aggregate>/<model>/query` 和 `POST /wow/dataset/<context>/<dataset>/query` 在 `kind: "list"` 且以 JSON 应答时，给出 `{"list": [...], "limited": <bool>}`：从 `list` 读记录，并检查 `limited`。
- 同样的路由在 `kind: "aggregate"` 时给出 `{"rows": [...]}`。
- `GET /wow/dataset` 给出 `{"datasets": [...]}`。
- 视图存储的 `GET /view-store/system-views` 给出 `{"views": [...]}`。

在 OpenAPI 文档里，查询的响应和 `GET /wow/dataset` 引用对象 schema `wow.ListResult`、`wow.AggregationResult` 和 `wow.DatasetList`。TypeScript 客户端返回同样的对象（[TypeScript 包](#typescript-packages)），在 Kotlin 里 `ViewStoreRoutes.systemViews` 返回 `SystemViewList`。

**状态追踪按 `next` 翻页，它的提交与事件查询的记录同一布局。** `GET /<context>/<aggregate>/{id}/state/trace` 有两处变化：

- 对存在且调用方可见的聚合，`from` 超过它的头部时答 `200` 和 `{"ref": …, "commits": [], "next": null}`，此前答 `404 wow.aggregate.not-found`；不存在或被隐藏的聚合仍然答这个 404。每个应答都带 `next`，即下一页的 `from`，到追踪末尾时为 `null`。此前在 `404` 或在一页少于 `limit` 时停止翻页的客户端，改为在 `next` 为 `null` 时停止。
- 每个提交采用事件查询记录的布局：原来的 `scope: { ownerId, spaceId }` 是平铺的 `ownerId` 和 `spaceId`，另外还有 `aggregateId` 和 `tenantId`，每个提交都带 `operator`，匿名调用方时为 `null`。它的 `access` 在声明的属性之外还包含内置的 `owner` 和 `space`。在 OpenAPI 文档里，`wow.CommitView` 引用 `wow.EventStream`，`wow.Scope` 这个 schema 已移除。

**开启 CoSec 的宿主从 `CoSec-Space-Id` 读取空间。** 开启 CoSec（`cosec.enabled=true`）时，OpenAPI 文档在每个操作和 `components.parameters` 里列出 `CoSec-Space-Id`，此前列出的是 `Wow-Space`。向这样的宿主发送 `Wow-Space` 的请求答 `400 wow.request.malformed`，并指出 `CoSec-Space-Id`；此前不一致时被拒绝为 403，一致时被接受。请发送 `CoSec-Space-Id`；TypeScript 客户端在 `WowClientOptions` 里传入 `spaceHeader: 'CoSec-Space-Id'`，或使用 `CoSecConfigurer` 的 `spaceIdProvider`。

**两个新的命令错误码，客户端要接受它不认识的错误码。**

- **`wow.command.decide-timeout`（504）。** 决策运行超过了它的上限（[配置](#configuration)）：什么都没有提交，用同一个请求 ID 重试是安全的。决策自己的 `withTimeout`、存储语句或查询用完了时间时，现在也这样应答，而不是 `wow.command.failed`（500）。
- **`wow.command.request-voided`（409）。** 这个请求没有提交，以后也不会提交：客户端要用新的请求 ID 重新发送命令。一条命令的追加卡住、超过键预留 30 秒的存活时间，而另一个聚合拿走了这个键时，现在这样应答，不再在没有键的情况下提交。`wow.reservation.losses` 不再计入这种情况。
- **错误码的集合是开放的。** 客户端必须接受它不认识的错误码，并按 problem 的 `retry` 成员行事。

**另一个聚合提交过的请求 ID 会被拒绝。** 一条命令所带的请求 ID 若已被同类型的另一个聚合提交，现在会以 `wow.command.request-id-reused`（409）拒绝，过去则作为那个聚合的重复请求回答。每条命令都应使用自己的请求 ID。MongoDB 的请求键只在分区内唯一，所以发给另一个分区聚合的这类命令仍会提交：MongoDB 日志在一个类型内可能存有同一请求 ID 两次，把它复制到 PostgreSQL 时会在第二条上因请求键失败。

### Manifest 与构建 {#the-manifest-and-the-build}

**基线记录它的 schema 生成器的修订号。** 每个提交的 `manifest/baseline.json` 都有一个正整数 `generatorRevision`，这个版本是 1。预发布版记录的基线没有它，读不出来：`checkWowManifest` 失败，`updateWowManifestBaseline` 也拒绝在它之上记录。用 `./gradlew updateWowManifestBaseline -Pwow.manifest.allowBreaking -Pwow.manifest.discardHistory` 重新记录基线，这次记录不与原来的基线做任何比较，然后审查它的差异并提交。这一次记录涵盖本页提到的基线的每处改变，预发布版的基线不必再做别的更新。

**Manifest 不再写出 Kotlin 视图名。** Manifest 里的状态只有 `schema` 与 `fingerprint`；生成的 `<State>View` 的二进制名 `state.view` 已从 Manifest、它的 JSON Schema、OpenAPI 文档与 `@ahoo-wang/wow-client` 的 `StateManifest` 中移除。api 模块的契约 jar 改为在 `META-INF/wow/contract.json` 旁的 `META-INF/wow/state-views.txt` 列出它的视图，`wow-cocache` 读这份清单。请用本版本重新构建每个 api 模块：早先 beta 构建的契约 jar 没有清单，`wow-cocache` 不会为其中的视图提供 `StateViewCache`。打成 shaded jar 时把各份清单拼接起来，与合并契约一样。

**`requires` 标记可以写在上下文或聚合上。** Manifest 用 `requires` 列出读者要按原意读它必须理解的标记。现在标记除了写在整份 Manifest 上，也可以写在某个上下文或聚合上，只对那一部分有效。不理解某个标记的读者拒绝整份 Manifest，并指明它写在哪里：JVM 的读者（宿主、构建、对端的契约）、`@ahoo-wang/wow-client` 的 `checkManifest` 与 TypeScript 生成器都如此。对端的契约与生成的客户端的路由部分保留所保留部分的标记。`checkWowManifest` 把任一层级新增的标记判为破坏。更早版本的读者会忽略写在上下文或聚合上的标记：这类标记从本版本起才起保护作用，所以要在 API 冻结之前落地。格式 1 尚未定义任何标记，所以现在没有 Manifest 因此改变。

**取不出标识符的名字或拒绝码在构建时被拒绝。** 模型里的每个名字，聚合、命令、事件、处理器和处理函数的名字，无论由 `@Name` 写出还是取自类名或函数名，都是一个字母后接字母、数字、`_` 和 `-`（`[A-Za-z][A-Za-z0-9_-]*`）。拒绝码（`@ErrorCode`）是以点连接的若干段，每段是一个字母或数字后接字母、数字、`_` 和 `-`。其他写法，编译器在声明处拒绝，内核的模型 DSL 在构建模型时拒绝，`generateWowContract` 与 `wow-generator` 拒绝含有它的 Manifest，并点名那一项。它们还拒绝同一上下文里名字得出同一个生成名的两个聚合（`order-item` 与 `order_item`），`generateWowContract` 还拒绝一个聚合里名字得出同一个常量的两个命令（`PlaceOrder` 与 `place-order`）。处理办法：在报错点名的声明上写一个合乎该形式的 `@Name`，或改正拒绝码；两个名字得出同一个标识符时，用 `@Name` 给其中一个另取名字。服务参数仍用 `@DependencyName` 限定，而不是 `@Name`。

**同一个常量的两个拒绝码，以及只有大小写不同的名字，在生成契约时被拒绝。** 名字得出某个 `Errors` 中同一个常量的两个拒绝码，例如 `invalid-item` 与 `invalid_item`（都是 `INVALID_ITEM`），过去会让第二个拒绝码没有常量；现在 `generateWowContract` 和 `wow-generator` 拒绝它们，并点名两个拒绝码：给其中一个换一个拒绝码。同一上下文里生成名只有大小写不同的两个聚合，例如 `orderItem` 与 `orderitem`，在两者是文件的地方同样被拒绝，因为 macOS 和 Windows 会把它们当作同一个文件：Kotlin 契约的对象（class 文件）与状态视图，以及 TypeScript 客户端的目录（即聚合与上下文的名字）。用 `@Name` 给其中一个另取名字。共用一个契约包、状态类又同名的两个上下文同样被拒绝，因为它们的视图会是同一个文件：给其中一个状态类改名，或让每个上下文各有自己的契约包。

**`schedule` 与 `snapshot` 是保留的聚合名，`partition` 不再保留。** 每个上下文都为它内置的任务聚合与快照重建聚合保留 `schedule` 与 `snapshot`（不区分 ASCII 大小写）。在任何上下文里，取这两个名字之一的聚合都会在构建时被编译器、Manifest 的合并、`generateWowContract`、kernel 的模型 DSL 与 `wow-generator` 拒绝：用 `@Name` 给它改名。聚合可以叫 `partition`，日志的分区计数器不再占用这个名字（[存储与格式](#stores-and-formats)）。

**Manifest 的 JSON Schema 按语法约束名称与错误码。** `META-INF/wow/manifest.schema.json` 以及 OpenAPI 文档的 `wow.Manifest` 现在为聚合、命令、事件和订阅的名称以及上下文的错误码携带 `pattern`。它们正是 Wow 编译器和两个契约生成器原本就执行的规则，所以 Wow 写出的 Manifest 依然有效。指南 › Manifest 与兼容 给出格式的每一种语法：名称、码、`$defs` 的键和可为 null 的引用。

**兼容检查：带 `@QueryAlias` 的状态字段改名同样是破坏，作业命令纳入比较，服务路由的参数接受得更多是增量的。** `checkWowManifest` 现在把用 `@QueryAlias` 改名的状态字段判为破坏：别名只让按旧路径写的查询继续可用，而存储的快照、快照查询的应答和发布的事件流带的是新名字。请保留旧字段直到读者迁移完，或在服务的下一个主版本改名。上下文的调度作业命令（`wow.schedule.EnableJob`、`RescheduleJob`、`DisableJob`）像聚合的命令一样比较；在上下文运行作业之前记录的基线会把它们报告为一次增量改变，运行 `updateWowManifestBaseline` 即可。服务路由的参数与路由的请求体一样按输入比较：数字放宽或枚举新增取值不再让检查失败，收窄仍然失败。路径变量改名或两个变量互换位置仍让检查失败，现在各自按此报告：按名字填路径的客户端（`@ahoo-wang/wow-client` 的 `ServiceRoutes.call`）与 OpenAPI 文档都用变量的名字。

**节点不会在读取一侧拒绝的自有载荷上启动。** 节点启动时只检查自己的 Manifest fragment 的引用，所以 schema 被读取一侧拒绝的状态或事件，节点照样启动，之后对它的每次读取或查询都失败；发布了事件流的节点则在装配时（状态的掩码）或该事件第一条发布记录处失败。现在启动时会编译自有载荷的以下内容：

- **每个节点的启动**，指明 fragment：fragment 本身就能决定的每个自有状态和事件体的掩码，每个自定义掩码策略都当作已注册，不读别名、弃用和索引。它拒绝位于任何读取都不遍历的键之下或位于查询路径无法命名的名字之下的 `@Sensitive` 值、任何遍历都不跟随的引用、不是对象的 `$defs` 值，以及位于联合类型之下的只写属性。
- **每个主机**，无论是否开启读取，指明聚合和载荷：用应用的掩码策略编译每个自有载荷的掩码。它拒绝应用没有注册的掩码策略。应用自己的 `PayloadMasks` bean 会取代 Wow 的，这一部分不编译它。
- **开启读取的主机**，指明聚合和模型：它的查询网关所编译的快照模型和 `events` 模型，基于内存存储的事实编译。它拒绝格式错误或指向另一个字段的 `x-wow-alias`，以及格式错误的 `x-wow-index`。没有网关编译的模型（查询未被提供的聚合的模型）不会被编译。

启动之后仍会遇到的：真实存储自身的事实，在第一次查询时（或在后端管理其索引的启动时）；掩码无法遍历的存储值，在读取它时。应用的 `MaskStrategyResolver` 或 `QuerySchemaSource` 抛出异常时，现在会使启动失败并指明该解析器或模型，而以前是使读取或查询失败。构建在它补全的内容中拒绝其中大多数形状，所以通常的原因是手写的、改过的或较早构建的 fragment；但不是全部：未注册的策略，以及构建不加检查地写出的查询注解的 pattern、scale 或 currency，会出现在此版本构建写出的 fragment 中。请按启动时的提示修改 schema（在 fragment 中，或在生成它的声明中），或注册该策略。定时命令的 schema 不受检查：读取一侧无法编译的仍答为 `null`，定时照常触发。

**Manifest 对某个聚合的说法与它的模型不同时，节点不启动。** 节点启动时原先只按命令、事件的名称与修订号以及生命周期命令比较 Manifest 与模型。一份在聚合的类写着 `OWNER` 的地方写成 `TENANT` 的片段（手写的、构建之后被改过的，或由这些类的另一次构建生成的）能让节点启动，而它的快照查询、事件查询和状态读取随后会把同一租户下所有属主的聚合答给一个属主级的调用者，准入却拒绝该调用者对这些聚合的命令。现在启动还会比较以下各项，有任何不同就拒绝启动，并与其他不同之处一起逐条列出：聚合的归属和 id 来源，它的访问属性（名称、值的类型、持有多个还是一个），它退役的事件，命令的内部标记（`@InternalCommand`）以及模型是否从命令体读取聚合 id（`@AggregateId`），挂载命令与事件的旧名称，以及模型知道而 Manifest 没有列出的事件（[Manifest 与兼容](../guide/manifest#the-start-holds-the-manifest-to-the-models)）。Wow Gradle 插件由同一模块的类生成的片段与这些类一致，所以按指南构建的服务看不到变化。现在无法启动的节点，其片段不属于它的类：用这些类重新生成它（对该模块做一次干净构建），或让手写的片段写出类所说的内容。命令的内部标记现在取自节点加载的类：针对其命令所在模块的较旧版本构建的领域模块，与其中命令新加了 `@InternalCommand` 的较新版本一起运行时，在重新构建之前启动会被拒绝。此外，构建现在会读取经类型别名写出的 `@InternalCommand`（`typealias Platform = InternalCommand`）：这样的命令此前由公开端口提供，现在离开公开端口及其 OpenAPI 文档，只由内部端口提供，与其他内部命令相同。每个节点只用它自己的类所在 jar 中的片段与它自己的模型比较，所以滚动升级期间并存的新旧版本节点互不影响。

**Manifest 用线上的名字指称 Saga 发送的命令。** 服务的 Manifest 原先用类（`#/$defs/<二进制名>`）列出 Saga 派生、调用或接收其回执的其他上下文的命令，并保留它的 schema。现在列的是命令在线上的名字 `<上下文>.<聚合>.<命令>`（由类路径上对方上下文的契约给出），或系统命令的名字（`wow.lifecycle.TransferOwner`），schema 则留给决定这条命令的上下文。`checkWowManifest` 比较这些名字：对端移动命令的类不算改变，命令在线上改名则是删除一个并新增一个。它读取构建类路径上的对端契约，一是为了对端命令保留的别名，所以对端改名并用 `@Alias` 保留旧名不算破坏；二是为了基线里仍按类列出的命令现在的名字。升级后，检查会要求基线记录这些名字一次：运行 `updateWowManifestBaseline`，它在兼容线内就能记录。

**`@Summary` 与 `@Description` 可为属性写文档，摘要是 schema 的 `title`。** 标在属性上，`@Summary` 是该属性的 schema 在 Manifest 中的 `title`，`@Description` 是它的 `description`；可以标在 Kotlin 属性上、它的字段上（`@field:Summary`）、Java 字段上或 record 的组件上。标在类上，`@Summary` 现在是类型 schema 的 `title`；类没有其他描述时，它不再是 `description`。生成的 TypeScript 客户端与 OpenAPI 文档都带上两者。请重新生成服务的基线（`updateWowManifestBaseline`）及其客户端：文字的改动对兼容检查不是变更，也不会重建任何快照。旧版 `wow-generator` 生成的客户端只读 `description`，不显示摘要。从 swagger 的 `@Schema(title = …, description = …)` 迁移来的代码可以改为声明 `@Summary` 与 `@Description`。

**会读取 swagger `@Schema` 的标题与描述。** 用 `io.swagger.v3.oas.annotations.media.Schema` 为类和属性写文档的服务（9.x 的服务即如此），这些文字重新出现在它的 Manifest 和生成的客户端中：`@Schema` 的 `title` 被读作它所在的类或属性的摘要，`description` 被读作描述，前提是 Wow 自己的 `@Summary` 或 `@Description` 没有写。无需改写任何代码。只读这两个属性：`name`、`hidden`、`requiredMode`、`nullable` 等都不改变什么，其他 swagger 注解也都不读。在 Kotlin 属性上写 `@get:Schema`、`@field:Schema` 或不带目标的 `@Schema`；接口属性上的 `@Schema` 不会为覆盖它的类写文档。用 `updateWowManifestBaseline` 记录新的基线：文字的改动对兼容检查不是变更。

**展开成员的必填名称带上前缀。** 带 `@JsonUnwrapped(prefix = …)` 或 `suffix` 的属性，以 Jackson 写出的名称（`home_street`）列出其类型的属性，`required` 却用类型自己的名称（`street`），任何请求体里都没有这些名称：JSON Schema 校验器、OpenAPI 文档对命令请求的校验和生成的客户端都会看到永远不存在的必填属性。现在两者都带上前缀和后缀。Manifest 基线里有这种属性的服务在重新记录基线时记录它（见上文），并重新生成它的 TypeScript 客户端。

**带前缀或后缀、包着其类型自己的展开成员的展开成员会让构建停下。** 对于带前缀或后缀、且其类型自己还展开一个成员的 `@JsonUnwrapped` 成员，Jackson 写出内层成员的属性时不带外层的前缀或后缀，读入时却要求带上。这样的状态的快照会被拒绝而改为重放日志，事件体读不出来或把可空的值读成 null，由 Jackson 写出的命令（转发到另一个节点、被调度、或由 Kotlin 客户端发送）会被拒绝；schema 描述的是读入的样子而不是存储的样子，脱敏路径也是如此。现在构建会在这样的状态、事件或命令上停下，并指明该成员及其类型展开的成员。请只在内层成员上写前缀或后缀，或者把内层的值作为一个属性持有（[Manifest](../guide/manifest)）。

**服务路由的响应中，包着其类型自己的展开成员的展开成员会让构建停下。** Jackson 写出这种成员的内层属性时不带外层的前缀或后缀，所以这种形状的路由响应发出时所用的名字，与它的 schema、OpenAPI 文档和生成的客户端所描述的不同。现在构建会在这样的响应上停下，与这种形状的状态、事件或命令一样，并指明该成员及其类型展开的成员；路由的请求按 schema 给出的名字读入，仍按原样描述。请只在内层成员上写前缀或后缀，或者把内层的值作为一个属性持有（[Manifest](../guide/manifest)）。

**值类型形状里的 `@Sensitive` 值会被标记，因而被掩码。** 生成器此前漏标了以下形状，所以每次读取、发布流和状态视图缓存都把它们原样返回：在 getter 上标记的值类类型属性（`@get:Sensitive val phone: PhoneNumber`：属性自己的、接口的或超类的，覆盖泛型成员时也一样）；在自身属性上、在该属性所覆盖的 getter 上或经由注解类标记的值类，以及在 `@JsonValue` 成员（它自己的，或接口的 getter）上标记的类型；成员在容器里持有敏感值类型的值类型（`value class Codes(val items: List<Code>)`）；以及经由类型参数（`Page<PhoneNumber>`）、Java 字段的泛型、`Optional` 或 `Sequence` 持有的敏感值类型。现在它们都像普通属性一样被标记：对照此前记录的基线，`checkWowManifest` 会把每个这样的属性报告为破坏性变更，此后它的值会被掩码。请用 `updateWowManifestBaseline` 重新记录基线（[兼容检查](../guide/manifest#the-compatibility-check)）。以下情形现在会让构建停下并点名所在的声明：值类型或其成员声明的级别比它包装的敏感类型、或比它所覆盖的 getter 更宽松；属性声明的级别比它的值类型更宽松，而该类型现在被认定为敏感；值类和它的属性声明了不同的敏感性，或属性声明了多个；值类型并不由之写出的成员上的 `@Sensitive`；经由类型参数持有敏感值类型的泛型值类型；不是值类型却直接或经由注解类带有 `@Sensitive` 的类，无论它现在从哪里被触及；成员的掩码保留负数个字符，或其策略无法实例化。值类类型属性的 getter 上的注解现在会被读取，所以 `@get:QueryText`、`@get:QueryIndex`、`@get:QueryAlias` 和 getter 的语义类型会受到与其他属性相同的检查（[查询](../guide/queries#a-sensitive-value-type)）。

**任何读取都无法掩码的 `@Sensitive` 值会让构建停下。** 有四种形状此前能通过构建：不写成字符串的敏感值（包装数字的值类）、由敏感值组成的 map 的列表、同一类型的各个分支（密封类型的子类型）以两条规则掩码同一路径，以及作为 map 键的敏感值类型。前三种让其负载的每次掩码读取、它的发布流和状态视图缓存都失败；键则被原样返回。现在构建会拒绝每一种，并指明所在的负载和路径或属性：请把值作为字符串持有，单独持有，或放在列表里、作为 map 的值、放在 `Optional` 里；让各分支在每条路径上一致；用不敏感的值作 map 的键，或把它的条目作为对象列表持有（[查询](../guide/queries#a-sensitive-value-type)）。

**any-getter 的条目中的敏感值会让构建停下。** Wow 的 JSON 把 `@JsonAnyGetter` 映射的条目写在类的属性旁边，用的是 schema 没有声明的键，每次读取与发布流此前都按存储原样答出。any-getter 的映射按其值的声明类型在任何深度（敏感值类型、带敏感属性的类、持有敏感值的递归或多态类型、包装敏感值的泛型值类）或作为它的键可能持有 `@Sensitive` 值的类，现在构建失败，并指明该类、它的 any-getter 以及敏感的类型或属性：请把这样的值放在它自己的属性里，读取会对它脱敏。any-getter 的值是构建不声明 schema 就描述不了的类（与该映射类型的属性一样：值类、由自己的序列化器写出的或按 `@JsonValue` 写出的类、`Map.Entry`）时，同样构建失败：请在 `wow { schemaOverrides }` 中声明它的 schema。值里的引用（`Optional`、`AtomicReference`，在它们的容器里也一样）同样被拒绝：请持有它所指的值 `X?`。声明为 `Any?`、接口或开放类的值按声明读取。

**引用按它所指的值描述，否则让构建停下。** 声明为 `AtomicReference<X>`、或声明为其他唯一类型参数就是所指类型的引用的属性，此前被描述为没有属性的对象，而 Wow 的 JSON 写出的是它所指的值，所以脱敏读取把它答为空；列表中或作为映射值的 `Optional` 或这种引用也一样。现在它按 `X` 描述，并接受 `null`，空引用就写成 `null`：它的 schema 因此改变，请重新记录 Manifest 基线（`updateWowManifestBaseline`）并重新生成客户端。状态、事件或命令中的其他引用现在都会让构建停下，并指明该类和该属性：固定或包装所指类型的 `AtomicReference` 子类（`class CardRef : AtomicReference<Card>()`）、带有不是所指类型的自身类型参数的类、引用的引用、本身就是引用的类、作为映射键的引用（请用它所指的值作键），以及被展开的引用（请持有 `X?` 并展开它）。请把属性声明为 `Optional<X>` 或 `AtomicReference<X>`，或者持有 `X?`；模块为该类或该属性声明的 schema（`wow { schemaOverrides }`）则以声明为准。指向值类、或指向 Wow 的 JSON 不写成对象的平台类的引用，在声明其 schema 之前与该类一样让构建停下。

**Kotlin 创建者接收的引用不再是必填的。** Kotlin 构造函数或 `@JsonCreator` 的参数，类型是引用、不可空且没有默认值（`val card: Optional<Card>`、`AtomicReference<Card>`、`OptionalInt`），标没标 `required = true` 都一样，此前列在它的 schema 的 `required` 里，而 Wow 的 JSON 把省略它的请求体或已存记录读为空引用。现在它不再列入，与服务一直以来的读法一致；Wow 的 JSON 照样写出它，空引用写为 `null`，状态的指纹不变。对照此前记录的基线，`checkWowManifest` 把它报为字段改为可选：在命令体与路由的请求里是增量的，在状态、事件与路由的响应里是破坏性的，因为它们的读者是按 `required` 构建的。读者读到的内容不变：重新记录基线（`updateWowManifestBaseline`）并重新生成客户端（[兼容性检查](../guide/manifest#the-compatibility-check)）。

**写出类的值类型、以及持有的值不同于其写出内容的值类，会让构建停下。** 作为列表、集合或数组的元素、映射的值、类型参数或 `Optional` 所指的值持有的、包装类的 Kotlin 值类（`value class Holder(val card: Card)` 的 `List<Holder>`），无论持有在哪里、其 `@JsonValue` 成员返回一个类的类（它自己的 getter 或字段，或接口的 getter），以及 `@JsonValue` 返回一个类的枚举，此前被描述为它们自己的属性或字符串，而 Wow 的 JSON 写出的是成员的值：schema 声明的是不会写出的内容，而成员的值所在的路径一条也没有声明。脱敏读取与事件读取只答出 schema 声明的内容，所以丢掉了这些值；发布流只对 schema 声明的路径脱敏，所以把这种路径上的 `@Sensitive` 值按存储原样带了出去。值为其无上界类型参数、类型参数可能持有应用的对象、作为属性持有的泛型值类（`value class Box<T>(val value: T)` 的 `Box<Card>`），此前被描述为任意值，每次读取与发布流都按存储原样答出它；Jackson 按类型不同于其属性的 `@JsonValue` 函数写出的值类，此前按该属性描述；被展开（`@JsonUnwrapped`）的值类型，Jackson 在属性自己的名字下整个写出它，此前被描述为其成员的属性，或什么也没有。现在它们都会让构建停下，并指明该类、它的成员和成员的类型，或者该属性：请在 `wow { schemaOverrides }` 中声明 schema，即成员所写内容的 schema，并标记它持有的每个 `@Sensitive` 值（`x-wow-sensitive`），或者直接持有成员的类型（`List<Card>`、`Card`）；被展开的则去掉 `@JsonUnwrapped`。不是泛型的值类作为属性持有时，照旧按它成员的类型描述，有上界的泛型值类按其上界描述，`@JsonValue(false)` 的类按 bean 描述；作为类型本身被遇到、包装字符串、列表或映射的值类型，此前就会让构建停下，现在也一样（[Manifest](../guide/manifest#a-type-written-by-a-custom-serializer)）。

**持有为接口、抽象类或没有类型 id 的密封类型的值，以及以类作键的 map，会让构建停下。** 这样的持有类型此前按它自己声明的属性描述，而 Wow 的 JSON 写出的是所持有的值的类，按那个类自己的属性：属性更多的类会在 schema 没有声明的名字下写出它们，读取会丢掉它们，发布事件流却原样携带；值类型会在声明为对象的地方写出其成员的值，被原样答出（`val code: Code` 持有 `@Sensitive value class Secret(val value: String) : Code`）。以没有键文本的类（数据类、接口、`Any`、基于类的值类型）作键的 map，此前描述为其值组成的 map，而 Jackson 把每个键写成它的 `toString`，其中包含该类的值，`@Sensitive` 的值也在内，写在任何掩码都到不了的名字下（`Map<Card, String>`，写成 `"Card(holder=h, number=N-1)"`）。现在两者都会让构建停下：持有类型在每个位置（属性、元素、map 的值、类型参数、引用所指之物、事件和命令的属性、any-getter 的值）停下并被指明；map 则指明属性和键，any-getter 自己的 map 也一样。请在 `wow { schemaOverrides }` 中声明持有类型的 schema，给它类型标识以及它持有的那些类，或者持有具体类；没有类型 id 的密封类型，以及标注了 `@JsonSerialize(as = …)` 或 `@JsonDeserialize(as = …)` 的类型，做法相同。用 `String`、数字、枚举或写成它们之一的值类型作 map 的键，给键的类一个 `@JsonKey` 成员或给属性或 any-getter 一个键序列化器（`@JsonSerialize(keyUsing = …)`），或者把条目作为对象列表持有；声明的 schema 不会解除键的停下，`@JsonKey` 成员是敏感值的键像敏感值类型的键一样被拒绝。原始 map 或以 `Any` 作键的 map 也会停下。平台类型、Wow 查询协议的类型（`me.ahoo.wow.api.query`）、有类型标识的类型，以及作为自身持有的开放类，仍按以前的方式描述（[Manifest 与兼容](../guide/manifest#a-type-written-by-a-custom-serializer)）。

**Manifest 门禁在每个版本上都拒绝让服务自己的历史不可读的改变。** 以下改变现在在每条兼容线上都会让 `checkWowManifest` 失败：删除事件而没有把它的每个名称列入 `@AggregateRoot(retiredEvents)`；删除事件的 `@Alias`；降低事件的 `@Revision`；在原地改变事件的结构，使已存储的记录不再能读（在同一修订号下改变字段类型、收窄它、使其必填，或把字符串读作另一个类，例如 `OffsetDateTime` 改为 `LocalDateTime`）；删除或重命名聚合或上下文（它的名称就是日志和快照的存储键）。后一个主版本和 `X.0.0-…` 预发布版以前会放过它们，现在也同样失败。请改为保持历史可读：停用事件，保留别名，提高修订号并配上 `@Upgrade`，用 `@Name` 或 `@BoundedContext(name)` 保留名称。如果这段历史被放弃（没有任何存储保存它，或者有意连同日志删除一个聚合），就用 `updateWowManifestBaseline -Pwow.manifest.discardHistory` 记录这个改变。`-Pwow.manifest.allowBreaking` 不再记录它，在读不出来的基线之上重新记录现在需要同时带上两个标志。

**schema 的键是模型的名字，不是 JVM 类名。** Manifest 的 `$defs` 的键，以及 OpenAPI 文档 `components.schemas` 里的名字，是中立的模型键（`<context>.<aggregate>`、`<context>.<aggregate>.<Name>`、`<owner>.<LocalName>`），此前是 JVM 二进制类名，例如 `me.ahoo.example.OrderState`。重新记录 Manifest 基线（见上文），并重新生成 OpenAPI 与 TypeScript 客户端；按类名匹配 `$defs` 的键或组件的工具改为匹配新的键。手写的、需要解析 JVM 类的 Manifest 或对端契约，要在它的 `$defs` 条目上带 `x-wow-class`：`#/$defs/<key>` 不再被当作类名读取。生成的 TypeScript 状态类型命名为 `<Aggregate>State`（`OrderState`、`ViewPreferencesState`），此前在两者不同时取状态类的简单名。

**kernel 找不到的命令函数会让构建停下。** kernel 按命令所读的类找命令函数，所以接收密封类型、接口或抽象类的函数处理不了它的任何命令，这些命令会被回答 `wow.command.unhandled`。编译器现在拒绝这样的函数，并列出密封类型的各个命令：每个命令类各用一个函数接收，共用的代码放进根的私有函数。用 kernel 的模型 DSL（`AggregateModelBuilder`）构建的模型，在构建时拒绝接口、抽象类、`Any` 或 `Command` 作为 `decide` 或 `evolve` 的键，也拒绝 `include` 或 `exclude` 指名的类既不是它决策的命令、也不是生命周期或调度命令的后置钩子。

### Kotlin API {#kotlin-api}

在一次处理中向同一目标发多条同类型命令的 Saga，要给每条一个 `CommandRequest.requestId`，即它所涉及的业务键，例如它预留的商品；按事件类型逐个处理的处理函数只在一次调用发多条时才需要键（[向同一目标发多条命令](../guide/sagas#several-commands-to-one-target)）。没有键时，这次处理作为 Saga 自身的错误失败，它的聚合停放，消息会指出处理函数、命令类型与目标。升级之前，先在本版本上运行领域的 `sagaSpec` 与 `scheduleSpec` 测试；但规格只有覆盖到发多条命令的那次处理时才会暴露它，而这可能取决于数据：eShop 的到货作业只有在某次触发读到同一商品的两次到货时（例如补跑错过的早晨），才会向同一库存发两条入库命令。用 `call` 发多条这类命令的处理函数，在第二条被拒绝之前已经发出了第一条，所以加上键之后，第一条会以它的键再执行一次：要在升级之前修好这样的 Saga，而不是等它停放之后。仍然沿用了存储的部署会发现，按事件类型逐个处理的处理函数派生的 ID 变了，所以升级前处理过、升级后又被重新投递的提交，会把它的命令再发送一次。这样的升级之前，按[滚动升级之前](#before-the-rollout)去做。

决策函数中保留下来的调用，若在命令按更新的状态再次决策时请求了别的东西（同一位置换了目标、命令类型或命令体），现在会让命令以 `wow.command.failed` 失败，过去它被答以第一次调用的提交：撤销这样的调用并改用 `scope.attemptKey()`，或者给它一个业务请求 ID。在 `onAppendFailure` 中撤销 Wow 调用，或作废以 `scope.command.requestId` 为键的第三方动作的决策函数，要用 `scope.attemptKey()` 作为这个动作的键：`CommandRequest.requestId = scope.attemptKey()`，或第三方的幂等键。否则下一次尝试或调用方的重试会被答以已被撤销的动作（[撤销外部动作](../guide/aggregates#undo-an-outside-act)）。

返回 `Mono` 或 `Flux`、在 `mono { … }`、`flux { … }` 里调用 Wow 客户端的决定函数，以及在 `runBlocking { … }` 里调用它的 `@Blocking` 决定函数，现在像挂起的决定函数一样，以从正在决定的请求推导出的请求 ID 发送每个保留的调用：重新决定时的调用被当作重复回答，而不是再执行一次；重新决定时请求了别的东西的调用会让命令失败（`wow.command.failed`）。可能改变的调用在 `onAppendFailure` 中以 `attemptKey()` 撤销，或者给它一个业务请求 ID。

after 钩子（`@AfterCommand`、`afterCommand`）调用 `reject(...)`，或其中的 `require`、`check` 失败时，现在以该码拒绝命令，什么都不写，本次尝试的补偿照常运行；原先命令以 `wow.command.failed` 失败。saga 的处理函数发出、调度、取消或调用的命令，若目标的 ID 是它在同一次处理里从 `context.ids` 取出的，现在以不可恢复的失败结束并停放该聚合；请用从提交算出的 ID 指定目标（源聚合的 ID、事件里的业务键），或者不带 ID 派生创建、在它回执的 `@OnCommitted` 处理函数里发出其后的命令。取来放进命令体的 ID 不受影响。

节点拒绝启动的情形：本地处理函数处理某个类型的所有事件，而它的上下文没有这个类型的聚合，即一个解析不了的对端来源。订阅同一个对端聚合的多个事件，读取的就是那个聚合。在 `@OnEvent(aggregates)` 中点名自己上下文的聚合的处理函数只读取这些聚合，点名上下文中没有的聚合则拒绝启动。不属于任何处理器种类的类里的 `@OnSchedule` 作业会编译失败，原先它能编译却从不运行。

**决定函数里库抛出的 `IllegalArgumentException` 是拒绝。** 「拒绝」指南现在写明了这一点：库自己抛出 `IllegalArgumentException` 时，命令像 `require` 一样被拒绝，带着它的消息；同一个调用也可能按值的不同答为拒绝或失败（`UUID.fromString`）。把状态里的值交给库之前先检查它。

`CommandRequest.id` 改名 `aggregateId`（构建器的 `aggregateId(...)`，以及 `toCommandRequest`、`send`、`wait`、`stream`、`call`、`schedule` 的 `aggregateId` 参数）；请求以一个字段 `targetScope: TargetScope?` 指明目标租户与作用域：`targetScope(TargetScope.of(tenant, scope))`，或只写 `targetTenant(tenant)`。只写租户的目标在每条路径上都以调用方自己的作用域在那个租户里行事；节点自己的命令客户端原先不带作用域，需要不带作用域时请明写 `Scope.NONE`。ID 与 ref 现在是两个重载，同时给出两者的调用编译不过。`TargetScope.scope` 可以为空（保留发送方自己的），`ServerCommandRequest.target` 与 `QueryCaller.target` 改名 `targetScope`，枚举 `me.ahoo.wow.api.problem.Retry` 改名 `RetryAdvice`（线上的拼写不变），`Problem.retryAfter` 改为 `Duration`，`CommandTarget.of` 的命令体在聚合 ID 之前，`Origin` 的服务在最前，测试 DSL 的 `EventEnvelope` 与测试服务器的 `PeerCall` 带聚合的 `ref`。

排序与投影 DSL 像过滤一样用 `"state".path { }` 指明路径之下的字段，`nested(...)` 已去掉。`beforeNow` 与 `afterNow` 接收 `kotlin.time.Duration`。`@QueryReference` 的成员改为 `aggregate` 与 `context`，Manifest 的 `x-wow-reference` 随之写作 `aggregate` 与 `context`：重新构建即重新生成。实现查询 SPI 的后端把 `SnapshotQueries`、`EventQueries` 改为 `SnapshotStoreQueries`、`EventStoreQueries`，`QueryError` 读 `message` 与 `violations`。被 `ReadAuthorizer` 拒绝的读取以授权器的 problem 应答，不带 `violations`。只有聚合查询会给出的查询错误码随聚合查询一起是实验性的。

`wow-spi` 与 `wow-query` 的每个公开声明现在都标明了级别。大多数是 `@WowSpi`：后端用的，次版本可能改变，使用时需要 `@OptIn(WowSpi::class)`，TCK 的测试套件也一样；其余是 `@InternalWowApi`，Wow 自己的，其中有 `QueryGateway`、`HttpQueries`、`KernelOptions`、`ManifestMerger` 与 `ManifestFragment`。从一份 Manifest 构造 `ContractDirectory` 用 `ContractDirectory.of`。`WowJson`、`ReadAuthorizer`、`MaskStrategyResolver` 与 `QueryCountCache` 仍是应用 API。

应用用不到的几个声明离开了公开 API：`wow-client` 的 `ClientMode`、`HttpCommandClient` 与 `HttpQueryApi`（用 `WowClient.service(...)` 或 `WowClient.user(...)`）、测试 DSL 的 spec 构造函数（用 `aggregateSpec`、`sagaSpec`、`scheduleSpec`）、`JobState` 的 setter、TCK 套件的常量（`TAIL_TIMEOUT_MS` 改为 `tailTimeout`），以及改为 Wow 内部的 `CommandWire`、`CallerWire`、`ReplyTo`、`EnvelopeCodec`（命令主题以协议页为契约）与 `WowHttpContract`。`ServerCommandRequest` 用 `of` 构造，各项以命名参数给出：`ServerCommandRequest.of(command, ref, caller = caller, wait = plan)`。`WowContainers` 的镜像标签不再是常量。

又有一些声明改为 Wow 内部。Kafka 传输的组成部分 `KafkaPartitionedSource`、`KafkaTopicAdmin`、`KafkaTopicProducer` 与 `KafkaOptions` 改为 `@InternalWowApi`，`TopicDurability` 改为 `wow-kafka` 模块内部：`KafkaTransportProvider`、它的选项与 `OffsetGapPolicy` 仍是公开的，传输在 `wow.kafka.*` 下配置（[Kafka](./kafka)）。`WaitSignal`、`CommandRoutes.JOBS` 与 `SystemCommands.JOBS`，以及宿主中仍然公开的 `@Bean` 方法（`wowJsonMapper`、`wowObserver`、`wowOtelQueryObserver`、`wowParkedMetrics`、`wowTracingTopicProducers`、`wowDataSource`、`wowMongoClient`、`wowMongoPoolGauge`、`wowTopicProducer`、`wowPartitionedSource`、`wowTopicAdmin`）也改为内部：这些 Bean 的名字不变，应用自己的 Bean 仍像以前一样取代它们。Gradle 插件的 `WowPlugin.CONTRACT_ATTRIBUTE` 与 `WowPlugin.version` 改为插件内部。`LedgerRequest`，即账本中搁置条目携带的运维请求，改为 SPI 级别（`@OptIn(WowSpi::class)`），与持有它的账本记录一样。

几个名字与它们的同类对齐。`ScopeHeader.QueryTarget.target` 改名为 `targetScope`。`ScheduleTick.of` 与 `JobTicked.of` 的参数顺序改为 `slot, due, skipped`，与 `ScheduleContext.of` 相同：三者都是 `Long`，按位置传参的调用仍能编译，但最后两个值会对调；请用命名参数（`ScheduleTick.of(tenant, job, slot, due = due, skipped = skipped)`）。`TopicTransportOptions.PARTITION_REFRESH` 改名为 `PARTITION_REFRESH_INTERVAL`，与 `ServiceNodeOptions` 的命名一致；配置键 `topics.partition-refresh-interval` 不变。`wow-models` 的 `DEPARTMENT_CODE_DELIMITER` 改为 `TreeCoded.CODE_DELIMITER`。`NamedCommand.target` 是聚合类型的名字，改名为 `aggregateType`。`QueryModel.from` 改名为 `QueryModel.of`。`ReadAuthorizer` 读取 `ReadAction.operation` 与 `ReadAction.entry` 时不再需要 opt-in：它们的类型 `QueryType` 与 `QueryEntry` 改为应用 API，不再是 SPI 级别。扩展的 `@Bean` 方法也像宿主的一样改为 Wow 内部，Bean 的名字不变：`wow-cosid` 的 `wowCosIdAggregateIdGenerator`，`wow-cocache` 的 `wowStateViewCaches`、`wowCoCacheSinks` 与 `wowStateViewCacheRegistrar`，`wow-spring-cloud` 的 `wowSpringCloudPeerDiscovery`、`wowRegistrationMetadata` 与 `wowSpringCloudDiscoveryHint`；`wow-cocache` 的 `WowCoCacheProperties` 也改为内部，它的配置键 `wow.cocache.*` 不变。

事件的数据在 Kotlin 中也叫 `body`，与日志、发布流和事件查询中一致：`PublishedEvent.payload` 改名为 `body`，SPI 的 `EventRecord.payload` 与 `StateEventPayload.payload` 也一样，它们 `of` 工厂的参数随之改名（`PublishedEvent.of(name, revision, body)`）。读取 `PublishedEvent` 的 JSON 的处理函数改读 `event.body`；后端改为读写 `record.body`。存储和传输的内容都不变：那里的字段本来就叫 `body`。

`ParkedNotifier` 读 `ParkedNotice` 自己的属性：`ref`、`subscription`、`fromVersion`、`reason`、`failedAt`、`retries`、`maxRetries` 与 `nextRetryAt`。它背后的台账记录 `notice.entry`、`notice.spec` 以及 `ParkedNotice.of` 现在属于 SPI 级别（`@OptIn(WowSpi::class)`）：原来读 `notice.entry.reason` 的通知器改读 `notice.reason`。

应用现在可以按类发送快照重建、在授权器里点名它的类型：`RebuildSnapshot.of(ids)` 与 `SnapshotRebuilds.REBUILD_SNAPSHOT`（`me.ahoo.wow.spi.snapshot`），无需选择使用内部 API。实现宿主取用的 SPI 扩展点（`GlobalIdGenerator`、`AggregateIdGenerator`、`FailureClassifier`、`Observer`、`CommandCaller`、`QueryObserver`）的类，用 `@OptIn(WowSpi::class)` 选择使用，Spring Boot 指南现已写明。

运行时的选项改为与设置它们的配置键同名：`ClusterOptions.maxInFlightPerNode`、`SnapshotOptions.maintenanceInterval`、`rebuildPageSize`、`rebuildMaxPages`、`AccessStampOptions.stampBatch`、`TimerOptions.claimTtl`、`SourceTopics.partitionRefreshInterval`（也是 `SourceTopics.of` 的参数），默认值常量随之改名。`wow-cosid` 的 `CosIdProperties`（最近几个预发布版本中为 `WowCosIdProperties`）改为该模块内部的类；它的配置键 `wow.cosid.aggregate-generator` 不变。后端的 TCK 测试用 `stream.withEvents(...)` 构造它拒绝的流。

本版本使用 springdoc-openapi 3.2.1，它基于 swagger-core 3.0 和 Jackson 3：

- **工件改名。** 应用自己声明了 swagger 工件的，要改名：`io.swagger.core.v3:swagger-annotations-jakarta`、`swagger-models-jakarta` 和 `swagger-core-jakarta` 改为 `swagger-annotations`、`swagger-models` 和 `swagger-core`，版本 3.0.0，由 springdoc 的 BOM 管理。修改过 `Json.mapper()` 或 `Json31.mapper()` 的代码，改用 `ObjectMapperFactory.addCustomizer` 定制 swagger 的 mapper：Jackson 3 的 mapper 不可变。
- **应用自己的 schema。** springdoc 从应用的类推导出的 schema 可能有变化：以缩写开头的 getter 保留其大小写（`getETag()` 是 `ETag`，不再是 `etag`）；Kotlin 类的非空属性列为 `required`；唯一公开构造函数的、不对应任何属性的参数，成为 `writeOnly` 属性。由 `/v3/api-docs` 生成的客户端会看到这些变化。Wow 路由的文档不变，`/v3/api-docs` 中和 `GET /wow/openapi` 中都一样。
- **Jackson。** swagger-core 3 要求 Jackson 3.2，高于 Spring Boot 4.2.0 管理的 3.1；用 `platform(...)` 引入 Boot BOM 的 Gradle 构建，在类路径上有 springdoc 的地方会解析为 3.2。Wow 的 JSON 在两者上都能运行；[Jackson](#jackson) 说明构建和启动时检查什么，以及如何只保留一个 Jackson。

`wow-spring-cloud` 扩展运行在 CoSky 8.0.1 上，它是 CoSky 正式版 8.0.0 的补丁版本（[Spring Cloud](./spring-cloud)）。使用 CoSky 8.0.0-rc.3 或 8.0.0 的服务可以直接换成 8.0.1：从 rc.3 到 8.0.0 CoSky 没有改动代码，它的发布说明称 8.0.1 可以从 8.0.0 直接替换。

**在 Wow 之外编写的存储或传输要实现变更后的端口。** `wow-spi` 的端口（`@WowSpi`）变了，自己的后端在跟上之前不再能编译：

- **`EventLog`** 要实现 `frontier(partition)`。它返回它能判断的最高序号，在该序号及以下不会再有条目提交：当序号由一个保持到提交为止的计数器发放时，就是它的 head。它要实现 `voidRequest`，并以 `RequestLookup?` 应答 `findByRequestId`：已提交的事件流本身，或者 `RequestLookup.Voided`。`appendedElsewhere`、`lineage` 和 `handedOff` 不再有默认实现，`Store` 的 `durable` 和 `probe()` 也一样。
- **`ReservationStore`。** `reserve` 返回 `ReserveOutcome`，且绝不接手另一个所有者已过期的待定预留，而是以 `ReserveOutcome.Expired` 报告它。实现 `takeOver`，它只在那一条预留（同一所有者、同一过期时间、同样的持有、仍已过期）仍持有键时替换它。`reserve`、`takeOver` 和 `abandon` 接收 `ReservationAttempt`，`Reservation.holds` 是 `List<ReservationHold>`。
- **`CheckpointStore`** 以 `(service, name, incarnation, subscription, partition)` 为检查点的键：它的成员接收 `CheckpointGroup`，即 `CheckpointGroup.of(LeaseGroup.of(service, name), incarnation)`，此前接收字符串；它还要在自己的一张表上实现 `recordIncarnation` 和 `incarnations`。
- **`LeaseStore`** 以 `(service, name, partition)` 为租约的键：`acquire`、`renew`、`release` 和 `owners` 接收 `LeaseGroup`，即 `LeaseGroup.of(service, name)`，此前接收字符串，`Lease.group` 与 `Lease.of` 也一样；它按原样存储成员的 `groups`。它以 `(service, membership, node)` 为成员的键：`heartbeat`、`members` 和 `leave` 接收 `membership`（服务自己的成员关系为 `""`），此前调用方把它拼在服务名后（`<service>/<membership>`）；心跳只删除它自己成员关系中过期的成员。`Observer` 的 `handling` 和 `ParkedNotice` 的 `group` 接收 `CheckpointGroup`：读 `group.group.service`、`group.group.name` 和 `group.incarnation`。
- **`PartitionedSource.readAt`** 已移除：实现删掉它的覆盖即可。写出 Wow 状态事件的生产者要写 `wow-partitions` 头（[Kafka 上的发布流](#published-streams-on-kafka)）。
- **`ContextBackends.of`** 接收它的七个存储，不再有默认值：`log, checkpoints, leases, ledger, snapshots, reservations, timers`。有意不提供快照、预留或定时器存储时显式传 `null`，有调度或 `@OnSchedule` 任务的上下文要提供 `TimerStore`。自己的 `QueryApi` 要实现 `of(Caller, TargetScope)`。
- **TCK。** 继承 `EventLogSpec` 的测试现在会运行作废记录的用例，`ReservationStoreSpec` 和 `ReservationHoldsSpec` 检查预留的规则。继承 `EventLogSpec` 或 `StoreTck` 的测试要先回答套件的新钩子才能编译：`opensOneStorePerContext`、`requestKeySpansType`（日志的请求键是覆盖整个聚合类型，还是像 MongoDB 那样只覆盖一个分区），以及 `holdingLog`、`refused`、`unwritableType`、`failingReadAfterWrite` 和 `createSnapshots`，存储没有对应情形的返回 `null`（`StoreTck` 只要求 `refused`，除非测试另行说明，它把 `requestKeySpansType` 当作 `true`）。`TopicTransportSpec` 的子类删掉 `deleteBefore` 的覆盖。

**命令、路由和读取共用一个 `Authorization`。** `me.ahoo.wow.runtime.admission.Authorization` 和 `me.ahoo.wow.query.policy.ReadAuthorization` 合为一个类型 `me.ahoo.wow.spi.auth.Authorization`（`Allowed`、`Denied`、`Denied.of`）：修改 import，`ReadAuthorizer` 的 `authorize` 返回它。`ReadAuthorizer` 的拒绝现在接受任何非空白的错误码，应用自己的也可以。

**`WowClient` 由它的模式的工厂创建。** `WowClient.builder()` 和 `WowClient.Builder` 已移除。在 Spring Boot 宿主之外自己创建 `WowClient` 的代码，调用 `WowClient.service(name, endpoints, WowClientOptions(timeout = 5.seconds))`，用户模式用 `WowClient.user(credential, endpoints, options)`。在 Java 里，选项是 `WowClientOptions.DEFAULT.withTimeout(Duration.ofSeconds(5))`，默认值够用时用两个参数的工厂。

**GA 之前最后定下的声明。**

- **树的子节点。** `ITreeState.children` 和 `TreeState.children`（`wow-models`）是 `Set<F>`，一个不可修改的有序集合，此前是 `SortedSet<F>`，`TreeState` 的这个属性是 final 的。重新编译；直接修改 `children` 的代码改为发出树的事件。
- **三个记录用 `of` 创建。** `ParkedEntry`（`ops-api`）、`SystemView` 和 `ViewEntry`（`view-store-api`）用 `ParkedEntry.of(...)`、`SystemView.of(...)` 和 `ViewEntry.of(...)` 创建：它们的构造函数、`copy` 和 `componentN` 离开了公开 API。它们的 JSON 不变。
- **`CommandRequest.Builder.timeout(java.time.Duration)`** 不再接受 `null`。Kotlin 调用方的 `timeout(null)` 解析为 `timeout(kotlin.time.Duration?)`；Java 调用方不调用 `timeout(...)`，或传入一个时长。
- **只有 Wow 自己使用的声明离开了公开 API**：`AccessAttribute.BUILT_IN` 和 `isValueType`，`ScopeAccess.allows` 和 `valueOf`，`RequestFacts.STANDARD` 和 `PROPAGATED`，`Ledger.COMMANDS` 和 `nameOf`，`Lifecycle`、`Schedules` 和 `ScheduleJobs` 的 `COMMANDS`、`EVENTS` 和 `nameOf`，以及 `ScheduleJobs.isJobName`；运行时的 `SubscriptionDirectory` 和 `ContractDirectory`；`wow-query` 的 `QueryAdmission`，以及 `QueryBudget` 的构造函数和检查；TCK 的 `ValueSemanticsSpec`；`OpenApiOptions` 的构造函数（用 `OpenApiOptions.of(...)`）和 `DevelopmentCallerResolver` 的构造函数。请继续使用名称常量、`Ledger.parkedId` 和 `targetOf`、`ScheduleJobs.typeOf` 和 `ScopeAccess.of`。

### TypeScript 包 {#typescript-packages}

wow-generator 生成的 TypeScript 客户端按 Kotlin 契约的命名给错误码常量命名（[生成客户端](../typescript/generate)）。单词切分不同、本地名以数字开头，或不以所在上下文名开头的错误码，得到另一个常量：`invalidURLValue` 原来是 `INVALID_URLVALUE`，现在是 `INVALID_URL_VALUE`；分析目录的 `ANALYTICS_CATALOG_DEFINITION_INVALID` 现在是 `ANALYTICS__CATALOG__DEFINITION_INVALID`。领域命令 `Gateway` 由 `gateway` 发送，原来是 `gatewayCommand`；按无 id 发送的方法名被另一条命令的名字占用时，改名的是命令本身（加 `Command`），而不只是那个方法。重新生成客户端，并改掉代码引用的名字；把 problem 的 `code` 与错误码文本或 `<Context>ErrorCode` 比较的代码无需改动。

**wow-generator：名称与 Kotlin 契约一致、冲突即拒绝、每个描述都带 `idSource`。** 请用这个版本重新生成客户端（`src/generated/`）：每个 `<Aggregate>Aggregate` 描述现在都写出 `idSource`（包括 `'assigned'`）。含连续大写字母的 Manifest 名称按 Kotlin 契约的写法拼写（`orderID` 是 `OrderID`，命令 `CreateURLShortcut` 的方法是 `createURLShortcut`）。同一上下文中有两个名称生成同一个名字的 Manifest（`order-item` 与 `order_item`，或上下文 `order-command` 中的聚合 `order`）以退出码 4 拒绝并点出两者：请用 `@Name` 给其中一个改名。

**wow-generator：生成客户端的名字与 Kotlin 一致，生成器不再猜测不认识的值。** 用这个版本重新生成所有客户端。
- 命令客户端经由 `commands` 发送，原来是 `client`。
- 上下文的等待各跳在 `<Context>Contract.Wait`（`EshopCatalogContract.Wait.committed()`），原来是 `eshopCatalogWait`。
- 聚合描述不再有 `path`，命令的精确数字标记按全名作键。
- 生命周期请求体是 wow-client 的 `TransferOwner` 或 `TransferSpace`。
- 服务路由的方法与命令的方法一样用驼峰命名。
- 没有属性的命令请求体是 `Record<string, never>`。
- `<Aggregate>StateField` 列出 Kotlin 契约所列的路径。
- 带有生成器不认识的值（较新 Wow 的值）的聚合、命令或服务路由会被省掉，并给出告警；请用较新的生成器生成。

**wow-generator：不再有 tsconfig 选项，行尾不再造成差异，wow-client 改为可选 peer 依赖。**
- 从 `generate` 命令中去掉 `-t`/`--ts-config-file-path`，从 `GeneratorOptions` 中去掉 `tsConfigFilePath`：输出从不依赖它们，CLI 现在会拒绝这个选项。
- 转换行尾的检出（`core.autocrlf`）不再让 `--check` 失败。
- 重新生成时，删掉旧文件后变空的目录也会一并删除。
- 配置中设置了 `apiClients` 时，Manifest 运行会告警，因为它从不读取这些配置。
- `@ahoo-wang/wow-client` 改为生成器的可选 peer 依赖。

**TypeScript 包：接受 fetcher 8。** Wow 的 TypeScript 包接受的 fetcher 范围为 `^5.1.5 || ^6.0.0 || ^8.0.0-rc.1`（`@ahoo-wang/fetcher`、`fetcher-decorator`、`fetcher-eventstream`）。应用可以从 fetcher 8 的第一个候选版本起与它们一起升到 8，也可以留在 5.1.5 及以上或 6.x。fetcher 8 去掉了 `fetcher-cosec` 与 `fetcher-react` 的安全 hooks，用到它们的应用改用 CoSec 自己的包（`@ahoo-wang/cosec-fetcher`、`@ahoo-wang/cosec-react`）。

**TypeScript 客户端为每个等待计划声明超时。** 带 `wait`、没有 `within()` 或 `timeout` 的命令，以及没有 `timeout` 的 `send`，现在都以 `Wow-Wait-Timeout` 声明 10 秒，与 Kotlin 客户端一向的做法一致，超过即应答 `504 wow.wait.timeout`；请给这样的计划设定它需要的等待，或者不带计划发送以沿用服务的默认等待。请求的 `headers` 不能再携带客户端自己写出的请求头（`Wow-Request-Id`、`Wow-Wait`、`Wow-Wait-Timeout`、`Wow-Scope`、`Wow-Space`、`If-Match`、`If-None-Match`、`Last-Event-ID`）：请改为设置请求自身的对应字段。

**wow-client：跳、续读选项与重试类型用 Kotlin 的名字，精确数字的标记只用一个名字，导出更少。**
- 构建等待链的跳用 `Hop.committed()`（以及 `accepted`、`snapshot`、`queryable`、`handled`），代替 `wait.committed()`。
- 流的 `resume` 接受 `maxAttempts`、`backoffMs` 和 `maxRetryAfterMs`。`maxAttempts` 含第一次请求，所以 `maxRetries: n` 对应 `maxAttempts: n + 1`。
- 手写的 `CommandClient` 以 `textNumbers` 接受标记，代替 `bodyNumbers`。数据集的标记写作 `dataset(context, dataset, textNumbers)`。`textNumberOr` 改名 `textNumbersOr`。
- `CountQuery` 和 `CountResult` 从 `@ahoo-wang/wow-client/dsl` 导入。
- 类型 `Retry` 改名 `RetryAdvice`。
- `StateReadOptions` 在 `version`、`at`、`minVersion` 中只取一个。
- `QueryViolation` 扩展 `Violation`。
- 以下不再导出：`DEFAULT_RETRY`、`checkManifest`、`queryPath`、各客户端的 `client` 成员，以及 `StateClient` 的 protected 读取方法。
- 用这个版本重新生成客户端：生成的跳构建器和命令选项使用新名字。

**wow-client：查询体与命令目标采用 Kotlin 的名字，导出更少。**
- 把 `FilterListQuery`、`FilterSingleQuery`、`FilterQueryable` 改名为 `ListQuery`、`SingleQuery`、`Queryable`，把 `FilterPagedQuery` 改名为 `PagedQuery`，它现在是唯一的分页查询体（`pagination?`、`total?`）；`pagedQuery()` 接受 `total`。
- 命令用一个 `targetScope: { tenantId?, ownerId?, spaceId? }` 指明它所操作的范围，与 Kotlin 的 `CommandRequest.targetScope` 一致：把 `targetTenant: 't'` 移进去（`targetScope: { tenantId: 't', … }`）。
- `CursorPage` 的 `list` 与 `nextCursor` 是 `readonly`。
- 不再导出：`pagedList`（直接写 `PagedList` 字面量）、`StreamEnd`、`StreamEndReason`、`FRAMEWORK_RETRIES`、`FrameworkRetry`、`FRAMEWORK_ERROR_PREFIX`、`PROBLEM_TYPE_PREFIX`、`parseRetryAfter`（问题的 `retry` 与 `retryAfterMs` 表达同样的信息）、`DynamicDocument`、`DynamicDocumentArray`（`Record<string, unknown>`）、`MAX_CURSOR_SIZE`。`@ahoo-wang/wow-view-store` 的 `datasetCatalogOf` 标为实验性，与它所读的数据集查询一样。
- 发出的请求不变。

**wow-client：命令请求中聚合的 id 改名为 `aggregateId`。**
- 在 `CommandRequest`（`commands.wait({ command, body, aggregateId })`）和生成的创建方法的选项（`createBrand(body, { aggregateId })`）中，把 `id` 改名为 `aggregateId`，与 Kotlin 的 `CommandRequest.aggregateId` 一致。
- 重新生成生成的客户端。
- 按 id 调用的方法的位置参数 `id`、状态读取的选项和发出的 HTTP 请求都不变。

**wow-client：`/dsl` 的枚举改为 `as const` 表，与根入口一致。** `@ahoo-wang/wow-client/dsl` 的每个枚举（`AggregationDatePart`、`AggregationDateUnit`、`AggregationExpressionOperator`、`AggregationExpressionType`、`AggregationFunction`、`AggregationGroupScope`、`AggregationGroupType`、`AggregationMetricType`、`ComparisonOperator`、`DateDiffUnit`、`DeletionState`、`DerivedExpressionType`、`FilterOperator`、`HavingExpressionType`、`PagingMode`、`QueryValueKind`、`RunningFunction`、`SearchMode`、`SensitivityLevel`、`SortDirection`、`StringComparison`、`TimeUnit`、`WindowFunction`）都改成一个 `as const` 对象和一个同名类型（其值的联合），写法与 `Stage`、`FunctionKind` 相同。成员读出来就是它的值（`FilterOperator.EQ` 即 `'eq'`），需要该类型的地方也接受字符串字面量。
- 把成员当类型用的地方前面加 `typeof`：`type: FilterOperator.EQ` 改为 `type: typeof FilterOperator.EQ`；编译器会逐个指出。
- 去掉成员后面的 `as const`（`FilterOperator.EQ as const`）：成员本身已是字面量，编译器拒绝这个断言（TS1355）。
- 读取成员、按成员比较或 `switch`、用 `Object.values` 遍历表的代码照常编译。
- 发出的请求不变。

**TypeScript：日期字段按日过滤，精确的键按数字发送。** 视图引擎给存储以日期保存的 `date` 字段（`temporal: { type: 'date' }`）发送条件覆盖的日子，如 `2026-10-13`；过去它发送读者所在时区午夜的时刻，而服务按 UTC 读取日期，在 UTC 以西会当成另一天，在 UTC 以东则在边界附近出错。`@ahoo-wang/wow-client` 的查询客户端把读作精确文本的字段（`int64`、`bigint` 或 `decimal` 字段）上的过滤操作数按它表示的数字写出；过去发出的是字符串，服务以 `400 wow.query.value-mismatch` 拒绝：现在对超过 2^53 的键读取记录或下钻都能得到回答。无需改动。

**TypeScript：续读用尽后丢失的查询流、`terms` 键与 `/testing` 的问题。** 被截断或连接丢失、续读次数用尽的流式查询，现在以 `WowProblemError` `wow.peer.unavailable` 拒绝（网络的错误是它的 `cause`），与 Kotlin 客户端一样，此前以 `TypeError` 或网络的错误拒绝。聚合查询中以生成类型声明为 `string` 的字段（`int64`、`bigint`、`decimal`）分组的 `terms` 键，以该字符串到达，于是超出 2^53 的两个分组不再合并。`@ahoo-wang/wow-client/testing` 的 `problemOf` 与 `problemResponse` 构造服务写出的问题：错误目录的 `retry` 与标题，以及 `Retry-After`。

`@ahoo-wang/wow-client` 以命令声明的等待再加 5 秒为界约束它的整个应答，与 Kotlin 客户端一样；没有声明的命令以客户端选项的 `defaultWaitMs` 再加 5 秒为界，没有给出时是一分钟再加 5 秒（[命令](../typescript/commands#when-a-command-fails)）：服务默认等待超过一分钟的部署，设置 `defaultWaitMs`，或者让每条命令声明它的等待。超过这个界限，请求被中止，调用以 `wow.command.unknown` reject，过去一个沉默的节点会让调用一直挂着。应答或事件流在开始之后丢失或无法读取的命令也以同样的方式 reject，过去它以网络自己的错误 reject：只对 `retry` 允许重试的 `WowProblemError` 重试的调用方，现在也会以请求 ID 重试这些情况，这是安全的。对聚合 `.` 或 `..` 的命令或状态读取（以及空 id 的状态读取）在发送之前就以 `TypeError` 拒绝，过去 URL 会把它送到另一个路由；续读查询流时得到的 `Retry-After` 超过 `resume.maxRetryAfterMs`（默认 5 秒）时，流立即以那个 problem 失败，而不是等它过去。

`@ahoo-wang/wow-client` 在每个 `POST` 上都带 `Content-Type: application/json`，不论有没有请求体，这是服务的要求（[跨站请求](./security#cross-site-requests)）：不带请求体调用的服务路由（`ServiceRoutes.call`，或生成的 `<Context>Routes` 中不接收请求体的路由的方法）此前不带类型发送，服务以 `415` 拒绝它。不带请求体的 `DELETE` 照旧不带类型。升级这个包即可，别的不用改。

`@ahoo-wang/wow-react` 的 `useCursorQuery` 只把某一页的游标交给答出那一页的查询与请求选项（[React](../typescript/react)）：`autoExecute: false` 时，查询或请求选项变了之后的 `fetchNext()` 读取当前查询的第一页；过去它从旧查询的游标继续读，并把那一页追加到旧的行后面。`useStreamQuery` 的 `abort()` 保留中止前读到的每一行和最后一行的位置；过去它只保留已经显示出来的行。

**wow-react：`problem` 是 problem 体、`StreamExecutor<Q, R>`，以及什么会结束一次运行。** hook 的 `problem` 是服务应答的 RFC 9457 体（`Problem`）：它的 `code`、`status`、`detail` 和 `violations`。`error` 是 `WowProblemError` 本身，重试提示（`retryAfterMs`、`retry`）仍在它上面。所以，原来读 `problem.retryAfterMs` 的代码，现在先判断 `error instanceof WowProblemError`，再读 `error.retryAfterMs`。`StreamExecutor` 的查询参数放在前面：`StreamExecutor<Q, R>`。请求还在途中时，如果查询或 `requestOptions` 变了，这个请求会被中止，不论 `autoExecute`。只有运行自己的信号能中止它：从别处来的 `AbortError`（例如执行函数自己的超时）会让这次运行失败。受控查询为 `undefined` 时，`useCursorQuery` 的 `hasMore` 为 `false`。

`@ahoo-wang/wow-view-store` 的 `WowViewStore` 对小于 1 或不是整数的 `pageSize` 抛出 `RangeError`，过去这样的存储会无止境地列出视图。它还从一次写入第一次尝试发出的地方发出它的重试，所以视图移走之后，已经落地的保存会被当作重复请求来回答。改过又改回的存储系统视图，按它现在的版本写入，过去答以 `CONFLICT`。对它从未发出过的修订写入偏好，答以 `CONFLICT`，过去答以 `UNAVAILABLE`。

**wow-view-store：选项改用 wow-client 的选项，入口不再导出保留作用域。**
- `WowViewStoreOptions` 与 `WowDatasetWordingsOptions` 继承 wow-client 的 `WowClientOptions`。网关前缀改用 `basePath`，不必再用改写 URL 的 fetcher；服务的默认等待更长时，设置 `defaultWaitMs`。它们的成员都是 `readonly`。
- 不再导出 `SHARED_SCOPE` 与 `SYSTEM_SCOPE`。自己的 Wow 客户端需要这个 `Wow-Scope` 时自己写：`{ ownerId: '(shared)' }`，或 `{ tenantId: '(platform)', ownerId: '(system)' }`。
- `WowDatasetWordings.set` 与 `clear` 收到 store 从未发出过的修订时，在发送之前就以 `INVALID` 拒绝。

**TypeScript 视图存储：存储从未签发的内容为 `INVALID`、分页上限，以及与服务一致的替身。** `WowViewStore` 与 `MemoryViewStore` 以 `INVALID` 拒绝它们从未签发的 revision 或列表游标，此前 `WowViewStore` 应答 `CONFLICT`。`WowViewStore` 对系统视图分页，所以列表的任何一页都不超过 `pageSize`。`@ahoo-wang/wow-view-engine/testing` 的 `MemoryViewStore` 与 `memorySource` 像服务那样应答：`MemoryViewStore` 拒绝视图存储服务所拒绝的配置、定义 ID 与偏好，对什么也不改变的写入不耗费 revision；`memorySource` 拒绝它从未签发的游标（`wow.query.invalid`、`invalid-cursor`），对 `total: 'none'` 不给出总数。依赖替身宽松行为的测试需要随之调整。

`MemoryViewStore` 像 `WowViewStore` 一样读取 revision：个人或共享视图的 revision 与偏好的 revision 都是计数（`'0'`、`'1'`……），所以以其他任何字符串（包括 `'01'`）写入都以 `INVALID` 拒绝，过去答以 `CONFLICT`；`WowViewStore` 拒绝 `'01'`，过去把它当作版本 1 发出。存储的系统视图的 revision 仍然不透明。以不是计数的 revision 预置个人或共享视图或偏好的 `MemoryViewStore` 抛出指明它的 `RangeError`：请以计数预置。`WowViewStore.setPreferences` 在写入之后的读取失败时，照写入的结果回答：冲突是不带偏好的 `CONFLICT`，过去是 `UNAVAILABLE`；没有给出版本而已经落地的写入，按它期望的版本加一回答。

**视图存储：存储的系统看板让它展示的视图保持共享。**
- 存储的系统仪表盘展示着某个共享视图时，认领它（设为个人）会被拒绝，与共享仪表盘展示时一样：`409 view-store.referenced-by-shared-dashboard`，`boards` 列出这些看板。
- `MemoryViewStore` 同样拒绝；配置的系统看板展示着的视图则不再拒绝，服务从来不查它。
- 要把这样的视图设为个人，先把它从系统看板上移走，或者取消发布那块看板。

**TypeScript 视图引擎：`MemoryViewStore` 拒绝已中止的调用。** `@ahoo-wang/wow-view-engine` 的 `MemoryViewStore` 以 `UNAVAILABLE` 拒绝信号已经中止的调用，什么也不写入，用它见过的请求 ID 重试也一样，就像 `WowViewStore` 拒绝一个没有发出的请求。`get` 与 `getPreferences` 现在接受端口的 `ReadOptions`。中止了信号却仍期待调用得到回答的测试需要随之调整。视图引擎的文档还写明：即使宿主只用根入口，UI 自己的依赖也会把 React 带进来；`ViewEngine.create` 不写存储；`memorySource` 在哪些方面与服务端一致、哪些方面不一致（查询预算、不精确的总数）；`wow-view-engine theme-check --json` 的输出形状不在 10.0 的承诺之内。

**wow-view-engine：持久化的汇总与绑定改名，每个名字只说一件事。**
- 存储的配置里，记录汇总的函数写 `function`（原为 `fn`），仪表盘面板绑定的字段写 `dashboardField`（原为 `globalField`）。已存的配置没有任何迁移：重新保存受影响的视图，或改写存储的 JSON。
- 代码里：
  - `/react` 的 `ViewListOptions` 改为 `UseViewListOptions`。
  - `ViewKind[]` 的选项与成员改为 `viewKinds`。
  - `ViewEngineOptions.newId` 改为 `newRequestId`。
  - 查询错误的上下文改用 `code`。
  - `CreateInput.scope` 改为 `audience`。
  - 工作台的来源看板改为 `boardOrigin`，`DashboardExtensionsOptions.board` 改为 `runtime`。
  - 没有看板时 `DashboardController.kinds` 为 `undefined`。
  - `en` 与 `zhCN` 的类型为 `Readonly<Record<MessageKey, string>>`。

**wow-view-engine：每个内核与选项一种形状，看板类型统一叫 Dashboard。**
- 编译与投影内核改为末位的选项包：`compileRecord(def, config, { kinds, context, page })`、`projectAnalysis(def, config, result, { totals, kinds, context, limits })`。
- 所有 `limits` 选项都接收部分的 `RuntimeLimits`。`validateDashboard` 的 `definitions` 改为 `lookup`。
- `actionHarness` 的 `now` 改为时钟（`() => new Date(at)`）。
- `fetchRecord` 与取值候选源的 `search` 改为接收 `{ signal }`。
- 改名：
  - `refusedScopeFilter`、`scopeFilterIssues`、`removeFixed`、`SummaryRow.over`、`RecordExportExtent`；
  - `Board…` 类型改为 `Dashboard…`，工作台的 `boardOrigin` 改为 `dashboardOrigin`；
  - 绑定的 `reading` 改为 `detail`；
  - `DashboardWorkbench` 改为接收 `defaultFilters` 与 `defaultTab`；
  - `DatasetResourcesOptions`、`UseDatasetsOptions`；
  - `RuntimeLimits.maxExportRows` 与 `maxListedViews`；
  - `builtinFieldKindRegistry`。
- `isRecordRuntime` 接受任意运行时，也接受空值。

**wow-view-engine：没有宿主用的名字退出入口。** 根入口、`/react` 与 `/ui` 不再导出 156 个只有包自己在用的名字：它的内部部件、内部 hooks 与工具函数，以及只有它们引用的类型。发布说明列出了这些名字。用过其中某个名字的宿主有三条路：改用有文档的组件与 hooks，把需要的几行抄到自己的代码里，或者为这个名字提 issue，它会带着参考页回来。`ViewRouteOf` 改从根入口导入，不再从 `/ui` 导入。分辨引用名字的查询超时，用 `isReferenceLabelTimeoutError(error)`。

**wow-view-engine：每样东西一个词。**
- 宿主提供远端候选来源的选项改为 `ViewEngineOptions.optionSource`（原为 `resolveOptions`），引擎上的 `ViewEngine.optionSource` 同名。
- 日期列里还没结束的那一桶改为 `AnalysisColumnView.unfinished`（原为 `ongoing`）；指标卡唯一的一期还没结束时，`MetricPeriod.unfinished`（原为 `partial`）。
- `/react`：
  - 重新读取视图列表用 `ViewListState.refresh`（原为 `reload`，选项类型 `ViewListRefreshOptions`）；
  - `destinationBoard` 改为 `destinationDashboard`，`toBoard` 改为 `toDashboard`，`SaveCommands.boards` 改为 `dashboards`。
- `/ui`：`RecordViewProps` 改为 `RecordViewOptions`，`ExportWindowProps` 改为 `ExportWindowOptions`，`BUILT_IN_PRESETS`／`BuiltInPreset` 改为 `BUILTIN_PRESETS`／`BuiltinPreset`。

**wow-view-engine：审查剩下的名字，以及四处没有宿主用的部件退出 `/ui`。**
- 问题码：`dashboard.binding.global-duplicate` 与 `dashboard.binding.global-unknown` 改为 `dashboard.binding.dashboard-field-duplicate` 与 `dashboard.binding.dashboard-field-unknown`，与绑定的 `dashboardField` 同名；由存储失败拼成的每个码里，存储的 `NOT_FOUND` 都写作 `not-found`（`view.open.failed.not-found`、`view.write.not-found`）。匹配这些码、或在自己的词表里给它们写了措辞的宿主，跟着改名。
- `RecordExportController.scopes` 改为 `extents`，一次导出的 `progress.scope` 与 `outcome.scope` 改为 `extent`。
- `SummaryCell.fn` 与 `AnalysisColumnView.fn` 改为 `function`。
- `AdmitFinding.definition` 改为 `definitionId`。
- `EmbeddedDashboard` 的 `filterModes` 采用 `DashboardGrid` 的形状 `{ filters, grouping }`：按筛选名给出的模式移进 `filters`（`{ customer: 'locked' }` 改为 `{ filters: { customer: 'locked' } }`），`groupingMode` 改为 `filterModes.grouping`。
- `MarkdownPanel` 与 `ContentPanel` 的 `headingLevel` 是 `PanelHeadingLevel`（2 到 6），`defaultRecordConfig` 与 `defaultAnalysisConfig` 接受 `Partial<RuntimeLimits>`，`MAX_VIEW_TITLE_LENGTH` 的类型是 `number`。
- `/ui` 不再导出：`WorkbenchShell` 与 `WorkbenchShellProps`；`NewAnalysisDialog`、`NewAnalysisDialogProps`、`NewAnalysis` 与 `FinalFocus`；`ChartImageSlot` 连同 `AnalysisChartProps.image`；以及 `CellField`（即 `DisplayField`）。`DashboardExtensionsOptions.optionsFor` 直接写成它的签名 `optionsFor?(remote: string): FieldOption[] | undefined`。
- 存储的视图与配置不变。

**未写名字的字段以标题作表头。** 视图定义没有给字段写 `label` 时，视图引擎现在先用查询描述符里该字段的 `title`（服务在状态属性上声明的 `@Summary`，属性没有声明时取其类型上的）为它命名，再用说明，再用路径；`defineDataset` 也这样为每一列命名。原先靠说明作未命名字段表头的控制台，在服务声明了标题之后会显示标题。要保留自己的表头，请给字段写 `label`；准入仍会记下每个未命名的字段（`definition.field.unlabelled`）。

**wow-view-engine：跨币种金额的平均参考线不再画出。** 金额的币种由每条记录自己持有时，若图表平均参考线所读的各行各自只有一种币种、却不是同一种（美元的一天挨着日元的一天），这条线不再画出：图表在上方说明原因，线的缺口读作 `{ kind: 'average', gap: 'not-additive' }`。中位线照旧画出。`CartesianGap` 的参考线成员（`kind: 'average' | 'median'`）的 `gap` 多了 `'not-additive'`：对这个 `gap` 做穷尽 `switch` 的宿主要为它加一个分支。原因用新的消息键 `label.chart.gap.statistic-not-additive` 说出：宿主自己的消息里没有这个键时显示内置的英文句子，因为宿主的消息合并在引擎的措辞之上；写成 `MessageOverrides` 的覆盖照旧编译，类型写成 `Record<MessageKey, string>` 的整份目录要补上这个键。存储的视图与配置不变。

**TypeScript 包：只发布 ESM。** `@ahoo-wang/wow-client` 和 `@ahoo-wang/wow-generator` 不再发布 CommonJS 包（`dist/*.cjs`、`dist/*.d.cts`）、`main` 入口和 `require` 导出条件：五个发布的包都只有 ESM（`"type": "module"`）。CommonJS 应用运行在 Node.js 22.12.0 或更高版本上，即这些包的 `engines.node`，在那里 `require()` 无需标志就能加载只有 ESM 的包。CommonJS 的 TypeScript 项目从 `"module": "node16"` 改为 `"module": "nodenext"`，或迁移到 ES 模块或 `"moduleResolution": "bundler"`。

**wow-client：结果是对象，追踪的布局，开放的 `retry`，以及每个服务路由上的请求 ID。**

- **结果是对象**，与路由的应答一致（[HTTP 与 problem](#http-and-problems)）。`QueryModelClient.list` 返回 `ListResult<R>`（`{ list, limited }`），`QueryModelClient.aggregate` 返回 `AggregationResult<ROW>`（`{ rows }`），`DatasetClient.list` 返回 `DatasetList`（`{ datasets }`）。在 wow-react 里，`useListQuery` 和 `useAggregateQuery` 的 `result` 就是这个对象。在 wow-view-engine 里，`ViewSource.aggregate` 和 `memorySource(...).aggregate` 返回 `AggregationResult`：读取 `.rows`。
- **状态追踪。** `StateTrace` 有 `next: number | null`，测试里的 `StateTrace` 字面量也要给出它。`CommitView<S, E, A>` 继承 `EventStream<E, A>`：原来读 `commit.scope` 的代码改读 `commit.ownerId` 和 `commit.spaceId`，`commit.access` 是 `StreamAccess<A>`，即声明的属性加上内置的 `owner` 和 `space`。`Scope` 接口不再导出：`Wow-Scope` 的目标是 `TargetScope`。
- **`Problem.retry` 是开放的**，即 `RetryAdvice | (string & {})`：需要封闭的 `RetryAdvice` 的代码读取 `WowProblemError.retry` 或调用 `retryOf(problem)`。类型 `Ownership` 已移除；请读取 `AggregateManifest['ownership']`。`new CommandRejectedError(result)` 对没有 `error` 的结果抛出 `TypeError`。
- **服务路由的请求 ID。** `ServiceRouteCall.requestId` 已移除：在选项里传入 `{ requestId }`，选项是 `ServiceRouteOptions`，即 `ServiceRoutes.call` 的第四个参数、生成的路由方法的最后一个参数，并重新生成客户端。服务路由的调用现在总是发送 `Wow-Request-Id`，没有给出时由客户端生成一个 UUIDv7，并在失败时记住它，供 `requestIdOf(error)` 和 `WowProblemError.requestId` 读取。
- **查询模型的描述符。** `QueryModelDescriptor.variants`、`VariantDescriptor` 和 `VariantsDescriptor` 已移除：V10 服务端不发送 `variants`，事件的变体在 `events` 字段的 schema 里。wow-view-engine 的 `FieldDefinition.variantKey` 和 `FieldDefinition.variants` 随之移除。
- **开启 CoSec 的宿主的空间头**是 `CoSec-Space-Id`：在 `WowClientOptions` 里传入 `spaceHeader: 'CoSec-Space-Id'`（[HTTP 与 problem](#http-and-problems)）。

### Chart {#the-chart}

服务的构建现在可以渲染它的 Kubernetes 清单：`wow { kubernetes { values.from(…); namespace = … } }` 让 `generateWowKubernetes` 进入 `assemble`，它把插件自带的 `wow-service` chart 渲染成纯 YAML 的 Kustomize base，即 `build/wow/k8s/`，供 `kubectl apply -k` 使用（[配合 Kustomize](./kubernetes#with-kustomize)）。没有任何破坏：安装 chart 的部署无需改动，没有写 values 的构建什么也不渲染。写了 values 的构建第一次渲染时把 Helm v4.3.1 获取到 Gradle 用户目录；`wow.helm.mirror` 与 `wow.helm.executable` 供无法访问 `get.helm.sh` 的构建使用。原先用 `helm template` 手工渲染 chart 的部署，可以改为在构建里写明同样的 values 文件。

服务插件中渲染 Kubernetes 清单的任务改名为 `generateWowKubernetes`（原为 `generateWowManifests`）：点名它的构建脚本或 CI 需要改用新名字。`WowPlugin` 伴生对象中除插件 id（`ID`、`API_ID`、`SERVICE_ID`）以外的常量改为 internal；构建脚本用字符串点名任务与配置。

`wow-service` chart 拒绝更多预发布版能渲染的 value（[Kubernetes](./kubernetes)）。chart 自己设置的键，在 `config`、`settings` 和 `env` 中都会被拒绝，Spring 能绑定的任何写法都算（例如 `WOW_WAIT_MAX_TIMEOUT` 或 `server_port`）：停止的上限（`wow.wait.max-timeout`、`wow.cluster.drain-timeout`、`wow.subscription.stop-timeout`：设置 `shutdown.*`）、端口（`server.port`、`wow.internal.port`：设置 `ports.*`）、节点的身份和地址、`POD_NAME` 和 `POD_IP`，以及 `env` 中的 `SPRING_APPLICATION_JSON`。`networkPolicy.public.onlyGateway: true` 时，`networkPolicy.public.from` 中不按标签指明 Pod 的条目（`podSelector` 为空或没有、`ipBlock`）会被拒绝：指明网关的 Pod，或保持 `onlyGateway` 关闭。生成的 values 把代码调用的对端写作 `service.contractPeers`，chart 按服务把你的 `service.peers` 与它们合并：重新生成 values（`generateWowHelmValues`，`assemble` 会运行它），你的文件给某个对端写了命名空间时，内部策略也会重新放行每个对端。预发布版生成的、带 `service.peers` 的 values 文件仍能渲染，按部署自己的对端来读。

`wow-service` chart 的 `autoscaling.keda.minReplicas` 至少是 1，和 HPA 的一样：设为 0 的 values 文件会被 schema 拒绝。ScaledObject 唯一的触发器是服务自己的 Pod 上报的积压，所以被 KEDA 缩到零的服务再也回不来（[Kubernetes](./kubernetes)）。

**chart 要求点名网关的命名空间。** `networkPolicy.public.onlyGateway` 为真时，`networkPolicy.public.from` 的每个条目都要点名网关所在的命名空间，否则 chart 不渲染：在网关模式下这条规则是服务唯一的认证，只按 Pod 标签、不限命名空间的规则让任何命名空间的所有者都能冒充网关。在条目的 `namespaceSelector` 里用 `kubernetes.io/metadata.name` 点名它，或者去掉 `namespaceSelector`，表示 release 自己的命名空间：

```yaml
networkPolicy:
  public:
    from:
      - namespaceSelector:
          matchLabels:
            kubernetes.io/metadata.name: gateway
        podSelector:
          matchLabels:
            app.kubernetes.io/component: gateway
```

使用默认的网关标签时，`networkPolicy.public.gatewayNamespace` 点名这个命名空间，`networkPolicy.public.sameNamespace: true` 表示 release 自己的命名空间，都不必重复 `from`；两者互斥，也都与自己写的 `from` 互斥。

**chart 不再自行声明只有网关能访问服务。** `networkPolicy.public.onlyGateway` 现在默认为 `false`。网关模式（`wow.cosec.mode: gateway`）的服务启动所需的声明 `COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true`，只有在你设置它之后才会写出。

values 不变地升级网关模式的 release 时，新 Pod 不会启动：CoSec 拒绝启动，并指出 `cosec.pipeline.identity.only-gateway-can-reach`。滚动更新停住，旧 Pod 继续服务，但旧 Pod 的容器一旦重启也会启动失败。所以要在升级之前，在以下条件成立后设置 `networkPolicy.public.onlyGateway: true`：`networkPolicy.public.from` 只放行网关的 Pod，集群的网络插件执行 NetworkPolicy，并且没有东西绕过 Pod 网络到达这些 Pod：

- 没有别的策略向它们放行更多；
- 没有第二个网络；
- 它们所在的节点上没有你不像信任网关那样信任的东西；
- 没有人能对它们做 port-forward 或 exec。

设置之后，以下情况 chart 拒绝渲染：`publicService.type` 为 `NodePort` 或 `LoadBalancer`，有 ServiceMonitor 或 PodMonitor 抓取 HTTP 端口，以及 `ports.internal` 等于 `ports.http`。它们都会让网关以外的东西访问到公开端口。你在 `config` 里声明的边界（`only-gateway-can-reach` 或 `only-trusted-callers-can-reach`）是你自己的，chart 一概不检查。

### CoSec {#cosec}

本版本使用 CoSec 8.0.1 和 CoCache 8.2.1，分别是 CoSec 8 的正式版 CoSec 8.0.0 和 CoCache 8.2.0 的补丁版本，不改变 API、线上形式和配置。从 8.0.0-rc.1 或 rc.2 升级，无需任何改动，也没有先后顺序：自 rc.1 以来 CoSec 没有改动 JVM 源码。从 8.0.0-beta.9 升级同样不需要顺序：服务、网关与控制平面可以按任意顺序升级，如 CoSec 的[升级：从 8.0.0-beta.9](https://cosec.ahoo.me/operations/upgrading-previews#from-8-0-0-beta-9) 所述。网关模式的服务无论模式如何设置，都接受最多 16 KB 的请求头，即身份的 8 KB 加上其他请求头的 8 KB，所以为此设置过 `server.max-http-request-header-size: 16KB` 的服务可以删掉这个配置项；超过上限的请求答 431，并写明服务器采用的上限。自己构建 `TokenAuthenticator`、读取 `ChangeEvent.change` 或实现 CoSec 控制存储的应用，按 CoSec 的页面去做；Wow 自己的代码都不用它们。使用 `@ahoo-wang/cosec-fetcher` 的前端安装不带标签的 8.0.1，可以换到 fetcher 8，也可以留在 6.1。CoSec 8 的镜像不发布 `latest`，请按版本或摘要固定网关。`wow-cosec` 在 10.0 中仍是试验性的：某个 10.x 次版本会去掉这个标记。

从 8.0.0-beta.8 升级，全部变化见 CoSec 的[升级：从 8.0.0-beta.8](https://cosec.ahoo.me/operations/upgrading-previews#from-8-0-0-beta-8)；Wow 的部署会遇到的是：

- **先检查已存储的模式。** `[ ] ( ) | ! ^ $ \` 在 CoSec 的文档、路由映射和变更的每个模式中都是保留字符，用反斜杠把它写作字面字符：`http:path:/odata/\$metadata`。升级一个环境之前，趁它还在运行 8.0.0-beta.8，用 [8.0.0-beta.9 发布包](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.0.0-beta.9)里的 `cosec-migrate check-patterns --to-redis <uri>` 检查它的 CoSec 存储。它只读不写：指出已发布文档和未关闭变更中，本版本拒绝或会读出另一种含义的每个模式，并说明升级前和升级后各要发布什么。留有未转义保留字符的模式会让升级后的实例整份文档失效，读这份文档的每个请求都回答 503；含反斜杠的模式能编译，但含义变了。自己做决定的服务加载 Wow 依据它的 Manifest 生成的路由映射：上下文的名字和服务路由的路径段都不能含这些字符，Wow 自己的路由也一个都没有。
- **先控制面，再服务，最后网关。** 按 CoSec 给出的顺序升级，每一步完成后再做下一步：
  1. 控制面宿主，以及内嵌控制面的 IAM 服务。
  2. 签发 CoSec 令牌的服务（它的所有副本一起），以及每个网关模式（`wow.cosec.mode: gateway`）的 Wow 服务。
  3. CoSec 网关的镜像，升级到 8.0.0-beta.9，以及其他每个自己校验 CoSec 令牌的宿主，其中包括自己做决定（`cosec.pipeline.mode` 为 `enforce`）的 Wow 服务。

  8.0.0-beta.9 的网关在 `CoSec-Identity` 中写入一个新成员 `auth.kind`，使用 8.0.0-beta.8 的服务对它回答 400 `invalid-request`，所以网关模式的服务要先于网关升级，与升级到 8.0.0-beta.8 时一样。本版本的服务无论有没有这个成员都能读取这个请求头，并且现在会忽略它不认识的成员，除非请求头的 `crit` 指名了它，所以以后的新成员不再需要这样的顺序。
- **两步之间。** 在 8.0.0-beta.8 网关之后的人，或在第 2 步之前登录的人，会被升级后的宿主读作工作负载：请求照旧决定，但批准变更和紧急授权（break-glass）要等网关升级、此人重新登录之后才行。升级前已批准的变更，升级后要重新批准。Wow 不依据凭据属于谁做任何决定，它的调用方也不记载这一点。
- **每个凭据都说明它属于谁。** CoSec 的 `Identity.Credential` 在方法之后多了一个必填的 `kind`（`Identity.Credential.Kind.PERSON` 或 `WORKLOAD`），登录的 `TokenSubject` 在 `id` 之后、校验器的 `VerifiedToken` 在 `app` 之后也一样：你自己的 `Authenticator`、登录或 `TokenVerifier` 不说明是哪一种就编译不过。用户的登录属于人；机器出示的任何凭据属于工作负载。现在决定谁可以批准变更、成为控制面的信任根或使用紧急授权的，是这个 kind，而不是方法的名字。你自己的校验器还要拒绝 JWS `crit` 头里指名了它不理解的东西的令牌（`TokenNotUnderstoodException`，回答 503）。Wow 不构造这些对象。
- **自己写身份或签令牌的测试。** `wow-cosec` 的 `CoSecIdentity` 写入 `auth.kind` 为 `person`，`cosec-testkit` 的 `IdentityHeader.forSubject` 写人的、`forWorkload` 写工作负载的。自己写这个请求头的测试也要写 `auth.kind`，测试为网关签的令牌要带声明 `cosec.kind`：缺了它们，人会被读作工作负载，而且什么都不会失败。请求头里拼错的成员现在被当作不存在，而不再被拒绝。
- **`@ahoo-wang/cosec-fetcher`。** 使用 CoSec 客户端的前端换到 8.0.1，安装时不带标签。刷新、注销或切换租户现在只发往客户端信任的端点（`isTrusted`，相对 Fetcher 的 `baseURL` 解析），并且不跟随重定向。通过一个 `baseURL` 就是认证服务的独立 Fetcher 发送的，如[认证](../typescript/authentication)的配置，不受影响；在已配置的 Fetcher 上发往另一个源的，需要把那个源加入 `isTrusted`。Wow 的控制台不做刷新，不受影响。

CoSec 8.0.0-beta.9 的其他变化涉及网关（默认最多写 6 KB 的身份，原来是 8 KB）、控制面和签发 CoSec 令牌的应用：这些按 CoSec 的那一页处理。从 8.0.0-beta.7 升级，全部变化见 CoSec 的[升级：从 8.0.0-beta.7](https://cosec.ahoo.me/operations/upgrading-previews#from-8-0-0-beta-7)；Wow 的部署会遇到的是：

- **先升级服务，再升级网关。** 先把每个网关模式（`wow.cosec.mode: gateway`）的 Wow 服务升级到本版本，之后再升级 CoSec 网关的镜像。8.0.0-beta.8 的网关总是在 `CoSec-Identity` 中写入一个新成员 `memberships`。使用 CoSec 8.0.0-beta.7 的服务严格读取这个请求头，对不认识的成员回答 400 `invalid-request`，所以在新网关之后，每个携带身份的请求都会失败，直到它的服务升级为止。本版本的服务无论有没有 `memberships` 都能读取这个请求头。控制面和其他依据转发身份做决定的宿主按 CoSec 的那一页升级。
- **主体的标识从不为空白。** CoSec 在服务的任何路由运行之前，就拒绝指明空标识或纯空白标识的凭据：`sub` 为空白的 `CoSec-Identity` 回答 400 `invalid-request`；你自己的认证器若用这样的标识构造 `PrincipalId`，它的请求以 503 失败，应改为回答 `Rejected`。升级之前，按 CoSec 那一页所示，找出空白主体的 API key 和绑定。
- **路由不带结尾的 `/`。** 自己做决定的服务（`cosec.pipeline.mode` 为 `enforce`）按 Manifest 的路由映射请求，这些路由没有一个以 `/` 结尾。对路径是某条路由加上一个 `/` 的请求，如 `POST /shop/cart/open-cart/`，CoSec 现在回答 400 `invalid-request`，而以前把它当作 `http` 动作来决定。每个路径都按 Manifest 写的那样发送，Wow 的客户端就是这样做的。网关模式服务前面的 CoSec 网关不加载路由映射，所以这一条不适用于它；本版本对网关自己的 DENY 规则和限流规则中以 `/` 结尾的路径做了什么改变，见 [CoSec 的那一页](https://cosec.ahoo.me/operations/upgrading-previews#from-8-0-0-beta-7)。
- **CoSec 开启时不能没有它的关卡。** 开启了 CoSec（`cosec.enabled`）的节点，若排除了 CoSec 的 `CoSecPipelineWebAutoConfiguration`，或用另一种类型的过滤器取代了它的过滤器，就不再启动。保留这个自动配置，或自己注册 CoSec 的过滤器，或以 `wow.cosec.mode: disabled` 运行节点以关闭 CoSec，Wow 的服务不带 `cosec` profile 时就是这样运行的。
- **自己构造 CoSec `Identity` 的测试。** 它的构造器新增了 `memberships`，在最后且有默认值，所以这样的测试针对本版本重新构建后无须改动即可编译。`IdentityHeader.forSubject` 把 `memberships` 写为空；`wow-cosec` 的 `CoSecIdentity` 不写它，网关模式的服务把这读作没有其他成员资格。

CoSec 8.0.0-beta.8 的其他变化涉及网关、控制面、签发 CoSec 令牌的应用，以及读取 CoSec Redis 的宿主的 `cosec.*` 设置，自己做决定的服务就是这样的宿主：这些按 CoSec 的那一页处理。Wow 不签发令牌，不调用控制面，也不设置那些键。从 8.0.0-beta.6 升级再无须做任何事；从 beta.5 升级，全部变化见 CoSec 的[升级：从 8.0.0-beta.5](https://cosec.ahoo.me/operations/upgrading-previews#from-8-0-0-beta-5)；Wow 的部署会遇到的是：

- **CoCache 8.1.0 在 Redis Cluster 上的缺陷。** Wow 10.0.0-beta.13 到 beta.16 运行 Spring Boot 4.2，依赖 CoCache 8.1.0。在 Spring Boot 4.2 的 Lettuce 之下，CoCache 8.1.0 的 Redis 后端（`cocache-redis`）连接 Redis Cluster 时，拒绝发往每个主节点的第一条命令：`Currently not connected. Commands are rejected.` 通过 `wow-cocache`（[CoCache](../guide/extensions/cocache)）在 Redis Cluster 上共享状态的服务，缓存最初的几次写入和读取会失败。单机 Redis 和 Sentinel 不受影响。CoCache 8.2.0 先连接每个主节点：`wow-cocache` 现在依赖它；自己声明了 CoCache 的 starter 和 `cocache-redis` 的应用，也把它们升到 8.2.0，修复就在其中。8.2.0 之下，解码为 `null` 的条目读取失败，而不再当作不存在；Wow 不写这样的条目。
- **十七个 `cosec.*` 键已移除**：各阶段的超时，现在是 `cosec.pipeline.timeout` 的份额；缓存、队列和快照的上限，现在是堆的份额。设了其中任何一个的服务或网关不会启动，并指出这个键和取代它的东西。Wow 一个也没设；把你的配置里设了的删掉。
- **转发头策略的键是 `server.request.header.forwarded.strategy`**，这是 Spring Boot 4.2 的键，其中 `native` 即 `web-server`。除非应用设了它或已弃用的 `server.forward-headers-strategy`，宿主把它设为 `web-server`；两个键都设时 Spring Boot 不启动（[记录客户端地址](./security#record-the-client-address)）。设了弃用键的应用，取值照旧生效，宿主的启动日志会指出应改用的键。
- **前面的 CoSec 部署。** 网关模式的 Wow 服务不持有文档、Redis 和控制面，所以除了版本号没有要改的。网关和控制面按 CoSec 的那一页升级：先升级每个控制面实例，再升级网关，网关的状态记录现在分成两部分；数据面的 Redis 用户需要新的 resident 键；网关保留多少文档取决于它的堆（[配置 CoSec 网关](./security#configure-the-cosec-gateway)）。
- **网关模式服务的测试。** 启动这种服务的测试，用 `cosec-testkit` 的 `IdentityHeader.ONLY_GATEWAY_CAN_REACH` 声明边界（`@SpringBootTest(properties = [IdentityHeader.ONLY_GATEWAY_CAN_REACH])`），不再自己写一份测试配置。接受属性表的启动方式，如 `wow-test-spring-boot` 的 `wowServer`，从 CoSec 8.0.0-beta.7 起只取它的键：`mapOf(IdentityHeader.ONLY_GATEWAY_CAN_REACH_KEY to "true")`。

本版本可以把 CoSec 的拒绝写成 Wow 的 problem，默认关闭：`wow.cosec.problems: wow`（[CoSec 的拒绝](./security#cosec-refusals)）。保持 `cosec` 时，每个回答与以前逐字节相同。它基于 CoSec 的 `ProblemRenderer`，属于 `wow-cosec`，而 `wow-cosec` 在 10.0 中仍是试验性的（`@ExperimentalWowApi`）。新增两个码：`wow.request.rate-limited`（429）与 `wow.auth.unavailable`（503），只有这些拒绝会用到它们。

### Kafka 上的发布流 {#published-streams-on-kafka}

10.0 预发布版写过的状态主题随升级重新创建，与它的存储一样（[主题](./kafka#topics)）。自预发布版以来，发布的事件流有这些变化：

- **记录进入它的聚合所在的分区。** 发布流的记录现在发往它的聚合在上下文日志中的分区，并在 `wow-partitions` 头中注明日志的分区数（[分区](./kafka#partitions)）。预发布版按键的哈希把它放在主题的各分区之间。没有这个头的记录（只有 10.0 预发布版的发布者或其他生产者会写出）会作为无法解码的停放，不再按键的哈希放置：预发布版留下的发布流要由这个版本的发布者重新发布。发布的节点在它的某个主题的分区少于 `wow.log.partitions` 时也拒绝启动，无论 `wow.kafka.ddl` 怎么设。
- **每次提交都有一条记录。** 聚合的事件全部已退役的提交以不带事件的记录发布，只设置或取消定时的提交带着它的定时事件发布，所以聚合在主题上的版本从它的第一条记录起连续不断。Wow 的订阅跳过不带事件的记录；外部的消费者要把 `events` 当作可能为空来读。
- **缺失的版本会停放。** 读取另一个上下文状态主题的订阅，在收到的记录高于它所见最后一个版本的下一个版本时，把聚合停放在缺失的版本上，并把这个聚合后来的记录压在它后面。迟到的记录一到，它的自动重试就按顺序解决；运维人员的重试接受这个缺口，从下一个存在的版本继续，跳过则丢弃被压住的记录。停放原因写明 `wow.subscription.version-gap`（[状态主题没有送达的版本](../guide/failures#version-gap)）。
- **事件的数据是 `body`。** 信封所携带的记录里，每个事件是 `{name, revision, body}`，原先是 `{name, revision, payload}`，与日志和事件查询模型一致；信封自己的 `payload`（即这条记录）不变。仍以旧写法到达订阅的记录会停放它的聚合：请跳过它，因为重试读到的是同一条记录。
- **不再带客户端地址。** 记录的 `headers` 中不再带客户端的地址和 `User-Agent`（`remote_ip`、`user_agent`）：它们是个人数据，留在请求到达的服务那里。`app_id` 与宿主列出的请求事实照旧带上。原先读取它们的消费者，在获准的前提下，改从源服务自己的记录中读取。
- **只有读者可能应答时，等待才随记录发出，且不带内部地址。** 只有在等待没有过截止时间、并且它下一跳是发布方之外另一个上下文的订阅，或者没有指明上下文时，记录才携带调用方的等待上下文，它的来源只写明等待开始所在的服务和节点（`service`、`node`），从不写内部地址（[已发布的主题](./security#published-topics)）。预发布版本把它连同来源的内部地址一起随被等待命令的每条记录发布。读一条等待在发布方上下文里继续或结束、或者已过截止时间的记录的消费者，读不到它了。Wow 的读者自己找出来源的地址（[安全](#security)）。
- **记录只带它的 schema 描述的内容。** 传输 Sink 像读取一样给状态和事件体脱敏，所以它略去封闭对象没有声明的属性，以及 JSON 种类不是 schema 所允许的值（[敏感值](../guide/published-streams#sensitive-values)），以前它按存储的样子发布它们。从记录里读这样的值的消费者再也读不到它：在属主的 schema 里描述它，或在属主提供它的地方读它。属主的旧节点在停下之前仍按存储的样子发布这样的值，新节点则略去它们。[状态视图缓存](../guide/extensions/cocache)的条目也同样变化。没有任何内容被略去、其类型的 schema 也不遮盖任何值的记录，像以往一样按编解码器的文本发出；被掩码改动的记录，或其类型的 schema 遮盖某个值的记录，像遮盖过的记录以往那样从解析后的树写出：值不变，数字写成十进制数的记号（`1.0E20` 写成 `1.0E+20`，`1.2345678E7` 写成 `12345678`，`-0.0` 写成 `0.0`），写了两次的键取最后一个值。
- **重新创建的主题是另一个主题。** 订阅在主题上按主题 id（broker 给每次创建的主题的 id）分别保存检查点，所以删除后以同一个名字重新创建的主题，无论多长，都按每个订阅的起点读取，读其他服务事件流的订阅从头读起。正在读它的节点在下一次查看新增分区时跟上新主题，启动的节点也这样读；每个节点记一条告警，写明主题、两个 id 和旧主题的检查点，这些检查点保留、不再读取（[读取其他上下文的事件流](./kafka#reading-other-contexts-streams)）。旧主题里订阅尚未读到的内容随主题一起丢失，它在旧主题里停放的聚合只能跳过。broker 当时没有给出主题 id 时保存的检查点不带代，在采纳或删除它们之前节点拒绝启动（[不带代的检查点](./kafka#checkpoints-of-no-incarnation)）。读取方服务的账号需要它所读主题的 `DESCRIBE` 权限，`READ` 已包含它。

所以预发布版的状态主题都要重新创建，一个也不保留：升级前后保留的主题，在删除预发布版的检查点之后会被从起点重新读取，而它的每一条记录都会让每个订阅方停放它的聚合。重新创建时不需要安排订阅方的先后：每个订阅都从起点读新主题。在发布它的服务不再提交任何东西时（不向它发命令、没有调度作业、没有到期的定时器：[滚动升级之前](#before-the-rollout)），删除每个状态主题，再以 `wow.log.partitions` 个分区重新创建它，并且只让本版本的节点向它发布。

重新创建的命令主题对上下文的命令摄入来说同样是另一个主题，而摄入只在启动时读取一次主题 id（[持久的命令摄入](./kafka#durable-command-intake)）。先停止向它发送命令，等摄入取走它里面的命令，或者接受摄入尚未取走的命令随主题一起丢失（用同一个请求 id 重试会再发送一次）；删除它，再以与日志相同的分区数重新创建；然后重启该服务的每一个节点，节点从头取走新主题。没有重启的节点会点名拒绝对它的每次读取，或者在那一页所述的那一种情况下，从旧偏移量继续读下去，直到重启。broker 当时没有给出主题 id 时摄入保存的检查点不带代，在采纳或删除它们之前节点拒绝启动（[不带代的检查点](./kafka#checkpoints-of-no-incarnation)）；删除之后，摄入会再次取走命令主题里仍保留的命令，其中已提交的每一条都按重复的请求应答。

**接收端拒绝的命令会让它的聚合的下一条命令等待。** 拒绝，或什么都没改变的命令，不在日志里留下任何东西。预发布版的接收端立即继续执行该聚合的下一条命令，所以崩溃之后再次读到的命令按它那时看到的状态决定，可能在发送方已被告知它被拒之后提交。现在该聚合在主题上的下一条命令要等到接收端的检查点存储到它之后，接收端会立即保存：它晚一次检查点存储写入执行，分区里更早的命令仍在执行时更久；这样的命令接连出现时，接收端写检查点比 `wow.subscription.checkpoint-interval` 更频繁（[持久的命令摄入](./kafka#durable-command-intake)）。只有主题上的命令等待：经其他途径到达该聚合的提交（端口上对未经主题路由的类型的请求、进程内派生的命令、来自另一个节点的转发）不受约束，在这样的提交之后再次读到的命令仍按它看到的状态决定。

### 从 9.x 迁移 {#a-migration-from-9-x}

migrate-data 的 `compare` 和 `export` 发现差异时以 `4` 退出（以前是 `3`），`3` 现在是 JVM 因 `OutOfMemoryError` 退出时的退出码。把 `3` 读作差异的脚本必须改读 `4`；从之前的 `deploy/migrate-data/job/job.yaml` 复制的 Job 清单必须在 `1`、`2`、`4` 时立即失败，而不是 `1`、`2`、`3`：这个列表随镜像而定。migrate-data 在某个存储或网络不可用或超时时还会以 `5` 退出（以前是 `1`）。配方中的 Job 对每个退出码的处理如下（[migrate-data CLI](../reference/migrate-data#exit-codes)）：

| 退出码 | 含义 | Job |
| --- | --- | --- |
| `0` | 完成。 | 完成。 |
| `1` | 失败：工具的拒绝、读不了的配置，或缺陷。 | 立即失败。 |
| `2` | 用法错误。 | 立即失败。 |
| `3` | JVM 因 `OutOfMemoryError` 退出（镜像设置的 `-XX:+ExitOnOutOfMemoryError`）。 | 从检查点重新运行。 |
| `4` | `compare` 或 `export` 发现了差异。 | 立即失败。 |
| `5` | 某个存储或网络不可用或超时。 | 从检查点重新运行。 |

`CUTOVER` 行给出导入在哪里结束：什么也没导入的一轮让切换点保持原处，而不是把它移到日志的头部。

已迁移服务自身上下文的 Saga 或 Reactor 无论怎样启动，都会略过其日志中切换点之前导入的历史，而不只是在首次从日志末尾启动时如此，正如它略过对端发布为已导入的记录；投影仍从中构建，补偿对已导入条目的停放重试仍会处理。首次切换看不到任何差别。在通过导出回退之后再次切换时，第二次导入追加的历史只由 9.x 的 Saga 处理：为回退而停止 V10 之前，让每个订阅的积压（`wow.subscription.backlog`）降到零，包括服务自身的 Saga（[切换](../migrate/cutover)）。

从 9.x 一对一移植的 Saga 不会保持 9.x 给它各函数的顺序，先前的页面没有说明这一点；它们所说的返回 `Unit` 的 `@OnRejected` 处理函数保留 9.x 的行为，只对处理函数彼此不依赖的 Saga 成立。V10 的每个处理函数是一个有自己检查点的订阅：积压之后，一个处理函数从较晚事件派生的命令，可能先于另一个从较早事件派生的命令到达目标，而接受所有错误码的处理函数会接受这次拒绝，于是这个步骤丢失，唯一的痕迹是 `wow.saga.rejection` 下的一行 INFO 日志。请检查每个移植过来的 Saga 中读取同一个聚合、向同一种目标聚合类型发命令的处理函数，并把这些步骤放在一个处理函数里派生（[处理函数之间的顺序](../guide/sagas#order-between-handlers)）。

**migrate-data 严格读取自身的状态。** 这个工具把它的两张表记录在 `wow_format` 里。预发布版工具留下的检查点文件、`<checkpoint>.reservations.jsonl` 文件（现在以 `{"format":1}` 开头），以及 `wow_migrate_checkpoint`、`wow_migrate_imported_key` 表或集合都会被拒绝：删掉它（删除该表或集合），迁移就会从它的 9.x 源头重新开始。更新版本的工具写下的也会被拒绝，并指出本版本不认识的内容：请用那个版本继续。

### 查询 {#queries}

内存查询参考实现和测试 DSL 的 `memoryQueries` 按码点给文本排序，与 PostgreSQL 和 MongoDB 一致。文本中混有 U+E000..U+FFFF 的字符和 U+FFFF 以上的字符时，按它排序的列表或分页、对它的范围（`gt`、`gte`、`lt`、`lte`、`between`）以及按文本指标排序的聚合，会以另一种顺序回答：升序时 `Ａ` 现在排在 `😀` 前面。断言旧顺序的规格要改为期望新的顺序。在 Elasticsearch 上，按文本指标取前 N（对文本的 FIRST、LAST 或 ANY 排序并带 `limit`）保留的分组与 PostgreSQL 和 MongoDB 相同。

忽略大小写的过滤条件在每个后端都按 Unicode 简单大小写折叠比较两边的文本（[查询语言](../reference/query-language)）：`ſ` 包含 `s`，`λόγος` 包含 `σ`，`5µm` 包含 `μ`，而在 PostgreSQL 和 Elasticsearch 上 `İstanbul` 不再以 `is` 开头。原来只折叠 ASCII 的 `C` locale PostgreSQL 数据库会折叠所有字母，土耳其语 locale 的数据库不再把 `I` 与 `ı` 折叠。在 MongoDB 上，模式超过 32,764 字节的 `value` 答以 `storage-unsupported`，过去是服务器报错。测试 DSL 的 `memoryQueries` 与参考实现一致。

内存查询参考实现（`memoryQueries` 规格和使用内存存储的节点读取的就是它）现在拒绝两种原来会回答的查询，与 PostgreSQL 和 MongoDB 的拒绝一致（[查询语言](../reference/query-language#the-capability-descriptor)）。按日期字符串比较、排序或分组，例如 `state.placedAt > "2026-01-01T00:00:00Z"`、按 `Instant` 排序，或基于它的日期直方图，得到 `unsupported-capability`：改为按纪元时间字段（支持所有能力的数字）或按系统时间字段比较、排序或分组。按两个相互独立的数组字段排序，得到 `parallel-array-sort`：只按其中一个排序。依赖其中任何一种的规格，以前在它的节点失败的地方通过；现在它像节点一样失败。普通字段的 `sum`、`avg`、`min` 和 `max` 在这里按存储的十进制数计算：0.1 与 0.2 之和是 `0.3`，而不是 `0.30000000000000004`；把存储的 `30` 之和与双精度的文本 `30.0` 比较的规格，现在看到的是 `30`。

**PostgreSQL 上的计算值也是双精度。** `expression` 过滤、基于表达式的指标或分组以及派生指标都按 `float8` 计算，与 MongoDB、Elasticsearch、ClickHouse 和内存后端一致。处在十进制数边缘的比较可能与以前的答案不同：`amount * 3 > 0.3` 会匹配 `amount` 为 0.1 的记录。需要精确的地方（如金额），比较或聚合存储的字段。超出双精度范围的计算值以 `400 wow.query.out-of-range` 拒绝。

查询的数字操作数小数点后至多 16,383 位、小数点前至多 131,072 位，即 PostgreSQL `numeric` 的上限。更宽的（`1e-500000000`）在问任何存储之前就以 400 `wow.query.invalid`（`storage-unsupported`）拒绝。与 ClickHouse 数据集的 `Float32`、`Float64` 列比较的数字须是双精度能表示的：超出双精度范围、或舍入为次正规数或零的同样被拒绝。投影里同一字段写了两次只算一次。

**PostgreSQL 读取名为 `null` 的字段。** PostgreSQL 上的快照查询原先把名为 `null`（不分大小写）的属性或映射键读作缺失：对它的过滤一行都不匹配。现在读出字段所持有的值。这种字段上的表达式索引会重新规划，其他索引不变。

**过长的忽略大小写操作数与孤立的代理项是要修改的查询。** 在 PostgreSQL 上，超过约 8,000 个字母的忽略大小写 `contains`、`starts-with` 或 `ends-with` 原先会得到回答，现在被拒绝为 `400 wow.query.invalid`（`storage-unsupported`）：缩短操作数，或改为区分大小写的匹配。在 ClickHouse 上，超过约 16,000 个字母的，以及超过其 128 KiB 查询参数的任何文本操作数，答以 `400` 而不是存储失败。含有未配对代理项的文本操作数或过滤器的 id 在每个存储上都是 `value-mismatch`：PostgreSQL 与 ClickHouse 把它读作 `?`，回答了它从未指明的行。

**MongoDB 拒绝以 `_id` 为别名的指标。** MongoDB 上指标以 `_id`（分组键所在的字段）为别名的聚合，原先回答的行并非查询所要求的；现在被拒绝为 `400 wow.query.invalid`（`storage-unsupported`）。给指标换一个别名；以 `_id` 为别名的分组照常接受。

数据集定义里忽略大小写的文本判断 `containsIgnoreCase`、`startsWithIgnoreCase` 和 `endsWithIgnoreCase` 现在按 Unicode 的简单大小写折叠比较两个文本，与查询里忽略大小写的过滤在每个存储上一样，并且第二个操作数必须是字面文本：以这种方式比较两个表达式的定义在起草或修订时被拒绝，并指出那个调用。把它改为与引号里的文本比较；这样比较的已发布数据集会在下一次重新编译时被标为需要修订，其间照常提供已发布的版本。与引号里的文本比较的已发布数据集，会在下一次重新编译时自行得到折叠后的匹配。

**分析目录数据集的回滚按发布的方式编译。** `RollbackDataset` 用数据源当前的状态编译较早版本的定义。不再能编译的定义（其中包括分析目录不能再读取的数据源）会被拒绝（`analytics.catalog.definition-invalid`），以前则会重新提供该版本。发布它需要审批者的（因为 `require-publication-approval`，或者有一列由敏感值计算而来），会请审批者批准。编译结果与发布时不同的（例如某个值此后受到更严格的保护），会作为下一个版本发布，采用其数据源当前给出的保护。编译结果与发布时相同的版本，照旧重新提供。

**数据集表达式中的非 ASCII 数字是定义的问题。** 分析目录中表达式含有其他文字的十进制数字（`٣`、`３`）的数据集，原先会以意外错误让命令失败；现在作为目录读不懂的表达式被拒绝，并指出这个数字。数字请用 ASCII 数字书写。

**事件查询的事件体路径只读取声明它的事件。** 对事件体字段的条件、分组或指标只读取其模式声明了该字段、且修订号为节点所知的事件：节点 Manifest 不认识的事件、修订号更新的事件，以及已不再声明该字段的事件的旧修订，都按没有这个字段读取，正如脱敏读取展示它们的那样。按事件体字段分组时，不声明该字段的事件不再进入 `null` 分组或 `missingKey`：要统计它们，请在展开的过滤条件中指明事件，或按 `name` 分组。

**字段的描述符带有它的 `title`。** 查询模型的描述符现在在每个字段的 `description` 旁给出它的 `title`：状态属性上的 `@Summary`，属性没有声明时取属性类型上的。`@ahoo-wang/wow-client` 的 `FieldDescriptor` 有了 `title?: string`。无需任何改动：没有声明摘要的字段不带这个成员；新带上它的模型，其描述符的 `version`（即 `ETag`）变动一次，缓存的描述符会被重新获取。

状态的查询字段对基类中带注解的私有字段遵循 Jackson（是 `state.who`，原先是 `state.owner`）：点名旧字段的查询会被拒绝。

**没有租户列的数据集是 `tenantless`。** 数据集文件用 `"scope": { "tenantless": true }` 声明一张没有租户列的表，原先写作 `"platform": true`：这个词指的是平台租户 `(platform)`，而这样的数据集的行属于默认租户。仍写 `"platform"` 的文件会让节点无法启动，指出该文件，并给出 `Unknown dataset scope properties: [platform].`。请在每个数据集文件中改名这个键，包括类路径上 `META-INF/wow/dataset/` 下的文件和 `<wow.query.dataset.config-directory>/wow/dataset/` 中的文件。在 Kotlin 中，`QueryDatasetBuilder.platform()` 改为 `tenantless()`，`QueryDatasetScope.platform` 改为 `tenantless`，`QueryDatasetScope.of` 的参数也随之改名（[数据集](../guide/datasets)）。

**数据集的身份列和事件时间列不能是敏感列。** 数据集的 `identity` 或 `eventTime` 指向它声明为 `sensitive` 的列（无论哪个级别）、其表的来源所保护的列（sink 的 `_state_flat` 中状态上 `@Sensitive` 属性对应的扁平列），或其内部或上层有敏感字段的列，会让节点无法启动，并指出数据集、该列及其角色；之后加入的这样的数据集在加入时被拒绝。由 `QuerySchemaSource` bean 这样保护的数据集，它的每个查询都会以 `500 wow.query.failed` 失败。这样的数据集原先按原值比较受保护的值：调用方的 `id` 和 `ids` 过滤能精确匹配它，列表和分页也按它排序。请在每个数据集文件和代码中构建的每个 `QueryDataset` 里，把 `identity` 和 `eventTime` 改为不持有敏感值的列（[从服务发布数据集](../guide/datasets#protection)）。调用方对数据集 schema 所保护的列的 `id`、`ids`、`tenant-id`、`owner-id` 或 `space-id` 过滤现在会被拒绝（`protected-comparison`），与直接指明该列的过滤相同，`QueryFilter` 写入的这类过滤也一样；节点自己追加的调用方作用域、路由选择和各策略的限制不受影响。分析目录在起草时就已拒绝这样的定义。

**分析目录把共享维度命名为 `tenantless`。** 没有租户列的数据源用 `ReviseSource` 的 `tenantless` 声明，原先是 `platform`；`SourceRevised`、数据源的状态（`state.tenantless`）以及已发布数据集的作用域（`scope.tenantless`）都使用同一个名字；控制台称之为共享维度。仍写 `platform` 的命令体会被拒绝（`unknown-property`），所以分析目录命令的客户端要随服务一起升级；控制台属于服务本身，随服务一起升级。预发布版本的存储不会被沿用：请在空的存储上启动这个版本的分析目录（[分析目录控制台](./analytics-catalog-console)）。

**快照关闭的聚合的状态读取，像快照开启时一样掩码和准入。** 只要服务有一个 `QueryPolicy` 或一个受治理的聚合，`@AggregateRoot(snapshot = false)` 聚合的状态读取（最新、某个版本或某个时间）和追踪中的状态就按空 schema 掩码和准入：它的 `@Sensitive` 值被原样返回，`CONFIDENTIAL` 的也不例外；受治理的这种聚合，除了服务以外没有调用方读得到。现在这种读取按状态的 schema 掩码、按它的访问属性准入，与快照开启时一样。快照开启的聚合、没有策略的服务都没有变化。

**读取会略去 JSON 种类不是 schema 所允许的值。** 状态读取、快照查询、事件查询和定时的命令，以前按存储的样子应答 schema 描述为另一种类的值，比如声明对象处的字符串、声明字符串处的对象；现在像发布的记录一样略去它：属性被移除，数组的元素为 `null`，载荷的根为 `null`（[脱敏止步之处](../guide/queries#where-masking-stops)）。这样的值处或值之下有掩码时，读取像以往一样失败。节点对每个 schema 和路径记一行 WARN 日志，只记一次。出现这样的日志时，schema 没有描述 Wow 的 JSON 在那里写出的内容：声明这个属性的 schema（`wow { schemaOverrides }`）或改变它的类型，值就会重新被应答。

**分析目录拒绝绑定 Wow 表 JSON 列中未声明的子路径。** `wow_catalog` 有 `declared_paths Array(String)` 列：ClickHouse Sink 会写出聚合状态和事件 schema 声明的所有子路径。预发布版创建的、没有此列的 `wow_catalog` 不会被 Sink 修改，分析目录拒绝读取它，并指出这一列：把它和 Sink 的表一起删除，并提高 Sink 的代数（[存储与格式](#stores-and-formats)）。分析目录拒绝 Wow 表文档列中未列于此的任何子路径——包括运行时子类、开放对象或新节点尚未进入已采纳 schema 的字段（[数据集与分析目录](../data/datasets#define-a-dataset)）。对于绑定了 Wow 文档列子路径的数据集，请先升级各服务的 ClickHouse Sink（待其写出新的 `wow_catalog` 行）再触发重新编译。

### 测试工具 {#the-test-kit}

用测试 DSL 编写的规格会按节点的处理方式检查命令。请针对这个版本重新构建测试：`aggregateSpec` 和 `aggregateSpecTests` 新增了 `policy` 参数。
- **为规格给出聚合的访问策略**，只要服务为该聚合注册了策略：`aggregateSpec(model, caller = …, policy = …)`。这时命令按其调用方的声明来决定。声明了访问属性、却没有给出 `policy` 的模型的规格现在会失败，与节点启动时一样，此前它在没有访问策略的情况下运行。
- **指定了 `scope` 的命令要由该作用域中的调用方发出**：`caller = Caller.owner("alice")`，或 `Caller.of(scope = …, subject = …)`。没有调用方的命令属于匿名调用方，网关不允许它指定作用域。
- **超过长度限制的 ID 按格式错误失败**，即长度超过 256 个字符的请求 ID、租户、所有者或空间的 ID。
- **Saga 规格像节点那样为定时的命令命名**：按目标的模型（用 `givenAggregate` 给出），或测试类路径上目标的契约。若规格向两者都没有描述的目标定时发送命令，就给出其中之一。

测试用的假对端（`fakePeer`，`wow-test-spring-boot`）像真实对端一样回答调用：被调用方的 `wow.callers.<service>.commands` 不允许的命令回答 403 `wow.call.command-forbidden`，不给时所有系统命令（`wow.*`）都被拒绝；不是 JSON 或读不成命令的命令体回答 400 `wow.command.malformed`。Saga 调用对端系统命令的测试要写明对端的许可：`fakePeer(context, callers = mapOf("<调用方服务>" to listOf("wow.lifecycle.DeleteAggregate")))`，与对端的配置必须写明一样。`fakePeer` 以带默认值的第二个参数接收这个映射，Kotlin 源码无需改动即可编译；按旧签名编译的代码需要重新编译。

用测试 DSL 编写的规格现在像节点那样发送并结算定时器。定时的命令在为它定时的那次提交的操作人和作用域中执行，且只带派生命令会继承的请求事实。决策抛出异常的定时命令会让定时器保持待处理，十次尝试后停放，而不再是已触发。若一个聚合的规格中的决策为同一上下文中另一个聚合定时命令，规格会在 `advanceTime` 时失败：请在那个聚合自己的规格中测试这条命令。下游一直施加背压的处理会在第二十次尝试时停放。无论服务如何配置，规格都使用节点的默认重试。

Saga 的处理函数若用它在同一次处理里从 `context.ids` 取出的 ID 指定命令的目标，会失败并停放它的聚合（[Kotlin API](#kotlin-api)）：改为发出不带 ID 的创建请求，在它回执的 `@OnCommitted` 处理函数里发出其后的命令。在 `sagaSpec` 中，`expectDeterministic()` 和 `whenRedelivered()` 现在像节点一样生成新的 ID，因此这样的 Saga 无法通过它们。原本期望第一次之后的处理再次得到 `id-1` 或 `<aggregate>-1` 的规格，现在会得到下一个 ID。

针对这个版本重新构建服务的代码：编译器生成的绑定现在会传入每个处理函数所绑定的上下文（`ProcessorBinding.saga`、`.project` 和 `.react` 接受 `context`）。手写的绑定只要使用具名参数，不改也能编译，也可以给出它的 `context`。用测试 DSL 编写的规格随节点一起改变：
- 处理函数读到的状态从 JSON 解码而来，各自一份，并处于它所绑定的上下文中；
- 被拒绝的回执带着命令的作用域；
- 同步调用的补偿被拒绝时会停放；
- 另一个上下文的命令的回执不再按 Saga 的 `@Retry` 重试；
- 应答客户端的 `stream` 会发出被拒绝和失败的结果。

领域、处理器和服务测试所用的内存日志，以及宿主的内存存储，现在拒绝 PostgreSQL 和 MongoDB 拒绝的内容。版本有间隔或跨两个上下文的组（`appendAll`）在写入任何内容之前抛出持久日志抛出的 `IllegalArgumentException`，过去它的前几个流已提交、之后才是冲突；宿主的内存存储拒绝在 `openLog(context)` 给出的日志上追加别的上下文的流，过去会提交它。这样的测试在生产中本来就会遇到这个异常：每个日志只追加一个上下文，组中同一聚合的版本要连续。

规格中决策时发出的调用取节点派生的请求 ID，所以原先通过的规格现在可能像节点一样失败。

**测试 DSL 不再出现 SPI 类型，目标只有一种给法。** 在 `wow-test`（`me.ahoo.wow.test`）里：

- `AggregateSpec.givenRecords` 接收 `PublishedEvent`：原来传 `EventRecord.of(name, revision, body)` 的测试改传 `PublishedEvent.of(name, revision, body)`，并去掉它的 `@OptIn(WowSpi::class)`。
- `AggregateSpec.timer(key)` 返回 `ScheduledTimer?`：把它的 `status` 与 `ScheduledTimer.Status` 比较，此前测试与 `me.ahoo.wow.spi.timer.TimerStatus` 比较。
- 接收 `scope: Scope?` 的 `whenCommand` 和 `givenCommands` 重载已移除：向保留下来的那个重载传 `target = TargetScope.of(scope = …)`。
- 接收 `tenantId` 和 `scope` 的 `routeCall` 重载已移除：调用 `routeCall(caller, target = TargetScope.of(tenantId, scope), queries, commands, requestId)`，它不需要 opt-in。实验性的重载不再给 `reserved` 默认值。
