# 06 模块

有哪些模块、为什么这样分、谁能依赖谁、公开的签名怎么改。Gradle 插件、契约的发布、部署清单与配置键在[构建与配置](06-build-and-configuration.md)。

## 1. 什么时候才拆出一个模块

占住一条理由才拆，都不占的用包划分：

1. **依赖隔离**：用户只为自己选的技术带上依赖。
2. **有人只要它**：第三方后端只要端口，测试 DSL 只要内核。
3. **有自己的公开面**：兼容承诺与别人不同。
4. **约束要由编译器守**：同在一个模块里，“内核不碰集群”只能靠人看。

### 端口、内核、运行时分成三个模块

写后端的人与合同测试只要端口（`wow-spi`，答查询的再加 `wow-query`）；领域模块与测试 DSL 只要内核（`wow-kernel`）；只有服务才要集群、订阅与等待（`wow-runtime`）。所以编译器生成的绑定只用内核的类型（`ProcessorBinding`），由运行时接上，领域模块看不到运行时。

- 没取：全放进一个 `wow-runtime`。测一个领域也要带上集群与订阅，内核碰没碰集群也没有编译器守
- 守住：`ArchitectureTest` `PositiveRulesTest`
- 来历：D43、D149

### 一种技术一个后端模块，用户直接加它

一个后端模块实现这种技术做得到的全部端口：日志、快照、查询与预留键共用一个驱动、一份连接。各后端也共用一个自动配置模块 `wow-spring-boot`。加上模块只是让它可选：`wow.backend` 默认 `auto`，取应用配好了连接的那一个；没有（开发 profile 除外）或不止一个，都拒绝启动。

- 没取：按角色拆（`wow-log-mongo` 与 `wow-query-mongo`），选 MongoDB 的两个都要，连接也被拆开；让 starter 用 Gradle 的特性变体带上后端：自动配置本就按类路径生效，白多一层
- 守住：`ArchitectureTest`
- 来历：D42、D44

### AI 工具单独成一个 npm 包 `@ahoo-wang/wow-ai-tools`

它原先分在 `wow-client` 与 `wow-view-engine` 里，占到前者四成代码；脱敏、预算与确认快照两边各写一份，视图引擎还多带一个 Markdown 解析器。拆开后，不用助手的应用不为它付出；只在 Node 里用协议工具的，也不必装 React 与视图引擎。视图引擎为它留两样：不提 AI 的端口 `ViewSurfaceHost`，与实验性的入口 `@ahoo-wang/wow-view-engine/spi`，里面是不带 React 的零件。

- 没取：继续作那两个包的子入口；拆走后在原处留转发
- 守住：`typescript/wow-ai-tools/test/architecture.test.ts`（每个入口不得引入什么）
- 来历：D644

## 2. 有哪些模块

表里是 Gradle 项目名，写的是只看代码想不到的；各装什么，见它 `build.gradle.kts` 的 `description`。

| 目录 | 模块 | 为什么单独一个，放什么 |
|---|---|---|
| `api/` | `annotations` | 稳定性标记、让覆盖率工具略过生成代码的 `@WowGenerated`、内部用的 `@Poko`。零依赖，本目录其余的都从它起 |
| | `api` | 见 §2.1 |
| | `query-api` | 查询协议与查询字段注解。纯数据；读写它的 JSON 在 `spi`，引擎、边缘与客户端共用 |
| | `manifest` | Manifest 的类型。纯数据；依赖 `api` 只为用编程模型的同一套词汇（错误码、`Creation`、名字的语法），不另抄一份 |
| `compiler/` | `compiler` `manifest-tools` `gradle-plugin` | 只在构建时运行，见[构建与配置](06-build-and-configuration.md) |
| `core/` | `spi` | 端口与它们的值类型（查询后端的在 `query`）、Wow 唯一的 JSON 配置 `WowJson`、主题信封的编解码 |
| | `kernel` | 模型，决定、演化、追加，内存后端 |
| | `runtime` | 准入、路由、集群通道、订阅、等待、状态点读、生命周期 |
| | `reactor` | 返回 `Mono`、`Flux` 的处理函数。只依赖 `spi`，领域模块用它不会带上运行时 |
| `query/` | `query` | 查询引擎与三种查询模型的网关。查询后端的端口（`QueryBackend`、`StoreQueries`、`QueryDatasetProvider`）也在这里，答查询的后端因此依赖它；可见性与遮罩也在这里，各入口才守同一条边界 |
| | `query-tck` | 查询后端的合同测试 |
| `backends/` | `postgres` `mongo` | 存储的全部端口与快照、事件的查询。`postgres` 还能答数据集查询，默认关着，免得与 `clickhouse` 相争 |
| | `elasticsearch` | 快照、查询与事件检索的 Sink；不做日志 |
| | `clickhouse` | Sink 与数据集查询；不做日志与快照 |
| | `kafka` | 传输、Sink 与 Kafka 来源；不依赖 `query`，信封在 `spi`，语义在 `runtime` |
| `edge/` | `http` | 由 Manifest 建路由。只做协议适配，读的语义在 `query` 与 `runtime` |
| | `client` | 不带 Spring 的 JVM 客户端：`CommandClient` 与 `QueryApi` 的 HTTP 实现。与进程内是同一套接口，路径取自对端 api jar 里的契约。与 `http` 互不依赖，两端共用的线上语法在 `api` 的 `wire` 包 |
| | `openapi` | 由 Manifest 得出 OpenAPI 文档，纯数据；swagger 只有宿主并入 springdoc 时用 |
| | `cosec` | CoSec 认定的身份与授权，实验性；自己不配置，由宿主装配 |
| | `observability` | 接在观测接缝上的追踪与指标 |
| `host/` | `spring-boot` | 自动配置。只装配，不写语义与安全规则：不用 Spring Boot 的宿主才不会漏掉 |
| `extensions/` | `models` `cosid` `spring-cloud` | 通用领域模型；聚合 ID 的生成；从注册中心找对端（实验性） |
| | `cocache-api` `cocache` | 共享别的上下文的状态视图。领域只依赖零依赖的 `cocache-api`，不带上 CoCache 与 Redis |
| | `gateway-affinity` | 网关的分区亲和插件，孵化中，不发布，见 [02](02-routing-and-leases.md) |
| `test/` | `test-dsl` | 测试 DSL，只依赖内核 |
| | `test-query` `test-spring-boot` | 处理器规格里真实的内存查询；为测试起一个真的服务。各成一个，`test-dsl` 才不带上查询引擎与宿主 |
| | `tck` `tck-containers` | 端口的合同测试；容器另放，跑合同测试不必有 Docker |
| | `test-matrix` | 矩阵套件共用的框架（仅测试依赖，内部孵化，不发布） |
| `migration/` | `migrate-data` | 9.x 数据的导入，见 [07](07-migration.md) |

`test/` 里其余的都不发布。`architecture` 守本页的规则。`simulation` 让几个节点的内核共用一份日志，跑在带种子的虚拟时间上，再按历史查对错。`spi-consumer` 是第三方的样子：不 opt in 任何标记，只凭公开端口写一个快照存储，跑通合同测试；日志端口只靠 §7 的闭包规则。`mutations` 把修过的缺陷放回当前代码，看该红的套件红不红，手动跑。端到端在 `:eshop-e2e`。

`platform/` 与 `examples/` 是 Wow 的应用，用来证明框架：像用户那样套用真的 Gradle 插件，按坐标声明 Wow，由根构建换成项目；不 opt in 内部接口，公开面缺了什么，编译器就指出来（`InternalOptInTest`，放行的逐条写明理由）。平台的 `api` 模块例外：根构建按框架的模块编译它们，默认 opt in，用到了内部接口也没有提醒。

### 2.1 `wow-api` 放什么

只放两类：领域代码会 import 的（注解、`Decision`、`DecideScope`、事件与处理函数的上下文、`QueryApi`），与线上契约的值类型（`Command`、`CommandResult`、`WaitPlan`、请求头的语法）。每个领域模块都带着它，所以它的第三方库只有协程与 `jackson-databind`，源码里只用 `Flow` 与 Jackson 的树：任意形状的内容就是一个 `ObjectNode`。

服务之间要对上、又不给应用用的（失败台账发往 ops 的 `LedgerEntry` 等），也在这里，标 `@InternalWowApi`。9.x 的 `modeling`、`messaging`、`command`、`event` 等包不再回来，守 `ArchitectureTest`。

## 3. 依赖方向

```mermaid
flowchart BT
    SPI[spi] --> API[api · query-api]
    MAN[manifest] --> API
    KER[kernel] --> SPI
    RT[runtime] --> KER & MAN
    RX[reactor] --> SPI
    Q[query] --> SPI & MAN
    BE[后端] --> SPI
    BE -. 答查询的 .-> Q
    OAPI[openapi] --> MAN
    HTTP[http] --> RT & Q & OAPI
    CLI[client] --> SPI & MAN
    COSEC[cosec] --> HTTP
    OBS[observability] --> RT & Q
    HOST[spring-boot] --> HTTP & CLI
    TEST[test-dsl] --> KER
    TCK[tck] --> SPI
    QTCK[query-tck] --> Q
    MIG[migrate-data] --> RT & BE
```

图是概略，完整的在 `ArchitectureRules.ALLOWED_PROJECT_DEPENDENCIES`，每条写着理由；主代码更窄的，在 `ALLOWED_MAIN_PROJECT_DEPENDENCIES`。要加一条依赖，先改名单。

由 `ArchitectureTest` 与 `PositiveRulesTest` 守：

- 契约模块不带框架与驱动；`query-api` 与 `manifest` 的源码连 JSON 库也不用，不过 `manifest` 经 `api` 仍带着 Jackson 与协程。`kernel`、`runtime` 与 `query` 除了 Wow 自己的，只有协程、Jackson 与日志门面；`kernel` 也不认识 Manifest，节点由运行时按它搭起来。
- 后端互不依赖。宿主不碰后端自己的查询包，索引经存储的查询端口管，宿主里才没有每种后端一条的分支。
- 各入口读状态只经 `query` 的 `ReadFacade`；宿主能用 `query` 的哪些类型，有一张名单。少了这两条，早晚有一个入口绕过可见性或遮罩。
- 只有 `spring-boot`、`test-spring-boot` 与分析目录的订阅端依赖 Spring Boot。扩展自己接上，宿主不导入它：配置只用 Spring 的类型，列在自己的 `AutoConfiguration.imports` 里；先后与类条件的注解属于 Spring Boot，所以改写在 `spring-autoconfigure-metadata.properties`。
- OpenTelemetry 与 Micrometer 只在 `observability` 与 `spring-boot`。核心只留接缝（`Observer`）：观测的人只看，不改变处理的结果。
- 迁移工具之外不出现 9.x 的类型名，见 [07](07-migration.md)。

Reactor 只在 `reactor`、`http`、`cosec`、`spring-boot` 与 Spring Cloud 的两个扩展里。契约、核心、查询与 `client` 有测试守着；后端与别的扩展由审查的人看。

## 4. 命名与目录

- 项目名就是目录名，不带 `wow-`；发布的构件由根构建加上前缀，用户看到 `wow-kernel`。例外写在 `settings.gradle.kts` 与根构建的 `artifactIds`：测试 DSL 叫 `:test-dsl`，因为 `:test` 会与任务重名，构件是 `wow-test`。
- `platform/` 按上下文分 `api`、`domain`、`server`，只发布订阅端 `catalog/client`（`ops-api` 与 `view-store-api` 不发布），见 [11](11-datasets-and-platform.md)。
- `typescript/` 是 npm 包；`deploy/` 是各服务的部署值与 chart。

## 5. 平台基线

### 最低 JDK 21，生产用 JDK 25

阻塞的驱动调用都放在虚拟线程上，为什么见 [03](03-stores.md)。JDK 24 之前，虚拟线程在 `synchronized` 里阻塞会钉住载体线程，几个就能让节点的存储与主题调用全都不再返回。最低仍是 21，有虚拟线程就够；CI 的测试、镜像与生产用 25，在 24 以下启动时告警一次。

- 没取：为 JDK 21 把 Kafka 等调用挪到平台线程池。只治一处，还多出第二套执行方式
- 守住：`JdkCheckTest`（只管告警）
- 来历：D29、D368

## 6. 发布

发布哪些，看根构建的 `publishedLibraries`，加上 `wow-bom` 与 `wow-dependencies`；`publicationCheck` 照发布的样子检查一遍，`publicationConsumerCheck` 再用发布出来的东西构建一个用户的服务。

### 发布的模块只带精简的平台

它们只引入 `wow-dependencies`，里面只有 Wow 运行时用到的库；契约模块连它也不引入，至多引协程的 BOM，也不带 SLF4J；Spring Boot 的 BOM 只由 `wow-spring-boot` 带入。其余库的版本由用户自己定。

- 没取：每个模块都带上整个构建的平台（`wowBuildPlatform`），用户没用到的库也被定了版本
- 守住：`publicationCheck`
- 来历：D287

## 7. 接口清单

哪一级接口承诺什么、哪些记进清单，见[准则](principles.md)第十条与 [API Levels](../docs/en/reference/api-levels.md)。这里写怎么读 `<目录>/api/<项目名>.api` 的改动，和它看不出的事。

- **只多出行**，随时可以，用户的源码因此编不过的除外：给他会实现、又没有标记的接口加没有默认实现的成员，给封闭的枚举或密封类型加值，10.0.0 起等下个主版本，`breaking-change` 手工加。**少了行或改了行**（删、改名、改返回类型、加参数，哪怕带默认值），旧的二进制就跑不了：10.0.0 前可以，PR 写明去了哪些签名、为什么；10.0.0 起，没有标记的只随 x.Y.0，连调用方的 Kotlin 源码也编不过的，等下个主版本。清单分不出后两种，由审查的人判。工厂函数加带默认值的参数，一并加 `@JvmOverloads`。
- 接口只为 Kotlin 设，没有 Java 门面、阻塞桥与 Java 测试接口，理由见 [01](01-programming-model.md#kotlin-是唯一推荐的语言java-不作支持)。已有的 `@JvmStatic`、`@JvmOverloads` 与收 `java.time.Duration` 的重载留着，不算承诺。
- 标 `@InternalWowApi` 有三处意外：接口的成员标了，别的模块里实现它的类也会少一行；外层类标了，嵌套类与伴生对象仍在清单里，要各自再标；构造函数标了、又收 `Duration` 的类（如各 `*Options`），仍留一行带 `DefaultConstructorMarker` 的，变了不算破坏。
- 公开签名带出的类型须公开（闭包），未标级别的不露 `@WowSpi`、`@ExperimentalWowApi`；`SurfaceRules.LEVELED` 顶层声明除名单外须标级别；测试 DSL 不露 `spi`；`data class` 见 [08](08-data-protocols.md)。由 `:architecture:check` 守，模块自身 `check` 不查。
- 不为旧二进制留隐藏的重载或 `compat(...)`，守 `ArchitectureTest`。它也拦 `@Deprecated`：10.0.0 起第一个弃用正式接口的 PR 要一并改它。
- 公开的枚举与密封类型在 KDoc 里写明会不会加值，照抄 `CaseSetRules` 的两句之一：集合天生是全的，写不会加，要加就等下个主版本；其余都写会加，使用者的 `when` 留 `else`。Wow 自己的 `when` 不留，加值时编译器逐处点名。守 `CaseSetRulesTest`。
- 清单只在一台机器上变的，用 `--rerun-tasks --no-build-cache` 重跑再提交。主构造函数标了 `@InternalWowApi`、参数都有默认值的类，别的文件只经它的成员（`copyWith`）复制，不直接调用：否则两种编译的字节码不同（#6551）。

### 契约 jar 链接到的签名，次版本里不变

一个服务的契约 jar 给别的服务用，双方的 Wow 可以差一个次版本，jar 却不重编。它链接到的类、函数、常量与注解元素因此不删不改；要多一个参数，就加一个重载。生成器要用新的入口，先让它随一个次版本发布，下个次版本才用：这一半没有测试，由审查的人看。领域 jar 里生成的代码随服务重编，由 `ModelProvider.BINDING` 对号。

- 没取：和别的签名一样只保源码兼容，靠重编：对方手里的 jar 没有人重编
- 守住：`ContractEntryPointsTest`，名单是它的 `contract-entry-points.txt`
- 来历：D48、D483 ⑯
