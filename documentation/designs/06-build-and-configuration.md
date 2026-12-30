# 06 构建与配置

一个服务怎么构建出来、契约怎样生成、部署清单从哪来、配置键怎么加，以及平台基线（最低 JDK，§4）。有哪些模块、谁能依赖谁，见[模块](06-modules.md)；Manifest 与兼容检查见 [05](05-read-and-contract.md)。怎么用写在文档站的[Kubernetes](../docs/zh/operate/kubernetes.md)与[配置参考](../docs/zh/reference/configuration.md)。

## 1. Gradle 插件

一种模块一个插件，由 `wow-gradle-plugin` 一起发布：

| 插件 | 用在 | 做什么 |
|---|---|---|
| `me.ahoo.wow` | 领域模块 | 接好 KSP，生成绑定；补全本模块的 Manifest 片段，挑出对端要的契约 |
| `me.ahoo.wow.api` | api 模块 | 收下它声明的领域模块的契约，生成对端用的代码 |
| `me.ahoo.wow.service` | 服务模块 | 领域模块的那些，加上合并 Manifest、与基线比、OpenAPI 文档、部署用的 values |

- 用 Wow 写的服务只能用 Gradle 构建，没有 Maven 插件：绑定靠 KSP 生成，Manifest 靠 Gradle 的 Worker 补全。
- 插件的 jar 不带 Wow 模块、Jackson 与 KSP。读写 Manifest 的活都由 `wow-manifest-tools` 在隔离的 Worker 里做（配置 `wowTools`），Wow 自己的构建因此也套用得了它。
- KSP 只由领域与服务两个插件的 marker 带来，不并进 jar 的依赖：api 插件放在根构建的类路径上时，分步迁移里还在 9.x 的模块才能用自己那版 KSP。
- `build-logic/wow-gradle-plugin` 把同一份源码再编译一遍，示例与平台服务就此走用户走的路。它不得有自己的源码，守 `IncludedGradlePluginTest`。
- 每个模块只配置自己，不动别的项目：Gradle 的隔离项目与配置缓存才用得上。

### 契约是 api 模块的一个特性，不进类型 jar

契约和由它生成的代码，要编译 domain 才得出。装进类型 jar，类型就绑在 domain 的编译上，互相消费的两个上下文在构建里成环。所以类型 jar 只含类型，契约另出一个 jar，作为同一坐标的 Gradle 特性发布；服务凭类型上的属性 `me.ahoo.wow.contract` 自动找到它，版本与类型一致。跨仓库成环的，环上第一个先用 `-Pwow.contract.publish=false` 只发类型。

- 没取：装进类型 jar；另立坐标：Gradle 的公开 API 做不到一个项目发两个坐标而不破坏依赖它的项目；每个 api 另设契约项目：使用者永远多一个模块
- 守住：`ContractSplitFunctionalTest` `CrossRepositoryFunctionalTest`
- 来历：D435、D436

### 服务名写在提供方的契约里，调用方不配

调用方只依赖对方的 api 模块，要凭它找到对方的节点。所以由领域模块声明一次 `wow { service }`，契约带着它：调用方的 DNS 发现由它推出地址，服务自己的 Manifest 也以它为名，用别的名字运行就拒绝启动。契约没写服务名的，只能经 `wow.peers.<context>.url` 访问。

- 没取：让每个调用方配置对方的服务名，同一件事写多处；写在 `@BoundedContext` 上，一个服务可以托管多个上下文
- 守住：`ContractDirectoryTest` `WowContractFunctionalTest` `DnsPeerDiscoveryTest`
- 来历：D330、D335

### 别的上下文读到的状态类，由契约生成

每个发布的状态，在 api 模块里由 `contract.json` 生成一个 `<State>View`：类型不可空，又必有或默认值写得进代码的字段，非空；其余可空，不认识的忽略，所以拥有者加字段不破坏读者。兼容检查守的是同一份 schema，正好是拥有者承诺的样子。它只供整条读取；带 projection 的查询走 `dynamic()`，不为它把字段都放宽成可空。schema 定不出类型的字段，生成就失败，不猜。

- 没取：直接用领域里的状态类，读者就得依赖 domain；用 KSP 生成，它跑在 domain 里，而读者只依赖 api
- 守住：`StateViewSourcesTest` `WowContractSourcesFunctionalTest`
- 来历：D362

### 服务的 Kubernetes 清单只有 `wow-service` chart 一个来源

探针、优雅停机、内部端口与网络策略只在 chart 里写一次，随 Wow 发版。代码知道的（服务名、对端、Manifest 的路由）由构建写成 values（`generateWowHelmValues`），部署方只写镜像、副本、存储与网关在哪。不用 Helm 的，`generateWowKubernetes` 拿插件自带的同一份 chart 渲染出 Kustomize base。渲染用的 Helm，版本与 SHA-256 写死在插件里，不用 `PATH` 上的，在哪台机器上渲染都一样；不渲染就不下载。

- 没取：每个服务一套手写清单，改一处要改遍；用 Kotlin 另写生成器，同样的规则写两处，迟早不一样；Operator：节点靠数据库里的租约互相发现，没有要它协调的事
- 守住：`KubernetesChartTest` `KubernetesManifestsFunctionalTest` `WowContractFunctionalTest`
- 来历：D395、D465、D470、#6693

## 2. 配置键

宿主由 `WowPropertiesBinder` 把 `wow.*` 绑到属性类上，再装配节点。新的属性类加进它的 `ROOTS`，不标 `@ConfigurationProperties`：标了，bean 会用上应用自己的转换器，条件与未知键的检查却用不上，同一个键读出两个值（守 `ConfigurationMetadataTest`）。规矩有四条：

- 一个键只有一个读者、一份默认值，都在属性类里；宿主与平台服务要用，读同一个 bean。例外有两种：提供者的选项，默认值在它的 `ProviderOption`；自己接上的扩展（`cosid`、`cocache`）不注册属性 bean，用 `compileOnly` 的 Spring Boot 绑定器绑自己的键，默认值在自己的属性类里。守 `ConfigurationReadersTest`（例外列在里面）`ConditionalKeysTest`。
- 没人读的 `wow.*` 键拒绝启动：Spring 对它一声不响，拼错一个授权的键，放行一切的授权器就留在那里。10.0.0 前改名也不留别名，旧键照样拒绝，报错指向迁移指南。认得哪些，取自类路径上各模块的元数据与提供者声明的选项，所以这两个扩展也自带自己的配置元数据。守 `ConfigurationKeysTest`；仓库自带的配置文件守 `PositiveRulesTest`。
- 每个键都有说明，元数据与属性类一致，配置参考由它生成。守 `ConfigurationMetadataTest`。
- 每个键都有兼容级别，由 `ConfigurationKeyLevels` 分类并由元数据生成器写入：列进清单并写明理由（定位/身份/凭据/持久化值、运维开关或策略、调用方/处理函数/停机界限三者之一）的键为承诺键，元数据不加标记，10.x 内不变；属于实验特性或实验模块的标为实验键；其余一律自动标为调优键，10.x 次版本可改名、移除或改默认值（发布说明列出；移除调优或实验键的次版本登记到 `RetiredConfigurationKeys`，启动告警而不拒启，拼写错误的未知键仍拒启）。未归类的键默认落为调优键，不会意外冻结；`deploy/`、`examples/`、`platform/` 随仓库发布的配置不得设置调优键。守 `KeyLevelTest` `RetiredConfigurationKeysTest`。

### 配置键按承诺、调优、实验三级分类，而非按前缀拆树

正式版之后，未标记的键整个主版本内都不能改名、移除或改变语义；若把批次大小、轮询间隔这类内部调优参数一并冻结，整个 10.x 都无法随实现演进调整。所以把每个键分为承诺、调优、实验三级：只有清单里写明理由的键是承诺键，生成器自动给调优与实验键加上标记，避免漏分的键被意外锁死，并在文档站两份配置参考页展示级别。

- 没取：拆出 `wow.tuning.*` 前缀：会打断 `wow.subscription.*` 与 `wow.subscriptions.[<context>.<name>].*` 逐级覆盖的对称结构；在公开 API 里加注解或元数据新字段：清单放在不发布的 `testFixtures` 中不增公开面，标记写在标准 `description` 中可直接在 IDE 提示中展示，且不偏离 Spring Boot 元数据格式
- 守住：`KeyLevelTest` `ConfigurationMetadataTest`
- 来历：#10497

### 能推导的不设键，只影响快慢的优化不留总开关

键随正式版发布就拿不走；多一个，用户多一处能配错，每个开关又多出一条生产不走、却得一直测的路。所以默认值从已有的事实得出：后端与传输看配了什么（`auto`），状态缓存取自堆，查询并发取自连接池；键只作覆盖。量过又默认打开的优化（追加攒批、把本节点的提交直接交给订阅、查询上限随写压力升降）只留各处部署会不同的容量，内部常量不做成键。会改变答案的不在此列：计数缓存能让计数落后，所以关得掉。

- 没取：每项优化配一个 `.enabled`。追加队列有过：高负载时更快，低并发只多几个百分点的开销，没有人需要关它；真要用时再加键，不破坏谁
- 来历：D299、D303、D309、D324

### 起名

`KeyNamingTest` 守开关、策略、重试与取值的叫法，还有每个词用 kebab-case、映射的键用复数、各级末尾同名；只在一级有的键，列进它的 `LEVEL_ONLY` 并写明理由。要靠判断的没有测试，加键的人与审查的人看：上面那条“能推导的不设键”，映射之外用单数还是复数，只有一种后端认得的有没有放进 `ProviderOption`。规矩是：

- **能逐级覆盖的，每级末尾同名，越具体越优先**：全局、`wow.stores.<名字>`、`wow.aggregates.[<上下文>.<聚合>]`，如 `query.events.unpinned` 三级都有。
- **默认用单数，按名字逐个设的用复数**：`wow.subscription.*` 与 `wow.subscriptions.[…]`，`wow.peer.*` 与 `wow.peers.<上下文>.*`。我调谁写在 `wow.peers`，谁调我写在 `wow.callers`。
- **只有一种后端认得的，由它的提供者声明成 `ProviderOption`**：对所有实例写 `wow.<类型>.*`，对一个存储直接写在 `wow.stores.<名字>` 之下，不放进 `wow.query` 这类公共的组。

## 3. 平台给服务加装的模块

### 分析目录的订阅端单独发布，经 `wow-spring-boot` 装配

服务加 `wow-analytics-catalog-client` 才订阅分析目录：发布流的消息与换成数据集的转换（目录节点也用它）、订阅、存盘、配置键与健康状态都在里面。框架模块不提分析目录的路由、配置键、制品、包与类型；不加它时这些键按未知键拒启。

- 没取：留在宿主里，每个服务都带着一个平台服务的线上契约；像 `cosid` 那样只以 `compileOnly` 用 Spring Boot 的绑定器与条件，可订阅要接在节点、查询与健康之后装配，依赖的是 `wow-spring-boot` 本身；再分纯库与 starter，没有不用 Spring Boot 的使用者
- 守住：`CatalogDecouplingRulesTest` `DatasetCatalogAutoConfigurationTest` `DatasetCatalogMetadataTest`
- 来历：#10485

## 4. 平台基线

### 最低 JDK 21，生产用 JDK 25

阻塞的驱动调用都放在虚拟线程上，为什么见 [03](03-stores.md)。JDK 24 之前，虚拟线程在 `synchronized` 里阻塞会钉住载体线程，几个就能让节点的存储与主题调用全都不再返回。最低仍是 21，有虚拟线程就够；CI 的测试、镜像与生产用 25，在 24 以下启动时告警一次。

- 没取：为 JDK 21 把 Kafka 等调用挪到平台线程池。只治一处，还多出第二套执行方式
- 守住：`JdkCheckTest`（只管告警）
- 来历：D29、D368
