# 类型化消费者读发布事件的旧 revision

日期：2026-12-20。基线：`origin/main` `01f32015aa`（`10.0.0-rc.32` 之后）。状态：已采纳（用户 2026-12-20 批准，含 §9 的四点），待实施。决定：[D635](decisions.md)（改 D621 ①）。议题：#7644，承 #7604。上位文档：[01 领域编程模型](01-programming-model.md) §8、[04 订阅与等待](04-subscriptions.md)、[08 数据协议](08-data-protocols.md)。

范围：另一个上下文的类型化处理函数（`E` 或 `StateTypedEvent<S, E>`）读发布流里低于其契约 revision 的事件。不在范围内：高于契约的 revision（§4.3）、记录所带状态的旧形状（§7）、由 Manifest 生成的消费者（§6.3）。

## 1. 现状与缺口

发布流的一条记录按**发布它的节点**当时的 revision 写出，此后不再改写。消费者一侧由 `PeerEvents` 决定怎么读：revision 与契约相等才解码为 api 的类，否则是 `PublishedEvent`；类型化处理函数遇到它所取的事件而 revision 不等，则整个提交失败、重试、停放（#7604 的方案 A）。于是：

| 次序 | 今天 | 本设计之后 |
| --- | --- | --- |
| 生产者先升级 | 新记录停放；消费者换上新契约后重试即交付 | 不变 |
| 消费者先升级 | 旧记录**永久**停放，重试无用 | 交付，不停放 |
| 在新契约上从头读主题（新消费者、重建投影） | 每个聚合停在第一条旧记录，**永久** | 交付，不停放 |

服务读自己的日志没有这个问题：它有模型里的 `@Upgrade` 链。缺的只是让同一条链到达消费者。

## 2. 决定摘要

1. **随契约走的升级函数写在事件类自己身上**：Kotlin 事件类的 `companion object`（`object` 事件则是它自己），Java 事件类的静态方法。事件类在 api 模块，函数便随 api 的 jar 到达消费者，不需要索引、不需要 api 模块跑 KSP。
2. **生产者与消费者用同一个函数**。生产者的模型从同一处绑定它，不存在两份。
3. **消费者的编译器绑定，运行时执行**：编译器把处理函数所取事件类的链写进生成的 `ProcessorBinding`，`PeerEvents` 在解码前执行。运行时不反射查找函数。
4. **主题、日志、快照、命令、REST、OpenAPI、Manifest 与 `contract.json` 一个字节都不变**（§5）。
5. **门禁守住“最早可读的 revision 只降不升”**，并在报告里写明由 Manifest 生成的消费者不受支持（§6）。

## 3. 什么移到哪个模块

```kotlin
// ordering-api：与事件类在一起
@Revision(2)
data class OrderShipped(val orderId: String, val carrier: String) {
    companion object {
        @Upgrade(event = OrderShipped::class, from = 1)
        fun carrierUnknown(node: ObjectNode): ObjectNode = node.put("carrier", "unknown")
    }
}
```

- `@Upgrade` 仍在 `wow-api`，签名不变。函数所需的 `tools.jackson.databind` 已是 `wow-api` 的 `api` 依赖（D362），所以**没有新依赖**。
- 领域模块的编译器对每个事件多读一处：事件类自身（类路径上的也读）所带的 `@Upgrade`，与本模块内的合成一条链。今天它“不读依赖里的 `@Upgrade`”，报错文案随之改写，指向伴生对象。

### 3.1 对生产者源码的影响

**没有源码被破坏。** 写在领域模块里的 `@Upgrade` 照旧编译、照旧升级服务自己的日志；它只是不随契约走，其事件的旧 revision 在消费者处如今天一样停放。要让消费者读旧 revision，生产者把函数从领域模块移到事件类的伴生对象，是一次剪切粘贴；两处同时留着是“同一 revision 两个升级”，编译错误，与今天的重复规则一致。

链可以只有一段随契约走：`1→2` 留在领域模块、`2→3` 在伴生对象里时，消费者读 2 和 3，revision 1 仍停放。消费者所用的是**以当前 revision 结尾的最长连续段**，其起点记为“最早可读的 revision”，下称**下限**；没有随行函数时，下限就是当前 revision。

新增的编译错误，都只针对写在事件类身上、今天在依赖里不起作用的函数：

| 情形 | 裁定 |
| --- | --- |
| 依赖中事件类伴生对象的 `@Upgrade` 是 `internal` 或 `private` | 错误：另一个模块的生成代码调用它 |
| 伴生对象里的 `@Upgrade(event = X)` 写在依赖中的另一个事件 `Y` 身上 | 错误：放到 `X` 的伴生对象 |
| 签名、断档、重复、越界 | 沿用现有规则 |

本仓库内的生产者只有 `view-store` 用到（`ViewUpgrades`，事件在 `view-store-api`），在第一个 PR 里移过去，文档 `event-evolution` 的示例随之改。

### 3.2 写随行升级函数的规则

消费者那里的输入是**发布出去的**正文，不是存储的正文，两者有三点不同。文档把它们写成规则：

- **脱敏后的值**：`@Sensitive` 的值已是掩码，只写（write-only）属性已被删去。升级函数不得依赖这些值，也不得在它们缺失时抛出。它若从敏感值推导新字段，生产者先升级后脱敏、消费者先脱敏后升级，结果会不同。测试 DSL 为此给生产者一项检查：对一条旧记录，先脱敏再升级，须与先升级再脱敏得到同一正文（§8 的第二个 PR）。
- **公开**：函数成为 api 的公共表面。改它的含义，就改了消费者对旧记录的读法，直到消费者换 jar 才生效。
- **纯函数**：与今天相同。抛出则该聚合在该订阅停放，原因里写事件名、起始 revision 与函数所在的类，不写值。

新标 `@Sensitive` 的字段，其旧记录在主题里本来就是明文；升级不加掩码，因为消费者早已能读到那条记录。这不变坏，也不变好。

## 4. 消费者一侧

### 4.1 编译器绑定什么

对每个读另一上下文、按类型取事件的处理函数，编译器列出 `E` 的具体类：`E` 自身，或密封类型的全部具体子类（`concreteClasses` 已能读库里的类）。每个类读 `@Revision` 与随行的 `@Upgrade`，把连续段写进生成代码：

```kotlin
ProcessorBinding.project<Any>(…) { … }
    .upgrading(OrderShipped::class.java, revision = 2, mapOf(1 to EventUpgrade { OrderShipped.carrierUnknown(it as ObjectNode) }))
```

`upgrading` 是 `ProcessorBinding` 的新增成员，返回副本，与现有的 `reading` 同形；各工厂方法的签名不动，所以 `kernel` 的 ABI 只增不改。手写绑定也可调用它。共享有序 Saga 的各成员合并成一份。

`E` 是未密封的接口或抽象类时，编译器列不出它的实现，不绑定任何链，旧 revision 照旧停放；文档写明把它声明为 `sealed`。

### 4.2 运行时怎么读

一个提交仍然**在任何调用之前整体判定一次**（#7604 的规则保留）：处理函数所取的每个事件，revision 等于契约的、或低于契约且不低于下限的，可读；否则抛 `PeerRevisionException`。可读的旧事件：

1. **先复制正文的树**。同一条记录会被多个订阅、多次重试读到，而升级函数通常就地改 `ObjectNode`；不复制，第二次就在升级过的树上再升一次。
2. 从其 revision 起逐级执行到契约的 revision。
3. 写成文本再绑定到类，与 `EventCodec.decode` 读自己日志的旧记录相同，数字保持精确。

链只在其终点等于契约声明的 revision 时使用；两者不等（类的 jar 与契约的 jar 不是同一版）按今天的规则停放。改名（`@Alias`）不需要另做：旧名先按契约找到事件，链按类取。

**取整个流的处理函数（`StateEvent<S>`）不变**：旧 revision 仍是 `PublishedEvent`。这是 #7604 定下的“有意读任何 revision”的方式，已有代码按它分支；悄悄改成类型化的值会让那些分支不再执行。

### 4.3 逐步走一遍

**消费者先升级**（契约 1 → 2，生产者仍在 1）：

1. 生产者发布 api 的新版，`OrderShipped` 为 revision 2，伴生对象带 `1→2`；生产者的服务尚未部署。
2. 消费者用新 api 编译，绑定链 `{1}`，部署。
3. 生产者的旧节点继续发布 revision 1：消费者升级到 2，处理函数收到当前的类。
4. 生产者滚动升级，主题里 1 与 2 交错：1 走链，2 直接解码。旧节点读不了 revision 2 的提交，按今天的规则停放自己的 Sink 条目，交给新节点。
5. 升级完成，全程没有停放。消费者若回滚到旧契约，则 revision 2 的记录停放，重新升级后重试即交付，与今天的“生产者先”相同。

所以升级页推荐的次序由“生产者先”改为**消费者先**；“生产者先”仍然无损，只是中途停放。

**在新契约上从头读主题**（重建投影，或新消费者）：

1. 订阅从主题保留的最早位置读起。
2. 每条旧记录按自己的 revision 走剩下的几步，聚合内次序不变，不停放。
3. 读到当前的记录后不再有额外开销。每条旧记录的开销是一次树复制、若干次升级、一次写文本与绑定；不读存储，不调远端。

**已经停放的条目**：消费者换上带随行链的契约后，重试 #7604 留下的旧 revision 条目即可交付，不必跳过。执行标识取自提交（`ref@version`）而非 revision，所以 Saga 派生命令的 ID 不变。

**高于契约的 revision** 仍停放，等消费者换契约：旧的 jar 里没有新 revision 的任何知识。

## 5. 存储与传输：不变，以及为何可以确定

| 面 | 为何不变 |
| --- | --- |
| 主题上的记录 | 由生产者的 `SinkSubscription` 写出，本设计不碰生产者的发布路径；升级发生在消费者内存里的副本上 |
| 事件日志、快照、检查点、停放台账的结构 | 读写它们的代码不动。停放条目的原因文字对“低于下限”这一种换说法（今天说“没有更新的契约能读”，这句话不再成立），结构不变 |
| REST、OpenAPI、命令与集群协议 | 不涉及 |
| Manifest、`contract.json` | 不加字段。消费者所需的一切在 api 的类里：`@Revision` 与 `@Upgrade` 都保留到运行时 |

实施时以测试守住：版本矩阵（#7611、#7643）的发布方不改，OpenAPI 快照、Manifest 的 JSON Schema 与其发布副本在三个 PR 里都不得有差异。

**考虑过并放弃：在 Manifest 的事件上加 `upgradesFrom`。** 它让门禁与消费者都能从契约读到下限，接线较少。但 Manifest 由 `GET /wow/manifest` 提供，也是 OpenAPI 的组件，加字段就是改 REST 结构；而消费者的编译器本来就看得到类，多出的信息只有门禁用，放进基线即可。声明式升级（§7）需要进契约，到那时再加。

## 6. 门禁

### 6.1 下限从哪来

编译器在 Manifest 片段旁写一份资源（`META-INF/wow/event-upgrades/<module>.json`），列出本模块中**类来自依赖**的每个事件的下限（`shop.order.OrderShipped` → 1），没有随行函数的下限就是当前修订号；类由本模块编译的事件不列，没有则不写文件。`generateWowManifestFragment` 把它与补全的片段放在一起，`checkWowManifest` 从服务合并 Manifest 所用的类路径收集。基线在 Manifest 之外记一个 `eventUpgrades` 键，只记低于修订号的下限，与现有的 `eventTombstones`、`storedCommands` 同样处理：没有条目就不写。所以没有采用随行升级的服务，基线文件不变。

实施时的修正（第三个 PR 的读者发现）：最初只列有随行函数的事件，门禁便把没列出的事件一律按“下限即修订号”判，单模块服务（事件类由自己编译，没有其他上下文的类型化消费者）提高任何发布事件的修订号都会被拒绝；服务模块自己的资源也不在门禁的类路径上。现在只判资源列出的事件，资源随补全的片段进入类路径。

### 6.2 拒绝什么

只看有发布流的聚合，只有一条规则：**事件的下限不得高于基线的下限**。违反即 `BREAKING`：同一兼容线内失败，下一个主版本或首个正式版之前的预发布版放行，与其他破坏相同，现有的出口（`-Pwow.manifest.allowBreaking`）保留。

| 变化 | 今天 | 之后 |
| --- | --- | --- |
| revision 1 → 2，`1→2` 随行 | 通过 | 通过 |
| revision 1 → 2，`1→2` 留在领域模块 | 通过 | 拒绝，指明把哪个函数移到哪个事件的伴生对象 |
| revision 2（下限 2）→ 3，`2→3` 随行 | 通过 | 通过，下限仍是 2 |
| revision 不变，随行函数被删或移回领域模块 | 通过 | 拒绝：先前能读的历史不再可读 |
| 事件与基线相同 | 通过 | 通过，无论有没有随行函数 |
| 聚合不发布流 | 通过 | 通过 |

链自身的完整（从 1 到当前无断档、无重复）仍由生产者的编译器保证，门禁不重复。第二行拒绝的是门禁今天放过的一种**变化**，不是未改动的源码，按兼容性级别记为 `compat: behaviour`。

删字段、改类型仍判为破坏，不因随行升级而放宽：状态轨迹、事件查询的客户端和由 Manifest 生成的消费者只读当前 revision 的形状。

### 6.3 报告什么

由 Manifest 生成的消费者在 10.0 不支持读旧 revision。门禁无法知道有没有这样的消费者，所以不拒绝，而是在 `build/wow/manifest-compatibility.txt` 里、有发布流的事件升 revision 那一行写全：

```text
ADDITIVE contexts[shop].aggregates[order].events[OrderShipped].revision: revision raised from 1 to 2. A typed
consumer on the JVM with this api reads its records from revision 1 on. A consumer generated from the Manifest reads
revision 2 alone.
```

现状核对：TypeScript 生成器与 `<Context>Contract` 都不生成读主题的处理函数，后者不生成事件类；没有 api 类的 JVM 消费者得到的一律是 `PublishedEvent`。所以这一条今天没有人因此变坏，它是对以后的生成器的边界说明。

## 7. 留给 10.x

- **声明式升级**：把改名、默认值、移动等步骤写成数据放进契约，由任何语言执行，使由 Manifest 生成的消费者也能读旧 revision。它改变契约所含的内容，需要自己的决定。
- **状态的旧形状**：记录所带的状态按发布时的形状解码，升级链只管事件。处理函数不读 `state` 就不受影响（状态在首次读取时才解码）；读了而形状不合，仍如今天停放。
- **消费者测试 DSL 里的旧 revision 记录**：函数由生产者的测试覆盖（`givenRecords` 与 §3.2 的脱敏检查），消费者一侧暂无入口。
- **未密封的事件父类型**的链绑定。

## 8. 拆分与次序

三个高风险 PR，依次合入；每个单独合入时都不使任何东西比 `main` 差。

| PR | 内容 | 失败在前的测试 |
| --- | --- | --- |
| 1. 编译器：事件类自带的升级函数 | 领域模块绑定类路径上事件类的随行 `@Upgrade`；§3.1 的错误；`@Upgrade`、`@Revision` 的文档；移动 `ViewUpgrades` | 事件在依赖里、升级在其伴生对象里的模块今天编译失败（“has no @Upgrade”） |
| 2. 消费者：绑定与执行 | `ProcessorBinding.upgrading`、生成代码、`PeerEvents`、停放原因；测试 DSL 中生产者一侧的检查：随行升级对旧记录的发布形式（脱敏、删去只写属性）所得，等于对升级后的存储形式脱敏；升级页的“把已有的升级移到事件的伴生对象”一节；`published-streams`、`event-evolution`、`upgrades`、`troubleshooting` 中英文页与技能文档 | 矩阵 `revision`、`rename-and-revision`、`sensitive-added` 三行在 `consumer-first`、`rolling-consumer-n1`、`from-beginning` 三列由 `PARKS_FOR_GOOD` 变为 `DELIVERED`；另有重试与两个订阅读同一条记录、提交内两种 revision、部分链、升级函数抛出 |
| 3. 门禁 | 下限资源、基线键、§6.2 的规则、§6.3 的报告；`manifest` 中英文页 | §6.2 的表，第二、四行在 `main` 上通过 |

次序的理由：2 需要 1 的读法；3 在 2 之前会要求生产者做一件尚无效果的事。#7644 由第三个 PR 关闭。

待第一个 PR 的首个提交证实的假设：KSP 能从类路径的类读出伴生对象函数上 `@Upgrade` 的两个参数。编译器今天已从类路径的类读 `@Revision` 与 `@Name`，也已列出伴生对象的声明；若函数注解读不出，退路是由 api 模块声明函数的清单，届时先改本文再写代码。

## 9. 已批准的几点

1. 随行升级函数的家是事件类的伴生对象（或 Java 静态方法），不是 api 模块里的任意顶层函数。
2. 取整个流的处理函数维持得到 `PublishedEvent`。
3. 门禁**拒绝**有发布流的事件升 revision 而升级函数不随行（§6.2 第二行），而不仅是报告。
4. 升级页推荐的次序改为消费者先。
