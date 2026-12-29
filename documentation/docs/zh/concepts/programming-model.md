---
title: 决定与演化
description: 将业务“决定”与状态“演化”分离，如何彻底消除 ORM 样板代码、让单元测试瞬时运行，并让领域模型多年保持整洁。
---

# 决定与演化

在传统的分层服务里，业务规则往往和 ORM 实体、Repository Mock、数据库事务与 HTTP 控制器缠在一起。仅仅测试一条取款规则，就要起一个假数据库或加载整个 Spring 容器；每次重构都可能不小心破坏隐藏的副作用。

Wow 把领域模型还原为纯粹的 Kotlin 类和函数。你只需编写业务规则，编译器在构建期完成全部绑定——运行时零反射，领域代码零基础设施依赖。

## 五类函数 {#five-kinds-of-function}

Wow 中的所有领域逻辑都清晰归入以下五类角色之一：

| 函数 | 输入 | 返回 | 能否做 I/O | 失败时 |
| --- | --- | --- | --- | --- |
| **决定（Decide）** | 当前状态 + 命令 | 事件、无变化或拒绝 | 能（经构建期绑定的领域服务） | 命令失败或被拒；除拒绝所带事件外不写入任何内容 |
| **演化（Evolve）** | 状态 + 单个事件 | 无（原地修改）或返回新状态 | **不能** | 属于模型缺陷，立即失败 |
| **投影（Project）** | 已提交事件流 + 新状态 | 无 | 能（保证写入幂等） | 在该投影中仅停放此聚合 |
| **反应（React）** | 已提交事件流 + 新状态 | 无 | 能（保证副作用幂等） | 在该反应器中仅停放此聚合 |
| **Saga** | 已提交事件流 + 新状态 | 要派生的命令 | 能 | 停放此聚合（除非声明了拒绝处理） |

**决定**与**演化**属于聚合；**投影**、**反应**与 **Saga** 属于订阅事件日志的处理器（见[订阅、失败与重放](./subscriptions)）。

## 先决定，再演化 {#decide-then-evolve}

Wow 将**决定**与**演化**拆开，因为它们回答两个截然不同的问题：

```mermaid
flowchart LR
    CMD[命令] --> DECIDE[决定 Decide<br/>校验规则 · 可做 I/O]
    STATE[(当前状态)] --> DECIDE
    DECIDE -->|拒绝| REJ[结构化拒绝<br/>HTTP Problem + 错误码]
    DECIDE -->|无变化| NOOP[已接受 · 不追加]
    DECIDE -->|产出事件| EVOLVE[演化 Evolve<br/>纯计算 · 禁止 I/O]
    STATE --> EVOLVE
    EVOLVE --> NEW[(新状态)]
    DECIDE -->|产出事件| LOG[(追加到事件日志)]
```

- **决定**回答：“基于现在的事实，应当发生什么？”所有业务规则都集中在这里。决定只返回三种值之一——**事件**、**无变化**，或**拒绝**（配合 `@ErrorCode` 自动写入 Manifest 并映射到 HTTP 状态码）。
- **演化**回答：“既然发生了这个事件，最新状态是什么？”历史事件会被永久保存并随时重放，因此演化必须严格纯粹：不做 I/O、不读时钟、不依赖外部服务。

看一个来自快速开始银行账户的真实例子——一条决定函数与对应的纯演化函数：

<!-- sample: examples/quickstart/src/main/kotlin/me/ahoo/wow/example/quickstart/Account.kt#withdraw -->

```kotlin
fun onCommand(command: Withdraw): Withdrawn {
    if (command.amount > state.balance) {
        reject(Rejections.INSUFFICIENT_BALANCE, "The balance is ${state.balance}.")
    }
    return Withdrawn(command.amount)
}
```

```kotlin
fun onSourcing(event: Withdrawn) {
    balance -= event.amount
}
```

因为模型只使用“事件、命令、状态”这三种业务语言，单元测试无需数据库、无需 Mock、也无需启动服务：

<!-- sample: examples/quickstart/src/test/kotlin/me/ahoo/wow/example/quickstart/AccountSpec.kt#withdraw -->

```kotlin
@Test
fun `a withdrawal the balance does not cover is rejected`() = aggregateSpec(model, id = "alice") {
    given(AccountOpened("Alice"), Deposited(100))
    whenCommand(Withdraw(150)) { expectRejected(Account.Rejections.INSUFFICIENT_BALANCE) }
    whenCommand(Withdraw(30)) {
        expectEvents(Withdrawn(30))
        expectState { balance.assert().isEqualTo(70) }
    }
}
```

聚合上没有吞异常的通用错误处理函数：业务拒绝就是决定函数里的显式分支，而下游失败后的业务补偿属于 [Saga](../guide/sagas)。

## 决定能触及什么 {#what-decide-can-reach}

决定函数只能通过内核可控的方式接触外界：

- **领域服务**：直接作为命令函数的参数声明。编译器在构建模型时绑定一次，每条命令零反射、零容器查找。
- **决定作用域（Decide Scope）**：用于在一次决定中跨聚合预留[唯一键](../guide/unique-keys)、登记追加失败时的补偿逻辑、[安排定时命令](../guide/scheduling)，或向调用方附带额外返回值。
- **命令**：既可以只接收纯业务命令体，也可以接收准入后的完整命令，读取聚合引用、调用方作用域和请求事实。

租户、所有者、空间与操作人绝不从命令体读取——准入阶段会在进入决定之前统一确定它们（以及来自路由路径、`@AggregateId` 属性或自动生成的目标聚合 ID；见[身份、租户与访问](./identity)）。

### after 钩子 {#after-hooks}

after 钩子在命令函数之后、基于同一状态执行，可向同一次原子提交继续追加事件。只要钩子失败，整条命令就会回滚，不写入任何数据。适合为一组命令统一追加公共领域事件。

### 生命周期命令 {#lifecycle-commands}

每个聚合无需写代码，默认即处理最多四条内置生命周期命令（`@AggregateRoot(lifecycle)`）：**删除**、**恢复**、**转移所有者**（所有者固定时如 `TENANT` 归属或 `idSource = OWNER` 自动省略）与**转移空间**，同时支持快照重建与 Saga 驱动的定时管理等系统命令。它们的决定与元数据演化由内核提供，并自动体现在快照中。

## 可变与不可变状态同样安全 {#safe-mutable-or-immutable-state}

演化函数既可以原地修改状态字段（默认写法，减少对象分配开销），也可以返回新的不可变状态。可变状态依然绝对安全，因为内核为你兜底了三条保证：

1. **失败绝不污染缓存**：每次尝试前从缓存取出状态实例，只有追加成功后才放回；失败则直接丢弃实例。
2. **单聚合串行执行**：每个聚合拥有独立车道，命令按到达顺序逐条执行，不存在并发修改。
3. **版本视图稳定不可变**：提交时内核将状态序列化一次，快照与所有订阅拿到的都是这份定格视图，而非内存中的活对象。

切记只在演化函数里修改状态，不要在决定函数或 after 钩子中直接改动字段——测试 DSL 会自动检测并拦截此类违规。

## 编译期绑定与调用形态 {#compile-time-binding-and-call-shapes}

服务的领域模型使用 Kotlin 注解编写。KSP 编译器在构建期校验模型合法性、生成零反射的绑定代码（`ModelProvider`），并产出 [Manifest](./contract)。（针对内核嵌入与独立单元测试，`wow-kernel` 也提供无需 KSP 的 Kotlin Decider DSL：`aggregate(...)`。）

为了让纯内存决策不承担协程调度开销，编译器在构建期根据函数签名静态选定调用形态：

| 形态 | 函数签名 | 运行时执行方式 |
| --- | --- | --- |
| **普通** | 普通函数 | 在聚合车道上直接内联调用，零挂起、零线程切换 |
| **挂起** | `suspend` | 在当前协程内运行，仅遇到真实 I/O 时才让出线程 |
| **Reactor** | 返回 `Mono` / `Flux` / `Publisher` | 通过 Reactor 适配模块桥接执行 |

若普通函数内包含阻塞 I/O（例如使用 JDBC 写入的投影），请标注 `@Blocking`，运行时会将其派发到虚拟线程，避免阻塞同线程上的其他聚合。

## 事件随时间变化 {#events-change-over-time}

事件日志永久保存，而业务代码不断演进，因此 Wow 将事件演进纳入编译期契约：

- **稳定名称**：事件按逻辑名（`context.aggregate.EventName`）存储，而非 Kotlin 包名或类名。调整包路径不影响历史数据；重命名类时用 `@Name` 固定存储名，历史旧名可通过 `@Alias` 继续读取。
- **修订号与升级链**：事件结构变化时提升修订号，并提供从上一修订号到新修订号的升级函数。编译器确保从修订号 1 到当前版本链条完整无缺口。
- **退役事件**：不再使用的历史事件类型可在聚合上声明为退役，重放与订阅将安全跳过它们。

## 延伸阅读 {#go-deeper}

- 动手编写聚合：[编写聚合](../guide/aggregates)
- 定义结构化业务错误码：[拒绝与错误码](../guide/rejections)
- 安全演进事件与状态：[演进事件](../guide/event-evolution)
- 零基础设施测试领域代码：[测试领域代码](../guide/testing)
- 查阅完整注解清单与载荷序列化规范：[注解](../reference/annotations)、[Schema 与序列化](../reference/schema-and-serialization)
