# V10 模块与目录

## 1. 划分原则

一个边界值得成为模块，只有四个理由；都不满足的，用包划分：

1. **依赖隔离**：用户只为自己选的技术付出依赖（选 Mongo 不必带上 PostgreSQL 驱动）。
2. **有独立的消费者**：有人只需要它（社区后端的实现者只需要端口，测试 DSL 只需要内核）。
3. **独立的公开面**：它有自己的 ABI 承诺。
4. **架构约束要由编译器守住**：同一模块里，「内核不得依赖集群通道」只能靠评审。

按这四条复审上一版：

| 上一版 | 问题 | 修正 |
|---|---|---|
| `wow-runtime` 装下 Gateway、内核、集群通道、订阅、等待、生命周期 | 又一个 9.x 的 `wow-core`（3.8 万行）；测试 DSL 与迁移工具只需要内核，却要带上整个运行时；「内核不碰集群」无法由编译器守住 | 拆出 `wow-kernel`（理由 2、4），D43 |
| 端口定义在 `wow-runtime` 里 | D12 让社区按合同自行实现后端，实现者与 TCK 只需要端口 | 端口独立为 `wow-spi`（理由 2），D43 |
| 按角色拆后端：`wow-log-mongo` 与 `wow-query-mongo` | 选 Mongo 的用户两个都要，同一个驱动与连接被拆开；9.x 的 `wow-mongo` 本来就在一个模块里实现事件存储、快照、查询与预留键 | 一种技术一个模块（理由 1），D42 |
| 漏了查询引擎 | 只列了协议与后端，9.x 1.5 万行的 `wow-query`（准入、能力表、编译）没有归属 | 补 `wow-query` |
| 漏了 Manifest 的类型 | 编译器写、运行时与 OpenAPI 读，类型放在哪里没说 | `wow-manifest`（取代 `wow-metadata`） |
| starter 靠 Gradle 特性变体拉依赖 | 特性变体只在 Gradle 里有效，Maven 用户只能手工加；自动配置本来就按类路径生效 | 一个自动配置模块，后端由用户直接加技术模块，D44 |

## 2. 模块

| 层 | 模块 | 内容 | 取代 9.x 的 |
|---|---|---|---|
| 契约 | `wow-annotations` | 稳定性注解：`@InternalWowApi`、`@ExperimentalWowApi`、`@WowSpi`；零依赖（D282） | — |
| 契约 | `wow-api` | 领域代码会 import 的东西与对外线上契约的值类型；依赖 `wow-annotations`、`wow-query-api`、kotlinx-coroutines 与 `jackson-databind`（任意形状的内容是 `ObjectNode`，D362；本模块源码只 import 这一个 Jackson 类型）（§2.1，D66、D282） | wow-api（重新设计，去掉查询协议） |
| 契约 | `wow-query-api` | 查询协议：`FilterExpression`、聚合、窗口；查询字段注解（`@Sensitive` 等）；纯数据，包名仍是 `me.ahoo.wow.api.query`（D125） | wow-api 的 `api.query` 包 |
| 契约 | `wow-manifest` | Manifest 的类型与 JSON schema；纯数据；依赖 `wow-api` 只为共用 `api.problem` 的 `Retry` 与 `CommandResult`（D366 ②） | wow-metadata |
| 编译 | `wow-compiler` | KSP：绑定代码与 Manifest；只依赖 `wow-api` 与 `wow-manifest` | wow-compiler |
| 编译 | `wow-manifest-tools` | 构建期内省：victools 生成 schema、状态指纹、片段补全与合并；只在 `wow-gradle-plugin` 的隔离 Worker 里运行（D83） | — |
| 编译 | `wow-gradle-plugin` | Gradle 插件 `me.ahoo.wow`：接好 KSP，构建期内省 schema、合并服务级 Manifest（D83） | wow-schema 的构建期部分 |
| 内核 | `wow-spi` | 全部端口（日志、快照、检查点、租约、失败台账、预留键、`Sink`、`TopicProducer`、`PartitionedSource`）与值类型（含 `StateEventRecord`、`StateView`、Kafka 信封与其编解码，D132），`@WowSpi` | wow-core 的 SPI |
| 内核 | `wow-kernel` | `AggregateModel`、decide → evolve → append 循环、结局查明、事件编解码与 revision 升级、状态版本视图、内存日志 | wow-core 的内核 |
| 内核 | `wow-runtime` | Gateway 与准入、Router、集群通道、Executor 与状态缓存、订阅运行时、等待、观测接缝、生命周期；状态点读（最新、按版本、按时间、轨迹，D231） | wow-core 的其余部分 |
| 内核 | `wow-reactor` | 领域处理函数的 Reactor 适配：返回 `Mono`/`Flux` 的处理函数（`awaitResult`，D9）；只依赖 `wow-spi`（测试中再依赖 `wow-kernel`，#8414），领域模块用它既不会带上运行时也不会带上内核（D149，#4328）。调用方用的 `ReactiveCommandGateway`、`ReactiveQueryGateway` 需要运行时，不放这里 | wow-core 的 Reactor 形态 |
| 查询 | `wow-query` | 查询引擎：准入、能力表、编译到后端；快照、数据集与 `events` 三个查询模型的网关；读的可见性（状态、数据集）；数据集；`QueryJson`。9.x 的协程移植（D126、D231） | wow-query |
| 查询 | `wow-query-tck` | 查询后端合同测试 `QueryBackendSpec` 与过滤语义矩阵（D196） | — |
| 后端 | `wow-postgres` | 日志、快照、查询、检查点、租约、台账、预留键（D10、D27） | （新增） |
| 后端 | `wow-mongo` | 同上，MongoDB（D11） | wow-mongo |
| 后端 | `wow-elasticsearch` | 快照、查询、事件检索 Sink（D13）；M6 之后的 6.7（D131） | wow-elasticsearch |
| 后端 | `wow-clickhouse` | 数据集查询后端、数仓 Sink（D18、D142） | wow-clickhouse、wow-bi |
| 后端 | `wow-kafka` | Kafka Router、Sink、Kafka 来源的订阅、跨上下文命令的传输；只依赖 `wow-spi` 与 `kafka-clients`，语义在运行时（D31、D33、D132） | wow-kafka |
| 边缘 | `wow-http` | 由 Manifest 物化路由、problem+json、SSE、信号入口（D30、D35）；只做协议适配，读的语义在 `wow-query` 与 `wow-runtime`（D231） | wow-webflux、wow-rest-contract |
| 边缘 | `wow-client` | 无 Spring 的 JVM 位置透明客户端（JDK HttpClient）：类型化 `CommandClient` 与 `QueryApi`；依赖 `wow-api`、`wow-manifest`、`wow-query-api`、`wow-spi`（D257、D293） | wow-apiclient |
| 边缘 | `wow-openapi` | Manifest → OpenAPI；swagger 依赖只在这里 | wow-openapi、wow-schema |
| 集成 | `wow-cosec` | CoSec 身份映射（`CallerResolver`）与命令授权（实验性，D374） | wow-cosec |
| 集成 | `wow-observability` | 观测接缝的追踪与指标（D289、D326 由 `:opentelemetry` 改名） | wow-opentelemetry |
| 扩展 | `wow-models`、`wow-cosid`、`wow-cocache`（含 `wow-cocache-api`）、`wow-spring-cloud` | 通用领域模型（D187）、CosId 聚合 ID 生成、CoCache 状态视图缓存适配（D364、D401）、Spring Cloud 对端发现（实验性） | wow-models、wow-cocache |
| 扩展 | `wow-gateway-affinity`（孵化中，不发布） | Spring Cloud Gateway 的分区亲和插件：从转发慢路径回传的 `Wow-Route-Hint` 学到分区属主，之后直发（D654）；Wow 模块里只依赖 `wow-spi`，Spring Cloud Gateway 与 CoSec 由网关宿主提供 | — |
| 宿主 | `wow-spring-boot` | 自动配置：按类路径装配，只做装配（D44） | wow-spring、wow-spring-boot-starter |
| 测试 | `wow-test` | 函数式测试 DSL（聚合、订阅）；只依赖 `wow-kernel` | wow-test、wow-mock |
| 测试 | `wow-test-query` | 处理器规格的真实内存查询（`memoryQueries`、`givenSnapshots`，D342）；依赖 `wow-test` 与 `wow-query`，`wow-test` 仍只依赖 `wow-kernel` | — |
| 测试 | `wow-test-spring-boot` | 为测试启动的 Wow 应用（`wowServer<App>(profiles…)`）：公开与内部端口绑定回环地址、由系统选端口，排空、停止、等待超时缩短；JDK HttpClient 的 JSON 客户端（`Answer` 带 Jackson `JsonNode`）；只依赖 `wow-spring-boot`，`wow-test` 仍只依赖 `wow-kernel`（D200）；只有 `wow-spring-boot` 与它引入 Spring Boot | — |
| 测试 | `wow-tck`、`wow-tck-containers` | SPI 端口合同测试（只依赖 `wow-spi`）与共享 Testcontainers 夹具（D196） | wow-tck |
| 测试 | `wow-test-matrix` | 矩阵套件共用的框架（行乘列、一条规则、一张已知差异表，#7629）；不依赖任何模块 | — |
| 测试 | `test/simulation`（不发布） | 多写者模拟：多个节点的内核共用一份日志，跑在带种子的虚拟时间调度器上，按历史检查结果（#8447） | — |
| 测试 | `test/spi-consumer`（不发布） | 第三方后端的证明：只凭公开的存储 SPI 与查询 facet、不做任何 opt-in 写一个只存快照的存储，用 `wow-tck` 的 StoreTck 运行（日志用例按设计跳过，日志 SPI 的公开闭包由 ABI 闭包规则检查，D350 ①）；依赖 `wow-spi`、`wow-query`，测试依赖 `wow-tck` | — |
| 迁移 | `wow-migrate-data` | 数据迁移工具（[07](07-migration.md)） | （新增） |
| 发布 | `wow-bom`、`wow-dependencies` | BOM 与依赖版本 | 同名 |

平台模块（ops、view-store、analytics 的 catalog 与 insights；dataset-registry 已并入 analytics catalog，D251；insights 即数据洞察 `Wow Insights`，没有自己的聚合，只有 `:analytics-insights-server` 与控制台，D623）按上下文分 `api / domain / server`，三个控制台服务（ops、analytics 的 catalog 与 insights）的 `/console-config.json` 与 `/view-store/**` 中继由不发布的 `platform/console-relay` 统一承载；它们是 Wow 应用，只依赖公开模块，用来证明框架（D146）。

示例：eShop（`examples/eshop/`，D158、D159）：五个上下文各有 `api`、`domain`、`server` 三个项目（`:eshop-<上下文>-*`）与只用于测试、不发布的 `:eshop-e2e`，都只能依赖 V10 模块（D118）。

### 2.1 `wow-api` 的内容（D66）

`wow-api` 只放两类东西：领域代码会 import 的（注解、`Decision`、`DecideScope`、订阅处理函数拿到的 `StateEvent` 与上下文、`Scope`），以及对外线上契约的值类型（`Command`、`CommandResult`、`WaitPlan`、`Rejection`）。框架内部的接口不放进来。

```text
me.ahoo.wow.api
├── access      AccessAttribute、AccessPolicy、AccessPredicate、ScopeAccess（D390）
├── aggregate   AggregateType、AggregateRef、Scope、Ownership、Creation、AggregateIdSource
├── decide      Command、Causation、Decision、Rejection、DecideScope、RequestFacts
├── subscribe   StateEvent、PublishedEvent、SubscriptionContext、SagaContext、CommandReceipt（D372）
├── result      CommandResult、FunctionInfo、ErrorInfo、Violation、WaitPlan、Hop、FrameworkCodes
├── problem     ProblemMapper、WowProblemException
├── lifecycle   删除、恢复、转移所有者、转移空间：系统命令与系统事件（D390 删去打标签）
├── schedule    定时命令（ScheduleJobs、Schedules，D166）
├── read        读侧入口（QueryApi、ReadRows、DatasetName、StateView）
├── route       自定义服务路由（RouteCall、RouteRefusal）
├── client      CommandClient、CommandRequest
├── caller      Caller、Operator、TargetScope
├── ledger      失败账本系统命令（Ledger，D304、D312）
├── wire        线上的头与线路编码（WowHeaders、WaitHeader、ScopeHeader 等，D286）
├── id          Ids
├── naming      TypeNames、NameRules（D282）
└── annotation  V10 注解集（[01](01-programming-model.md) §3，D67）；稳定性标记（`@InternalWowApi`、`@ExperimentalWowApi`、`@WowSpi`）在 `wow-annotations`（D282）
```

包的划分以 `api/api` 的 ABI 文件为准，本表只说明用途。

9.x 的其余部分的去向：

| 9.x 包 | 规模 | 去向 |
|---|---|---|
| `query/**` | 约 6,600 行 | M6 移植为 V10 的 `:query-api`，去掉 `Condition`（6.1a，D125） |
| `modeling`（`*Capable` 混入接口）、`naming`、`messaging`（`Header`、`Message`、`FunctionInfo*`） | 约 1,900 行 | 删除；`FunctionInfo` 的语义进 `CommandResult`（D60） |
| `command`（`CommandMessage`、`CommandResultAccessor`…）、`event`（`DomainEvent`、`EventMessage`） | 约 850 行 | 删除，由 `Command`、`StateEvent` 取代 |
| 生命周期事件、`exception/ErrorInfo`、`abac` | 约 1,100 行 | 按 V10 语义重做（`lifecycle`、`result`；标签进生命周期命令） |

## 3. 依赖方向

```mermaid
flowchart BT
    API[wow-api]
    QAPI[wow-query-api]
    MAN[wow-manifest]
    COMP[wow-compiler] --> API & MAN
    SPI[wow-spi] --> API
    KER[wow-kernel] --> SPI & MAN
    RT[wow-runtime] --> KER
    RX[wow-reactor] --> SPI
    Q[wow-query] --> QAPI & SPI & MAN
    BE[后端<br/>postgres · mongo · elasticsearch · clickhouse · kafka] --> SPI
    BE -. 实现查询后端时 .-> Q
    HTTP[wow-http] --> RT & Q
    OAPI[wow-openapi] --> MAN
    HOST[wow-spring-boot] --> RT & HTTP
    TEST[wow-test] --> KER
    TESTQ[wow-test-query] --> TEST
    TESTQ --> Q
    TESTSB[wow-test-spring-boot] --> HOST
    TCK[wow-tck] --> SPI
    SPIC[spi-consumer] --> SPI & Q
    SPIC -. 测试 .-> TCK
    MIG[wow-migrate-data] --> KER
```

图是概略。权威的依赖清单是架构测试的 `ArchitectureRules.ALLOWED_PROJECT_DEPENDENCIES`，此外还有：`wow-http → wow-openapi`、`wow-cosec → wow-http`、`wow-observability → wow-runtime, wow-query`、`wow-client → wow-api, wow-manifest, wow-query-api, wow-spi`、`wow-migrate-data → wow-postgres, wow-mongo`，以及 `extensions/` 下的 `wow-models`、`wow-cosid`、`wow-cocache`、`wow-cocache-api`、`wow-spring-cloud`、`wow-gateway-affinity`（只依赖 `wow-spi`）。

由架构测试强制：

- `wow-api`、`wow-query-api`、`wow-manifest` 没有运行时依赖。
- `wow-kernel` 不依赖集群、订阅、等待与任何驱动；`wow-runtime` 只依赖 kotlinx-coroutines 与 Jackson，不依赖 Spring、Reactor 与驱动。
- 后端只依赖 `wow-spi`（实现查询后端时再依赖 `wow-query`），后端之间互不依赖。
- Reactor 只出现在 `wow-reactor` 与 WebFlux 适配层；swagger 只出现在 `wow-openapi`；只有 `wow-spring-boot` 依赖 Spring Boot。
- 观测只经固定接缝挂入，不改变处理结果。
- 任何模块都不依赖 `wow-migrate-data`，也不出现 9.x 的类型名（[07](07-migration.md) §4），拒绝 9.x 遗留物的两处检测器除外（编译器的 `ModelNames.FRAMEWORK_PACKAGES` 与 Gradle 插件的 `WowPlugin.NINE_X_PROCESSORS`）；由架构测试 `PositiveRules`（`CORE_IMPORTS`、`NINE_X_NAMES`、`NINE_X_DETECTORS`）强制（R5.C-10，#4937）。配置键不按 9.x 名单检查：键名与作用范围只按语义与易用性定，仓库里配置文件出现的每个 `wow.*` 键都必须是已声明的 V10 键（`undeclaredConfigKeys`，#5095；运行时由 D302 拒绝未声明的键）。

## 4. 目录结构（D41）

按 §2 的层分目录。Gradle 项目名与目录不带 `wow-` 前缀，artifactId 与 jar 名由根构建统一设为 `wow-<名字>`（D87）；下表列的是 artifactId，目录名去掉前缀即是（如 `wow-kernel` 在 `core/kernel`）：

```text
api/            wow-annotations  wow-api  wow-query-api  wow-manifest
compiler/       wow-compiler  wow-gradle-plugin  wow-manifest-tools
core/           wow-spi  wow-kernel  wow-runtime  wow-reactor
query/          wow-query  query-tck
backends/       wow-postgres  wow-mongo  wow-elasticsearch  wow-clickhouse  wow-kafka
edge/           wow-http  wow-client  wow-openapi  wow-cosec  wow-observability
host/           wow-spring-boot
test/           test-dsl  test-query  test-spring-boot  tck  tck-containers  matrix  spi-consumer  architecture  code-coverage-report  simulation  benchmarks/  migration-rehearsal  mongo-cluster  mutations  publication-consumer  rc-drill  routing-spike  lease-spike（自 spi-consumer 起不发布）
extensions/     wow-models  wow-cosid  wow-cocache  wow-cocache-api  wow-spring-cloud  wow-gateway-affinity（不发布）
migration/      wow-migrate-data
bom/            bom/（wow-bom，项目 :bom）  dependencies/（wow-dependencies，项目 :wow-dependencies）
platform/       console-relay/  console-kit/  ops/  view-store/  analytics/catalog/  analytics/insights/（平台服务、共享中继与控制台组件；只发布 `:ops-api` 与 `:view-store-api`）
examples/       eshop/（D204）  quickstart/（D217）
deploy/         各服务的 Kubernetes 清单与 Helm chart（helm/wow-service 等）
typescript/     wow-client  wow-react  wow-generator  wow-view-engine  wow-view-store  wow-ai-tools（D644）  storybook  integration-test
documentation/  docs/（文档站）  designs/（本目录）；skills/  build-logic/  config/ 在根目录
```

## 5. 平台基线

- JVM：编译按 21，它也是最低版本（D29），换取虚拟线程（`@Blocking` 派发，D36）；CI 的测试、Wow 的镜像与测量跑在 25 上，生产也推荐 25（D368）。
- 第三方版本集中在 `gradle/libs.versions.toml`、仓库构建自己的平台 `wowBuildPlatform` 与随模块发布的 `wow-dependencies`。
- 坐标：`groupId` 是 `me.ahoo.wow`，包名也都在它下面，示例用 `me.ahoo.wow.example`；`artifactId` 与 §2 的模块名相同。

## 6. 发布与构建

- 发布模块即根构建 `build.gradle.kts` 中的 `publishProjects`（`abiProjects` 加 `:migrate-data`、`:manifest-tools` 与两个 BOM `:bom`、`:wow-dependencies`；D216）。
- 示例、平台服务与测试应用像用户那样用 Gradle 插件、按坐标声明 Wow，由根构建换成项目；同一服务自己的模块仍写 `project(...)`（D363）。守 `IncludedGradlePluginTest` `publicationConsumerCheck`。
- 不设 `wow-it`：端到端在 `:eshop-e2e`，多节点与故障注入在各模块的集成测试，迁移演练在 `test/migration-rehearsal`。`test/mutations` 把已修复的缺陷放回当前代码，看守它的套件会不会红，手动运行。

### 发布的模块只带精简的平台

它们只引入 `wow-dependencies`，里面只有 Wow 运行时用到的库；契约模块连它也不引入，只引协程的 BOM，也不带 SLF4J；Spring Boot 的 BOM 只由 `wow-spring-boot` 带入。其余库的版本由用户自己定。

- 没取：每个模块都带上整个构建的平台（`wowBuildPlatform`），用户没用到的库也被定了版本
- 守住：`publicationCheck`
- 来历：D287

## 7. 接口清单

哪一级接口承诺什么、哪些记进清单，见[准则](principles.md)第十条与 [API Levels](../docs/en/reference/api-levels.md)。这里写怎么读 `<目录>/api/<项目名>.api` 的改动，和它看不出的事。

- **只多出行**，随时可以。**少了行或改了行**（删、改名、改返回类型、加参数，哪怕带默认值），旧的二进制就跑不了：10.0.0 前可以，PR 写明去了哪些签名、为什么；10.0.0 起，没有标记的只随 x.Y.0，连调用方的 Kotlin 源码也编不过的，等下个主版本。清单分不出后两种，由审查的人判。工厂函数加带默认值的参数，一并加 `@JvmOverloads`。
- 接口的成员标了 `@InternalWowApi`，别的模块里实现它的类也会跟着少一行。
- 不为旧二进制留隐藏的重载或 `compat(...)`，守 `ArchitectureTest`。它也拦 `@Deprecated`：10.0.0 起第一个弃用正式接口的 PR 要一并改它。
- 公开的枚举与密封类型在 KDoc 里写明会不会加值，照抄 `CaseSetRules` 的两句之一：集合天生是全的，写不会加，要加就等下个主版本；其余都写会加，使用者的 `when` 留 `else`。Wow 自己的 `when` 不留，加值时编译器逐处点名。守 `CaseSetRulesTest`。
- 清单只在一台机器上变的，用 `--rerun-tasks --no-build-cache` 重跑再提交。主构造函数标了 `@InternalWowApi`、参数都有默认值的类，别的文件只经它的成员（`copyWith`）复制，不直接调用：否则两种编译的字节码不同（#6551）。

### 契约 jar 链接到的签名，次版本里不变

一个服务的契约 jar 给别的服务用，双方的 Wow 可以差一个次版本，jar 却不重编。它链接到的类、函数、常量与注解元素因此不删不改；要多一个参数，就加一个重载。生成器要用新的入口，先让它随一个次版本发布，下个次版本才用：这一半没有测试，由审查的人看。领域 jar 里生成的代码随服务重编，由 `ModelProvider.BINDING` 对号。

- 没取：和别的签名一样只保源码兼容，靠重编：对方手里的 jar 没有人重编
- 守住：`ContractEntryPointsTest`，名单是它的 `contract-entry-points.txt`
- 来历：D48、D483 ⑯
