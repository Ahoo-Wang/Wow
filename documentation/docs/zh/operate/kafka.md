---
title: Kafka
description: Wow 用 Kafka 做什么、每个上下文拥有哪些主题、怎样创建主题并确定它们的大小，以及守住传输保证的设置。
---

# Kafka

Kafka 只负责跨越服务边界的通信：上下文之间异步传递的命令、返回的回执，以及向外部读者发布的事件流。**在服务内部，事件日志就是总线——Kafka 绝不介入写入主路径，且 Wow 不使用 Kafka 消费组**（分区归属与消费位点统一保存在服务自身的租约与检查点中，告别消费组重平衡风暴与独立 offset 运维）。本页说明何时需要 Kafka、主题规划、持久性护栏、持久命令摄入及跨上下文流消费。

## 服务什么时候需要 Kafka {#when-a-service-needs-kafka}

满足下面任何一条，服务就需要主题传输，生产环境中即 Kafka：

- 它的 Saga 向另一个上下文发命令；
- 其他上下文向它发命令（`wow.kafka.command-intake.enabled: true`）；
- 某个聚合类型的命令经 Kafka 路由，以便持久摄入；
- 它订阅另一个上下文发布的事件流；
- 它以 `wow.ops.publish.enabled: true` 发布失败台账。

没有传输的节点遇到上面任何一种情况都会拒绝启动，并指出是什么需要传输。它发布的流不算这种需要：默认每个聚合都发布，这并不意味着有人读取。没有传输时，节点不发布其中任何一个，并在启动时说明一次：

```text
This service runs without a topic transport, so it does not publish its streams [<context>.<aggregate>, …]. To publish them, configure Kafka (wow.kafka.bootstrap-servers) or another transport provider.
```

什么也不发布的节点则记录 `This service needs no topic transport: it publishes no stream and takes no topic.`。回执没有单独的需要：它们为发往另一个上下文的命令而返回，而这些命令本来就需要传输。等待和 Saga 的同步调用走内部 HTTP 端口，不经过 Kafka。

`wow.transport` 选择节点的主题传输。默认的 `auto` 取已配置的传输（设置了 `wow.kafka.bootstrap-servers` 就是 Kafka）。没有配置时，开发中的节点（`wow.dev-profiles` 中的某个 profile 处于激活状态）把主题保存在 JVM 里：同一进程中的服务不需要 broker 就能互相访问，它承载的每个上下文都接收自己的命令，并且在 ops 上下文运行于同一个 JVM 时（或设置 `wow.ops.publish.enabled: true` 时）发布失败台账。其他节点没有主题。`wow.transport=memory` 有意把主题保存在 JVM 里；开发以外会被拒绝。这些主题的每个分区只保留最近的 `wow.memory.topic-retention` 条记录（默认 1,000 条），更早的像 broker 的保留策略那样丢弃，落后更多的订阅从保留的最早一条接着读。它们只用于试用服务，不能用于压测或部署。`wow.transport=none` 在任何 profile 下都不给节点主题，不论配置了什么；需要主题的节点会拒绝启动。把 `wow.kafka.bootstrap-servers` 设为空并不能关掉主题：开发中的节点这时会把主题保存在 JVM 里。

Broker 需要 Apache Kafka 3.4 或更高版本（Wow 针对 Confluent Platform 7.4 / Apache Kafka 3.4 测试）：Wow 依赖主题 ID（KIP-516）来区分重建后的主题世代，启动时会探测一次 broker 版本，低于 3.4 时记录一条告警（不拒绝启动；见[最低支持环境](./upgrades#minimum-supported-environment)）。

类路径上有 `wow-kafka` 模块并设置了 `wow.kafka.bootstrap-servers` 时，传输会被装配。eShop 的 ordering 服务用它的 `kafka` profile 连接：

<!-- sample: examples/eshop/ordering/ordering-server/src/main/resources/application.yaml#kafka -->

```yaml
wow:
  kafka:
    bootstrap-servers: localhost:9092
    # Execute the commands other contexts send to wow.eshop-ordering.commands (the payment's), which has as many
    # partitions as the context's log (wow.log.partitions, 64 by default).
    command-intake:
      enabled: true
```

## 主题 {#topics}

每个上下文拥有自己的主题；其他上下文的主题归它们自己。

| 主题 | 由谁写入 | 由谁读取 |
| --- | --- | --- |
| `wow.<context>.<aggregate>.state` | 本上下文的 Kafka Sink，每个发布的聚合每次提交一条记录 | 其他上下文的订阅、外部消费者 |
| `wow.<context>.commands` | 其他上下文的 Saga 和定时器；对经 Kafka 路由的聚合类型，还有本上下文自己的节点；只要它发布失败台账，还有 ops 对其台账的操作（`wow.ledger.*`） | 本上下文 |
| `wow.<context>.receipts` | 其他上下文，在它们拒绝本上下文的 Saga 发出的命令、或提交了 Saga 要求回执的命令时。只要上下文的某个 Saga 可能向另一个上下文发送命令，上下文就有这个主题：它有 `@OnRejected` 或 `@OnCommitted` 处理函数，或者它派生或定时的命令类不是本上下文任何聚合自己决策的命令（`@Sends`，否则看返回类型）。生命周期命令和定时命令也算：每个聚合都决策它们，它们可能发往任何上下文的聚合。只有上下文有这个主题时，命令才在 `replyTo` 里带上它。主题由记录指明，所以谁能写那些上下文的命令主题，谁就能让它们往这里写回执（[限制命令主题](security#restrict-the-command-topics)） | 本上下文的 Saga |

上下文的节点把它所接收命令的回执写到每条命令记录指明的上下文（`replyTo`）的回执主题，所以它们需要在每个给它发命令的上下文的回执主题上拥有 `Write` 权限，其他的都不需要（[限制命令主题](security#restrict-the-command-topics)）。代理仍在应答节点、而节点写不了某条回执时（主题缺失、没有回执要去的那个分区、拒绝该节点写入，或某个分区不接受写入），只有那条命令失败：先重试，再停放在接收处的订阅 `wow.commands` 下（只接收台账操作的节点是 `wow.ledger.commands`），原因写明该主题，以及节点的管理端是否认为它缺失或分区太少。该聚合在主题上的后续命令排在它后面等待，分区里的其他聚合继续处理，无论有多少聚合这样失败。主题的某个分区一时不接受写入（没有 leader、同步副本少于它的 `min.insync.replicas`，或写入超时），在节点看来就像被拒绝：节点以前会暂停直到它重新接受写入，现在则停放回复到那里的命令。创建该主题、补上缺少的分区、授予写权限，或等它的分区重新接受写入，然后重试这条命令；它的自动重试（`wow.subscription.parked.*`：默认 10 次，第一次在 3 分钟后，此后每次间隔加倍）会在主题能接收回执后处理它（[订阅停放了聚合](troubleshooting#a-subscription-parks-aggregates)）。代理完全不应答节点时，则是分区暂停，不停放任何东西，直到代理恢复。

聚合默认会被发布；它也可以不发布、发布时不带状态，或者指定另一个主题。`wow.kafka.topics.prefix` 在每个主题名前加一个前缀，例如 `staging.`，写入和读取两侧都加。每条记录都是以聚合为键的信封，所以一个聚合的记录保持顺序（[线上协议](../reference/protocols#kafka-envelope)）。

状态主题为发布的聚合的每个提交都有一条记录，所以一个聚合在其上的版本从它的第一条记录起连续，没有空缺：事件全部被聚合退役的提交以不含事件的记录发布，Wow 的订阅会略过它；只设置或取消调度的提交带着它的调度事件发布（[状态事件](../reference/protocols#state-event)）。只有当你跳过了传输 Sink 停放的提交（例如 broker 永久拒绝的记录）时，才会缺一个版本。读取这个主题的服务随后会把聚合停放在缺失的版本上，前提是它们还记得这个聚合——每个分区只在内存里记住最近见到的 4,096 个聚合，已被挤出该窗口的或在重启后见到的聚合会悄无声息地继续前进——而在停放处，运维人员的重试会接受这个缺口（[状态主题没有送达的版本](../guide/failures#version-gap)）。10.0 预发布版写过的状态主题，与每个预发布版的存储一样，要在 10.0 正式版向它发布之前重新创建。

状态主题保存的每个状态和事件里，[`@Sensitive`](../guide/queries#where-masking-stops) 值都已脱敏：transport sink 在写入时脱敏。有两种记录保存原值：

- **属主声明为揭示的事件流**（`@AggregateRoot(revealsDisplay = true)`）按原值保存它的 `DISPLAY` 值，除非属主关掉了 `wow.query.sensitivity.display-shared`。
- **10.0.0-beta.14 及更早版本写入的记录**保存提交时的每个值（[升级部署](./upgrades#sensitive-values-on-a-published-stream)）。

主题保留它们的期间这些值一直都在，所以谁能读到它们由主题的 ACL 决定：只把一个上下文的状态主题的读权限授予订阅它的服务和应当读它的外部消费者。

### 分区 {#partitions}

- **命令主题的分区数与它所属上下文的日志完全相同**（`wow.log.partitions`）。命令在主题中的分区，就是它的聚合在日志中的分区，所以读到它的节点就是拥有这个聚合的节点。分区数不同时，命令会到达不拥有其聚合的节点，所以读取命令主题的节点在启动时检查它（不论 `wow.kafka.ddl` 如何），主题缺失或分区数不同就拒绝启动。节点不接收其命令、只接收台账命令的上下文，在 `wow.ops.publish.enabled` 为 `auto` 时不会因主题缺失而通不过 `validate`（设为 `true` 时仍要求主题存在）：主题缺失或分区数不同时，节点发出警告，并在没有台账命令的情况下运行。绝不要给命令主题增加分区。增加了分区的命令主题，会在读取它的每个节点下一次启动时按上文被拒绝；在那之前，节点只读取日志的那些分区，所以发送方放到新分区上的记录（读到了新分区数的发送方就会这样放），没有任何节点读取。运行中的节点每隔 `wow.kafka.topics.partition-refresh-interval`（30 秒）检查一次分区数。分区数不再与日志相同时，节点记录一条错误，每次检查都让 `wow.command.topic.mismatches` 加一，并在 `topics` 健康中把该主题报告为 `DEGRADED`；它保持就绪，继续服务日志的那些分区。先[恢复该主题](#recover-a-grown-command-topic)，再重启读取它的任何节点。不是 Wow 节点、按别的方式分区的生产者放到聚合所在分区以外的记录，由那个分区的属主读取，再转发给聚合的属主，不在该聚合在主题上其他命令的顺序之内；它被停放后不能重试，只能跳过。
- **状态主题的分区数至少与它所属上下文的日志相同。**
  - **放置：** 每条记录都发往它的聚合在日志中的分区，与命令相同，并在 `wow-partitions` 头中注明（[Kafka 信封](../reference/protocols#kafka-envelope)）。发布的节点在启动时检查分区数，无论 `wow.kafka.ddl` 怎么设，主题缺失或分区更少时都拒绝启动。
  - **扩容：** 服务运行时可以增加分区，不会移动任何聚合：新加的分区保持为空，所以不带来并行度。一个发布的流按其上下文日志的分区数（`wow.log.partitions`）读取。
  - **没有该头的记录**不说明放置：读取的节点把它的聚合作为无法解码的停放，该分区继续前进（[失败处理](../guide/failures)）。头中给出的分区与所在分区不同的记录照常处理，读取的节点遇到时每个分区警告一次。
- **回执主题的分区数至少与它所属上下文的日志相同**，即由其 Saga 读取它的那个上下文的日志。
  - **放置：** 每条回执都发往它的命令在 `replyTo.partition` 中指明的分区（[主题上的命令](../reference/protocols#commands-on-a-topic)）：Saga 自己的日志分给它所处理的那次提交所属聚合的分区，所以一个聚合的回执留在同一个分区里，并保持顺序。接收命令的上下文照此写入，不按键的哈希放置。Saga 可能向另一个上下文发送命令的节点在启动时检查分区数，无论 `wow.kafka.ddl` 怎么设，主题缺失或分区更少时都拒绝启动。
  - **扩容：** 服务运行时可以增加分区，不会移动任何回执：新加的分区保持为空。

对状态主题和回执主题，读取的节点每隔 `wow.kafka.topics.partition-refresh-interval`（30 秒）查找新分区，并从开头读取它们，不需要重启。停放在这两类主题上的聚合，无论主题增加了多少分区，都在读到它的分区重试（[失败处理](../guide/failures)）。

### 恢复被扩容的命令主题 {#recover-a-grown-command-topic}

命令主题不能扩容。它的分区数一旦超过所属上下文日志的分区数 `N`（`wow.log.partitions`），在节点仍在运行且主题未被删除重建的前提下，发到分区 `0` 至 `N - 1` 的命令照常执行，发到分区 `N` 及以后的命令没有任何节点读取。这些命令会留在主题里，直到超过保留期，所以要在保留期内恢复。

**不要先重启该服务的节点。** 分区数不对时节点拒绝启动，所以重启、滚动更新或扩容节点，会让仍在执行的命令也停下来。当该服务的节点仍在运行并读取原主题时，按顺序执行以下步骤：

1. **停止所有发送方。** 包括每个向该上下文发送命令的服务、ops 服务，以及在命令经主题路由时（`wow.routing: topic`，或某个类型自己的 `routing`）该服务自己的调用方。对后者，关闭入口流量，但让节点继续运行：它们还要执行主题里已有的命令。
2. **等待摄入处理完它读取的全部命令。** 在 `/actuator/health/wow` 中确认 `subscriptions` 未将 `wow.commands` 标记为 `unread`、`unreadPartitions` 或 `failing`（无法读取主题或其部分分区时，对应分区的 `wow.subscription.backlog` 会保留上次采样值，可能显示为 `0`），并且 `wow.commands` 的 `wow.subscription.backlog` 在每个分区都保持为 `0`。然后重试或跳过停放在 `wow.commands` 下的每个条目：主题重新创建之后，从旧主题停放的命令不能再重试。
3. **导出分区 `N` 及以后的记录**，按偏移量顺序，每条都带上分区、键、头和值。值就是发送时的命令，所以要像保护主题那样保护导出的内容。
4. **停止该服务，删除主题，再重新创建它**，分区数为 `N`，设置与原来相同（[创建主题](#creating-topics)）。
5. **把导出的每条记录写到分区 `q mod N`**，`q` 是它原来所在的分区；按偏移量顺序写入，键、头和值保持不变，并等待全部副本确认（`acks=all`）。这就是它的聚合在日志中的分区：Wow 发送方只按 2 的幂放置命令，而 `N` 能整除它。分区数是其他值时，Wow 发送方什么也不发送，所以没有它写入的记录需要移动。
6. **启动该服务，再启动发送方。** 之前运行过的每个发送方都要重启：它们一直沿用第一次读到的分区数。新主题从开头读取，`topics` 恢复为 `UP`，你写入的每条命令都执行一次。

**若该服务已无节点在运行**（例如主题在停机期间扩容，或所有节点已经重启并因启动校验被拒绝），分区 `0` 至 `N - 1` 中不仅可能留有尚未越过摄入检查点的命令，还可能留有停放中的命令以及被其挡住的后续命令（检查点已经越过它们，而失败台账只存偏移量与原因、不存命令正文），且此时没有运行中的摄入去排空或重试。删除主题之前：

- 先停止所有发送方。
- 对失败台账中停放在 `wow.commands` 下且属于该旧主题 incarnation（`fromIncarnation` 匹配旧主题 ID）的每个聚合，按记录键筛选并按偏移量顺序导出该聚合从 `fromPosition` 到该分区检查点（分组 `intake:<context>`、对应旧主题 ID）之间的全部记录——这一步会同时导出被停放的命令以及被它挡在后面的所有命令。
- 对分区 `0` 至 `N - 1`，从摄入检查点（某分区无检查点时从偏移量 `0`）导出至分区末尾；对分区 `N` 及以后，从偏移量 `0` 导出至分区末尾。
- 删除并按 `N` 个分区重建主题。
- 对每个分区 `0..N - 1`，先按偏移量顺序回写该分区导出的停放与被挡记录（若确认某条停放命令为毒丸，可刻意省略它并决定是否保留其后续被挡命令），再回写该分区检查点之后的未读记录，最后按偏移量顺序把分区 `N` 及以后的记录写到 `q mod N`（`acks=all`）。
- 启动服务，并跳过旧主题上遗留的 `wow.commands` 停放条目（它们指向已删除的旧主题，不能再重试），再重启所有发送方。

**若主题是被删除并以更多分区重新创建的**（`topics` 健康中带有 `recreated: true`，或 ERROR 日志提示本节点在重启前不读取任何分区），运行中的节点会拒绝新的 incarnation，连分区 `0` 至 `N - 1` 也**不会**读取（此时 `subscriptions` 健康显示 `unread`、`unreadPartitions` 或 `failing`，`wow.subscription.backlog` 会停留在上次值）。请停止所有发送方，从偏移量 `0` 导出**全部分区**（`0` 及以后），停止服务，删除并按 `N` 个分区重建主题，先写入原分区 `0..N - 1` 的记录、再写入 `N` 及以后映射到 `q mod N` 的记录（`acks=all`），最后重启服务与发送方。

`wow.kafka.command-intake.enabled` 关闭、也没有类型经主题路由时，服务只通过订阅 `wow.ledger.commands` 接收台账命令（第 2 步以及下文主题缺失场景中应观察 `wow.ledger.commands`，而非 `wow.commands`），并从新主题的末尾开始读取。这种情况下跳过第 5 步，把导出内容中的运维操作重新执行一次。

命令主题不存在，或分区数比日志少时，也会出现同样的信号。这说明它曾被删除，其中尚未处理的命令也随之丢失。停止发送方，按 `N` 个分区创建主题（或补上缺少的分区），重启该服务的节点，确认无 `unread`/`unreadPartitions`/`failing` 且 `wow.commands`（只接收台账命令的服务为 `wow.ledger.commands`）积压降为 `0` 并处理完停放条目（避免新命令超前于之前转发的旧命令），再重启发送方。

### 发布速率 {#publish-rate}

传输 Sink 每次 `TopicProducer.send` 调用最多打包 512 条记录，稳态下保持最多 4 个并发在途批次（追赶积压时扩展至 8 个），配合默认 64 KiB 的生产者批次大小（`batch.size=65536`）高效填充 broker 分区批次。在单次调用内，不同聚合的记录会直接并行发送给 broker 而无需按键串行；同一聚合在同一批次中的多次提交仍逐条等待前一条确认后再发送下一条，从而保证单个聚合的事件流严格按版本顺序发布，且被 Kafka 永久拒绝的记录不会被该聚合的后续版本越过。若批次发送中途 broker 不可达或拒绝权限，生产者会立即停止提交该批剩余记录（遇到单条记录拒绝时其余键仍继续发送）；协程取消时会立即中断阻塞中的发送，而不会逐条耗尽 `max.block.ms`。因此，单个热点聚合仍受限于每次提交一次确认往返（在 Kafka 默认 `linger.ms=5` 下约每秒 150 条记录），而分散在多个聚合上的工作负载可以通过批处理与并发写入流水线跟上节点自身的饱和吞吐。落后的流只是迟到，从不乱序，聚合的速率降下来后就会追上；其间该聚合的命令照常应答。

在传输 Sink 的订阅 `wow.transport-sink.<aggregate>` 上观察它：该聚合所在分区的 `wow.subscription.backlog` 与 `wow.subscription.progress`（[可观测性](./observability#metrics-and-traces)）。单个聚合每条记录的时间大半是生产者的 `linger.ms`，Kafka 默认 5 毫秒，`wow.kafka.properties.linger.ms` 为节点的每个生产者设置它（[客户端设置](#client-settings)）。

### 创建主题 {#creating-topics}

启动时，节点按 `wow.kafka.ddl` 检查它的上下文拥有的主题；没有设置时它跟随 `wow.ddl`，存储和主题共用一个设置：

| `ddl` | 启动时 |
| --- | --- |
| `auto`（默认） | 节点先用日志的分区数、`wow.kafka.topics.replication-factor`、`wow.kafka.topics.min-insync-replicas` 和 `wow.kafka.topics.configs.*` 创建缺失的主题，然后校验。它从不修改已存在的主题。`wow.kafka.topics.configs.*` 会应用到 `auto` 创建的每一个主题（命令主题、回执主题与状态主题一并适用），因此包含 `compact` 的 `cleanup.policy` 会被拒绝（日志压缩会在不产生缺口的情况下丢弃同一个键更早的记录，破坏命令、回执、状态事件的连续交付与停放重试）。`min-insync-replicas` 小于 1 或高于 `replication-factor` 会拒绝启动：每一次等待全部副本的写入都会失败。在开发模式之外，把 `replication-factor` 或 `min-insync-replicas` 设得低于 2 同样会拒绝启动，除非显式开启 `wow.kafka.topics.allow-single-replica: true`。 |
| `validate` | 只要它的某个主题缺失、命令主题的分区数与日志不完全相同，或者回执主题或某个已发布状态主题的分区比日志少，节点就不启动。消息会列出每个这样的主题。以 `wow.ops.publish.enabled: true` 发布失败台账的服务，即使没有其他上下文调用它，也需要自己的命令主题，用于 ops 的 `wow.ledger.*` 操作；而在发布为 `auto`（默认）且节点不接收命令时，`validate` 不把该命令主题列入必需项，缺失时改为发出警告并在没有台账命令的情况下运行（检查它是否存在仍需对该主题的 `DESCRIBE` 权限，否则可设 `wow.ops.publish.enabled: false`）。它还会检查类路径上每个带有契约且会决策命令的对端上下文的命令主题——因为网关可能把请求转发给其中任意一个，而不只限于本节点主动发送的目标——且从不创建这些主题；当它的某个 Saga 可能向另一个上下文发送命令时（见上面的主题表），无论 Saga 是否处理这些命令的拒绝，它还需要自己的回执主题：没有处理函数接收的拒绝会停放 Saga 的聚合（[编写 Saga](../guide/sagas#handle-a-rejection)）。它不检查本上下文要写的回执主题：那些是给它发命令的上下文的主题，它的契约并不列出它们。 |
| `none` | 节点不创建也不校验它的主题：主题由别人管理。但接收某个上下文命令的节点，在该命令主题缺失或分区数与日志不同时仍拒绝启动；发布状态主题的节点，或 Saga 可能向另一个上下文发送命令的节点，在该状态主题或自己的回执主题缺失或分区比日志少时也拒绝启动。 |

开发和测试用 `auto`。生产环境中自己创建主题，并设置 `wow.ddl: validate`（或只设 `wow.kafka.ddl`），它在首次启动时就能发现缺失的主题。对 eShop 的 ordering 上下文：

```bash
kafka-topics --bootstrap-server kafka:9092 --create --topic wow.eshop-ordering.commands --partitions 64 --replication-factor 3 --config min.insync.replicas=2
kafka-topics --bootstrap-server kafka:9092 --create --topic wow.eshop-ordering.receipts --partitions 64 --replication-factor 3 --config min.insync.replicas=2
kafka-topics --bootstrap-server kafka:9092 --create --topic wow.eshop-ordering.order.state --partitions 64 --replication-factor 3 --config min.insync.replicas=2
```

节点从不因为读取或写入主题而顺带创建它：消费者设置了 `allow.auto.create.topics=false`，而 Kafka 生产者在首次写入某个主题前会通过 `describeTopics` 确认该主题已存在（若 broker 随后报告主题不存在或发送超时，会重新确认），主题缺失时直接失败而不是让 broker 自动创建。但其他外部客户端仍可能触发：开启 `auto.create.topics.enable`（Kafka 的默认值）时，任何触及不存在主题的客户端都会按 broker 的 `num.partitions` 创建它。在开发模式之外，节点启动时还会检查 broker 的 `auto.create.topics.enable`（需要集群上的 `DESCRIBE_CONFIGS` 权限；被拒时仅记一条 `WARN` 而不阻断启动），若为开启则发出警告。拥有命令主题、回执主题或已发布状态主题的服务遇到分区数不符会拒绝启动（若分区数不是合法的 Wow 2 的幂，报错会提示可能来自 `num.partitions`），只接收台账命令的服务则在没有台账命令的情况下运行并发出警告，而读取其他上下文已发布事件流的对端服务也会拒绝加入分区数不是合法 Wow 2 的幂的主题（保持加入中、节点未就绪，直到主题被扩容或重建为合法分区数）。请在 broker 上关闭它（`auto.create.topics.enable=false`），让 Wow 创建自己的主题（`ddl: auto`）或检查它们（`validate`）。与缺失的主题被等待不同，节点启动时 broker 的名字无法解析会让它停下：节点退出，指出这些主机和 `wow.kafka.bootstrap-servers`，由它的编排器重启它。注意 Apache Kafka 客户端自身仍会在启动时以 `INFO` 原样记录 `bootstrap.servers`（`ProducerConfig values:`、`ConsumerConfig values:`、`AdminClientConfig values:`），并在某一项 DNS 解析失败时以 `WARN` 记录该条目（`Couldn't resolve server … from bootstrap.servers`）；这些日志来自 `kafka-clients` 而非 Wow，因此切勿在 `wow.kafka.bootstrap-servers` 中放入凭据或用户信息（认证设置应通过 `wow.kafka.properties.*` 传入）。

## 持久性 {#durability}

上下文的命令主题、回执主题和已发布状态主题上已确认的记录，都必须挺过一个 broker 的丢失：否则已接收的命令会丢失、被拒命令的 `@OnRejected` 永远不会运行，或者读取发布流的一方会漏掉版本（发送方已经推进了自己的偏移量或检查点，不会再发一遍）。只有当主题的副本数和 `min.insync.replicas` 都至少为 2 时才成立。在开发模式之外（`wow.dev-profiles` 中的 profile——默认为 `dev` 和 `local`——均未激活时），只要配置会创建低于此要求的主题（`wow.kafka.topics.replication-factor` 或 `wow.kafka.topics.min-insync-replicas` 小于 2），或者节点上下文已存在的任一命令主题的副本数或 `min.insync.replicas` 小于 2，节点都会在启动时拒绝启动。若在非开发环境中刻意采用单副本部署，可显式设置 `wow.kafka.topics.allow-single-replica: true`，改为记录 `WARN` 警告并放行启动。在开发模式之外，对于上下文读取的已存在回执主题和发布的已存在状态主题，若副本数或 `min.insync.replicas` 小于 2，节点会在启动时记录指明该主题和这两个值的 `WARN` 警告而不拒绝启动（设置 `wow.kafka.topics.allow-single-replica: true` 时也照常警告）；调整时先提高副本数、再提高 `min.insync.replicas`，避免中途 `acks=all` 写入失败。在开发模式之外，启动还会拒绝任何 `cleanup.policy` 包含 `compact` 的已存在命令主题（不能用 `wow.kafka.topics.allow-single-replica` 放行），并对 `cleanup.policy` 包含 `compact` 的已存在回执主题和已发布状态主题记录 `WARN` 警告：请改用 `cleanup.policy=delete` 配合保留期。检查每个主题的 `min.insync.replicas` 和 `cleanup.policy` 会调用 `describeConfigs`，需要服务命令主题、回执主题和已发布状态主题上的 `DESCRIBE_CONFIGS` 权限：`READ` 和 `WRITE` 只蕴含 `DESCRIBE`，不包含 `DESCRIBE_CONFIGS`。节点会把命令主题与回执主题、已发布状态主题分开查询，并按主题逐个读取回执与状态主题的配置，因此在某一个回执或状态主题上缺少 `DESCRIBE_CONFIGS` 权限不会跳过对命令主题或其他可读回执与状态主题的检查。当 Kafka 拒绝 `describeConfigs` 调用时，节点会记录一条指明 `DESCRIBE_CONFIGS` 和被拒主题的 `WARN` 日志，并在不校验这些主题持久性的情况下继续运行。

无论 `wow.kafka.properties` 怎么设，生产者都是幂等的，并等待所有同步副本确认（`acks=all`）。在一次发送中，同一聚合的下一条消息要等前一条被确认后才交给 broker。被 Kafka 永久拒绝的消息，无论是客户端还是 broker 拒绝的，都不会被该聚合之后的消息越过：同一次发送中排在它之后的消息不会写入，这次发送失败。不同聚合的消息一起发送。

## 持久的命令摄入 {#durable-command-intake}

默认情况下，命令经集群通道路由到它的聚合的属主，`accepted` 只表示它通过了准入：运行中的节点会在界限内用同一个请求 ID 重试已回答 `accepted` 但失败的命令（退避期间不占用 lane，因此同一聚合的后续命令可能越过它执行），并把仍未恢复的以 `skipOnly` 停放在 `wow.commands.accepted` 下，而在这之前停止的节点仍会丢掉它。对于一旦被接收就不能丢的命令，例如异步摄入或吸收负载高峰，用 `wow.aggregates.[<context>.<aggregate>].routing: topic` 让它们的聚合类型经 Kafka 路由：

- 准入这种命令的节点把它写进上下文的命令主题，并等待 broker 确认。只等待 `accepted` 的请求在 broker 确认后以 202 返回；从此这条命令就是持久的。
- 聚合所在分区的属主从主题读取并执行它，所以一个聚合的命令保持顺序。更长的等待，例如 `snapshot`，照常继续。
- broker 在等待的超时时间内没有确认时，等待在 `accepted` 结束，结果为失败。节点连不上任何 broker、Kafka 客户端最多按它的 `max.block.ms` 扣住这次发送时（它还没有该主题的元数据，或缓冲区已满），等待也照样在这时结束；客户端连通后命令仍可能被写入，此后失败的发送会记入日志。节点同时在途的发往命令主题的发送至多 `wow.wait.max-registered` 个，不论其等待是否已结束，只等到 `accepted` 的计划也算在内；超过这个数，发往命令主题的命令会立即得到 `wow.command.busy` 答复，不会被发送，而不经过主题的命令照常执行。用同一个请求 ID 重试不会被决定两次。
- 接收端拒绝的命令，或什么都没改变的命令，不在日志里留下任何东西，所以该聚合在主题上的下一条命令要等到接收端的检查点存储到它之后：被拒的命令在崩溃或移交之后可能被再次读到之前，主题上没有命令提交，再次读到时它按被拒时的状态决定。经其他途径到达该聚合的提交不受约束：端口上对未经主题路由的类型的请求、服务的 Saga 或定时器在进程内派生的命令、来自另一个节点的转发；在这样的提交之后再次读到的命令，按它看到的状态决定，与再次发送的命令一样。为这样等待的命令，接收端立即保存检查点，即检查点存储的一次写入；这样的命令接连出现时，写入比 `wow.subscription.checkpoint-interval` 更频繁。分区里更早的命令仍在执行时（等待到期的命令，或正在重试的命令），等待会更久；检查点存储不可用期间，等待一直持续。其他聚合的命令不等待。

只有在边缘准入的命令才走这条路。Saga 或定时器发出的命令本来就是持久的，因为发送方会一直重试直到它提交。

有聚合类型经 Kafka 路由的上下文，无论 `wow.kafka.command-intake.enabled` 怎么设都会读取它的命令主题。否则，在应当执行其他上下文发来的命令的服务上，设置 `wow.kafka.command-intake.enabled: true`。ops 服务对停放聚合的操作也以同样方式到达，即服务命令主题上的 `wow.ledger.*` 命令。发布失败台账的服务在摄入关闭时也会自行读取它们：它只执行这些命令，越过其他命令，不发送回执也不触发等待，但会把每条越过的命令按 `wow.command.unhandled` 计入 `wow.command.refusals`，并按命令类型各记一条 `WARN`，写明发送方上下文（记录带回复地址时）和 `wow.kafka.command-intake.enabled`（[ops 服务与控制台](./ops-console)）。要让这些台账操作送达，它的命令主题必须存在且分区数与日志相同（在 `ddl: validate` 下，`wow.ops.publish.enabled: true` 时强制要求，`auto` 时缺失则告警；在主题创建或修好之前已启动的节点必须重启才会开始读取，且由于 `wow.ledger.commands` 从主题末尾开始，重启之前发出的操作需要重新发起）。

`wow.kafka.offset-gap` 同样约束摄入对自身命令主题和回执主题的读取，而不只针对读取其他上下文事件流的订阅。如果保留策略在摄入读到之前删除了命令主题或回执主题上位于摄入检查点之后的偏移量，默认的 `fail` 会让摄入停下，直到以 `wow.kafka.offset-gap: earliest` 重启服务，而 `earliest` 会跳过这些已删除的命令或回执（并把缺口计入 `wow.subscription.offset.gaps`）。请把命令主题和回执主题的保留时间设得长于摄入可能遇到的任何宕机或积压。

删除后重新创建的命令主题会丢掉它原有的内容：旧主题上摄入尚未取走的命令不会再执行。等待超过 `accepted` 的调用方会等到超时，用同一个请求 id 重试则会把它再发送一次，发到新主题。摄入按主题 id 分别保存检查点，与读取其他上下文事件流的订阅一样，所以不会从旧主题的偏移量开始读新主题；但节点只在摄入启动时读取一次主题 id。所以按这个顺序重新创建命令主题：

1. 停止向它发送命令，等摄入取走它里面的命令；或者接受摄入尚未取走的命令就此丢失。超出日志分区数的分区上的命令，摄入永远不会取走：增加过分区的主题，改按[恢复被扩容的命令主题](#recover-a-grown-command-topic)处理。
2. 删除主题并重新创建，分区数与日志相同。
3. 重启该服务的每一个节点。启动的节点从头取走新主题的每一条命令。

没有重启的节点仍记着旧主题的 id。通常它会点名拒绝对新主题的每次读取：每次尝试都在日志里留下一条告警，写明主题和它的两个 id，读取的重试次数用尽之后改记错误，并一直重试到节点重启，不取新主题的任何命令。不过 Kafka 按主题名称拉取正在进行的读取，所以有一种情况下节点会继续读下去：重新创建之后这次读取的第一次拉取，发现新分区已经到了读取所在的偏移量，而且此时读到的记录的 leader epoch 不低于前一条（更低的 epoch 会结束读取，之后如上拒绝；从未换过 leader 的主题两边都是 epoch 0）。此时节点从这个偏移量起取走新主题的命令，直到重启；这个偏移量之前的命令要到重启时才被取走，它已取走的命令届时会再取一次：已提交的命令凭请求 id 按重复的请求应答，未提交的则重新决策。

摄入的检查点在它自己的分组里，按主题 id 分开：`service` 为 `<service>`，`lease_group` 为 `intake:<context>`，`incarnation` 为 `<主题 id>`，订阅名为 `wow.commands`（只取账本命令的节点上为 `wow.ledger.commands`）。它们是命令主题的偏移量，所以与上下文的日志分组 `<context>` 分开保存，日志的每个订阅在那里保存它在日志中的位置；摄入仍在日志分组的租约下运行。启动时的告警写明摄入在旧主题上的检查点。它们不再被读取，也没有害处：留着它们。告警列为「none named」的（broker 当时没有给出主题 id 时保存的），是分组 `intake:<context>` 下不带代（`incarnation = ''`）的那些行，不给出主题 id 的源就把摄入的检查点保存在那里。broker 当时没有给出主题 id 时摄入保存的检查点不带代，在采纳或删除它们之前节点拒绝启动（[不带代的检查点](#checkpoints-of-no-incarnation)）；删除之后，命令摄入（`wow.commands`）会再次取走命令主题里仍保留的命令，其中已提交的每一条都按重复的请求应答，而只取台账命令的摄入（`wow.ledger.commands`）则改为从末尾开始——事后检查失败台账，把漏掉的运维操作（重试、跳过）再发一次。

## 读取其他上下文的事件流 {#reading-other-contexts-streams}

服务读取其他上下文的主题时不使用消费组。它的租约把主题的分区分配给它的节点，方式与分配日志的分区相同；偏移量保存在服务自己的检查点存储里，与它的其他检查点放在一起。每个节点、每个主题一个消费者，供给读取该主题的每个订阅。所以在 Kafka 里没有需要管理、重置或监控的消费组；订阅的位置就是它的检查点。

当分区里已经没有订阅或命令摄入要读取的那个偏移量时（被保留策略删除了），这就是一个**偏移量缺口**。`wow.kafka.offset-gap` 同时决定读取其他上下文主题的订阅，以及摄入读取自身命令主题与回执主题时接下来怎么办：

- `fail`（默认）：读取失败，订阅停在原处并记录错误；
- `earliest`：订阅从最早保留的偏移量接着读，跳过丢失的部分。

无论哪种，缺口都会记为一条错误，并计入指标 `wow.subscription.offset.gaps`；为它设置报警。每个主题的保留时间都要长于任何订阅可能落后的时间。

**第一次读不算缺口。** 从头读主题的订阅或摄入，在还没有检查点的分区上从最早保留的偏移量开始，不论 `wow.kafka.offset-gap` 怎么设：在那之前就被删除的记录，本来就轮不到它读。节点会报出它从哪里开始，每个分区一次：一条告警，写明主题、分区和偏移量（分区打开读取之前起点又往后移的，再告警一次），并计入指标 `wow.subscription.trimmed.starts`。从某个时刻开始的订阅，如果查找该时刻时停在最早保留的偏移量且该偏移量大于 0，或开始读取前保留策略越过了找到的偏移量，也以同样方式报出：该时刻之后写入的记录，可能在它读到之前就已被删除。这样建起来的投影缺少已被删除的内容；在摄入第一次读到之前就被删除的命令不会执行，尽管发送方得到过 `accepted`；被删除的回执也不会送到等它的处理函数。要让后来的读取方拿到更多，就把主题保留得更久。这个偏移量在读取任何记录之前就保存为订阅的检查点，首次读取以 `ReadPosition.First` 开始：若在开始读取之前（包括排队等待 `wow.subscription.max-catch-ups` 许可，默认 2 个，期间）保留策略继续后移，源会发出 `SourceGap` 推进检查点并告警而不计作偏移量缺口，收到首条信号后转为 `ReadPosition.Resume`。一旦开始读取，或在排队期间发生重启或分区移交（此时已能看到保存的检查点），读到之前被删除的都是缺口，服务在处理第一条记录之前就停下的也一样。读取方服务没有任何节点运行时给主题增加的分区，同样从偏移量 0 读起，不论订阅的起点怎么设：每个订阅已经读到几个分区，保存在分组 `topic-partitions:<topic>` 里，所以节点再次启动时知道哪些分区是后来增加的。在那之前被保留策略从中删除的内容是缺口，与节点运行时增加的分区一样。

所以新服务读取开头已被删除的主题时不需要 `earliest`，即使各分区排队等读时保留策略还在继续删除；在短保留期的长追赶中途重启、移交分区或打开后读取持续失败，且尚未读到第一条记录时，仍可能停在缺口。若服务跨重启追赶耗时超过保留期，调大该主题的保留（`retention.ms`，设了 `retention.bytes` 的也要调大）。曾为此留在 `earliest` 的，把它改回 `fail`：`earliest` 连真正的丢失也会越过。检查点早于最早保留偏移量的订阅，仍要靠它才能继续。

订阅在一个分区首次启动时，如果 broker 没有及时说出它从哪里开始（例如分区没有 leader），就一个检查点都不保存，与它一起在这个分区首次启动的其他订阅的也不保存，分区里什么都不读。从头开始的，等 10 秒；从末尾开始的，等到 Kafka 客户端的 `default.api.timeout.ms`，默认一分钟。之后节点照样持有这个分区，所以摄入取的命令所属的日志不必等到有答案；节点按 `wow.subscription.read-retry` 的退避继续询问。得到答案之前，节点按整次故障只记一次日志（首次失败一条 `WARN`，耗尽 `wow.subscription.read-retry.error-after-attempts` 后一条写明失败分区的 `ERROR`，其间记 `DEBUG`，恢复时一条 `INFO`），从第二次尝试失败起，`subscriptions` 健康项把它列在 `failing` 下（并计入 `wow.subscription.failing.partitions`），节点保持就绪。得到答案后，各订阅把起点存为检查点，自行开始读取：不需要重启，也不需要 `earliest`。只有命令主题在此期间被删除重建的摄入才需要重启：失败信息会写明。从某个时刻开始的，则在分区开始读取之后单独查找，不影响其他订阅；broker 使查找失败时，按 `wow.subscription.read-retry` 的退避重试，并在成功前将分区列在 `failing` 下。

**重新创建的主题与代（incarnation）。** 删除后以同一个名字重新创建的主题不是缺口，而是另一个主题：它的偏移量指向的是别的记录。订阅按主题 id（broker 为主题的每一次创建给出的 id）分别保存检查点，所以无论新主题里有多少条记录，都不会从旧主题的偏移量开始读新主题。读取该主题的节点在下一次查看新增分区时（`wow.kafka.topics.partition-refresh-interval`，默认 30 秒，不能关闭）跟上新主题：每个订阅按它的起点读取，读其他服务事件流的订阅从头读起，对旧主题里各聚合的记忆不再保留。在此之前，节点不在它上面放置任何读取：每次读取在放置时检查一次，不按记录逐条检查。

主题被删除时已在进行的读取，或在主题重新创建之前刚刚放置的读取，会按主题名继续向 broker 请求它的偏移量；一旦新分区比这个偏移量短（刚创建的主题就是这样），无论 `wow.kafka.offset-gap` 怎么设，这次读取即告结束，此后放置的每次读取都被拒绝。只有当新分区在重新创建后这次读取的第一次拉取时已经有了这个偏移量（比如节点卡住期间发布方写入了记录），读取才可能在新主题里继续下去。Kafka 不会把拉取到的记录属于哪个主题 id 告诉客户端，所以对分区的每次读取（节点共享的那次读取，以及第二次读取，比如正在追赶的订阅）都会比较它读到的记录的 leader epoch：同一分区的 epoch 沿偏移量只增不减，一旦某条记录的 epoch 低于它前一条，读取就作为缺口结束，并如上记录和计数，之后那一轮加入新主题。自创建以来换过 leader 的主题，epoch 高于新主题起始的 0；从未换过 leader 的主题（例如单 broker 上的主题）两边都是 0，它的读取会一直继续到那一轮。这期间读到的内容由旧主题的订阅处理，之后又在新主题里从起点再处理一次，所以不会丢失，至多有一个刷新间隔的内容被处理两次。在状态事件流上，这次读取可能先读到某个聚合较晚的版本、后读到较早的版本，版本检查会把它停放在旧主题下；订阅加入新主题之后，这个条目属于旧主题，什么也不拦下，跳过它即可。要避开这个窗口，就在删除并重新创建主题之前，停掉读取它的服务，或暂停它们的订阅；如果没有这样做，等读取方跟上新主题之后，跳过在旧主题下停放的条目。

主题重新创建之后才启动的节点以同样方式读新主题：已经读过该主题更早 incarnation 的 `JOIN` 订阅，即使另一个订阅已经先在新 incarnation 的某些分区上保存了检查点，也会在所有分区上从头读新主题（除非 `wow.subscriptions.[<context>.<name>].start` 明确覆盖），而新加入的 `JOIN` 订阅在已有其他订阅读过的分区上仍从末尾开始。两种情况都各在 worker 启动之前记一条告警，写明主题、两个 id，以及旧主题的检查点和它们的数量：这些检查点保留下来，不再读取，每次启动都会告警。它们没有害处：没有读取会从它们开始。留着它们：靠它们才知道某个 `JOIN` 订阅以前读过这个主题，没有它们，它可能从新主题的末尾开始。

告警列为「none named」的检查点（broker 当时没有给出主题 id 时保存的），是分组 `topic:<topic>` 下不带代（`incarnation = ''`）的那些行。旧主题在这些检查点之后的内容随主题一起，对它的订阅来说就丢失了。

**相对持久化检查点的 leader epoch 回退。** 当传输层上报 leader epoch 时，`wow_checkpoint` 中每个主题检查点还会持久化该订阅最后一条已完成记录的 broker leader epoch，检查点保存也不会向低于已存储 epoch 的值回退。在重启、分区移交或追赶读取期间——例如分区因 unclean leader 选举被截断，或者主题在相同 incarnation 或不带代检查点下被重建或恢复——只要检查点之后的记录携带的 leader epoch 低于该检查点持久化的 epoch（或 worker 已经观测到的 epoch），读取就会被 `LeaderEpochRegressionException` 拒绝：

```text
Subscription <subscription> of group <group> partition <partition> received sequence <sequence> at leader epoch <epoch>, below expected epoch <expected>: the topic was recreated or truncated across a leader change.
```

该记录不会被接纳，订阅停在它之前，节点保留租约并按退避无限重试该分区的读取：首次失败以 `WARN` 记下上述信息，耗尽 `wow.subscription.read-retry.error-after-attempts` 后记一条 `ERROR`（之后按最大退避以 `DEBUG` 持续重试），且该分区一直列在 `subscriptions` 健康项的 `failing` 下并计入 `wow.subscription.failing.partitions`，直到运维人员介入。恢复时，先核查该主题的历史以确认 leader epoch 回退的原因。然后停掉服务的全部节点，先导出这些行（[怎么做，怎样看出已经生效](#move-or-drop-a-checkpoint-by-hand)），再删除错误所写的订阅在所写分区上的检查点，主题 id 是它的分组末尾的那一个：

- **PostgreSQL：** `DELETE FROM wow_checkpoint WHERE service = '<service>' AND lease_group = 'topic:<topic>' AND incarnation = '<topic id>' AND subscription = '<subscription>' AND partition = <partition>`（摄入则将 `lease_group` 换为 `'intake:<context>'`）。
- **MongoDB：** `db.wow_checkpoint.deleteMany({ service: "<service>", lease_group: "topic:<topic>", incarnation: "<topic id>", subscription: "<subscription>", partition: <partition> })`（摄入则将 `lease_group` 换为 `"intake:<context>"`）。

分组末尾没有 id 的，`incarnation` 为 `''`。订阅随后在该分区上按没有检查点的订阅那样起步。为那次启动设置 `wow.subscriptions.[<context>.<name>].start`：`beginning` 重读这个分区，`end` 从它的末尾继续。

**停放条目与 unclean leader 选举。** 订阅在旧主题里停放的聚合不会挡住新主题里的任何记录：它的条目只能跳过，原因写明它指向的是先前那个主题的偏移量，跳过它也不会丢掉之后读到的任何内容。该聚合如果在新主题里再次失败，新的停放会替换那个条目，并记录一条告警，写明被替换的条目，并说明它在旧主题里拦下的内容已随那个主题而去；新的停放照常显示，按重试规格重试，也可以发起请求。主题订阅停放的条目显示在它所读 incarnation 的分组之下，按各部分给出：`service` 为 `<service>`，`group` 为 `topic:<topic>`，`incarnation` 为 `<主题 id>`，`/wow/ops/subscriptions`、`/wow/ops/parked` 与 webhook 都一样，`wow.subscription.parked.aggregates` 上则是它的 `wow.group` 与 `wow.incarnation`；订阅加入新的 incarnation 之后，它的所有条目（在旧 incarnation 里停放的也在内）都显示在新 incarnation 的分组之下。

`wow.kafka.offset-gap` 只决定早于分区最早保留偏移量的那种偏移量。当主题上报了代（incarnation）时，续读还会把持久化的 leader epoch 传给 Kafka 的 `seek`（KIP-320），因此因 unclean leader 选举（`unclean.leader.election.enable`）而被截断的分区——即便之后又长回并超过检查点偏移量——无论 `wow.kafka.offset-gap` 怎么设，都会仅让该分区以 `TruncatedPartitionException` 结束。`wow.kafka.offset-gap: earliest` 不会清除 `TruncatedPartitionException`；核查丢失或被重写的数据后，按上文 `LeaderEpochRegressionException` 相同的停服、导出、删除步骤移除 `wow_checkpoint` 中受影响分区的检查点行，并为那次启动将 `wow.subscriptions.[<context>.<name>].start` 设为 `beginning` 或 `end`。结束在读取偏移量之前的分区同样以 `OffsetGapException` 结束。停放重试同样要求停放时记下的精确偏移量仍在主题中：若被日志压缩、保留期或截断移走，重试会把该停放标为 `skipOnly`，而不是悄悄跳过被停放的记录。unclean 选举会丢弃 Kafka 已经确认过的记录，这超出了 Kafka 自身所保证的范围。读取主题 id 需要该主题的 `DESCRIBE` 权限，`READ` 已经包含它。

要恢复因保留期缺口而停下的订阅，设置 `wow.kafka.offset-gap: earliest` 并重启它的节点：读取发出 `SourceGap`，将检查点推进并保存到最早保留偏移量（即使分区已清空也是如此），然后从那里继续。跳过的区间对这个订阅来说就丢失了，并仍计入 `wow.subscription.offset.gaps`。之后把这个选项改回 `fail`，以保持严格的默认行为。如果这种丢失不可接受，而发布过的内容在别处仍然完整，就改为用一个新的订阅名重建。

主题里也可能有 Wow 读不了的记录：

- **这个版本读不了的信封**，例如更新的格式。它让自己的聚合停放，等运维处理；如果它的键没有指明聚合，就被跳过；两种情况都计入 `wow.subscription.undecodable.messages`。
- **根本不是信封的记录**，没有值的记录（tombstone）也在其内。说明有别的生产者在写这个主题，最可能是同一个 broker 上的 9.x 服务：它的状态主题名为 `wow.<context>.<aggregate>.state`，与发布的事件流默认的名字相同。这是主题用错了，所以不停放任何东西：读取这个分区会失败，分区上的订阅停在这条记录之前，按退避重试；该故障会写明主题、分区和偏移量记入日志（首次失败 `WARN`，耗尽 `wow.subscription.read-retry.error-after-attempts` 后一条 `ERROR`，其间 `DEBUG`），并列在 `subscriptions` 健康项的 `failing` 与 `wow.subscription.failing.partitions` 中。主题的其他分区照常读取。用 `wow.kafka.topics.prefix` 给 Wow 服务各自的主题（发布方和读取方的服务用同一个前缀），或者给它们单独的 broker，然后重启。

### 不带代的检查点 {#checkpoints-of-no-incarnation}

broker 当时没有给出主题 id 时保存的检查点不带代：即分组 `topic:<topic>` 下 `incarnation` 为 `''` 的行；对摄入而言，是分组 `intake:<context>` 下 `incarnation` 为 `''` 的行。没有什么能说明主题在它们保存之后是否重新创建过。所以只要一个主题的读取方留着这样的检查点、且对应的 `(subscription, partition)` 在该主题的任何 id 下都没有检查点（包括其他读取方或分区已有带代检查点的混合状态），节点就不启动它们：它在任何处理函数运行之前拒绝启动，写明每一个这样的分组，各自报错为 `Topic <topic> is its incarnation <id>, and <n> checkpoints of its subscriptions (<names>) are kept in group <group> under no incarnation, none under any incarnation of the topic`（若已有其他读取方或分区存在带代检查点，则说明 `with no checkpoint for those partitions under any incarnation of the topic`），接着是下文语句要填的服务和分组，以及盖章要填的代（即该 id），后面是出路。启动时读不到主题 id 或它的检查点的节点（`wow.kafka.ddl: none` 下 broker 或存储不可用）照常启动，在加入该主题时再判断：它扣住该主题的订阅，每次尝试都记下同样的拒绝，主题停在加入中、节点未就绪，直到运维处理。摄入则在它第一次读取时判断，那时它的拒绝会让节点启动失败。

主题还有第二个分组 `topic-partitions:<topic>`：每个订阅一行，在分区 0 上，`position` 是该订阅已经读到这个主题的几个分区。它不带代的行不会阻止启动，但与主题的检查点一起处理，所以针对主题的语句同时选中这两个分组。摄入没有这样的分组。

先停下服务的所有节点并导出这些行（[怎么做，怎样看出已经生效](#move-or-drop-a-checkpoint-by-hand)），再由运维对 `wow_checkpoint` 中的这些行在三条出路中选一条（按列选出：主题用 `service = '<service>' AND lease_group IN ('topic:<topic>', 'topic-partitions:<topic>') AND incarnation = ''`，摄入用 `lease_group = 'intake:<context>'`）：

1. **采纳它们**（前提是主题从未重新创建过，且读取方服务和其主题发布方的所有节点都在读取方追上之后正常停下）：用盖章语句把它们记成主题现在的 id 的检查点，每个订阅从那里接着读：
   - **PostgreSQL：** `UPDATE wow_checkpoint SET incarnation = '<topic id>' WHERE service = '<service>' AND lease_group IN ('topic:<topic>', 'topic-partitions:<topic>') AND incarnation = ''`（摄入则将 `lease_group` 换为 `'intake:<context>'`）。
   - **MongoDB：** `db.wow_checkpoint.updateMany({ service: "<service>", lease_group: { $in: ["topic:<topic>", "topic-partitions:<topic>"] }, incarnation: "" }, { $set: { incarnation: "<topic id>" } })`（摄入则将 `lease_group` 换为 `"intake:<context>"`）。

   某个订阅可能已经有这个主题 id 下某个分区的检查点。这时它没有 id 的那一行并不妨碍启动，而上面的语句会遇到唯一键：两个分组各自盖章，在条件里加上该分组在这个主题 id 下还没有行的那些 `subscription` 与 `partition`，其余的行保持原样。
2. **删除它们**，让每个订阅从它的起点读主题（读别的服务的流的 Saga 或 Reactor 从头读，每条记录再处理一遍，但已有别的订阅在主题 id 下留有检查点的分区从末尾读；命令摄入（`wow.commands`）读主题仍保留的命令；只取台账命令的摄入（`wow.ledger.commands`）则从主题末尾开始，因此事后要检查失败台账，把漏掉的运维操作（如重试、跳过）再发一次）：
   - **PostgreSQL：** `DELETE FROM wow_checkpoint WHERE service = '<service>' AND lease_group IN ('topic:<topic>', 'topic-partitions:<topic>') AND incarnation = ''`（摄入则将 `lease_group` 换为 `'intake:<context>'`）。
   - **MongoDB：** `db.wow_checkpoint.deleteMany({ service: "<service>", lease_group: { $in: ["topic:<topic>", "topic-partitions:<topic>"] }, incarnation: "" })`（摄入则将 `lease_group` 换为 `"intake:<context>"`）。
3. **删除并从末尾起读：** 删除这些行，并为那次启动设置 `wow.subscriptions.[<context>.<name>].start: end`，订阅从主题末尾读，它的检查点与末尾之间的内容不会被读到。

只要读取方留着的不带代检查点在主题的某个 id（当前的或更早的）下都已经覆盖，该主题就不会被拒绝，照上文读取。在有这项检查之前就已在本版本上启动过的服务，只要每个留有不带代检查点的读取方分区都已在某个主题 id 下留有检查点，也不会被拒绝：它在主题 id 下的检查点就是它读到的位置，从那里接着读。要改为从末尾读，就用新名字部署这个处理函数，并设 `start: end`（[改名与回卷](./ops-console#rename-and-rewind)）。

### 手工挪动或删除检查点 {#move-or-drop-a-checkpoint-by-hand}

谁也不要手工改写 Wow 的表：所有保证都以此为前提。这里只要一个条件写错，就会略过一段日志，或让 Saga 与 Reactor 重做一遍。但有四种情形会让订阅停住，又没有别的出路：[leader epoch 回退](#reading-other-contexts-streams)、[broker 日志截断（`TruncatedPartitionException`）](#reading-other-contexts-streams)、[检查点没有主题 id](#checkpoints-of-no-incarnation)、[日志恢复到了检查点之前](./backup#when-checkpoints-are-ahead-of-the-log)。文档只为这四种给出语句，到 10.1.0 有了取代它们的运维命令为止（[#8879](https://github.com/Ahoo-Wang/Wow/issues/8879)）。每一种都这样做：

1. **停下服务的所有节点。** 仍在运行的节点会用自己的位置盖掉你改的。
2. **导出该服务的检查点**，并保存好这个文件：别处没有记录每个订阅读到了哪里。PostgreSQL 上，在 `psql` 里执行 `\copy (SELECT * FROM wow_checkpoint WHERE service = '<service>') TO 'wow_checkpoint.csv' CSV HEADER`。MongoDB 上执行 `mongoexport --uri "<uri>" --db "<database>" --collection wow_checkpoint --query '{"service": "<service>"}' --out wow_checkpoint.json`。
3. **先用语句里的同一组条件查出这些行**，与错误所写的对照，再执行语句。它报出的行数应与查出的相同。
4. **启动节点。** 没有节点再拒绝启动或记下同样的错误，且 `GET /wow/ops/subscriptions`（[Ops 服务与控制台](./ops-console#without-the-ops-service)）里每个改过的订阅都在新的位置上、落后量在减少，就是生效了。`wow.subscription.backlog` 也显示落后量。

检查点被删掉的订阅，在该分区上按新订阅那样起步（[重放与回填](../concepts/subscriptions#replay-and-backfill)）。读别的上下文的流的 Saga 或 Reactor，如果服务的另一个订阅在该分区上有检查点，就从末尾开始。需要重读这些记录时，为那次启动设置 `wow.subscriptions.[<context>.<name>].start: beginning`。

## 客户端设置 {#client-settings}

`wow.kafka.properties.*` 把设置原样传给每个生产者和消费者，例如 `security.protocol` 和 SASL 设置、`client.id`、`linger.ms` 或 `batch.size`。除非由 `wow.kafka.properties.batch.size` 显式覆盖，Wow 将生产者的 `batch.size` 默认设为 `65536`（64 KiB，高于 Kafka 默认的 16 KiB），使批量的传输 Sink 写入能高效打包进 broker 分区批次。少数设置归 Wow 所有、不能覆盖，因为传输的保证建立在它们之上：`acks=all` 的幂等生产者、不使用消费组并固定经典消费者协议（`group.protocol=classic`，移除 `group.id` 与 `group.remote.assignor`）且不提交（`enable.auto.commit=false`）、不自行重置偏移量（`auto.offset.reset=none`）、只读已提交记录（`isolation.level=read_committed`，避免执行外部事务生产者已中止事务中的记录），以及读取时不创建主题（`allow.auto.create.topics=false`）。在 `wow.kafka.properties.*` 中设置 `partitioner.class`、`partitioner.ignore.keys=true` 或 `transactional.id` 会在启动时被拒绝：Wow 按日志分区器为每条记录显式指定分区（客户端分区器设置不会生效，因此直接拒绝而非静默忽略），且不运行 Kafka 事务。

`wow.kafka.*` 只接受 Kafka 传输声明的设置（[配置项](../reference/configuration)列出了它们），以及 `properties` 和 `topics.configs` 下的任意键；其他键会使启动失败，并指出该键。`topics.prefix`、`command-intake.enabled`、`ddl` 和 `topics.partition-refresh-interval` 是每个主题传输都有的设置，因此社区传输在它自己的类型下同样接受它们。
