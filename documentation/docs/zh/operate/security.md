---
title: 保护部署
description: 怎样认证调用方、授权命令、只让系统自己的服务访问内部端口、Kafka 和存储，以及怎样不让个人数据进入一份永不修改的日志。
---

# 保护部署

Wow 服务有两扇门：公开端口，调用方在这里发送命令和查询；内部端口，系统自己的节点和服务在这里互相通信。**只需在领域模型中声明一次租户、所有者、访问策略与 `@Sensitive` 脱敏规则**，Wow 就会在命令写入、快照/事件查询、ClickHouse 数据集与控制台上一致执行，并配合网络策略守住双端口边界。背后的模型见[身份、租户与访问](../concepts/identity)。

## 推荐的生产安全边界

```mermaid
flowchart LR
    EXT["外部客户端 / 浏览器"] -->|"HTTPS + 令牌 / Cookie"| GW["CoSec 网关<br/>认证 · 路由授权 · 清除伪造请求头"]
    GW -->|"NetworkPolicy: onlyGateway<br/>CoSec-Identity"| PUB["公开端口 (server.port)<br/>wow.cosec.mode: gateway"]
    PEERS["集群对等服务 / 平台服务"] -->|"NetworkPolicy: wow.ahoo.me/platform<br/>Wow-Service + wow.callers"| INT["内部端口 (wow.internal.port)<br/>严禁对外暴露"]
    PUB & INT --> KERNEL["内核与查询引擎<br/>作用域 · 访问策略 · 字段脱敏"]
```

**三步生产加固主路径（CoSec 网关模式）：**
1. **前置 CoSec 网关：** 用 Kubernetes `NetworkPolicy` 限定只有网关能访问公开端口（`networkPolicy.public.onlyGateway: true`），服务开启 `wow.cosec.mode: gateway` 与 `server.request.header.forwarded.strategy: web-server`。
2. **封闭内部端口、Kafka 与存储：** 通过 `NetworkPolicy` 或防火墙阻断集群外访问，并通过 `wow.callers` 显式列出各对等服务可调用的命令白名单。
3. **补齐细粒度授权：** 对跨租户运维动作与需要按角色隔离的租户级读模型，注册 `CommandAuthorizer.operational` 与 `ReadAuthorizer` Bean。

## 检查清单 {#checklist}

- 只有网关能访问公开端口，除非由服务自己的 CoSec 做决定（[CoSec 在哪里决定](#where-cosec-decides)）。
- 平台之外永远访问不到内部端口、Kafka 和存储：用网络策略只让平台自己的 Pod 访问它们。`deploy/` 里的网络策略覆盖 MongoDB 和 migrate-data（`deploy/mongodb/networkpolicy.yaml`、`deploy/migrate-data/networkpolicy.yaml`），chart 为每个服务生成它自己的；Kafka 和其他存储的网络策略由平台自己提供。
- 网关自己写转发头，并去掉客户端发来的 `CoSec-Identity`；它从不把客户端发来的传下去。网关之后的服务显式设置 `server.request.header.forwarded.strategy: web-server`（默认为 `none`）。
- 如果公开 API 的模式不应对外公开，在网关或 Ingress 上限制 `GET /wow/openapi`，或设置 `wow.http.openapi.enabled: false`（`GET /wow/manifest` 在公开端口上默认关闭）。
- ops 控制台与数据目录控制台的安全响应头由它们前面的网关或 Ingress 设置；服务自己不设置（[把网关放在前面](#put-the-gateway-in-front)）。
- 调用方解析器认证发往公开端口的每个请求；CoSec 提供了一个。
- 服务说明了它的命令、读取和 `@ServiceRoute` 路由各由谁授权（[说明由谁授权](#say-who-authorizes)）。
- 第一个请求到达之前，CoSec 的文档已经发布到一个以 `maxmemory-policy noeviction` 运行的 Redis。
- 只按路由授权不够的地方，命令按动作授权。
- 每个服务列出其他服务可以在它的内部端口上调用的系统命令；有助于发现错误时，也列出领域命令和模型。
- `DISPLAY` 值不能到达对端的服务，关掉 `wow.query.sensitivity.display-shared`：否则能访问它内部端口的任何工作负载都能读到原值（[内部端口上的 `DISPLAY` 值](#display-values-on-the-internal-port)），它声明为揭示的事件流的每个读者也一样（[敏感值](../guide/published-streams#sensitive-values)）。
- 只有服务自己的节点、给它发命令的服务和 ops 能写它的命令主题，也只有它的 Saga 给其发命令的上下文能写它的回执主题：命令主题的每个写入方，都能让该上下文往它能写的任何回执主题写一条回执（[限制命令主题](#restrict-the-command-topics)）。
- 已发布事件流的记录从不携带节点的内部 `host:port` 地址（等待延续到另一个上下文时只携带服务名和节点 ID；见[已发布的主题](#published-topics)）；主题的 `Read` ACL 仍限定谁能读取其中的事件与状态。
- 数据库和消息代理的密码是密钥。
- 事件里没有你可能不得不删除的个人数据。
- 公共端口前的 CORS 策略只允许你自己页面的来源，用于认证的 cookie 只在必须时才跨站发送（`SameSite=None`）（[跨站请求](#cross-site-requests)）。
- 只有平台租户 `(platform)` 的主体持有平台角色：分析目录的角色、`view-store.system-writer`、ops 服务的 `ops.operator` 与 `ops.viewer`，以及 `wow.cosec.cross-scope` 中的角色。只有一个租户的部署把它的运维人员移到那里（[平台角色](#platform-roles)）。

## 认证调用方 {#authenticate-callers}

宿主用它的 `CallerResolver` 把每个请求变成一个调用方。没有解析器时，开发 profile（`wow.dev-profiles` 中的某个 profile）中的节点从任何客户端都能设置的 `Wow-User`、`Wow-Owner`、`Wow-Roles`、`Wow-Tenant` 和 `Wow-App` 请求头读取调用方，不带 `Wow-User` 的请求是默认租户的匿名调用方（[调用方是谁](../guide/http#who-the-caller-is)）。它会记录一条警告；其他节点拒绝启动，不论它绑定什么地址：回环的 `wow.internal.host` 并不表示开发模式，因为它会以匿名身份服务的公开端口在回环之外也能访问。公开端口监听在 Spring Boot 绑定它的地址上（`server.address`，不设置时是所有网卡）；这个地址不是回环网卡时，开发 profile 中的节点在启动时会说明：能访问它的任何机器都能指定调用方。有意匿名的服务用一个返回 `CallerResolver.ANONYMOUS` 的 `CallerResolver` Bean 表明这一点。解析器从不返回服务身份（`Caller.ofService`、`service = true`）：服务只在内部端口上声明自己，公开路由、运维路由和订阅路由对这样的调用方返回 403 `wow.auth.forbidden`，所以客户端发送的任何内容都不会被当作服务信任。公开端口的机器客户端是普通调用方，带着它的角色（`Caller.of(subject = "billing-job", roles = listOf("operator"))`）。

有两个主体前缀保留给框架自己：`service:`（服务身份）和 `system:`（自行发出命令的框架组件）。不是服务身份的调用方，其主体以其中之一开头时（不区分大小写，`System:importer` 也算），在每个路由上都答 403 `wow.auth.forbidden` 并说明这条规则，不论调用方来自哪个解析器；节点的准入也拒绝它，所以应用自己的代码用它以这样的前缀构造的调用方经网关发送命令也会被拒绝；读取侧同样如此：以这样的调用方经节点自己的 `QueryApi` 读取，不论读什么，都在读取任何东西之前得到同样的答复。不是终端用户发出的命令（服务自己的命令、定时器的命令）记录下来的调用方不带主体（`Command.recordedCaller`），所以它的决策以命令所在租户和作用域里的匿名调用方读取；以这个调用方读取对端或向对端发送命令时，对端看到的也是匿名调用方：服务模式的客户端所声明的根不带操作员。请给这样的客户端本服务自己的身份（以其 `wow.service`、未设置时以 `spring.application.name` 构造的 `Caller.ofService`），对端把它当作调用方服务本身；或者给别的主体：对端拒绝以保留前缀开头、又不是调用方服务自己的根。签发这类主体的身份系统请把它们改名。

::: warning wow-cosec 在 10.0 中是实验性的
`wow-cosec` 要求 CoSec 8.1.0 或更高版本，且所有 CoSec 模块版本一致：类路径上的 CoSec 版本过低或缺少所需接口时，`CoSecCallerResolver` 初始化会拒绝启动。`wow-cosec` 在 10.0 中仍是实验性的：它的接口尚未作为稳定 API 审查过，所以在 10.x 内可能改变。它的类型（`CoSecCallerResolver`、`CoSecCallerOptions`、`CoSecCommandAuthorizer`、`CoSecServiceRouteAuthorizer`、`CoSecActions`）以及宿主的 `CoSecAutoConfiguration`、`CoSecRouteMapAutoConfiguration` 和 `CoSecAuthorizersAutoConfiguration` 都是 `@ExperimentalWowApi`（[API 级别](../reference/api-levels)），`wow.cosec.*` 配置键也可能随之改变。只靠依赖和配置键启用 CoSec 的服务无需再做什么；在 Kotlin 代码里用到这些类型时，以 `@OptIn(ExperimentalWowApi::class)` 选择使用。一个 10.x 的次版本会去掉这个标记。不用 CoSec 的服务不受影响：其余 API 的级别不变。
:::

类路径上有 `wow-cosec` 以及 CoSec 的 starter 和 WebFlux 模块（`me.ahoo.cosec:cosec-spring-boot`、`me.ahoo.cosec:cosec-webflux`）时，除非应用自己定义了 `CallerResolver`，CoSec 的解析器就是宿主的解析器。CoSec 的管道认证每个请求并解析它的作用域，即决定这个请求时所在的应用和空间；解析器把 CoSec 构建的安全上下文变成调用方：

- **租户和主体标识**来自主体；CoSec 的默认租户 `(0)` 即 `wow.tenant.default`。没有安全上下文的请求，或者其主体未经任何凭据证明的请求，返回 401。标识为空白（空或纯空白）的主体证明不了任何身份：CoSec 在任何路由运行之前就拒绝指明它的凭据；应用自己的代码构造的这种主体的安全上下文返回 401，不论它有哪些角色。标识按原样使用，从不去除首尾空白。
- **所有者。** 主体是所有者级调用方，作用于它自己的聚合；除非它在请求的作用域中具有 `wow.cosec.tenant-level` 中的某个角色，这时它是租户级调用方，作用于它租户的每个聚合，例如为每个买家发货的员工。你自己的解析器用 `Caller.of(..., tenantLevel = true)` 说明这一点，这样的调用方没有所有者；没有所有者、也没有这样说明的调用方，只够得着不记录所有者的聚合。
- **空间**是 CoSec 作用域的空间。客户端在 `CoSec-Space-Id` 中指明它，只有当主体在那个空间中有角色时 CoSec 才接受；不带它时，请求处于 CoSec 的默认空间，这不是任何 Wow 空间。在 CoSec 宿主上，`CoSec-Space-Id` 是宿主自己的空间请求头：OpenAPI 文档以 `CoSec-Space-Id` 替代 `Wow-Space`，携带 `Wow-Space` 的请求会得到 400 `wow.request.malformed`，并指出应发送 `CoSec-Space-Id`。
- **应用。** 调用方的应用（`Caller.app`），也就是提交记录的请求事实 `app_id`，是 CoSec 作用域的应用：宿主自己的应用（`cosec.authorization.scope.app-id`）；没有时，是请求的凭据声明的应用（令牌的 `aud`、API Key 的 `app`）；再没有时，在 CoSec 网关之后，是网关转发的应用。客户端不能自己声明应用：CoSec 不读取 `CoSec-App-Id`。作用域没有应用时，调用方也没有应用。
- **角色和属性。** `Caller.roles` 列出主体在作用域空间中的角色（`Caller.hasRole` 检查归属，`roles` 为 `null` 时返回 `null`），与 `Caller.attributes` 分离：`"roles"` 从不是属性，也不能通过 `caller.claim("roles")` / `caller.claims("roles")` 读取。其余每个主体属性都以自己的名字成为一项声明，供访问策略读取（`caller.claims("departments")`）。CoSec 不告诉应用主体的策略，所以 `wow.cosec.tenant-level` 和 `wow.cosec.cross-scope` 只按角色指明调用方。在 CoSec 网关之后，声明就是网关转发的那些（`cosec.gateway.identity.claims`）。收窄或补充调用方的 `DecoratingCallerResolver` 应通过 `caller.toBuilder()` 派生调用方，以保留 `roles`（含 `null`）、`tenantLevel` 及其他已认证字段。
- **凭据种类。** `Caller.credentialKind`（保留属性 `Caller.CREDENTIAL_KIND`）报告 CoSec 验过的是自然人登录（`CredentialKind.PERSON`）还是工作负载 / API Key（`CredentialKind.WORKLOAD`），认证器未声明凭据时为 `null`；主体自带的同名声明一律忽略。由于 CoSec 对缺少 `cosec.kind` 声明的令牌（以及缺少 `auth.kind` 的转发头）默认按 `WORKLOAD` 处理，`credentialKind` 只用于选择查表或可见性分支（例如在 `DecoratingCallerResolver` 中对工作负载跳过按成员收窄），本身从不作为访问授权依据。
- **在别处行事。** 只有平台租户 `(platform)` 中、具有 `wow.cosec.cross-scope` 中某个角色的主体，才能在 `Wow-Scope` 里指明另一个租户或作用域。在别的租户中持有同一角色什么也不授予，边缘会拒绝持有者（[平台角色](#platform-roles)）。
- **服务。** CoSec 主体从来不是服务身份。服务只在内部端口上声明自己（[关上内部端口](#close-the-internal-port)）。

CoSec 怎样认证请求、怎样检查客户端声明的应用和空间，见 CoSec 的指南：[认证](https://cosec.ahoo.me/integration/authentication)、[应用与空间](https://cosec.ahoo.me/integration/web#app-and-space)。

Wow 不对应用的 `CallerResolver` 或其授权器（`CommandAuthorizer`、`ReadAuthorizer`、`ServiceRouteAuthorizer`）设置时间上限。永不应答的解析器或授权器会把请求拖过 `Wow-Wait-Timeout`，所以它调用的任何远程客户端都需要有自己的超时。

## 记录客户端地址 {#record-the-client-address}

每条命令记录客户端的 `User-Agent` 和地址（`user_agent`、`remote_ip`），每个都截断到 512 个字符。宿主默认把 Spring Boot 的 `server.request.header.forwarded.strategy` 设为 `none`，并在启动时记录生效的策略：这样直接访问的节点（没有网关，或前面的代理追加而非覆盖请求头）会记录连接的对端地址，不会被客户端伪造 `X-Forwarded-For` 写入事件流。在开发 profile（`wow.dev-profiles`）之外且开启客户端事实（`wow.http.client-facts.enabled`，默认开启）时，如果既未配置 `server.request.header.forwarded.strategy` 也未配置 `server.forward-headers-strategy` 而沿用宿主默认值，启动日志会以 `WARN` 级别发出提醒——因为在网关之后这会把网关地址永久记入追加式事件日志；在受信网关之后显式配置 `web-server`，或直连服务显式配置 `none`，均可消除该告警。在会覆盖 `X-Forwarded-For` 的受信网关之后（并由网络策略保证客户端无法绕过网关）部署时，显式设置 `server.request.header.forwarded.strategy: web-server`（`SERVER_REQUEST_HEADER_FORWARDED_STRATEGY=web-server`）；`wow-service` chart 声明只有网关能访问服务时（`networkPolicy.public.onlyGateway: true`）会替你设置它，除非 `config`、`settings` 或 `env` 已设置了策略。应用若设的是 Spring Boot 4.2 弃用的键 `server.forward-headers-strategy`（其中 `native` 即 `web-server`），它的取值照旧生效：这时宿主两个键都不设，因为两个键同时设置时 Spring Boot 不启动；启动日志那一行会指出应改用的键。不用 `framework`：CoSec 在它之下不启动，因为 Spring 的转发头转换器会把客户端写下的地址当作远端地址（[代理之后的客户端 IP](https://cosec.ahoo.me/integration/web#client-ip-behind-proxies)）；在 `web-server` 之下，CoSec 自己读取 `X-Forwarded-For`，信任一层代理（`cosec.authorization.remote-ip.max-trusted-index`）。

## 跨站请求 {#cross-site-requests}

调用方解析器凭 cookie 认证请求时（CoSec 的 `cosec.pipeline.allow-cookie-token`，或应用自己的解析器），另一个站点的页面可以让用户的浏览器向公共端口发送请求，连同 cookie，以用户的身份行事：跨站请求伪造（CSRF）。浏览器只对简单请求不先询问就跨站发送：只带少数几个请求头的 `GET`、`HEAD` 或 `POST`，有请求体时其类型是 `text/plain`、`application/x-www-form-urlencoded` 或 `multipart/form-data`。其他请求之前都有一次预检，即一个 `OPTIONS` 请求，由服务（或它前面的网关）的 CORS 策略回答；只有策略允许页面的来源，浏览器才发送请求。

所以会改变状态的路由不接受任何简单请求能构成的形式：

- **`POST`** 发往命令（聚合的命令、生命周期命令、作业命令）或服务路由时，要带 `Content-Type: application/json`（或 `application/<name>+json`），无论有没有请求体：不带就答 `415`。带了这个类型的 `POST` 就不是简单请求。三种方法里只有 `POST` 会改变状态，所以这条规则针对 `POST`。
- **请求体** 是其他类型或不带类型时，在每个接受请求体的路由上都是 `415`。
- **`PUT`、`PATCH` 与 `DELETE`** 总要预检，所以不带请求体时不需要类型：删除聚合的 `DELETE` 保持原样。
- **`GET`** 是读取，页面总能让浏览器发出一个（一张图片、一个链接）。服务路由的 `GET` 处理函数不得改变状态。

这些只在 Wow 自己的路由和服务路由（`@ServiceRoute`）上成立。应用自己的 `@RestController` 都没有：它的 `POST` 不带 JSON 类型也会被接受，带内部端口请求头（`Wow-Service`、`Wow-Call`、`Wow-Reveal`）的请求在那里也不会被拒绝。这样的控制器要自己检查类型，并且不信任这三个请求头。

CORS 策略只放行你自己页面的来源。Wow 的客户端（包括生成的客户端）在每个 `POST` 上都带这个类型；你自己的客户端也要如此。

## 说明由谁授权 {#say-who-authorizes}

开发 profile（`wow.dev-profiles`）之外，只有服务说明了它处理的每一类请求由谁授权，公开端口才会启动：命令、读取，以及声明了 `@ServiceRoute` 时的服务路由。这几类都不会因为什么都没配就对所有人开放；节点拒绝启动时会一次列出所有还没说明的类别。（打开 `wow.http.ops.enabled: true` 时，`GET /wow/ops/subscriptions`（动作 `wow:ops.subscriptions`）即使服务没有 `@ServiceRoute` 也同样由 `ServiceRouteAuthorizer` 决定。）下面任何一种都算说明：

| 由谁授权 | 怎样说明 | 覆盖哪些类别 |
| --- | --- | --- |
| 服务自己的授权器 | `CommandAuthorizer`、`ReadAuthorizer` 或 `ServiceRouteAuthorizer` Bean | 它自己那一类 |
| 服务入口上的 CoSec | 服务里装有 CoSec 的 starter 和 WebFlux 模块，并处于 `cosec.pipeline.mode: enforce`（其默认值） | 全部 |
| 前面的 CoSec 网关 | `wow.cosec.mode: gateway`，或 `cosec.pipeline.mode: gateway` | 全部 |
| 别的网关，或者没有人：端口对所有人开放 | 把该类型的 `ALLOW_ALL` 注册为 Bean | 它自己那一类 |

```kotlin
@Bean
fun commands(): CommandAuthorizer = CommandAuthorizer.ALLOW_ALL

@Bean
fun reads(): ReadAuthorizer = ReadAuthorizer.ALLOW_ALL

@Bean
fun serviceRoutes(): ServiceRouteAuthorizer = ServiceRouteAuthorizer.ALLOW_ALL
```

有三种设置说明的内容比看上去少：

- 只管 Wow 运维命令的授权器（`CommandAuthorizer.operational`、`operationalAuthenticated`、`operationalTenant`，或它们的 `allOf`）不算说明了命令由谁授权：其余命令它都放行。要在它旁边再给一个，`CommandAuthorizer.ALLOW_ALL` 也可以。
- 你自己的 `ReadAuthorizer` 和 `AccessPolicy` 都由查询面来问。查询面关闭（`wow.query.enabled: false`）时，状态、版本、时间点与 trace 的读取照常提供，却没有谁去问它们，所以有其中任何一个的节点在每种模式下都拒绝启动：开发 profile 中、由 CoSec 决定请求时，以及旁边另有 `ALLOW_ALL` 时也一样。没有查询面的节点，只有单独的 `ReadAuthorizer.ALLOW_ALL` 才算说明了读取由谁授权。
- 从转发身份取得调用方的主机（`cosec.pipeline.caller: forwarded-identity`）不在自己的入口上做决定：它要用别的方式说明由谁决定。

入口上的 CoSec 按路由授权；要对每条命令按动作检查，还需打开 `wow.cosec.authorizer.enabled`（[CoSec 在哪里决定](#where-cosec-decides)）。

## 授权命令 {#authorize-commands}

授权在准入时、命令运行之前进行：

- **按路由。** 在 CoSec 决定请求的地方，它的管道在路由运行之前，按一个资源上的动作为请求授权。
- **按动作。** 设置 `wow.cosec.authorizer.enabled: true` 后，CoSec 还会以调用方的身份为请求的每条命令和每次服务路由调用授权（[CoSec 在哪里决定](#where-cosec-decides)）。你自己的 `CommandAuthorizer` 也做同样的事。另一个服务经命令主题转发给本服务的调用方请求，两者还会在本服务的接收处再被询问一次（[见下](#where-cosec-decides)）。开关关闭时（默认），动作的检查是公开边缘上 CoSec 的流水线，服务在内部端口上的调用不经过它：节点按它的准入、它的调用方列表、它自己的命令授权器、内核的守卫和访问策略决定服务模式请求的调用方，没有 CoSec 的逐动作检查（[调用其他服务](../guide/calling-services#configure-a-peer-over-http)）。
- **按作用域。** 无论授权器怎么说，内核都会拒绝作用于调用方作用域之外的聚合的命令，如同聚合不存在（`404 wow.aggregate.not-found`），查询也只返回调用方可以看的东西（[授权读取](#authorize-reads)）。
- **按访问策略。** 有自己访问策略（其状态的 `AccessPolicy` Bean）的聚合，只在策略的 `write` 允许调用方修改它时才接受命令，取代作用域。被拒绝的调用方，若策略的 `read` 也对它隐藏该聚合，内核答 `404 wow.aggregate.not-found`，若它能读，答 `403 wow.aggregate.forbidden`；创建，以及改变聚合访问属性的命令，会在它留下的聚合上再检查一次。服务派生的命令和以服务自身身份发送的命令受信任；进程内客户端的默认调用方是匿名的，会被拒绝（[策略在哪里生效](../guide/ownership#where-a-policy-applies)、[哪些是受信的](../guide/ownership#what-is-trusted)）。

运维人员操作停放聚合的路由 `/wow/ops/parked`、删除不再计划的查询索引的 `/wow/ops/query-indexes/drop-unplanned`，以及按需立即触发定时任务与聚合定时器的 `/wow/ops/schedules/run-job` 与 `/wow/ops/schedules/fire-timer` 默认关闭（`wow.http.ops.enabled`）。打开后，它们的动作和读取按系统命令 `wow.ledger.*` 与系统动作 `wow.query.DropUnplannedIndexes`、`wow.schedule.RunJob`、`wow.schedule.FireTimer`（Wow 的运维命令）授权。除非有授权器决定它们（见下文），它们全部被拒绝（403 `wow.auth.forbidden`），默认从不放行，宿主在启动时发出警告。涉及所有租户的动作若来自只限于一个租户的调用方，无论授权器怎么说都会被拒绝（[见下文](#whole-service-actions)）。

运维动作不会打开调用方自己够不着的聚合。`/wow/ops/parked` 与 `/wow/ops/schedules` 下的路由，在询问授权器之前，先把调用方限制在条目、定时器或 `TENANT` 任务所属聚合的边界之内：

- **所有者与空间。** 读取要求调用方可以读这个聚合，动作要求可以修改它。所以管整个租户的运维人员要是租户级调用方：使用 CoSec 时具有 `wow.cosec.tenant-level.roles` 里的某个角色，不使用时由 `CallerResolver` 给出 `tenantLevel = true`；管所有租户的运维人员则为 `crossScope = true`。任务的实例属于租户：只比较空间，不比较所有者。
- **访问策略。** 有 `AccessPolicy` 的聚合按策略授予的范围触及：读取看它的 `read`，动作看它的 `write`，对租户级和跨作用域的调用方也一样。
- **没有状态。** 聚合没有状态时（创建命令停放了，或历史读不出来），没有所有者和空间可以比较。跨作用域的调用方够得着它，不在任何空间里行事的租户级调用方也够得着；聚合属于租户时，该租户里不在任何空间里行事的调用方都够得着。有访问策略时，没有调用方能在这些路由上触及它。
- **别的上下文。** 别的上下文的聚合，只有节点的 `NodeQueryApi` 能让调用方看到该聚合时才显示它的条目——Wow 自带的会读取本节点承载的上下文，以及类路径上带有 `*-api` 契约的每个对端（和 `wow.peers` 列出的对端），并按对端对调用方的裁决为准（无论是否列在 `wow.peers` 中，对端不可用或超时都会使读取或列表以 `503`/`504` 失败，而不会静默略去其条目；对端读不出其历史的聚合则不显示，与有访问策略的本地聚合一样）。这类条目从不在这里处理：到 [Ops 控制台](./ops-console)重试或跳过它。

调用方读不到的，应答是 `404`，与不存在的条目或聚合一样，列表也不包含它；调用方能读但不能改的聚合上的动作，应答是 `403 wow.auth.forbidden`。只有调用方也能读该条目时（按上面的边界，也按授权器的 `wow.ledger.Read`），动作的应答才给出条目的内容。对其他调用方，`retry` 与 `skip` 不带 `entry`，`mark-recoverable` 与 `apply-retry-spec` 应答 `200`，只含请求指明的 `subscription` 与 `aggregate`，过期的动作（`409 wow.ledger.stale`）也不说条目是何时停放的。

列表的一页条目可能少于 `limit`，甚至一条都没有，却仍有 `next`：把它原样作为 `after` 传回，直到它为 null。`next` 是加密的，不点名读到了哪里，也不点名略去了什么（每页随机抽取扫描预算以提高探测成本），只说明列表还没有结束。它只属于给出它的那次列表：自己编造的、改动过的、换了 `subscription` 或由别的租户的调用方传回的，应答都是 `400`。在负载均衡和重启之后，服务内任意节点都能接着读，自给出起至少 30 分钟；过期后同样是 `400`，从头列一遍即可。这里没有要配置的东西：各节点通过租约存储共享密钥（[PostgreSQL](./postgresql)、[MongoDB](./mongodb)）。滚动发布增删订阅的版本期间，若节点不提供列表余下的某个订阅，它应答 `503` 并附 `Retry-After`：把同一请求再发一次。

Wow 内置聚合的系统命令在公开端口上遵循同一规则：定时任务的命令（`POST /<context>/schedule/{id}/wow.schedule.enable-job`、`wow.schedule.reschedule-job` 和 `wow.schedule.disable-job`）以及聚合类型的快照重建（`POST /<context>/<aggregate>/wow.snapshot.rebuild-snapshot`）。除非服务的某个授权器决定它们，公开端口对所有调用方（包括匿名调用方）都拒绝它们（403 `wow.auth.forbidden`），宿主在启动时说明这一点。只管别的事、对不认识的命令不提异议的授权器不会放开它们：决定它们的授权器要说明这一点（`CommandAuthorizer.decidesOperational`）。CoSec 的授权器（`wow.cosec.authorizer.enabled`）决定它们，由策略把它们的动作（[见下文](#action-names)）授予运维人员。网关模式的服务没有 CoSec 授权器，用 `CommandAuthorizer.operational` 给出自己的授权器。公开端口拒绝它们，内部端口对经调用发出的调用方请求也同样拒绝：任务自己的命令、Saga 发出的命令，以及服务自己在内部端口上的调用（如 ops 的）照常发送。聚合的生命周期命令（`wow.lifecycle.*`）作用于聚合本身，与它的领域命令一样授权并检查作用域。

`CommandAuthorizer.operational` 构造决定它们的授权器：它只被问到 Wow 的运维命令（`CommandAction.isOperational`：定时任务的命令、快照重建、运维人员对停放条目的操作和对它们的读取 `wow.ledger.*`，以及 `wow.query.DropUnplannedIndexes`、`wow.schedule.RunJob` 和 `wow.schedule.FireTimer`），对其他动作不提异议。服务身份（`caller.service`）不会被问到：服务之间的调用是受信的，内部端口只把系统命令交给 `wow.callers.<service>.commands` 为它列出的服务。调用方的角色是 `caller.roles`（未知时为 `null`，例如不含角色的 `Wow-Call`）、`caller.hasRole("operator") == true`，不论由哪个解析器给出：开发调用方取自 `Wow-Roles`，CoSec 的取自主体在请求作用域中的角色，应用自己的解析器通过 `Caller.of(..., roles = ...)` 或 `caller.toBuilder()` 给出（`"roles"` 不放进属性）。服务的其他授权器也会被询问，各管各的事；授权器按框架对命令的了解来区分它们，而不是按名字的前缀。`CommandAction.isSystem` 对每个系统命令为真，生命周期命令也在其中，所以把「只有员工能发」这类规则放在 `isSystem` 上，会连所有者删除自己的聚合也一起挡住；`action.commandIs<ShipOrder>()` 比较命令的类，多个命令共有的标记接口也算：

<!-- sample: fragment -->

```kotlin
@Bean
fun operators(): CommandAuthorizer = CommandAuthorizer.operational { caller, action ->
    if (caller.hasRole("operator") == true) Authorization.Allowed
    else Authorization.Denied.of("Only an operator sends ${action.type.name}.")
}

@Bean
fun shipping(): CommandAuthorizer = CommandAuthorizer { caller, action ->
    if (action.commandIs<ShipOrder>() && !caller.tenantLevel) {
        Authorization.Denied.of("Only an employee ships an order.")
    } else {
        Authorization.Allowed
    }
}
```

测试用 `Caller.of(subject = "olivia", roles = listOf("operator"))` 构造带角色的调用方。

客户端永远不该发送的命令，例如由 Saga 记录的支付网关答复，应标注 `@InternalCommand`，而不是只靠策略挡住：漏配一条规则就会失守。公开端口不挂它的路由：无论策略怎样，请求它的应答都与任何未知路径相同：已认证的调用方得到 `404`，没有凭据则是 `401`；CoSec 的路由映射也不含它（[只在内部受理的命令](../guide/aggregates#keep-a-command-internal)）。内部端口照常受理 `wow.callers.<service>.commands` 许可的服务发来的调用，节点的授权器与对任何命令一样裁决它。

### 涉及所有租户的动作 {#whole-service-actions}

运维人员的有些动作涉及整个服务，而不是某一个租户。来自只限于一个租户的调用方时，这些动作在询问授权器之前就被拒绝（403 `wow.auth.forbidden`），错误详情说明它需要可以跨作用域行事的调用方：

| 动作 | 位置 |
| --- | --- |
| 运行 `SYSTEM` 或 `SHARDED` 任务，无论是否指明 `tenantId` | `POST /wow/ops/schedules/run-job` |
| `SYSTEM` 或 `SHARDED` 任务实例的定时器（`aggregate` 为 `schedule`，`key` 为 `tick`） | `POST /wow/ops/schedules/fire-timer` |
| 发给 `SYSTEM` 或 `SHARDED` 任务的命令：`enable-job`、`reschedule-job`、`disable-job` | 公开端口上的 `POST /<context>/schedule/{id}/wow.schedule.<command>`，以及内部端口上经由调用转来的调用方请求 |
| 对 `SYSTEM` 或 `SHARDED` 任务实例的停放条目的动作：`retry`、`skip`、`mark-recoverable`、`apply-retry-spec` | `POST /wow/ops/parked/<action>` |
| 删除不再计划的查询索引 | `POST /wow/ops/query-indexes/drop-unplanned` |
| 读取节点的订阅 | `GET /wow/ops/subscriptions` |

这些任务的实例位于默认租户 `(0)`，所以该租户的调用方与其他租户的调用方一样，只限于自己的租户。默认租户中若有节点不认识的任务的实例，也按这类任务处理。`TENANT` 任务以及其他所有聚合的定时器只涉及一个租户，该租户的调用方在授权器允许时可以操作它们。运行 `SYSTEM` 或 `SHARDED` 任务时指明 `tenantId`，仍然涉及所有租户：处理函数返回的命令中只有发往该租户的会被发送，但处理函数会完整运行，包括它们自己所做的事，并且任务的常规 tick 会等待这次运行。所以只限于一个租户的调用方不能靠指明自己的租户来运行这类任务；可以跨作用域行事的调用方指明 `tenantId`，则只发送那个租户的命令。

只有一个租户的部署同样需要这样的调用方。使用 CoSec 时，运维人员是 `(platform)` 中具有 `wow.cosec.cross-scope.roles` 里某个角色的主体（[平台角色](#platform-roles)），任务命令要指明任务所在的租户：`Wow-Scope: tenant="(0)"`；`fire-timer` 和停放条目的动作则从请求体的 `tenantId` 读取。因此，这类任务失败后要恢复，重试或跳过它的停放条目也要由这样的运维人员来做；`(0)` 的调用方仍然可以读取该条目。在 ops 服务中，`(platform)` 的 `ops.operator` 就能操作每个服务的条目，这些条目也在内，不需要别的角色：它的 `cosec` profile 已把 `ops.operator` 与 `ops.viewer` 列为跨作用域角色（[ops 服务与控制台](./ops-console#who-may-do-what)）。不使用 CoSec 时，由应用的 `CallerResolver` 给运维人员设置 `crossScope = true`。宿主的开发调用方从不跨作用域行事，所以在开发 profile 中，表中的每个动作都需要这样的解析器。

### 动作名称 {#action-names}

一条命令、一个服务路由在 CoSec 中只有一个名字，无论是 CoSec 决定 HTTP 请求，还是授权器在进程内决定命令，所以一条策略同时守住两者：

| 对象 | 动作 | 资源 |
| --- | --- | --- |
| 命令 | `<context>:<command>`，命令在 Manifest 中列出的名字：`eshop-ordering:CreateOrder`、`shop:wow.lifecycle.DeleteAggregate` | `<aggregate>/<id>`：`order/o-1` |
| 路径不带聚合 ID 的命令路由（创建命令、挂载或 `@Unaddressed` 命令，以及 `@AggregateId` 写在请求体中的命令） | `<context>:<command>` | `<aggregate>`：`order` |
| 一个聚合类型的快照重建 | `<context>:wow.snapshot.RebuildSnapshot` | `snapshot/<aggregate>` |
| 定时任务的命令 | `<context>:wow.schedule.EnableJob` 及其他任务命令 | `schedule/<job>` |
| 服务路由 | `<context>:<route>`：`analytics-catalog:publications` | `route/<route>`：`route/publications` |
| 查询或状态路由 | `http:<METHOD>` | 它的路径 |
| 单服务 `/wow/ops/*` 运维路由（`wow.http.ops.enabled: true`，不在路由映射内） | HTTP 管道：`/wow/ops/…` 上的 `http:<METHOD>`；进程内（`wow.cosec.authorizer.enabled` / `CommandAuthorizer` / `ServiceRouteAuthorizer`）：`<context>:wow.ledger.*`（含 `wow.ledger.Read`）、`<context>:wow.query.DropUnplannedIndexes`、`<context>:wow.schedule.RunJob`、`<context>:wow.schedule.FireTimer`、`wow:ops.subscriptions` | HTTP 管道：`/wow/ops/…`；进程内：`<aggregate>/<id>`（`wow.ledger.*`、`FireTimer`）、`<aggregate>/(none)`（`DropUnplannedIndexes`）、`schedule/<job>`（`RunJob`）、`route/ops.subscriptions` |

路径不带聚合 ID 的路由在 HTTP 路由准入时只按聚合类型 `<aggregate>` 评估，而进程内的命令则按目标聚合 `<aggregate>/<id>` 评估（请求体 `@AggregateId` 字段指明的 ID，或服务端选定创建 ID 之前的 `<aggregate>/(none)`：不带 ID 的创建命令在获得 ID 之前即完成授权，被拒绝的请求不会读写存储）。这类命令的策略都要同时写出带 ID 和不带 ID 的聚合类型。`http:` 动作上的策略从不覆盖命令路由和服务路由：它们处于各自上下文的命名空间。

谁能做什么，由 CoSec 的文档决定：平台的文档、每个应用的文档和每个租户的文档。编写它们请参考 CoSec 的指南，而不是本页：[策略语言](https://cosec.ahoo.me/policies/language)、[角色权限](https://cosec.ahoo.me/policies/role-permissions)、[测试策略](https://cosec.ahoo.me/policies/testing)。

### CoSec 在哪里决定 {#where-cosec-decides}

- **在自己做决定的服务中**（`cosec.pipeline.mode` 为 `enforce`，CoSec 的默认值），CoSec 的管道读取宿主根据服务 Manifest 构建的路由映射：它的命令路由和服务路由，使用上面的名字，取代 `cosec-routes.json`。内部命令的路由不在其中，因为公开端口不提供它们。应用自己声明了 `RouteMap` Bean 时保留它。这样的服务持有 CoSec 的签名密钥，并从 CoSec 的 Redis 读取文档（[CoSec 快速开始](https://cosec.ahoo.me/guide/quick-start)）。它的探针在每个端口上同样经过 CoSec：平台文档安装之前，Actuator 的 readiness 和 liveness 都回答 503，所以文档尚未发布时 kubelet 会重启 Pod；安装之后回答 401，除非有一条语句允许任何人 `GET` `/actuator/health/readiness` 和 `/actuator/health/liveness`。在部署服务之前发布文档，连同这条语句（[应用上的 Actuator](https://cosec.ahoo.me/integration/web#actuator-on-an-application)）。在网关之后，探针是匿名请求，可以通过。
- **在 CoSec 网关之后**（`wow.cosec.mode: gateway`），由网关决定。网关不加载路由映射，所以它的策略写的是请求路径上的 `http:<METHOD>` 动作，服务自己不按策略决定任何事（[以网关模式运行服务](#run-services-in-gateway-mode)）。

设置 `wow.cosec.authorizer.enabled: true` 后，`CoSecCommandAuthorizer` 和 `CoSecServiceRouteAuthorizer` 在进程内为每条命令和每次服务路由调用授权，无论它经哪条路径到达命令网关：按上面的动作，以它所来自的请求的主体、在那个请求的作用域中授权。只有 CoSec 自己做决定的地方才装配它们，这需要 CoSec 的 `AuthorizationChecker`：网关模式或关闭了 CoSec 的服务没有它，在那里打开这个开关会让节点拒绝启动并说明原因，而不是静默不起作用。开关默认关闭：没有它、也没有你自己的授权器时，在这样的节点能启动的地方（[说明由谁授权](#say-who-authorizes)），通过了路由的命令就被允许，上面内置聚合的系统命令除外。你自己的 `CommandAuthorizer` 与 CoSec 的授权器一同询问，命令需要两者都允许（[组合规则](../guide/spring-boot#beans-the-application-gives)）；只应在没有 CoSec 时才决定的、按你自己的角色授权的授权器，注入 `ObjectProvider<CoSecCommandAuthorizer>`，在存在它时不提出异议，平台服务就是这样做的。

不由请求携带的命令，CoSec 的授权器不提出异议：Saga、定时器或补偿发出的命令，定时任务的命令，以及服务在内部端口上自己的调用，即 saga 的调用或服务以自己身份发出的调用。CoSec 没有属于它们的请求可以决定。Saga、定时器或补偿的命令带着它自己的服务所准入的根命令的作用域和操作人；在进程内或经自己的命令主题发送时，不会为它询问任何授权器，CoSec 的或别的：它是服务自己的代码，谁可以引起它，已在准入引起它的请求或事件的地方决定。saga 在另一个服务内部端口上的调用，由那个服务以调用服务的身份授权。服务在内部端口上的调用由它的调用方列表决定（[关上内部端口](#close-the-internal-port)）。服务模式的请求不属于它们：它的调用方就是它的主体，没有任何凭证向本节点证明过这个主体，所以 CoSec 的授权器按下文拒绝它，运维命令也一样。内部端口不运行 CoSec 的流水线：开关关闭时，节点按它的准入、它的调用方列表、它自己的命令授权器、内核的守卫和访问策略决定这样的调用方的命令。

请求的调用方若不是 CoSec 为该请求认证的主体，CoSec 无法评估它，授权器拒绝它，Wow 的运维命令也一样（403 `wow.auth.forbidden`）。这样的调用方包括：你自己的 `CallerResolver` 映射成另一个主体或租户的调用方，它为没有凭据的请求给出的匿名调用方，你的代码在处理请求时以另一个调用方发出命令（`CommandClient.of(caller)`），以及服务在服务模式请求中为之担保的调用方。请以请求的调用方发出这样的命令，或者不用这个开关，改用你自己的授权器决定这类调用方。服务身份只在内部端口上接受，CoSec 不在那里运行，也不询问它。

另一个服务经命令主题转发给本服务的调用方请求，两端都为它授权：转发服务的授权器在调用方凭据得到证明的地方授权，本服务的授权器在接收处、读取命令体之前再授权一次。在那里与端口上一样，持有本服务某个平台角色的别的租户的调用方先被拒绝（[平台角色](#platform-roles)），然后按本服务自己的策略准入调用方，再授权。本服务的授权器被告知这个调用方是调用服务为之担保的（`CommandAction.vouched`），带着转发服务解析出的角色与属性，所在的租户和作用域由本服务决定；拒绝就是命令的答复，经它的等待返回，带着授权器的码和文字。授权器出错时没有给出答复，既不算拒绝，也不算放行：命令留在主题上再次尝试，和接收端 `wow.commands` 的任何技术失败一样。存储不可用时，分区暂停，不停放任何东西，等其中一条命令成功后继续；存储繁忙时，命令退避后再试；其他失败，以及超过订阅超时的一次尝试，在预算内重试，之后把聚合停放到失败台账，在那里可以重试或跳过这条命令，它之后的命令排在它后面等待。命令被停放后，对它的等待以 `FAILED`、`wow.subscription.parked` 结束，或在那之前到达自己的截止时间；计划止于 `ACCEPTED` 的请求两者都看不到。CoSec 的授权器拒绝这样的调用方，就像拒绝服务模式请求的调用方一样：打开开关时，转发给本服务的每个调用方请求都被拒绝，`403 wow.auth.forbidden`；只等到 `ACCEPTED` 的等待看不到它，但命令不会执行。请让这类调用方带着凭据以用户模式调用本服务，或者不用这个开关，改用你自己的授权器决定它们，它可以凭转发服务的担保放行。按角色决定的授权器，对这样的调用方要看 `vouched`：它的角色是转发服务的一面之词，不是本服务见过的凭证。转发服务以自己身份发出的命令、saga 和定时器的命令，以及本服务自己按主题路由的命令，都不带调用方请求的标记，在接收处不授权；带标记却没有调用方的记录也不授权。这个标记是写入方的一面之词，所以谁能写命令主题，决定了谁在这里被授权（[限制命令主题](#restrict-the-command-topics)）。

### CoSec 的拒绝 {#cosec-refusals}

CoSec 拒绝的请求在任何路由之前由 CoSec 回答：它的状态、它的响应头（`CoSec-Request-Id`，以及它设置时的 `Retry-After` 与 `RateLimit-*`）和它的 problem，即 `https://cosec.ahoo.me/problems/<type>` 加上 CoSec 的 `code`（`TOKEN_EXPIRED` 等）。这是默认的 `wow.cosec.problems: cosec`。设为 `wow.cosec.problems: wow` 时，回答体改为 Wow 的 problem，状态与响应头仍是 CoSec 的：

| CoSec 的拒绝 | Wow 的 `code` |
| --- | --- |
| `invalid-request`（400） | `wow.request.malformed` |
| `unauthorized`、`token-invalid`、`token-expired`、`token-revoked`（401） | `wow.auth.unauthenticated` |
| `forbidden`、`scope-rejected`（403） | `wow.auth.forbidden` |
| `too-many-requests`（429） | `wow.request.rate-limited` |
| `unavailable`（503） | `wow.auth.unavailable`，不带 `Retry-After`：CoSec 对它不设这个头 |
| `internal-error`（500） | 没有码，`about:blank`，与 Wow 自己的意外错误一样 |

CoSec 的 `type` 与 `code` 放在成员 `cosec` 里，`requestId` 和 `traceId` 保留 CoSec 的名字。CoSec 以后新增的拒绝类型保持 CoSec 的回答体。应用自己声明了 CoSec 的 `ProblemRenderer` 时，无论开关怎样，都由它写回答体；启动日志会说明由哪个渲染器写。

是否打开，取决于两件事：

1. **它是给自己做决定的服务用的。** 在推荐的部署里，大多数 401 和 403 由前面的 CoSec 网关答出，网关的回答体仍是 CoSec 的形状，因为这个开关属于服务。网关之后的服务打开它，客户端就会看到两种形状：网关给的 CoSec 形状和服务给的 Wow 形状，而原本只有一种。
2. **CoSec 的 TypeScript 客户端认不出这些拒绝。** 设为 `wow` 后，顶层的 `type` 与 `code` 是 Wow 的，`@ahoo-wang/cosec-fetcher` 不再能把令牌过期与其他拒绝区分开。直连服务、并用它刷新令牌的应用，要改读 `cosec.code`，或者把开关留在 `cosec`。

## 授权读取 {#authorize-reads}

查询、状态读取和 trace 分层授权，每一层收窄前一层允许的范围：

- **按路由。** 在 CoSec 决定请求的地方，路由路径上 `http:<METHOD>` 动作的策略放行或拒绝它（[动作名称](#action-names)）。在 CoSec 网关之后，由网关的策略决定。
- **按读取者。** 服务自己的 `ReadAuthorizer` Bean 决定调用方是否可以读取某个模型：给定调用方和它读取的东西（聚合类型或数据集、模型、操作、入口，以及调用服务是否为这个调用方担保），它在读取任何东西之前允许或拒绝这次读取，所以被拒绝的调用方得不到任何信息，连某个状态是否存在都不知道。模型的描述（查询路由的 `GET`，它的字段、操作符与预算）同样要问，操作是 `DESCRIBE`：被拒绝的调用方看不到这个模型的任何东西。拒绝答 `403 wow.auth.forbidden`，或授权器指明的其他码——[错误码表](../reference/error-codes)里的框架码（例如没有应用的请求答 `wow.query.malformed`），或通过宿主错误状态表解析的应用码。它按谁在读拒绝（角色、应用），从不按读的是什么拒绝。每个入口的每个调用方都会被询问，包括进程内的 `QueryApi.of(caller)`；不带调用方读取的受信任进程内代码不被询问。对等服务为调用方请求所做的读取，即内部端口上的服务模式读取，以调用服务为之担保的调用方被询问，授权器也被告知这一点（`ReadAction.vouched`，就像 `CommandAction.vouched` 告知命令的授权器）：本节点没有证明过这个调用方的任何凭据，它带着调用方的租户、作用域、主体、跨作用域能力和应用，不带角色或其他属性。按凭据所证明的东西决定的授权器拒绝这样的调用方。调用服务以自己身份所做的读取，不是被担保的。按路由的那一层不适用于这样的读取：内部端口不运行 CoSec 管道，前面也没有网关，所以除了调用服务可以读取的模型（`wow.callers.<service>.reads`，[关上内部端口](#close-the-internal-port)）之外，只由读取授权器决定这个调用方。
- **按作用域。** 查询准入把调用方的作用域加进每个查询，状态读取也检查它：租户总是加上；所有者只对 `Ownership.OWNER` 的聚合加上；调用方在某个空间里行事时，加上空间。租户级调用方没有所有者可比，读取整个租户；其他没有所有者的调用方，只读到不记录所有者的。调用方不在某个空间里行事时，不加空间。查询里的过滤条件不能放宽它。在事件上，所有者和空间是聚合当前的所有者和空间，每条流都记着它们（[谁能看到什么](../guide/event-queries#who-sees-what)）。
- **按访问策略。** 有服务自己的访问策略的聚合，按策略的 `read` 授予调用方的读取，用每个聚合的访问属性比较，取代作用域的所有者与空间：下推到每个查询，在状态读取时求值，也作用于该聚合的数据集（[策略在哪里生效](../guide/ownership#where-a-policy-applies)）。

**属于租户的聚合，租户里的每个调用方都能读取。** `Ownership.TENANT` 不记录所有者，所以作用域不加所有者：购物者和员工一样读取商品，所有者级调用方也读取它的租户和空间里所有这样的聚合。这对目录是对的，对只有某些角色才能读取的聚合就不对了。Wow 没有自己的读取角色，所以这样的服务要带一个读取授权器，拒绝没有该角色的调用方。平台的服务就是这样做的：运维服务的 `ReaderRole` 只放行查看者或操作员，分析目录的 `AnalyticsCatalogReaderRole` 只放行它的读者。不论 CoSec 是否在那里决定，运维服务的角色都决定对它条目的每次读取：在运维服务自己由 CoSec 决定时，CoSec 在查询路由上的 `http:` 策略先决定（[ops 服务与控制台](./ops-console)）。

<!-- sample: fragment -->

```kotlin
class ReaderRole : ReadAuthorizer {
    override suspend fun authorize(caller: Caller, read: ReadAction): Authorization =
        if (caller.roles?.any { it in OpsRoles.READERS } == true) {
            Authorization.Allowed
        } else {
            Authorization.Denied.of(
                "${caller.subject ?: "An anonymous caller"} may not read ${read.ref}: it needs ${OpsRoles.VIEWER} " +
                    "or ${OpsRoles.OPERATOR}.",
            )
        }
}
```

把它注册为 `ReadAuthorizer` 类型的 Bean；宿主按 Bean 顺序询问每一个，在读取任何东西之前。有两点要做对：

- **它按谁在读拒绝，从不按读的是什么拒绝。** 拒绝是 `403 wow.auth.forbidden`，或 `Denied` 指明的其他码（框架码如视图存储对没有应用的请求回答的 `wow.query.malformed`，或应用码）。调用方看到哪些行由访问策略决定：被它隐藏的聚合读起来就像不存在，状态读取返回 404 `wow.aggregate.not-found`。
- **受信代码不被询问。** 受信代码（`NodeQueryApi.trusted()`）和订阅的处理函数不带调用方地读取，读的是整个租户，作为节点自己的代码：不会为它们询问任何读取授权器。

读取授权器只授权读取。谁能修改属于租户的聚合由命令授权器决定（[授权命令](#authorize-commands)）：没有授权器时，路由放行的任何调用方都能发送它的命令。

## 把网关放在前面 {#put-the-gateway-in-front}

Wow 信任网关转发的身份，所以网关本身就是一条边界。每个部署都要满足两条要求：

1. **只有网关能访问公开端口。** 绕过网关访问到公开端口的客户端，可以自己发送一个 `CoSec-Identity`，冒充任何人。部署清单里的网络策略只让网关的 Pod 访问它，前提是集群的网络插件执行网络策略，且公开 Service 是 `ClusterIP`。
2. **网关覆盖服务信任的请求头。** 它根据自己接受的连接设置转发头 `X-Forwarded-For` 和 `Forwarded`，而不是把客户端发来的传下去或在后面追加；它还去掉客户端发来的 `CoSec-Identity`，只转发它自己校验过的身份，CoSec 网关在每条路由上都这样做，与配置无关。否则客户端可以自己选择地址或身份。

宿主看不到网络，所以启动时不检查这两条。

**控制台的安全响应头由网关或 Ingress 设置。** [ops 控制台](./ops-console)和[数据目录控制台](./analytics-catalog-console)是单页应用，由各自的服务从发行包的 `ui/` 目录以静态文件提供。这两个服务都不设置安全响应头，视图存储服务和其他任何 Wow 服务也不设置：没有 `Content-Security-Policy`、`Strict-Transport-Security`、`X-Content-Type-Options`，也没有防嵌入的头（`X-Frame-Options` 或策略里的 `frame-ancestors`）。请在访问控制台的地方设置它们，也就是控制台前面的网关或 Ingress。

**API 模式仅限内部使用时，不要把 `GET /wow/openapi` 暴露到公网。** `GET /wow/openapi` 在公开端口上默认打开（`wow.http.openapi.enabled: true`），方便 API 工具与 Swagger UI 开箱即用；它不包含 `@InternalCommand` 路由，而列出内部命令与完整模式的 `GET /wow/manifest` 在公开端口上默认关闭（`wow.http.manifest.enabled: false`）。在不希望对外公开 API 模式的生产部署中，请在网关或 Ingress 上拦截 `/wow/openapi`（或为该路由要求认证），或者设置 `wow.http.openapi.enabled: false`。

再次发送的命令，只有带着同一个请求 ID 才是同一条命令。客户端在丢失应答后重发命令时，要带上同一个 `Wow-Request-Id`，服务会把它当作重复请求应答，而不会执行两次。CoSec 开启时，没有 `Wow-Request-Id` 的命令取请求的 `CoSec-Request-Id` 作为请求 ID；CoSec 关闭时（`wow.cosec.mode: disabled`），不读 CoSec 的任何头。CoSec 网关为它转发的每个请求设置一次这个头，请求的重试（例如 Spring Cloud Gateway 在连接重置后的重试）会再次发送同一个值，所以服务把重试的命令当作重复请求应答。这种去重只对命令成立：服务路由的处理函数在重试时会再次运行，它经 `call.commands` 发出的命令以 `call.requestId` 去重（[服务路由](../guide/service-routes)）。请求同时带有两者时，以 `Wow-Request-Id` 为准。

### 以网关模式运行服务 {#run-services-in-gateway-mode}

在 CoSec 网关之后，服务不必再校验一遍令牌，也不必持有 CoSec 的文档。`wow.cosec.mode: gateway` 为此设置 CoSec 的默认值：`cosec.enabled=true`、`cosec.pipeline.mode=gateway` 和 `cosec.jwt.enabled=false`。应用自己设置的 `cosec.*` 键仍然优先。在这个模式下，除非应用自己设置了 `server.max-http-request-header-size`，CoSec 会把服务器的请求头上限从 8 KB 提高到 16 KB：在请求的其他请求头之外，给网关转发的身份（`cosec.pipeline.identity.max-size`，8 KB）留出空间。它的启动日志说明生效的上限，超过上限的请求以 431 回答并指明这个上限（[服务器在路由之前拒绝的请求](../reference/http#server-refusals)）。

```yaml
wow:
  cosec:
    mode: gateway
```

网关认证并授权每个请求，把它校验过的内容放在 `CoSec-Identity` 中转发：主体、主体的租户，以及作用域的应用、空间和角色。服务从中读取调用方。它不持有 CoSec 的签名密钥、文档或 Redis，也没有 `AuthorizationChecker`：在网关的决定之外，调用方还能做什么，由服务自己的授权器决定。`wow.cosec.mode: disabled` 关闭 CoSec（`cosec.enabled=false`），用于不带网关运行的服务。eShop 的服务和 Wow 的平台服务（ops 服务、视图存储和分析目录）在 `cosec` profile 下以网关模式运行。

**只有网关能访问网关模式的服务。** 它相信收到的任何 `CoSec-Identity`：其他能给它发请求的人，声称是谁就是谁。要在网络上保证这一点：像部署清单那样，用只放行网关 Pod 的网络策略，然后声明它：在 `cosec.pipeline.identity.only-gateway-can-reach: true`（`COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true`）声明只有网关能访问它之前，服务不会启动；开着隐藏方法过滤器（`spring.webflux.hiddenmethod.filter.enabled`）时也不会启动。`wow-service` chart 只在你设置 `networkPolicy.public.onlyGateway: true`（默认关闭）且它的公共 NetworkPolicy 开启（`networkPolicy.enabled`，默认开启）时写出这个声明：设置它，就是你担保集群的网络插件执行 NetworkPolicy、没有东西绕过 Pod 网络到达这些 Pod，并且那条策略放行的 `networkPolicy.public.from` 只有网关的 Pod。在此之前，网关模式的服务不会启动：CoSec 拒绝启动，并指出 `cosec.pipeline.identity.only-gateway-can-reach`；这些事实成立后，设置 `onlyGateway: true`。eShop 与平台服务的部署 values 都设置了它。`from` 放行的每个 Pod 都能向服务声称任何身份：`from` 中有条目不按标签指明 Pod（`podSelector` 为空或没有、`ipBlock`）时，它放行所到之处的每个 Pod，chart 拒绝写出这个声明；条目不点名命名空间时也拒绝：Pod 的标签由它所在命名空间的所有者设置，只按标签、不限命名空间的规则让每个命名空间的所有者都能冒充网关。条目在 `namespaceSelector` 里用 `kubernetes.io/metadata.name` 点名网关的命名空间，或者不带 `namespaceSelector`，表示 release 自己的命名空间；chart 的默认值没有点名，所以在你点名之前不渲染（[网络策略](./kubernetes#network-policies)）；`from` 还放行别的 Pod 时，不要打开 `onlyGateway`，服务在你于声明成立之处自己写出它、或改变它的模式之前不会启动。`publicService.type` 不是 `ClusterIP` 时 chart 也拒绝写出这个声明，因为 NodePort 或 LoadBalancer 会绕过网关，把到达节点端口或负载均衡器的流量转发过来；有监控抓取 HTTP 端口时也拒绝，因为抓取方必须被放行到那里：把指标放到单独的端口上。这个声明还依赖 chart 看不到的东西：网络插件执行 NetworkPolicy；没有别的策略向这些 Pod 放行更多（NetworkPolicy 是叠加的）；Pod 上没有接入第二个网络；Pod 所在节点上没有你不像信任网关那样信任的东西（NetworkPolicy 总是放行 Pod 自己所在的节点）；集群的 RBAC 不允许别人对这些 Pod 做 port-forward 或 exec。不执行 NetworkPolicy 的插件会忽略策略，这时能访问端口的人都能声称任何身份。chart 的安装说明写明它检查了什么、声明依赖什么。`config`、`settings` 或 `env` 自己写出这个键时，声明是你的，chart 一概不检查，也不设置 `SERVER_REQUEST_HEADER_FORWARDED_STRATEGY`。以其他方式部署的服务，在它的网络让这句话成立之后自己写出它。不带这个请求头的请求是匿名的，解析器以 401 回答；CoSec 以 400 回答无法读取的请求头，以 401 回答早于 `cosec.pipeline.identity.max-age`（60 秒）的请求头。详情见 CoSec 的指南：[网关之后的服务](https://cosec.ahoo.me/integration/web#services-behind-the-gateway)、[信任边界](https://cosec.ahoo.me/guide/security-model#trust-boundaries)。

**服务只在自己相信这个请求头的地方转发它。** 在网关模式下，或作为从转发身份取得调用方的主机（`cosec.pipeline.caller: forwarded-identity`），服务为一个请求发出的用户模式调用、解析其他服务访问策略的调用、Wow Insights 门户的数据集 BFF，以及平台控制台的视图存储中继，都带上该请求的 `CoSec-Identity`。由 CoSec 自己校验令牌、或 CoSec 关闭的地方，请求里的 `CoSec-Identity` 是客户端自己写的，它们都不转发。没有 CoSec 模块的主机无从得知这个请求头是谁写的，同样不转发。如果这样的主机前面有网关写入它，就用 `wow.peer.forwarded-headers: Authorization, CoSec-Identity` 声明，对等服务的调用和 Wow Insights 门户的数据集 BFF 就会带上它。所以受其他服务访问策略约束的数据集来源，要在网关之后，或者拥有该策略的服务用自己的 `CallerResolver` 或 `AccessResolveCallerResolver` 从另一个转发的请求头读取调用方，才能解析；否则按拒绝回答。

### 配置 CoSec Gateway {#configure-the-cosec-gateway}

CoSec Gateway（`cosec-gateway-server`，镜像 `ghcr.io/ahoo-wang/cosec-gateway`）基于 Spring Cloud Gateway，Wow 的端到端测试在 eShop 和平台服务之前运行的就是它，使用下面的设置。它们是上面两条要求在这个网关上的写法：

- **它是边缘。** `server.request.header.forwarded.strategy: none`（Spring Boot 4.2 的键；镜像从 CoSec 8.0.0-beta.6 起运行在 Spring Boot 4.2 上）：它从不把客户端的 `Forwarded` 或 `X-Forwarded-For` 当作自己的远端地址，而 Spring Boot 在 Kubernetes 上的默认做法会这样做。
- **它只写一次客户端地址。** 从 Spring Cloud Gateway 4.1 起，X-Forwarded 头过滤器只为 `trusted-proxies` 匹配的对端写入，所以只设 `for-append: false` 不起作用。`trusted-proxies: ".*"` 加上 `for-append: false`，把它接受的对端写成唯一的 `X-Forwarded-For`，替换客户端带来的值；`forwarded.enabled: false` 不发送服务会优先采用的 `Forwarded` 头。
- **它重试丢失的连接，从不重试回答。** `Retry` 过滤器在 `IOException` 或 `TimeoutException` 时把请求重发一次，`POST` 也一样：重试带着同一个 `CoSec-Request-Id`，或客户端的 `Wow-Request-Id`，所以服务把重试的命令当作重复请求回答；服务路由的处理函数则会再次运行，它发出的命令以 `call.requestId` 去重（[服务路由](../guide/service-routes)）。`series: INFORMATIONAL` 不匹配任何最终状态，所以不会重试任何响应。连接池中的连接最多空闲 15 秒，所以很少会复用到已经消失的 Pod 的连接。
- **它按自己 Redis 中的 CoSec 文档做决定。** 网关从 Redis 读取 CoSec 8 的文档（schema 2：平台文档，以及每个应用、每个租户各一份），这个 Redis 必须以 `maxmemory-policy noeviction` 运行：网关在启动时检查它，不满足就不启动。在流量到达之前用 `cosec-migrate publish --to-redis` 发布文档：平台文档存在之前，网关对每个路由的请求都回答 503，并报告自己未就绪。没有任何 Wow 服务连接这个 Redis。它在内存里保留多少文档，由它的堆（四分之一）决定，而不是由某个设置决定：2 GiB 堆约保留 14,500 份典型的租户文档，要保留更多就给它更大的堆；指标 `cosec.snapshot.bound` 和它的启动日志会说明算出的结果。Redis 启用了 ACL 用户时，给网关的用户授予 CoSec 的[存储](https://cosec.ahoo.me/operations/storage#redis-keys)一页为数据面列出的键；缺少它们，网关启动时以 `NOPERM` 失败。
- **它只把身份转发给声明了的路由。** 只有指向已注册服务的路由（`lb://`），或元数据写了 `cosec-identity: true` 的路由，才会收到 `CoSec-Identity`。下面的路由指向 Kubernetes Service 的 URL，所以每条都带这个元数据；缺了它，路由后面的服务读不到调用方，以 401 回答。不要把它加到指向第三方的路由上。
- **它不转发凭据。** 默认情况下，它会从转发的每个请求中去掉 `Authorization` 请求头、API Key 请求头、`authorization` 查询参数和 `authorization` Cookie。网关模式的服务不读取其中任何一个。
- **探针在它自己的端口上，Actuator 在另一个端口上。** 镜像在 8080（客户端使用的端口）上提供 `/livez` 和 `/readyz`，在管理端口 8081 上提供 Actuator（`/actuator/health`、`/actuator/prometheus`），CoSec 不对 8081 做任何授权：把它留在集群内部。按文档做决定的网关，只要在应用端口上通过 HTTP 暴露了 `health` 以外的 Actuator 端点，就不会启动。端到端清单的探针用 `/livez` 和 `/readyz`；就绪要等平台文档和各预热租户的文档装好。

<!-- sample: .github/ga-e2e/gateway/gateway.yaml#settings -->

```yaml
server:
  port: 8080
  # The gateway is the edge: it never takes a client's Forwarded or X-Forwarded-For as its remote address. Spring
  # Boot defaults to the web-server strategy on Kubernetes, which would (run 7 recorded the claimed 203.0.113.9).
  # Spring Boot 4.2's key, which the image (on Spring Boot 4.2 from CoSec 8.0.0-beta.6) reads.
  request:
    header:
      forwarded:
        strategy: none
spring:
  data:
    redis:
      host: redis
      port: 6379
  cloud:
    gateway:
      server:
        webflux:
          # The X-Forwarded headers filter writes X-Forwarded-* only for a peer trusted-proxies matches (Spring Cloud
          # Gateway 4.1+); unset, it writes none and the service sees the gateway's own address. Every peer matches:
          # the gateway is the edge, its peer is the client (the forwarded strategy none above), and
          # for-append: false writes that peer as the one X-Forwarded-For, whatever the client sent.
          trusted-proxies: ".*"
          x-forwarded:
            for-append: false
          # Only X-Forwarded-For carries the client's address on: a Forwarded header the services would prefer over
          # it is not sent.
          forwarded:
            enabled: false
          # Connections to a service's pods idle at most 15 s: a pod that died stays in the endpoints a little
          # while, and a pooled connection to it answers a reset; shorter than that, a stale one is rare.
          httpclient:
            pool:
              max-idle-time: 15s
          # Every route retries a request once when its connection fails (reset, refused, timed out), POST
          # included: Wow deduplicates a command by its request id, the client's Wow-Request-Id or else the
          # CoSec-Request-Id the gateway sets once per exchange, and a retry carries the same one
          # (the "a resent request keeps its request id" scenario, through the flaky upstream below). A response is
          # an answer and never retried (series INFORMATIONAL: no final status matches).
          default-filters:
            - name: Retry
              args:
                retries: 1
                methods: GET,POST,PUT,PATCH,DELETE
                series: INFORMATIONAL
                exceptions: java.io.IOException,java.util.concurrent.TimeoutException
```

每条路由把一个上下文的路径前缀发往它的服务：

<!-- sample: .github/ga-e2e/gateway/gateway.yaml#routes -->

```yaml
# Each service by its context prefix. A route takes the CoSec-Identity of a permitted request only when
# it opts in (metadata cosec-identity: true) or targets lb://: these target a Kubernetes Service's URL.
routes:
  - id: eshop-catalog
    uri: http://eshop-catalog-service
    predicates: [Path=/eshop-catalog/**]
    metadata: { cosec-identity: true }
  - id: eshop-basket
    uri: http://eshop-basket-service
    predicates: [Path=/eshop-basket/**]
    metadata: { cosec-identity: true }
```

网关用 CoSec 的签名密钥（`cosec.jwt.secret`）校验每个请求的令牌，按文档决定请求，并转发身份。它的设置和文档的格式属于 CoSec：[部署网关服务](https://cosec.ahoo.me/operations/deployment)、[第一批文档](https://cosec.ahoo.me/operations/storage#the-first-documents)、[配置](https://cosec.ahoo.me/operations/configuration)。网关上粗粒度的文档，例如让任何已认证主体通过的文档，把每个调用方能做什么留给服务自己的授权器决定。

网关的 Pod 带有 `app.kubernetes.io/component: gateway` 标签，也就是服务公开端口的网络策略在网关的命名空间里所放行的标签，这个命名空间由每个服务的 values 点名。

## 关上内部端口 {#close-the-internal-port}

内部端口承载平台的节点和服务之间转发的命令、等待信号、同步调用和读。平台内部是受信环境：内部端口不用令牌，它的边界是网络。谁能发信号，谁就能伪造任意命令的结果，所以：

1. **把它留在平台之内。** 不能有公网负载均衡、Ingress 或端口映射指向它，并用网络策略只让平台自己的 Pod 访问它。Kafka 和存储也一样。
2. **用 `wow.internal.host` 把它绑定到内网网卡。** 不设置时，开发 profile 中的节点绑定 `127.0.0.1`，其他节点绑定本机名字解析到的地址，这个地址是公网地址时拒绝启动；你指定的地址按原样使用，只要它是其他节点能访问的主机与端口。节点的内部地址只是主机与端口：DNS 名、IPv4 字面量或放在方括号里的 IPv6 字面量，加上 1 到 65535 的端口。带路径、查询、片段或用户信息的 `wow.node.address`，以及不是这样的主机的 `wow.internal.host`（带下划线的名字），会拒绝启动并指出该键；两者都没有设置时推导出的地址也一样，即本机名字解析到的 IPv6 地址的作用域是对端读不了名字的网卡（名字里有 `-` 或空格）时。开发 profile 的 `127.0.0.1` 总是合格的。
3. **每个请求都声明自己的服务。** 节点或服务在每次转发、信号、调用和读的 `Wow-Service` 请求头里放上自己的服务名，即 `wow.service`，没有时为 `spring.application.name`。服务名由字母、数字、`.`、`_` 和 `-` 组成，以字母或数字开头，最多 253 个字符；服务名不符合的节点不会启动。这个请求头是声明，不是凭据：它能发现配置错误，例如某个服务的列表不允许的调用，或者发到另一个服务节点上的转发。
4. **每条路由只接受它服务的那些服务。** 转发，以及待机和激活路由（`GET /wow/node/standby`、`POST /wow/node/activate`），只接受同一个服务的节点：没有这个请求头时返回 401 `wow.auth.unauthenticated`，来自另一个服务时返回 403 `wow.auth.forbidden`。等待信号和内部成员表路由（`GET /wow/internal/members`）接受任何声明了自己的服务，没有请求头时返回 401。同步调用（`Wow-Call`）或读接受任何声明了自己的服务，并以该服务的身份（主体 `service:<name>`）处理；没有声明服务的请求返回 403。saga 的调用是该服务自己派生的命令。调用的等待只指明发起节点的服务名和节点 ID，从不携带内部 `host:port` 地址：等待的来源属于另一个服务的调用去掉等待后继续。每个发信号的节点在自己这一侧把 `(service, node)` 解析为内部 `host:port`（同一服务内从活着的租约成员解析，跨服务经对端发现与 `GET /wow/internal/members` 解析），并在连接前校验解析出的地址是不带路径、查询、片段或用户信息的主机与端口。服务模式客户端的请求就是它所声明的调用方：对端把它当作这个调用方的请求来决定，包括聚合的所有者与空间、访问策略和授权器，拒绝其公开端口所拒绝的（没有授权器决定的运维命令、内部命令、框架命名空间中的请求 id），并记录这个调用方（[调用其他服务](../guide/calling-services#configure-a-peer-over-http)）。公开端口以 403 拒绝 `Wow-Service` 和 `Wow-Call`，也以 403 拒绝解析器返回为服务身份的调用方：服务身份受访问策略、运维授权器（`CommandAuthorizer.operational`）和揭示原值的读取信任，只在内部端口上被接受。
5. **在有帮助的地方，列出每个服务可以调用什么。** 在 `wow.callers.<service>` 下，以调用方声明的名字为键，`commands` 列出该服务可以调用的命令，`reads` 列出它可以读的模型。两者都是可选的：没有 `reads` 时，服务可以读所有模型；`commands` 则是合在一起的两份列表。领域命令在没有条目点名任何领域命令时全部开放，一旦点名，就只开放点名的那些；系统命令（`wow.*`，例如删除、恢复、重建快照）不点名就永远不能调用。所以只点名系统命令的 `commands`，仍然开放所有领域命令。上下文的命令接收处对任何携带其他服务身份（`caller.service = true`）的非转发命令记录执行同样的 `commands` 许可检查，在读取命令体之前以 `wow.call.command-forbidden` 拒绝未允许的命令（包括 `@InternalCommand` 与未列出的 `wow.*` 系统命令）。这些列表用来发现错误，挡不住谎报名字的 Pod。服务名按服务声明自己的名字书写。Spring 的绑定只按字母（不分大小写）和数字比较条目的名字，而环境变量写不出短横线或点，所以 `WOW_CALLERS_ORDERINGSERVICE_COMMANDS_0` 写出的是条目 `orderingservice`。当某个服务没有自己的条目，而按这种比较就是它名字的某个条目列出了命令或读取时（`ordering-service` 与 `orderingservice` 并存，反过来也一样，或与 `Ordering_Service` 并存），它调用的每条命令、读取的每个模型都会以 403 被拒绝，并指出这些条目，节点对每个这样的条目警告一次；该服务仍可读取 Manifest。什么都没列出的条目不限制任何服务，也不会把任何服务挡在外面。请在配置中写该服务的条目。确实有两个服务这样命名时，各自在方括号中写自己的条目，Spring 按原样比较方括号里的名字；没有列表的条目也算数，该服务仍可调用所有领域命令、读取所有模型：

   ```yaml
   wow:
     callers:
       "[ordering-service]": {}
       "[orderingservice]":
         commands: [Checkout]
   ```

   当 `wow.callers` 中有两个或多个条目共用同一个绑定名（例如 `ordering-service` 和 `orderingservice`）时，节点会在启动时记录一条警告并点名这些条目，因为每个条目都被当作各自独立的服务，而环境变量只会落到不带方括号的那个条目上。

eShop 的 ordering 服务把这些组合在一起。它的 basket 服务同步调用一条命令，别的都不调用；它的 inventory 和 payment 服务为跨进它们的等待发信号，这不需要配置项：

<!-- sample: examples/eshop/ordering/ordering-server/src/main/resources/application.yaml#internal-port -->

```yaml
wow:
  # One node, its data in memory, for trying the service out. The `mongo` profile serves it from MongoDB, the `postgres`
  # profile from PostgreSQL; the `kafka` profile connects it to the other contexts; without it, the node on this machine
  # keeps its topics in its JVM (wow.transport), where the inventory does not see the commands its sagas send.
  internal:
    port: 9093
  # The basket service's checkout calls this command gateway synchronously, on the internal port
  # alone, naming itself (Wow-Service): the internal port is reachable by the shop's own pods alone,
  # so a service that names itself is taken on that network's word, and may name the buyer the order is for.
  callers:
    eshop-basket-service:
      # The commands the basket may call, a list that catches a misconfiguration: its checkout
      # submits the order, and nothing else. A system command (wow.*: delete, restore, transfers) is never
      # called unless listed here.
      commands:
        - eshop-ordering.order.SubmitOrder
```

它的 Kubernetes 网络策略（由 Wow 的 chart 渲染）就是边界。第一条只让网关的 Pod 访问 HTTP 端口；第二条只让本服务的节点、eShop 的其他 Pod 及其对端访问内部端口：

<!-- sample: deploy/helm/wow-service/templates/networkpolicy.yaml -->

```yaml
{{- include "wow-service.validate" . -}}
{{- if .Values.networkPolicy.enabled }}
{{- $name := include "wow-service.name" . -}}
# The public port: reachable from networkPolicy.public.from alone, the gateway's pods by default (labelled
# app.kubernetes.io/component: gateway, in the namespace the values name), which verify the callers. Enforced where the cluster's
# network plugin enforces NetworkPolicy.
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: {{ $name }}-public
  labels:
    {{- include "wow-service.labels" . | nindent 4 }}
spec:
  podSelector:
    matchLabels:
      {{- include "wow-service.selectorLabels" . | nindent 6 }}
  policyTypes:
    - Ingress
  ingress:
    - from:
        {{- toYaml .Values.networkPolicy.public.from | nindent 8 }}
      ports:
        - port: http
          protocol: TCP
    {{- if and (include "wow-service.metricsEnabled" .) (eq (include "wow-service.metricsPort" .) "metrics") }}
    - from:
        {{- toYaml .Values.networkPolicy.metrics.from | nindent 8 }}
      ports:
        - port: metrics
          protocol: TCP
    {{- end }}
---
# The internal port: the cluster channel, the wait signals and the calls of other services. It takes no token: a node
# names its service on each request (Wow-Service), and this policy is the boundary. It admits the service's own nodes
# (wow.ahoo.me/service), the pods of its platform (wow.ahoo.me/platform, from partOf), the peers it calls (their wait
# signals come back to it, admitted by wow.ahoo.me/service in their namespaces; NetworkPolicy works at L4, so an
# admitted peer reaches the whole internal port, not the signal path alone), and networkPolicy.internal.from. Where the
# network plugin does not enforce NetworkPolicy, keep the internal port off every network but the platform's.
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: {{ $name }}-internal
  labels:
    {{- include "wow-service.labels" . | nindent 4 }}
spec:
  podSelector:
    matchLabels:
      {{- include "wow-service.selectorLabels" . | nindent 6 }}
  policyTypes:
    - Ingress
  ingress:
    - from:
        - podSelector:
            matchLabels:
              wow.ahoo.me/service: {{ $name }}
        {{- with .Values.partOf }}
        - podSelector:
            matchLabels:
              wow.ahoo.me/platform: {{ . }}
        {{- end }}
        {{- range include "wow-service.peers" . | fromJsonArray }}
        {{- if .service }}
        - podSelector:
            matchLabels:
              wow.ahoo.me/service: {{ .service }}
          {{- if and .namespace (ne .namespace $.Release.Namespace) }}
          namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: {{ .namespace }}
          {{- end }}
        {{- end }}
        {{- end }}
        {{- with .Values.networkPolicy.internal.from }}
        {{- toYaml . | nindent 8 }}
        {{- end }}
      ports:
        - port: internal
          protocol: TCP
{{- end }}
```

不执行网络策略的网络插件会忽略它们。这时要用别的办法，例如节点的防火墙，让内部端口只在平台的网络上可达，因为没有别的东西关得上它。公开端口也一样：没有策略把它限制给网关，网关模式的服务就不能声明只有网关能访问它。

**加密。** 内部端口按设计使用明文 HTTP/1.1 与 HTTP/2（h2c）。平台内的流量必须加密时，把服务放进带双向 TLS 的服务网格，例如 Istio 或 Linkerd。Wow 在内部端口上没有原生 TLS，也没有这个计划。

### 内部端口上的 `DISPLAY` 值 {#display-values-on-the-internal-port}

服务要读取对端 `@Sensitive(DISPLAY)` 字段的原值，必须明确要求：订阅处理函数的 `context.queries.revealed()` 在每次读取对端模型时都带上 `Wow-Reveal: display`。读取的根是调用方服务自己的，并且对端共享它的 `DISPLAY` 值（`wow.query.sensitivity.display-shared`，默认开启）时，对端返回原值。代表终端调用方的读取，不论由谁转发，对端都以 403 拒绝；公开端口拒绝这个请求头。`CONFIDENTIAL` 值对每个读取方都保持脱敏。

Wow 不在内部端口上认证服务。能访问某个服务内部端口的工作负载，可以在 `Wow-Service` 里声明任何服务名，在 `Wow-Call` 里声明服务自己的根，再用 `Wow-Reveal` 读到该服务 `DISPLAY` 值的原值。限制谁能访问内部端口，用上面的网络策略，或者用能认证工作负载的服务网格，是运维方的控制手段。

`DISPLAY` 值不能离开本服务时，关掉 `wow.query.sensitivity.display-shared`。这时它不向任何对端揭示，不论对端声明自己是哪个服务，要求揭示的读取一律以 403 拒绝。它发布的每个事件流也都遮盖这些值，契约声明为揭示的也一样。它自己在进程内的揭示读取不受影响。这个控制不取决于是谁在问。保持 `wow.query.sensitivity.display-comparable` 关闭（默认）的部署，过滤条件也无法用范围条件逼近 `DISPLAY` 值，无需服务认证，就在 `DISPLAY` 值周围有了一道屏障。

遮蔽 `DISPLAY` 值是一种显示控制，不是保密：默认过滤条件不会比较它的原值，开启 `wow.query.sensitivity.display-comparable` 后范围条件才能逼近它。`@Sensitive` 管的是查询和读取返回什么，不管 Wow 存储什么，它也不是静态加密（[脱敏止步之处](../guide/queries#where-masking-stops)）。

## 限制命令主题 {#restrict-the-command-topics}

Kafka 也在平台之内，而命令主题是一个入口：`wow.<context>.commands` 上的记录不经端口对请求的那些检查就会执行：接收处按 `wow.callers` 检查携带其他服务身份的非转发记录，按上下文自己的租户策略和保留目标准入带有调用方的记录，并对转发服务标为调用方请求的记录按服务的平台角色判定、为它授权，但谁能写这个主题，谁就能随意写出调用方、这个标记、提交的 causation 以及操作人、租户和作用域。记录不签名。用 Kafka 自己的认证和 ACL，让只有给这个上下文发命令的服务能写它的命令主题：它自己的节点、Saga 和定时器给它发命令的上下文、向它转发调用方请求的服务，以及发送运维人员操作的 ops。对 eShop 的 ordering 上下文，payment 服务会给它发命令：

```bash
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:ordering --operation Write --topic wow.eshop-ordering.commands
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:payment --operation Write --topic wow.eshop-ordering.commands
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:ops --operation Write --topic wow.eshop-ordering.commands
```

其他主体在这个主题上都没有 `Write` ACL。启用授权器并且 `allow.everyone.if.no.acl.found=false`（代理的默认值）时，没有 ACL 的主体会被拒绝。[Kafka](kafka#topics) 列出了每个上下文拥有的主题以及谁写它们。为了让服务在启动时检查自身命令主题、回执主题和已发布状态主题的持久性（`describeConfigs`），还需为其主体授予这些主题上的 `DescribeConfigs`（`DESCRIBE_CONFIGS`）权限：`Read` 和 `Write` 只蕴含 `Describe`，不包含 `DescribeConfigs`（[持久性](kafka#durability)）。

**命令主题的写入方也在写回执。** 记录的 `replyTo` 指明回执要回到哪个上下文，以及回执针对的 Saga 执行和聚合。接收命令的上下文把回执（拒绝，或在记录要求时的提交）写到那个上下文的回执主题 `wow.<context>.receipts`，无论记录指明的是哪个上下文、哪次执行、哪个聚合。所以对一个上下文命令主题的 `Write` 权限，包含让这个上下文为任意执行和聚合写一条回执（拒绝或提交），写进它的主体能写的任何回执主题。

回执不签名，读取它的上下文也分不清这是它的 Saga 发出的命令的回执，还是它从未发出的命令的回执：指明回执主体的内容（命令的 id 和类型、Saga 执行、causation、操作者、作用域和请求头）都来自命令主题的写入方写下的记录；只有结果是服务方上下文自己的（错误或提交的结果、版本、它决策过的命令的聚合）。它的 Saga 像处理任何回执一样处理它：

- `@OnRejected` 处理函数会做补偿，`@OnCommitted` 处理函数会继续往下走，都在执行所属聚合 `replyTo.ref` 的租户中（服务方的接收处不检查它），带着回执携带的操作者、作用域和请求头；
- 一条拒绝如果指明了它的 Saga 没有的订阅，或指明的 Saga 不接收其拒绝的命令类，会停放它所指的聚合；命令类型不在它的契约中的回执也一样；
- 回执按命令 id 和种类在内存中去重：一条伪造的回执若复用了 Saga 确实发出的命令的 id 并先被读到，真正的回执就会被当作它的副本丢弃。

记录的等待上下文同样是写入方写的：服务方节点经内部端口把等待的信号发给它指明的节点（[关上内部端口](#close-the-internal-port)），提交回执还会把链条的其余部分带到接收方上下文的 `@OnCommitted` 一跳。台账操作也一样：只要记录带有 `causation`，且其 `replyTo` 指明 ops 上下文（两者都是写入方的一面之词），接收处就接收 `wow.ledger.*` 命令，即对其上下文某个停放条目的操作（重试、跳过、标为可恢复、重试规格）。所以一个上下文命令主题的写入方，可以像运维人员一样处置该上下文的停放条目，其中包括因回执而停放的命令（跳过会丢掉回执）。运维路由在没有授权器决定时拒绝这些操作；在主题上，唯一的检查是它的 ACL。

划定这一点的是回执主题的 ACL。只给服务方上下文的主体授予给它发命令的那些上下文的回执主题的 `Write` 权限，其他的都不给。对 eShop 的 ordering 上下文，它接收 payment 上下文的 Saga 发来的命令，又因为发布失败台账，还接收 ops 上下文的操作：

```bash
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:ordering --operation Write --topic wow.eshop-payment.receipts
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:ordering --operation Write --topic wow.ops.receipts
```

命令主题的 `Write` 权限也只给信任到这一步的主体。这包括它们彼此信任：命令主题的每个写入方都能经由它触及该主题其他发送方的回执主题，因为服务方上下文能写其中每一个。上例中，`payment` 和 `ops` 都能经由 `wow.eshop-ordering.commands` 触及对方的回执。

代理仍在应答上下文的节点、而节点写不了某条回执时（主题缺失、没有 `replyTo` 指明的分区、拒绝它写入，或某个分区不接受写入），接收处停放那条命令并写明该主题：该聚合在主题上的后续命令排在它后面，它们的等待以 `FAILED` 结束，直到它被重试或跳过；分区里的其他聚合继续处理（[Kafka](kafka#topics)）。命令主题的写入方可以对它选中的聚合这样做，只要指明一个该上下文写不了的回执主题，或其中写不了的分区。

记录还说明命令是否由提交派生（`causation`）：写上它就是声称这是服务端派生的命令，像 Saga 的命令一样受信任。不是派生的，记录说明是谁发送的（`caller`），目标的访问策略比较其中的声明。能写这个主题的一方写这两者和写操作者一样容易，所以主题的 ACL 是唯一的边界。在访问策略下，两者都没有的记录被拒绝。记录还说明它是否由转发服务为调用方请求写入（`relayed`）：服务的命令授权器在接收处只询问这样的记录，不询问别的记录，所以不写这个标记或不写调用方的写入方在那里不被授权；和记录的其余部分一样，这个标记是写入方的一面之词。`assigned` 也是，它表示创建命令的 ID 由准入选定：设置了它、而请求已在另一个聚合上提交的记录，会得到那次提交的回答，与直接指定那个聚合的记录一样，且只在其调用方能触及那个聚合时。调用方的声明在主题保留期内留在主题的记录里（[主题上的命令](../reference/protocols#commands-on-a-topic)）。

## 已发布的主题 {#published-topics}

已发布事件流的记录会到达它的主题的每个读者，平台之外的系统也一样。记录不带客户端地址（[事件中的个人数据](#personal-data-in-events)），也不带节点内部地址。当等待没有过截止时间，并且它下一跳是事件流所在上下文之外另一个上下文的订阅，或者没有指明上下文时，记录携带调用方的等待，但只指明发起方服务名与节点 ID（`service`、`node`）。发布方节点只凭等待本身和它自己的上下文判断，不读另一个上下文的契约：它手里的契约副本可能比那个上下文旧。平台内的读者在自己这一侧经对端发现（或 `wow.peer.services.<service>`）和 `GET /wow/internal/members` 把 `(service, node)` 解析为发起节点的内部端口；外部读者永远看不到内部 `host:port` 地址。在发布方上下文里继续或结束的等待，或者过了截止时间的等待，不放进记录。

主题的 `Read` ACL 仍划定哪些主体可以读取事件流的事件、状态以及服务与节点标识。

## 写错的设置 {#mistyped-settings}

写错的安全设置会悄悄保留默认值，而有些默认值允许一切。所以任何 `wow.*` 键未知时，宿主都拒绝启动；`wow.callers` 和 `wow.peers` 下每一项的键也会检查。

## 事件中的个人数据 {#personal-data-in-events}

事件是事实。日志永久保存它们，Wow 既不提供删除事件，也不提供加密粉碎（crypto-shredding）。在模型里要为此做好打算：

- 尽可能不让个人数据进入事件，例如姓名、地址、电话号码和关于某个人的自由文本。把它们保存在可以删除的读模型里，例如投影的表或另一个服务，并在事件里放一个不透明的 ID。
- 决定函数需要个人数据时，让它通过领域服务读取，而不是把数据带在事件里。
- [预留键](../guide/unique-keys)（例如必须唯一的邮箱地址）在日志和预留里都只保存摘要，从不保存原文。摘要同样无法从日志里删除。它是假名化，不是匿名化：能读到存储的人猜一个值，就能验证它对不对，所以它仍是个人数据（[键保存成什么](../guide/unique-keys#what-is-stored-of-a-key)）。聚合 id 不是这样的键：它按原文保存、按原文写进日志行，所以个人数据要先取哈希再作 id。
- 提交的操作人记录为不透明的 ID。每次提交都会记录请求事实：已认证的应用，以及对公开端口上的请求，客户端的远程地址和 User-Agent，即 `remote_ip` 和 `user_agent`。IP 地址和 User-Agent 属于个人数据，一旦写入就无法删除。它们留在请求到达的那个服务里：服务发布到状态主题、供其他上下文读取的记录，以及 ClickHouse Sink 默认写入的历史行（`wow.clickhouse.sink.include-client-facts: false`）两者都不带，`app_id` 和宿主的请求事实照常写入。你自己的 Sink（`SinkProvider`）两者都会收到，收到的 `@Sensitive` 值也没有脱敏：运行时只对发布流脱敏和剔除，所以目的地不该持有的内容要由这样的 Sink 自己去掉（[脱敏止步之处](../guide/queries#where-masking-stops)）。把事件日志以及显示这些事实的服务日志都当作含有个人数据的数据来对待，并据此设置日志的保留期。`wow.http.client-facts.enabled`（默认 `true`）可以关闭地址和 User-Agent 的记录：设为 `false` 时，公开端口两者都不记录。不要再往 `wow.http.request-facts` 里加其他个人数据。CoSec 的设备 ID `CoSec-Device-Id`（CoSec 的 TypeScript 客户端从每个浏览器发送）就是这样的数据：只有应用把它列在那里时 Wow 才记录它。
- 快照、数仓和检索索引都从日志派生：在那里删除一行，并不会删除事实。

## 平台角色 {#platform-roles}

平台角色是服务凭其名称授予全平台权力的角色：分析目录的四个角色（`analytics.catalog.admin`、`analytics.catalog.approver`、`analytics.catalog.editor`、`analytics.catalog.viewer`），视图存储的 `view-store.system-writer`（它写每个租户都读的系统视图），ops 服务的 `ops.operator` 与 `ops.viewer`（它们对每个服务、每个租户的停放条目执行操作和读取，见[ops 服务与控制台](./ops-console)），以及 CoSec 的跨作用域角色（`wow.cosec.cross-scope.roles`）。身份服务可能允许租户的管理员授予任意名称的角色，所以角色的名称本身证明不了什么：平台角色只对平台租户 `(platform)`（`Caller.PLATFORM_TENANT`）的调用方有效。

- **在边缘拒绝。** 别的租户的调用方持有平台角色时，它的请求在每个路由上都答 403 `wow.auth.forbidden`，不论调用方来自哪个调用方解析器，并且在路由读取请求之前。详情说明这条规则（"The caller of tenant acme holds view-store.system-writer, a platform role, which counts only for a caller of tenant (platform)."）。角色被拒绝而不是被丢弃，持有者因此知道原因。
- **在接收处同样拒绝。** 另一个服务经本服务的命令主题转发来的调用方请求，在本服务的命令接收处按本服务的平台角色判定，与端口上一样：别的租户的调用方持有其中之一时被拒绝，码与详情相同，在本服务准入这个调用方、询问它的授权器之前，经命令的等待答复；止于 `ACCEPTED` 的等待看不到它，命令也不执行。判定的是本服务的平台角色，不论转发服务声明了什么：本服务声明的角色凭它自己的授权器和访问策略授予权力。没有被转发服务标为调用方请求的记录（本服务自己经主题路由的命令也在其中）在那里不按它们判定；这个标记是写入者的一面之词（[限制命令主题](#restrict-the-command-topics)）。服务在内部端口上为之担保的调用方不带角色；服务自己的代码为 `CommandClient` 构造的调用方不按它们判定：这条规则立在调用方进入服务的地方，即它的边缘和接收处。
- **在代码中声明。** 服务以 `PlatformRoles` bean 声明它的平台角色，宿主把所有这样的 bean 合在一起；没有配置键指明它们。CoSec 的集成加上它配置的跨作用域角色：配置的名称只会增加拒绝。租户自己的角色仍属于租户，`view-store.shared-writer` 也是。
- **平台租户是保留的。** `(platform)` 是平台自己的调用方的租户。固定在这个租户的聚合类型只接受该租户的调用方和服务自己的代码发出的命令：别的租户的调用方，其命令落在这里时，由内核以 403 `wow.auth.forbidden` 拒绝，不论它有什么角色，作为边缘规则之后的兜底。转换器由调用方的请求做出的命令属于这个调用方，按它变成的类型受此询问，所以转换器不能把别的租户的调用方带进来。saga 派生的命令、定时器和作业的命令是服务自己的代码，不受此询问；服务模式客户端的命令属于它的调用方，要受此询问。
- **没有豁免。** 只有一个租户的部署把持有这些角色的账号移到 `(platform)`，在 CoSec 或签发它们的任何身份服务中。
- **开发调用方。** 宿主的开发调用方从不跨作用域行事：`Wow-Roles` 设置角色，其中的平台角色只在 `Wow-Tenant: (platform)` 时有效。

服务也可以保留目标（`ReservedTargets`，`@ExperimentalWowApi`），例如视图存储保留它的所有者 `(shared)` 和 `(platform)` 的系统视图：服务的解析器给出的任何调用方都可以在 `Wow-Scope` 里指明它们。保留目标授予的仅此而已：它不带来到达范围（只有跨作用域的调用方能到达每个租户，在运维路由上也是如此），也不带来别的目标；谁能在那里写入由授权器决定。指明的租户不是调用方自己租户的保留目标，在那里只开放受其所有者限制的聚合，调用方此时处在目标的作用域里。即：不受访问策略约束的 `Ownership.OWNER` 聚合，或其策略要求该所有者的受约束聚合（`ownerAndSpace(caller)`，单独出现、作为 `allOf` 的一项，或出现在 `anyOf` 的每个分支里，视图存储的策略就是如此）。`Ownership.TENANT` 的聚合不记录所有者，所以默认规则和 `ownerAndSpace(caller)`（在这里只比较空间）都不把调用方限制在某个所有者上，只按声明判定的策略也一样，目标会向任何声明被接受的调用方开放那个租户的聚合。对它们的读取和命令一律答 403 `wow.auth.forbidden`，在每个入口都是如此，服务路由的 `call.queries` 与 `call.commands` 也包括在内。策略导致的拒绝会说明怎么改：对 `Ownership.OWNER` 的聚合，在策略里加上 `ownerAndSpace(caller)`，或不要保留该目标；对 `Ownership.TENANT` 的聚合，应当不保留该目标。这里的策略如果自己拿属性 `OWNER` 与目标的所有者比较，就不会这样被拒绝，但它什么都不授予，因为这样的聚合都没有所有者：读取一个也找不到，命令会被拒绝。没有绑定到本服务聚合的数据集，如果它的主表属于带访问策略的聚合，就同样按该策略判断。当这个聚合属于别的服务时，它的策略必须用声明式规则定义读取，由数据集携带该规则；用闭包定义的读取由那个服务决定，该数据集不开放。数据集列表会略去目标不开放的数据集。只有这样的请求才会做这项检查：没有跨作用域权限的调用方指明了别的租户的保留目标。没有查询引擎的节点不读访问策略：它的状态读取按默认规则限制，目标指明的所有者对其有约束。因此指明租户的保留目标也必须指明所有者：服务保留了指明租户却未指明所有者的目标时不能启动，错误信息会说明要么指明所有者，要么不指明租户。

## 租户 {#tenants}

一个系统的所有服务共用一个租户空间：一个租户 ID 在每个服务里都指同一个客户，并原样跨服务传递。在每个服务里都以同样的方式解析调用方的租户。可以给聚合类型指定一个固定租户 `wow.aggregates.[<context>.<aggregate>].tenant`，无论调用方是谁，它的所有命令和读都落在那个租户里，saga、定时器和作业发出的命令也一样。这时它的所有者只按 ID 比较，所以所有者 ID 必须在调用方的各个租户之间唯一（[固定的租户](../guide/ownership#a-fixed-tenant)）。
