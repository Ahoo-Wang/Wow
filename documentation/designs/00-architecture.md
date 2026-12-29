# Wow 的架构

只写总图，以及换掉它要动好几页的那几条决定；只动一页的决定写在那一页，这里不重复。[宪法](constitution.md)与[准则](principles.md)在上；接口、算法与细节在各主题页与代码里。

## 总原则：单一事实真相

同一件事只有一个来源，其余都从它得出，或对照它检验。写两处，迟早不一样。

| 层 | 唯一的来源 | 从它得出的 |
|---|---|---|
| 数据 | 事件日志 | 状态、快照、索引、投影、数仓、发布出去的流 |
| 契约 | 领域模型编译出的 Manifest | 接口、客户端、查询描述、视图、文档 |
| 代码 | 每条规则的那一处实现 | 其余各处调用它；不得不各写一遍的，由一套对照测试守住 |
| 文档 | 每句话的那个家 | 别处一句加链接 |

两段代码碰巧相同、但会因不同原因而改的，不必合并。

## 总图

```mermaid
flowchart TB
    subgraph 契约
        MODEL[领域模型] --> KSP[wow-compiler] --> MAN[(Manifest)]
    end
    subgraph 写
        GW[准入 · 身份 · 授权] --> RT[路由] --> K[内核<br/>决定 · 演化 · 追加]
    end
    LOG[(事件日志<br/>每个上下文一份)]
    subgraph 订阅
        SUB[订阅运行时<br/>租约 · 检查点 · 停放] --> SNAP[快照] & PROC[投影 · Saga · 反应器] & SINK[Kafka · ClickHouse · ES]
    end
    subgraph 读
        Q[查询] --> HTTP[HTTP] --> TS[TypeScript 客户端 · 视图引擎]
    end
    KSP --> K
    K --> LOG --> SUB
    HTTP --> GW
    PROC --> GW
    SNAP & PROC & SINK --> Q
    MAN --> HTTP & TS
```

| 部分 | 做什么 | 主题页 |
|---|---|---|
| 契约 | 从领域模型生成绑定与 Manifest | [编程模型](01-programming-model.md) [事件演进与定时](01-events-and-schedules.md) [契约](05-read-and-contract.md) |
| 写 | 准入、路由、执行、追加 | [写平面](02-write-path.md) [路由与租约](02-routing-and-leases.md) |
| 日志与快照 | 事实与最新状态 | [日志](03-log-and-snapshot.md) [快照](03-snapshots.md) [两种存储](03-stores.md) |
| 订阅 | 一切由事实派生的事 | [订阅](04-subscriptions.md) [上下文与等待](04-contexts-and-waits.md) |
| 读 | 查询、HTTP、客户端、视图 | [契约](05-read-and-contract.md) [查询与客户端](05-queries.md) |
| 模块与依赖方向 | 谁能依赖谁、怎样构建与配置 | [模块](06-modules.md) [构建与配置](06-build-and-configuration.md) |
| 协议与格式 | 存下的、发出的、节点间的 | [数据协议](08-data-protocols.md) [JSON](08-json.md) [ClickHouse](08-clickhouse-tables.md) |
| 安全 | 边界、身份、授权、访问策略 | [安全](10-security.md) [数据权限](10-data-access.md) |
| 数据集与分析 | 外来数据、分析目录、AI 工具 | [数据集与平台](11-datasets-and-platform.md) [AI 工具](11-ai-tools.md) |

## 部署的样子

一个系统的全部服务在同一个集群里，彼此可以直接调用。内部端口不对外暴露，由网络策略守；公开端口由谁授权，见准则第五条；常见的是前面有网关，或服务自己带 CoSec。同一个服务的节点之间只有一条通道：转发命令、等待信号、停放通知。服务之间：事件走发布的主题，命令走对方的命令主题，同步调用走对方的内部端口；跨服务的等待信号直接发到发起的那个节点，命令的结果走发起方的回执主题。

## 四条硬的结构约束

- 依赖只朝一个方向：契约模块不带运行时，内核不依赖运行时（集群、订阅的运行与等待都在那里）也不认识驱动，运行时不认识 Spring、Reactor 与驱动，后端互不依赖。守 `ArchitectureTest` `PositiveRulesTest`。
- 命令成没成，只由日志的那一次追加决定；其余都由它派生。守 `KernelSnapshotTest`。
- 几个实现共守的约定只有一套合同测试，第三方凭公开端口就能跑；已知差异逐条登记。守 `StoreTck` `QueryBackendSpec` `Divergences` `AcmeSnapshotsStoreTck`。
- 公开的签名不出现内部类型，应用与第三方后端用不着内部接口。守 `SurfaceRulesTest` `InternalOptInTest`。

## 为什么这样

### 没有事件总线，订阅直接读日志

追加之后再发布是两次写，中间崩溃，事件就永远没有发出去。订阅带着检查点读日志，崩溃后从原处接着读。

- 没取：先追加再发布到总线（9.x）；事务外箱（多一张表、多一个搬运的角色，丢失的窗口换成了延迟）
- 来历：D5

### 正确性靠日志的唯一约束，不靠“只有一个写者”

同一聚合的命令送到同一个节点，只为少读库；送错了、旧主醒来，也只会撞上版本约束而重来，不会写坏。

- 没取：写之前核对主人的令牌。唯一约束挡住重复的版本，追加时对上一版的检查挡住缺口，已经写不坏；核对只会让接手期间的命令失败；处理函数对外的副作用，核对了也仍可能重复。租约里有换手编号，只供看，不用来拦
- 守住：`ClusterTest` `KernelClusterTest`

### 绑定在编译期生成，运行期不反射、不扫描

写错的模型在构建时就报出来；启动时不扫描类路径，也不用反射去找处理函数。

- 没取：运行时反射（9.x）
- 代价：改注解要重新编译；编译器要跟着 Kotlin 与 KSP 升级

### 聚合的最新状态就是默认的读模型

不写一行投影代码就能按字段查询。要别的形状，再写投影或数据集。

- 没取：每种查询都由用户自己写投影

### 内核用协程，Reactor 只在适配器里

- 没取：以 Reactor 为内核（9.x；它的 Kafka 适配已停止维护）
- 守住：`ArchitectureTest`

### 历史包袱只放在迁移工具里

9.x 的类型名与格式只出现在迁移工具里：源码由 Skill 改写，数据由工具导入。其余代码只留两样：导入的历史做个记号，Saga 与反应器不重做；导入的事件与值照样读得出。

- 没取：在 10.x 里同时认两种格式
- 守住：`PositiveRulesTest` `ImportedHistoryTest`
