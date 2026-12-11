---
title: 用 Java 编写领域
description: 用 Java 编写命令、事件、聚合和拒绝错误码，由同一个编译器构建，用 Kotlin 测试 DSL 测试；以及 Java 目前还做不到的事。
outline: deep
---

# 用 Java 编写领域

Wow 编译器读取 Java 源码就像读取 Kotlin 源码一样：同样的注解、同样的生成模型、同样的 Manifest。领域模块可以用 Java 写、用 Kotlin 写，或者两者混用。本页用 Java 写一个小的账户聚合，并列出 Java 目前还做不到的事。它就是仓库里的 Java 冒烟测试 `examples/java-smoke`，每次改动构建都会编译并测试它。

## 准备模块 {#set-up-the-module}

Java 领域模块和 Kotlin 领域模块一样，应用 Kotlin JVM 插件 `kotlin("jvm")` 和 Gradle 插件 `me.ahoo.wow`：KSP 在 Kotlin 编译中处理模块的 Java 源码，它生成的模型是 Kotlin 代码。没有 Kotlin JVM 插件的模块，插件会配置失败，并指出修正方法。冒烟测试作为 Wow 自己构建中的一个项目，也是这样应用的。

## 命令与事件 {#commands-and-events}

命令和事件是 Java record。`@Summary` 在 Manifest 中为它们写说明：

<!-- sample: examples/java-smoke/src/main/java/me/ahoo/wow/example/java/Withdraw.java -->

```java
package me.ahoo.wow.example.java;

import me.ahoo.wow.api.annotation.Summary;

/** Withdraw money. */
@Summary("Withdraw money")
public record Withdraw(long amount) {
}
```

## 聚合 {#the-aggregate}

根是一个标注了 `@AggregateRoot` 的类，带一个接收其状态的构造函数。它的命令函数是普通的 public 方法，按注解或按名字 `onCommand` 找到：

<!-- sample: examples/java-smoke/src/main/java/me/ahoo/wow/example/java/Account.java -->

```java
package me.ahoo.wow.example.java;

import me.ahoo.wow.api.annotation.AggregateRoot;
import me.ahoo.wow.api.decide.RejectedException;
import me.ahoo.wow.api.decide.Rejection;

/**
 * An aggregate root written in Java. Its decide functions are plain Java methods: they return the event they
 * produce, and reject a command by throwing a {@link RejectedException} of a {@link Rejection}. A Java decide function cannot call the {@code suspend} functions of the API,
 * such as {@code DecideScope.reserve}, and the test DSL is Kotlin, so the tests of a Java domain are Kotlin.
 */
@AggregateRoot
public class Account {
    private final AccountState state;

    public Account(AccountState state) {
        this.state = state;
    }

    public AccountOpened onCommand(OpenAccount command) {
        return new AccountOpened(command.owner());
    }

    public AccountRenamed onCommand(RenameAccount command) {
        return new AccountRenamed(command.owner());
    }

    public Deposited onCommand(Deposit command) {
        requirePositive(command.amount());
        return new Deposited(command.amount());
    }

    public Withdrawn onCommand(Withdraw command) {
        requirePositive(command.amount());
        if (command.amount() > state.getBalance()) {
            throw new RejectedException(
                Rejection.of(AccountRejections.INSUFFICIENT_BALANCE, "The balance is " + state.getBalance() + ".")
            );
        }
        return new Withdrawn(command.amount());
    }

    private static void requirePositive(long amount) {
        if (amount <= 0) {
            throw new RejectedException(Rejection.of(AccountRejections.INVALID_AMOUNT, amount + " is not positive."));
        }
    }
}
```

- 方法返回它的事件，或返回 `null` 表示不做改变，通过抛出 `new RejectedException(Rejection.of(code, message))` 拒绝。返回类型无法指明事件时，返回一个用静态方法 `Decision.events(...)` 和 `Decision.reject(code, message)` 构建的 `Decision`；`Decision.NoOp.INSTANCE` 什么都不改变。返回类型是接口或抽象类、又不是密封的，会导致编译错误，因为它没有指明事件。
- 返回 `Decision` 的方法要在 `@OnCommand(produces = ...)` 中指明它的事件，与 Kotlin 一样。
- 方法可以在命令之后接收领域服务和 `DecideScope`，也可以接收 `Command<X>` 而不是 `X`。

## 状态 {#the-state}

状态是一个可变类，每个事件对应一个 public 的 `onSourcing` 方法。它的 getter 就是 Jackson 序列化进快照的内容，也是测试 DSL 用来比较、以检查决定没有修改状态的内容：

<!-- sample: examples/java-smoke/src/main/java/me/ahoo/wow/example/java/AccountState.java -->

```java
package me.ahoo.wow.example.java;

/**
 * The account's state: mutable, evolved by its public {@code onSourcing} methods, one per event. Its getters are what
 * Jackson serializes (snapshots, the test DSL's purity check).
 */
public class AccountState {
    private String owner = "";
    private long balance;

    public String getOwner() {
        return owner;
    }

    public long getBalance() {
        return balance;
    }

    public void onSourcing(AccountOpened event) {
        owner = event.owner();
    }

    public void onSourcing(AccountRenamed event) {
        owner = event.owner();
    }

    public void onSourcing(Deposited event) {
        balance += event.amount();
    }

    public void onSourcing(Withdrawn event) {
        balance -= event.amount();
    }
}
```

## 拒绝错误码 {#rejection-codes}

`@ErrorCode` 写在一个 `public static final String` 字段上。不带点的错误码是本地名，声明在根类或嵌套在根类中的类的字段上；带点的错误码是完整的，就像这些：

<!-- sample: examples/java-smoke/src/main/java/me/ahoo/wow/example/java/AccountRejections.java -->

```java
package me.ahoo.wow.example.java;

import me.ahoo.wow.api.annotation.ErrorCode;

/** The account's rejection codes: {@code @ErrorCode} on Java {@code static final String} fields. */
public final class AccountRejections {
    @ErrorCode(description = "An amount is always positive.")
    public static final String INVALID_AMOUNT = "smoke.account.invalid-amount";

    @ErrorCode(description = "The balance does not cover the withdrawal.", status = 409)
    public static final String INSUFFICIENT_BALANCE = "smoke.account.insufficient-balance";

    private AccountRejections() {
    }
}
```

## 测试 {#test-it}

测试 DSL 是 Kotlin 写的，所以 Java 领域的测试用 Kotlin 写，放在同一个模块里。它们运行编译器从 Java 源码生成的模型：

<!-- sample: examples/java-smoke/src/test/kotlin/me/ahoo/wow/example/java/AccountSpec.kt#rejection -->

```kotlin
@Test
fun `a Java rejection should carry the code of a Java field`() = aggregateSpec(model, id = "alice") {
    given(AccountOpened("Alice"), Deposited(100))
    whenCommand(Withdraw(150)) { expectRejected(AccountRejections.INSUFFICIENT_BALANCE) }
    whenCommand(Deposit(0)) { expectRejected(AccountRejections.INVALID_AMOUNT) }
    whenCommand(Withdraw(30)) {
        expectEvents(Withdrawn(30))
        expectState { balance.assert().isEqualTo(70) }
    }
}
```

## Java 目前还做不到的事 {#what-java-cannot-do-yet}

Java 的命令函数和溯源函数都是普通的同步方法（Java 处理函数做阻塞 I/O 时加上 `@Blocking`，让运行时在虚拟线程上执行它）。API 中有一部分依赖 Kotlin 的 `suspend` 函数、`Flow` 或 Kotlin 内联值类（`kotlin.time.Duration`），Java 无法直接调用：

| 只在 Kotlin 中 | 在 Java 中改为 |
| --- | --- |
| `ScheduleRule.after(kotlin.time.Duration)`（在 JVM 上方法名会被修饰） | 调用 `ScheduleRule.After.of(long millis)`；`ScheduleRule.at(Instant)`、`ScheduleRule.At.of(long)` 与 `ScheduleRule.Cron.of(...)` 也可以直接在 Java 中调用 |
| `DecideScope.reserve`（`suspend`） | 在同一个混合模块中，用 Kotlin 编写预留唯一键的聚合 |
| `DecideScope.onAppendFailure` 与 `DecideScope.afterAppend`（接收 `suspend` lambda） | 用 Kotlin 编写该聚合，或把提交后的副作用移到 `@Reactor` 或 `@Saga` 中 |
| 决定函数或订阅处理函数中的 `QueryApi`（`suspend` / `Flow`） | 引入 `wow-client` 并用 `JavaQueryApi.of(queries)` 包装（调用阻塞方法时在处理函数上标 `@Blocking`），或用 Kotlin 编写该处理函数 |
| `SagaContext.call`，对另一个上下文的同步调用（`suspend`） | 派生命令：返回它，由命令主题投递 |
| 测试 DSL（`wow-test`） | 用 Kotlin 编写测试 |

Java 写的应用代码通过 `wow-client` 中的命令客户端和查询客户端 Java 门面 `JavaCommandClient` 和 `JavaQueryApi` 调用它们，调用是阻塞的，或者返回 `CompletableFuture`（[调用其他服务](./calling-services#from-java)）。

在 10.0 中，Wow 的次版本源码兼容性承诺覆盖 Kotlin 源码（[API 级别](../reference/api-levels)）；Java 源码在 10.0 中不在该源码兼容承诺范围内，不过公开工厂方法在次版本新增带默认值的参数时，会在可行处补充 `@JvmOverloads`。
