# 05 契约：Manifest 与 REST

一个服务对外说了什么、写在哪里、怎样改才不破坏读它的人。查询怎么执行、TypeScript 怎么读，见[查询与客户端](05-queries.md)；构建插件怎么分工，见[构建与配置](06-build-and-configuration.md)；每种变化怎么判，见文档站的[Manifest 与兼容](../docs/zh/guide/manifest.md)。

## 1. Manifest

```text
源码 ─编译器─▶ 模块的片段 ─构建时补 schema─▶ 合并成服务的 Manifest ─┬▶ 路由、命令解码、等待计划、查询准入
                   │                                             ├▶ OpenAPI、TypeScript 客户端
                   └─挑出对端要的─▶ api 模块的契约 ─▶ 别的服务       └▶ 提交的基线 ─▶ 兼容检查
```

- **片段**：领域分散在各模块，编译器按 `<context>/<module>.json` 各自写出片段与升级下限（不取根项目名、group 或代码源路径，免受检出目录与胖包影响，#11355），构建与启动按同套规则合并，重名就停。
- **schema 分两步得出**：编译器只有源码，列出类型；构建时加载编译好的类，按 Wow 的映射器补上 JSON Schema、查询关键字与状态指纹。运行时不生成 schema；只有状态指纹，内核从类上自己再算一遍，快照比的是它，不是 Manifest 里的，所以两边必须用同一个 `StateJson.fingerprint`，守 `SchemaIntrospectorTest`。
- **启动时再对一遍**：读的一侧按 Manifest 判归属与访问，写的一侧按类上的标注判，两边不同就会越权。所以归属、ID 来源、访问属性、命令与事件的名字、事件的修订号、内部标记等逐项比，有一处不同就不启动，守 `ManifestCheckTest`。schema 不比，敏感标记也在里面：它由构建从类生成，启动时不再核对。
- **不写进去的**：查询模型有哪些能力，取决于部署时选的存储，由查询路由的 `GET` 答；访问策略与固定租户是部署的事，见[安全](10-security.md)；数据集在运行时发布，有自己的目录。
- **谁读得到**：它列出全部路由、schema 与内部命令，所以公开端口默认不给（`wow.http.manifest.enabled`），内部端口总是给，守 `PublicManifestTest`。
- **给对端的契约**：别的服务要发这个上下文的命令，或读它发布的状态与事件，只依赖它的 api 模块。`META-INF/wow/contract.json` 是从片段里挑出来的那一部分，和由它生成的代码装在 api 模块自己的契约 jar 里，不在类型 jar 里。对端的节点从类路径上找到它，拿来校验要发的命令、跨上下文的等待计划，并解码收到的事件；不需要配置，也不必去问对方的服务。
- **给命令加字段**：只能可空、默认 null。滚动升级时，新节点转发来的命令带着它，旧节点不认识，值又不是 null，就拒收（#7534）；兼容检查拦下它。

**`$defs` 与服务路由内联 schema 的方言**是一套封闭关键字，由 `:manifest` 的 `SchemaDialect` 统一定义、校验并发布到 `manifest.schema.json`（公开文档剥离 `WOW_CLASS`），各读者同源读取（#10490，守 `SchemaKeywordRulesTest`）。`schemaOverrides`、补全片段、构建合并与节点启动均拒绝方言外关键字、非法取值与未知 `x-wow-*`；对端契约与拉取 Manifest 对未知 `x-wow-*` 告警放行。非标量类型一律写入 `$defs` 仅此一份（不论引用次数）；类对象总带 `properties`；`const` 仅作类型 ID；多态联合一律用 `anyOf` 引 `$ref` 并带 `x-wow-type-id`（仅把自己列为子类型的开放类，其自身对象写在联合内），子类型直接扁平写入自身定义、`@JsonUnwrapped` 成员直接展平进宿主且拒绝重名冲突，无 `allOf`（#10484，守 `CanonicalManifestDefsTest`）。对象标明类或属性且缺 `additionalProperties` 即封闭；映射键写在 `propertyNames`。各端读法一致，守 `SchemaDialectEnforcementTest` `SchemaDialectTest` `ShapeMatrixTest`。

### Manifest 只有一份格式

某一种语言的生成选项不进 Manifest：TypeScript 类型、OpenAPI 与对端的契约都从它来，加进一种语言的选项，别的读者就得认识它，而格式从 10.0.0 起冻结。

- 没取：给 Manifest 加各语言的扩展栏，让生成器各取所需
- 来历：#6550

### 一个类型只写一份 schema，收与发的差别由 `readOnly` 得出

计算属性由服务写出，从不读回。它在 schema 里标 `readOnly`；服务每次都写出的还列为必填，类型可空的不列。把这份 schema 当输入的，各自按 `readOnly` 不要求它：TypeScript 生成器、OpenAPI 的 `<名>Input` 组件、兼容检查。所以加一个计算属性总是加法。

- 没取：按收、发各放一份定义。两份迟早不一样，每个读者还要多认一种
- 守住：`InputComponentsTest` `ComputedPropertyCompatibilityTest` `inputParity.test.ts`
- 来历：D460、#6642

### schema 由映射器造出的模型直接生成并核对

标注只是 Jackson 的输入，照着标注再推一遍等于重写 Jackson，总有对不上的。所以构建时把 Wow 的映射器为每个类造出的序列化器与反序列化器走一遍（`WrittenModel`），直接由这份模型写出 JSON Schema，并与写出的结果逐路径核对，对不上就停止构建，不改写；状态指纹仍由类算出（见 [03](03-log-and-snapshot.md)），不跟着变。

- 没取：借第三方反射生成器（如 victools）再猜一遍，六天里每天新出 4 到 9 处不符，修不完；走 Jackson 的格式访问者，遇到类型 ID、对象标识、视图与值类不出声或答错
- 守住：`WrittenSchemaParityTest` `WrittenModelTest` `WrittenModelFactsTest`
- 来历：D73、D84、D504、#7812、#8862

### 没归类的 JSON 形状在构建时拒绝

描述错了，敏感值就落在没有标记的路径上，读的人也跟着读错；拒绝只让作者多写一段 schema。所以形状列成一张封闭的表（`ContractShapes`），每条归类都落在其中。对象标识、视图、写成数组的 bean 列为拒绝，没归类的序列化器也一样；出路是由模块声明 schema（`wow { schemaOverrides }`），或换一种写法。声明只解决描述不出：状态、事件与命令里，写出的样子自己读不回来的（如写成对象的枚举）或 Jackson 没有读法的值（如函数类型），声明了也拒绝，仅服务路由载荷豁免（#10389）。

- 没取：照反射猜测描述，错了再补规则；只按标注列白名单，漏掉不靠标注的，如模块注册的序列化器
- 守住：`ContractShapesStep4Test` `UnrowedTypeRefusalsTest` `ContractShapesTableTest` `ContractShapesInventoryTest`
- 来历：D504、#7959

### 查询常量由编译器按源码生成，拿不准就不生成

领域模块自己的主源码就用这些常量，等不到编译之后才补全的 Manifest。编译器问不了 Jackson，所以只往它能肯定是普通 bean 的类里走：少一个常量，查询改写路径的文本；多一个，补全片段时停下构建，由 `wow { queryLeaves }` 让路径止于那里，JSON 不变。

- 没取：由 Manifest 生成常量；平台包与抽象类以外一律往里走，`ObjectNode` 的 getter 就成了常量
- 守住：`QueryPathShapesTest` `StateQueryFieldsTest`
- 来历：D504、#7940

### 契约对比仓库里的基线，按值往哪边走判兼容

命令与路由的请求是别人发来的，只能收得更宽；路由的应答是别人读的，只能给得更少，多一个枚举值、必填变可选都算破坏。状态与事件两头都守：服务自己还要读回存下的，所以少一个枚举值、数字收窄也算破坏。升修订号只管自己的记录，不豁免读者；类型化的消费者读得到的最早修订号也不得升高。自己的历史读不回来，升主版本也不放行，除非写明放弃；漏的一处见 [01](01-events-and-schedules.md)。基线由服务提交，加法也记，评审时看得见。

- 没取：不分方向的一套规则，事件加枚举值算加法，旧的订阅方却读不了；对比上一个已发布的制品，服务不发布制品
- 守住：`SchemaCompatibilityTest` `ManifestCompatibilityTest` `ManifestCompatibilityFunctionalTest` `EventUpgradeFloorsTest`
- 来历：D76、D349、D363、#7644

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

## 2. REST

- 路径里只有上下文、聚合与 ID。租户、归属与空间取自认定的调用方；能跨作用域的，用 `Wow-Scope` 说在哪里行事，见[安全](10-security.md)。
- 命令是 `POST /{context}/{aggregate}/{id}/{command}`，创建可以不带 ID。每个查询模型一条路径 `…/{model}/query`：`POST` 查询，做什么写在请求体的 `kind` 里，`GET` 答它的能力。
- `GET …/{id}/state` 读一个聚合，可以指定版本、时刻，或至少到哪一版（`minVersion`，用来读到自己刚写的）；`…/state/trace` 逐次提交追溯。历史怎么重放，见[日志与快照](03-log-and-snapshot.md)。
- 错误一律是 `application/problem+json`。框架的码只在 `FrameworkErrors` 里定义一次，每个写明状态与能不能重试；两种客户端都照它，不各写一张重试表。
- OpenAPI 是 Manifest 的投影，只含公开端口的路由。宿主有 springdoc，就并进它的默认文档，路径或组件冲突则不启动。

### 路由保留上下文前缀

网关按第一段把请求转给服务；一个服务可以承载几个上下文，不同上下文的聚合可以同名。`/order/order/…` 这样的重复，靠给上下文起名解决，或由网关改写对外的路径。

- 没取：去掉前缀让路径短一截：两个上下文有同名的聚合就撞，网关也得逐个聚合配转发
- 守住：`FrozenHttpRoutesGuardTest`
- 来历：D313

### 命令的路由由命令名推出，不能自定义，也没有收任意命令的入口

编译器按上下文、聚合与命令名算出路由，写进 Manifest；服务端、OpenAPI 与两种客户端都照它走。合并时只允无变量或 `{id}` 路径变量。

- 没取：自定义路径、方法与变量（9.x 的 `@CommandRoute`、`@AggregateRoute`），身份就多出几处来源；按租户、归属各生成一套路由（9.x）；一个入口收所有命令（9.x 的 `/wow/command/send`），它绕过命令上“不开放”的声明
- 守住：`AnnotationSetTest` `:manifest CommandRoutesTest` `ManifestMergerVariableRoutesTest` `FrozenHttpRoutesGuardTest`
- 来历：D16、D104

### 只有平台自己发的命令，由命令类上的注解声明

标了 `@InternalCommand` 的命令，公开端口不挂它的路由，请求它与未知路径一样答 404；公开的 OpenAPI 与生成的 TypeScript 客户端里也没有它。Manifest 照列，并记 `internal`：内部端口、Saga 的 `derives` 与等待计划都要用它的名字。内部端口只收服务自己发来的，仍按 `wow.callers` 与本服务的授权判；替用户转来的同样答 404，见[安全](10-security.md)。

- 没取：只靠授权挡，漏写一条策略就对外开了；用配置关掉路由，Manifest、OpenAPI 与客户端就和实际的路由不一致
- 守住：`InternalCommandRoutesTest` `PublicCommandsTest`
- 来历：D388

### 上下文自己的 HTTP 路由也写进 Manifest

`@ServiceRoute` 标在宿主给的 bean 的函数上，编译器把它列进 Manifest 的 `routes` 并生成绑定。它因此像查询一样准入，再经授权，也进 OpenAPI 与客户端，受兼容检查。处理函数只拿到 `RouteCall`，看不到 HTTP 请求，所以能像决定函数一样测；读写用它给的 `queries` 与 `commands`，仍以调用方的身份。

- 没取：手写 WebFlux 路由，绕过准入，契约里也看不到；把视图存储的系统视图做成聚合来避开自定义路由，存储停机时的退化、初始数据、配置与 ID 都要跟着变
- 守住：`ServiceRoutesTest` `ServiceRouteTest` `ServiceRouteCompatibilityTest`
- 来历：D359

### 等待计划用自己的请求头，不用标准的 `Prefer`

等待写在 `Wow-Wait` 与 `Wow-Wait-Timeout` 里，写法见[跨上下文与等待](04-contexts-and-waits.md)。计划写错了、走不通，必须当场拒绝（`wow.wait.invalid`），不能悄悄换一种等法；`Prefer` 按 RFC 7240 只是偏好，服务端认不出就不理。标准头含义对得上的照用：期望版本用 `If-Match`，读状态带 `ETag`。内核只认一个期望版本，不为 `If-Match` 另设前置条件，所以指不出唯一版本的答 400；`*` 用在不总是创建的命令上不加条件，聚合不存在就照没带它那样答，不照 RFC 9110 答 412（[线上协议](../docs/zh/reference/protocols.md)）。

- 没取：`Prefer`（最初的设计）。标准里只有整秒的 `wait` 与 `respond-async`，写不出“等到哪一步、哪个订阅”
- 守住：`FrozenHttpRoutesGuardTest` `:http CommandRoutesTest`
- 来历：D98，改 D16；D355

### 公开端口的命令都经过 WebFlux，不另开直连

直连要与 WebFlux 逐项同答，还得在启动时按 Spring 的内部构成判断有没有会被绕过的过滤器与异常处理，漏认一个，宿主放在那里的检查就落空。这份代价要由量得到的收益来付，而收益没有量到。内部端口的 `FastForwardHandler` 只收节点间的转发，不受此限。

- 没取：命令先于 WebFlux、直接在 Reactor Netty 上处理（已删）。门槛事先定为每条命令 CPU 中位数至少省 10%；单节点、每秒 6,650 条、成对交替两轮，量得 4.6% 与 -4.5%；后一轮受后台干扰，前一轮没有，也不到门槛。峰值未量
- 来历：D655、#10292
