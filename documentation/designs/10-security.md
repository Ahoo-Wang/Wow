# 10 安全

谁认人、谁判权，为什么这样定。认出来的人看得到哪些聚合与字段，见[数据权限与敏感值](10-data-access.md)。怎么部署见文档站的[保护部署](../docs/zh/operate/security.md)。

## 谁认人，谁判权

Wow 不认证终端用户。登录、令牌、限流、CORS 与对外的 TLS 归前面的网关，或本服务入口上的 CoSec。它们不懂领域模型，下面四道只能由服务自己判，谁也不代替谁：

| 判什么 | 由谁 |
|---|---|
| 能不能做这个动作、读这个模型 | 授权器：`CommandAuthorizer`、`ServiceRouteAuthorizer`，读是 `ReadAuthorizer`，由查询引擎问；按谁在问拒绝，读还没开始，所以不透露聚合在不在 |
| 在哪个租户里 | `TenantPolicy`，写与读共用 |
| 碰得到哪些聚合 | 访问策略，见[数据权限](10-data-access.md#数据权限) |
| 看得到哪些字段 | 遮罩，见[敏感值与个人数据](10-data-access.md#敏感值与个人数据) |

宿主把认定的身份变成 `Caller`。公开端口上只有 `CallerResolver` 这一处来源：开发用的节点之外，没有它就不启动；有意匿名的服务，用返回 `CallerResolver.ANONYMOUS` 的 bean 明说。

## 三个入口

| 从哪里进来 | 凭什么认调用方 | 谁授权 |
|---|---|---|
| 公开端口 | `CallerResolver`。服务身份，以及 `Wow-Service`、`Wow-Call`、`Wow-Reveal` 三个请求头，一律 403 | 上面的授权器。没配的那一种放行，只有运维命令相反；所以开发用的节点与 CoSec 判权之外，每一种由谁判都要写明，否则不启动 |
| 内部端口 | 请求在 `Wow-Service` 里自报的服务名，只算声明 | 转发只收同一服务的节点，等待信号收任何报了服务名的。调用与读先查 `wow.callers.<service>`，[没列就放行](#wowcallers-没列就放行只有系统命令要点名)；再问授权器，服务以自己身份来的只有名字，没有角色。替用户来的，公开端口会拒绝的这里也拒绝。只有[问访问策略](10-data-access.md#聚合的访问策略只由拥有它的服务定别处照规则判或去问它)的不查名单，它带着用户的完整身份 |
| 命令主题 | 记录里写的；谁能写，由主题的 ACL 定 | 以别的服务身份来的，只查同一份 `wow.callers`，不问授权器。标明替用户转来的，`@InternalCommand` 当作没有这个命令，其余照本服务端口的规矩准入，再授权一次。自己的、Saga 与定时发出的不问授权器：引出它们的已经判过。别的服务的 Saga 发来的不带调用方，连 `wow.callers` 与访问策略也不查，只有 ACL 拦着。`wow.ledger.*` 只收写明来自 ops 上下文 Saga 的，运维是谁由 ops 服务判过 |

- 公开端口上的命令、读取与 `@ServiceRoute` 各由谁授权，服务要写明，有四种说法：本服务的授权器（`CommandAuthorizer`、`ReadAuthorizer`、`ServiceRouteAuthorizer`）；本服务入口上的 CoSec；CoSec 网关（`wow.cosec.mode: gateway` 或 `cosec.pipeline.mode: gateway`）；对所有人开放，或由别的网关判，就把该类型的 `ALLOW_ALL` 注册为 bean。缺一样就拒绝启动，开发用的节点除外；没有 `@ServiceRoute` 的服务不问第三样。只管运维命令的授权器不算说过命令；查询面关闭（`wow.query.enabled: false`）时，若存在 `AccessPolicy` 或除 `ALLOW_ALL` 以外的 `ReadAuthorizer`，无论是否开发模式、是否由 CoSec 判权都拒绝启动，因为状态与历史读取不会询问它们。谁能碰整个租户，由解析器在 `Caller.tenantLevel` 上说；它是一个字段，不是一项属性，因为属性照抄主体的声明，这件事只由解析器定。两样都不靠默认，见[准则](principles.md)第五条；守住：`HostPublicPortAuthorizationTest`、`PolicyWithoutQueryPlaneTest`。
- 执行命令或 `@ServiceRoute` 的 `POST` 必须写明 JSON 类型，没有正文也一样，否则 415。浏览器跨站发请求，不先预检的只有简单类型与没写类型的，防跨站靠的就是这一道。
- 这一道和三个请求头的 403，只管 Wow 自己的路由。应用另写的路由要自己防跨站；控制器里要了 `Caller` 参数，或过滤器与自定义路由向宿主的 `PublicCallers` 问调用方，身份才照公开端口的规矩查。数据洞察的数据集 BFF 与视图存储中继共用 `platform/console-relay` 的请求守卫（拦截内部与非法 `Wow-` 头并为正常与拒绝应答均附安全头）与身份信任规则（默认不转本服务不信的 `CoSec-Identity`）。

### 系统内部不要凭据，边界是网络

宪法的前提是内部网络受信。节点与服务只自报服务名，它和 `wow.callers` 的名单一样，只为认出配错，挡不住谎报的人；内部端口走明文，主题上的记录不签名。所以内部端口单独监听，它、主题与存储都不得从集群外到达：等待信号能直接完成等待，进得来的人就能伪造任意命令的结果。这靠网络策略与 ACL 守；节点看不见网络，查不了。

- 没取：每个服务一个集群令牌、每对调用一个服务令牌（做过，已删），要人保管和轮换，防的是前提以外的人；记录签名、内部端口自带 TLS，同理：要加密，用服务网格的 mTLS
- 守住：`HostDeclaredServicesTest` `ServiceCallRoutesTest`；旧的令牌键拒绝启动，见 `ConfigurationKeysTest`
- 来历：D298 D299 D300，改 D208 D226

### `wow.callers` 没列就放行，只有系统命令要点名

名单只为认出配错，边界是网络。领域命令、模型与系统命令各算各的：只列了系统命令的，领域命令仍全部放行；`wow.*` 的系统命令不点名就拒绝，单写 `*` 不算。

- 没取：没列就拒绝。每份配置都得补一行 `*`，收紧的却只是本来就受信的调用方
- 守住：`CallPermitsTest`
- 来历：D226 D299 D300

### 网关之后的服务信它转来的身份，前提由运维担保

`wow.cosec.mode: gateway` 时，服务从 `CoSec-Identity` 读调用方，不配密钥、不验令牌，`CoSecIdentityCallerResolver` 与 CoSec `IdentityCodec.decode` 采用同一套标识校验。代价是到得了公开端口的人都能冒充任何人且看不出来，故“只有网关到得了”由运维声明，否则 CoSec 拒绝启动；chart 的 `networkPolicy.public.onlyGateway` 默认 `false`，设为 `true` 后与渲染结果矛盾即拒绝。

- 没取：每个服务自己验签，密钥要复制到每处并一起轮换（非对称验签不必复制，要纵深防御时再加）；chart 替运维声明，它看不到网络策略是否真执行
- 守住：`DerivedDefaultsEnvironmentPostProcessorTest` `CoSecIdentityCallerResolverTest`；chart 的 `only_gateway_test.yaml` `configmap_test.yaml`
- 来历：D295 D296 D549 #8456

### 凭据种类放进保留属性，不另加 `Caller` 构造字段

CoSec 区分自然人（`person`）与工作负载/API Key（`workload`）。`Caller` 将其存入保留标准属性 `Caller.CREDENTIAL_KIND`，经可空 `Caller.credentialKind` 读取；`CoSecCallerResolver` 丢弃主体同名声明，并从 `RequestSecurity` 读 `principal.apiKey` 与 `principal.credential?.kind`（不用会把未声明凭据判为工作负载的 `principal.workload`）。无 `cosec.kind` 的旧令牌默认按 `workload` 读，故该字段只选分支不单独授权；`Caller.service` 仍仅留给内部端口。

- 没取：另加构造字段（`Caller.of` 装饰器会静默丢失，摘要与主题线格式均须改）；布尔 `workload`（掩盖 `null`）
- 守住：`CallerTest` `CoSecCallerResolverTest` `CoSecIdentityCallerResolverTest` `CoSecAccessResolveDecoratingCallerTest` `AccessResolveClientDigestTest`
- 来历：#10625

### 是不是开发用的节点，只看 `wow.dev-profiles`

开发用的节点信请求头自报的身份，数据可以只在内存。生产节点误判成它，谁都能自报身份。所以要有列在这个键里的 profile 生效才算；默认只有 `dev` 与 `local`，名为 `test`、`demo` 的多是共用环境，由用户自己列。

- 没取：绑在回环地址就算开发（原来的做法）：边车后面的生产节点、主机名解析成 `127.0.1.1` 的机器都会中招
- 守住：`HostCallerResolverRequiredTest` `HostResolvedLoopbackTest` `HostTransportTest`
- 来历：D301 D481 D485 #6972

### 应用代码向 `PublicCallers` 问调用方，不直接调 `CallerResolver`

`CallerResolver` 只做应用实现的端口，本身不拦服务身份、保留前缀、跨租户平台角色或空间不符。应用自己的控制器、`WebFilter` 与自定义路由要认调用方，都向宿主提供的 `PublicCallers`（`callerOf` / `callerOrNull`）问，由 `verifyCaller` 一处守住与 Wow 路由相同的 401/403 规矩；`CallerArgumentResolver` 只是它的适配。`CallerResolver.resolve(exchange)` 扩展不进公开 API。

- 没取：在 `CallerResolver.resolve` 上加 `@OptIn` 标记，会把标记压到每个实现该端口的应用上
- 守住：`CallerFunnelRules` `PublicCallersParityTest` `PublicCallersTest`
- 来历：#10499

### 平台角色只在平台租户里算数

租户的管理员可以给角色起任何名字，所以凭名字授予全平台权力的角色（`PlatformRoles`），别的租户的人拿着就拒绝，经命令主题转来的也一样。落进 `(platform)` 租户的命令，只收这个租户的调用方与服务自己的，能跨作用域的也不例外；读不受此限。`service:` 与 `system:` 开头的主体留给框架，解析器给出的一律拒绝。

- 没取：只看角色名；去掉这个角色、照常往下走，持有的人不知道为什么没有权限
- 守住：`PlatformRolesTest` `RelayedPlatformRolesTest` `ReservedSubjectsTest`
- 来历：D499 #7346 #7364 #7786

### 准入拒绝时不凭请求 ID 泄露提交

请求 ID 可能猜得出，调用方也可能已够不到聚合。授权、许可、平台角色或租户拒绝（含 `context.call`）从不查，停在 `ACCEPTED`，与没用过的一样（Saga 按不明重试）；格式错只给[服务自己的进车道](02-write-path.md#准入的拒绝进了车道才算数)。外部[校验不过](02-write-path.md#校验不过先查这个请求提交过没有)与[转换过](02-write-path.md#转换换了结果先查这个输入提交过没有)的，内核会当重复答才告诉；转换过先问授权器。不准照原拒绝答。已作废答 `wow.command.request-voided`，判不出答 `wow.command.unknown`。

- 没取：授权拒绝也查，会泄露提交；查到直接送内核，“不存在”与“无效”之差说出同一件事
- 守住：`RefusedRetriesSecurityTest` `TransformedRetriesSecurityTest` `CallRetriesTest` `HopProvenRefusalsTest`
- 来历：#10852 #10876 #11059 #11185

### 运维命令没有授权器认领，就一律拒绝

重建快照、停用作业、处理停放的条目，运维人员和别人一样从公开端口来，由同一套身份与授权判。别的授权器对不认识的命令多半放行，所以有授权器还不算：它的 `decidesOperational` 为真，放行才作数。

- 没取：默认放行；挪到内部端口，那里不验身份，分不出谁是运维
- 守住：`OperationalAuthorizationTest` `OperationalAuthorizerTest` `ServiceIdentityRoutesTest`
- 来历：D469 #6681 #6683

### 别的服务替用户发来的，收的一方按自己的规则判

租户策略、保留目标与授权规则归收的一方，发送方不一定知道；落在哪个租户与作用域，也以收的一方为准。经命令主题转来的，转的一方先判过，带着它解析出的角色与声明；经内部端口来的，只有收的一方判，`Wow-Call` 除应用外不带角色与声明，授权器与访问策略凭它们才放行的都不放行。`vouched`（命令与读都有）告诉授权器：这个调用方只有对方担保，本节点没核对过凭据；CoSec 的授权器因此一律拒绝。要按角色、声明或由 CoSec 判，就用用户模式调用，转发用户自己的凭据。

- 没取：以发送方服务的身份执行，用户就越过了自己的权限；只由发送方判，收的一方的规则就落空
- 守住：`IntakeRelayedAuthorizationTest` `CallAdmissionTest` `CoSecVouchedCallersTest`
- 来历：D503 #7692 #7739

### 固定租户是部署的事，不进模型与 Manifest

一个类型的聚合全放在哪个租户，由提供它的服务用 `wow.aggregates.[<context>.<aggregate>].tenant` 说。别的服务不知道它：发来的命令只带上代哪个租户行事，落在哪里由目标服务定。没点名租户的，落进固定的那个；点名了另一个的，拒绝，不忽略也不改写，否则发的人以为它去了那里。

- 没取：注解（9.x 的 `@StaticTenantId`），换一处部署就要改领域代码；写进 Manifest 让发起方先算好，契约就带上了部署配置
- 守住：`TenantPolicyTest` `HostFixedTenantTest` `IntakeTenantTest`
- 来历：D116 D448 #6556

### 固定的租户藏住了已有的提交，就拒绝启动

命令与读只去固定的租户，在别的租户里的聚合就找不到了，再建一次便是第二份历史。所以启动和从待机激活时，先问该类型的日志存储有没有别的租户的提交（`FixedTenants`）：有就拒绝，点名类型、存储与两边的租户；有意留着的，用 `allow-other-tenants` 放行，每次启动都警告，检查无法完成时也警告后启动。看不出三种：固定的租户后来又拿掉；登记表记录丢失的存储；滚动发布时，旧配置的节点在检查之后又往别处提交，要到下次启动才拒绝。

- 没取：只警告，没人看见就成了两份历史；问快照，它可能在别的存储，也可能没有
- 守住：`:runtime FixedTenantsTest` `FixedTenantStartTest`
- 来历：#10424

### 点名别的租户的保留目标，只打开所有者拦得住的类型

保留目标让调用方凭 `Wow-Scope` 到别的租户去，例如各租户读视图存储的系统视图。在那里只有它点名的所有者拦着，所以没有访问策略的，只打开归所有者所有的类型；有访问策略的，谓词必须要求这个所有者才打开；数据集的策略是别的服务用代码写的，这里看不到谓词，不打开。读与写都问 `TenantPolicy.opens`；点名了租户却没写所有者的，启动时拒绝。

- 没取：有访问策略的一律不打开（视图存储的策略本就要求所有者，各租户会读不到系统视图）；读与写各判各的
- 守住：`TenantPolicyTest` `QueryTargetsTest` `CallerAdmissionTest`
- 来历：D555 #8454 #8499
