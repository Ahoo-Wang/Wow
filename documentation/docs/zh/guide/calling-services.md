---
title: 调用其他服务
description: 用类型化的命令客户端把命令对象发往任意上下文：进程内、经命令主题或经 HTTP；配置对端、service 与 user 模式，并按名字调用命令。
outline: deep
---

# 调用其他服务

发送命令的应用代码，例如控制器、定时任务或集成代码，使用命令客户端。它接收命令对象和命令所针对的聚合，无论聚合在哪里提供服务都能到达：在本服务里、经命令主题到对端上下文，或经 HTTP 到对端。三种情况下代码都一样。本页说明怎样发送、怎样配置对端的位置，以及会返回什么。Saga 则是派生它的命令：见[编写 Saga](./sagas)。

## 发送命令 {#send-a-command}

宿主提供一个 `CommandClient` Bean。用 `of(caller)` 选择调用方（服务路由的处理函数则经 `call.commands` 发送，它在这次调用所在之处行事：[服务路由](./service-routes)），然后连同聚合的 id 发送命令对象：

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#send -->

```kotlin
val ref = EshopOrderingContract.Order.ref(Caller.DEFAULT_TENANT, "client-alice-1")
val submitted = basket.bean<CommandClient>().of(alice).wait(SubmitOrder(items), "client-alice-1")
submitted.ref.assert().isEqualTo(ref)
```

命令不指明路径，也不指明类型名：客户端根据命令的类，从服务的模型和类路径上的契约找出聚合类型。创建命令不指明 id，由服务端分配。

| 调用                  | 返回                                                                                                                                     |
| --------------------- | ---------------------------------------------------------------------------------------------------------------------------------------- |
| `send(command, id)`   | 命令被接受后的结果；对端的命令，则是在它的主题确认收到之后，以 service 模式经 HTTP 时则是在它提交之后                                    |
| `wait(command, id)`   | 命令的等待计划的结果。没有指定计划时，在快照包含这次提交之后返回；对端的命令，默认在提交时返回（[等待能跟到哪里](#how-far-a-wait-goes)） |
| `stream(command, id)` | 等待中每一跳结果的 flow，最后一个就是 `wait` 返回的结果；收集这个 flow 才会发送命令。以 service 模式经 HTTP 时，只有那一个结果           |

这些调用从客户端的包导入（`import me.ahoo.wow.api.client.wait`）。ref 可以代替 ID 指明聚合，`wait(command, to = ref)`：它的类型、已分配时的 ID 和它的租户。调用接受 ID 或 ref，二者不能同时给出：它们是两个重载，同时写两者编译不过。每个调用都接受一个块，`wait(command, id) { wait(WaitPlan.COMMITTED); requestId(key) }`，按 `CommandRequest.Builder` 的名字设置请求的其余内容：`to(ref)`，以及聚合 `type`（`DeleteAggregate` 这类每个聚合都接受的生命周期命令总要指明它）、`wait` 计划及其 `timeout`、让命令幂等的 `requestId`（不写时生成新的）、聚合的 `expectedVersion`，以及对被允许在另一个作用域行事的调用方，`targetScope`（`TargetScope.of(tenant, scope)`：不写作用域则保留调用方自己的），或者一步只写 `targetTenant`。否则租户和作用域就是调用方自己的：与调用方相同的目标租户不改变任何东西，只写了租户的目标在那个租户里以调用方自己的作用域行事，进程内与经 HTTP 都一样。每个调用也接受事先造好的请求，原样传入：`command.toCommandRequest(id) { … }`（`import me.ahoo.wow.api.client.toCommandRequest`），或者 `CommandRequest.builder(command)`；带着块传入请求会失败，因为请求不是命令。

命令总有一个可追责的调用方：在 `of` 给出别的调用方之前，客户端以匿名调用方发送，命令没有受信任模式。系统发送方传入它自己的服务调用方。

## 返回什么 {#what-comes-back}

`send` 和 `wait` 只返回成功的结果。否则抛出异常：

| 异常                       | 何时                                                                                                                                                            | 重试                                                                                                 |
| -------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------- |
| `CommandRejectedException` | 聚合拒绝了命令，或者准入拒绝了它（未知、格式错误或无效的命令，被禁止的调用方）。`code` 是错误码，`error` 是整个错误，`violations` 是命令违反的字段              | 否：同一个请求会再次被拒绝。[被拒绝的可能是命令之后的一步](#when-what-failed-came-after-the-command) |
| `WowProblemException`      | 技术故障：节点繁忙或正在关闭、存储或 broker 不可用、等待超时。`code` 和 `status` 说明是哪一种，`violations` 列出对方拒绝的字段（例如 `wow.request.invalid` 的） | 按它的 `retry` 和 `retryAfter`：是否重试、是否用同一个请求 ID，以及多久之后                          |

要区分结果已经确定的命令和结果未知的命令，除了异常类型，还要读异常的 `retry`。`CommandRejectedException` 是已决定的答复，同一个请求会再次被拒绝；被拒绝的是不是命令本身，由它的结果说明（[见下](#when-what-failed-came-after-the-command)）。`retry` 为 `SAME_REQUEST` 的 `WowProblemException` 可能已经提交（`wow.command.unknown`、`wow.wait.timeout`）：用同一个请求 ID 再发一次，已经提交的命令会作为重复被答复，绝不会提交两次。`NEW_REQUEST` 表示没有做过重试会重复的事，`NONE` 表示再试同样失败（`wow.command.failed` 什么也没提交）。不带 `requestId` 的请求每次发送都取新的，所以自己重试时要设置它。修改后的命令请使用新的 `requestId` 发送：对端只按命令类型识别复用的请求 ID，不比较命令体，同一命令类型沿用同一 ID 重试时，无论命令体是什么，都以第一次的结果回答。

经对端命令主题发送的命令，在 `send` 应答之后才由对端决定。只有对端才给出的拒绝，会让命令在那里结束：已以 `ACCEPTED` 应答的 `send` 看不到它，等待 `COMMITTED` 的 `wait` 在等待期间会收到它。无论有没有人等待，对端都会把它按聚合和错误码计入 `wow.command.refusals`（[可观测性](../operate/observability)），并在日志里留下一行 WARN。对端的授权器出错时没有给出答复，所以命令会保留：对端会重试它，一直失败就把它停放在自己的失败台账里（[主题上的命令](../reference/protocols#commands-on-a-topic)）。

`stream` 发出每个结果，无论状态如何。按错误码捕获拒绝的例子，见[拒绝与错误码](./rejections#what-the-caller-receives)。

### 失败的是命令之后的一步 {#when-what-failed-came-after-the-command}

等待在第一个失败的跳结束，所以两种异常说的都可能是命令之后的事。看异常的 `result`：

- **说的是命令本身**：结果的 `hop.stage` 是 `ACCEPTED` 或 `COMMITTED`，并且 `commandId` 就是 `correlationId`。
- **命令已经提交**：阶段是 `HANDLED`，或者 `commandId` 不是 `correlationId`，后者说明这是 Saga 派生的命令。被拒绝或失败的是处理这次提交的函数，或者那条派生的命令。
- **`wow.subscription.parked` 从不表示命令被拒绝。** 在 `HANDLED`，命令已经提交，等待到达的某个订阅停放了。在 `COMMITTED`，命令被挡在同一聚合更早的命令之后，那条命令重试或跳过之后它就会执行。

后两种情况下，不要把命令作为新的请求再发一次，否则它会执行两次。用它发送时的请求 ID 再发是安全的：已经提交的命令会作为重复被答复。这个 ID 要自己留着：派生命令的结果写的是它自己的 ID。

## 每条命令发往哪里 {#where-each-command-goes}

| 聚合                        | 客户端怎样到达它                                                    |
| --------------------------- | ------------------------------------------------------------------- |
| 本服务的                    | 在进程内，不编码命令                                                |
| 对端上下文的，默认          | 经对端的命令主题 `wow.<context>.commands`；主题收到后 `send` 就返回 |
| 列在 `wow.peers` 下的对端的 | 经 HTTP 发往对端的服务                                              |

客户端从对端 api 模块的契约认识对端，服务在类路径上就能找到它，所以应用只需依赖对端的 `*-api` 模块。

### 等待能跟到哪里 {#how-far-a-wait-goes}

| 命令怎样发出                   | 没有指定计划时，在哪里返回 | 计划可以写                                |
| ------------------------------ | -------------------------- | ----------------------------------------- |
| 在进程内                       | 快照；聚合没有快照时是提交 | 每个阶段，以及等待链                      |
| 经对端的命令主题               | 对端的提交                 | `accepted` 与 `committed`                 |
| 以 service 模式（默认）经 HTTP | 对端的提交                 | `accepted` 与 `committed`，都在提交时返回 |
| 以 user 模式经 HTTP            | 快照；聚合没有快照时是提交 | 每个阶段，以及等待链                      |

计划写得比这条路能跟到的更远，即 `snapshot`、`queryable`、`handled(…)` 或命令自身之外的上下文的跳，在命令发送之前就被拒绝：`wait` 抛出 `CommandRejectedException`，错误码是 `wow.wait.invalid`；`stream` 发出这个被拒绝的结果。命令在提交时返回，要看到它写下的东西，就按结果返回的版本读聚合的状态，`state(id, minVersion)`（[写后即可查](./reading-state#read-your-own-write)）；列表要等对端写入快照之后才包含它。

## 配置经 HTTP 访问的对端 {#configure-a-peer-over-http}

列在 `wow.peers.<context>` 下的对端经 HTTP 访问，有两种模式：

| 模式            | 访问                                | 身份                                                                                                                                                                                     | 等待跟到                 |
| --------------- | ----------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------ |
| `service`，默认 | 对端的内部端口，地址是 `url`        | 本服务，声明自己，代表它发送时指明的调用方                                                                                                                                               | 提交；越过它的计划被拒绝 |
| `user`          | 对端的公开路由，地址是 `public-url` | 终端用户，转发当前正在处理的请求的请求头（`wow.peer.forwarded-headers`，默认是 `Authorization`；服务[相信 `CoSec-Identity`](../operate/security#run-services-in-gateway-mode) 时还有它） | 计划的终点               |

在 service 模式下，客户端在 `Wow-Service` 请求头里声明本服务，即它的 `wow.service`。内部端口只有平台自己的 Pod 能访问，所以对端接受本服务指明的调用方；对端如果在它的 `wow.callers` 中为本服务列出了命令和模型，这些列表限制本服务可以调用和读取什么。Saga 的同步调用也发往这个 `url`，模式由 `wow.peer.mode`（或对端自己的 `mode`）决定。只有 service 模式能送达对端的内部命令（`@InternalCommand`，[只在内部受理的命令](./aggregates#keep-a-command-internal)）：user 模式调用的公开路由对它们答 `404`。basket 服务就是这样访问 ordering 的内部端口的：

<!-- sample: examples/eshop/basket/basket-server/src/main/resources/application.yaml#calls -->

```yaml
# The checkout saga submits the order to the ordering service synchronously, through its command
# gateway on its internal port (wow.internal.port there; its public port refuses a call), naming this service
# (Wow-Service), which the ordering service lists the commands of (wow.callers there).
peers:
  eshop-ordering:
    url: http://127.0.0.1:9093
```

服务模式下，客户端在 `Wow-Call` 里声明它代为发送的调用方：其租户、所有者与空间、主体、应用，以及它能否跨作用域行事；另外单独带上请求指名的目标（命令的 `targetScope`、`QueryApi.of(caller, target)` 的目标，或服务路由的 `call.queries` 所读的 `Wow-Scope`）。对端按自己的规则决定这个调用方能否把命令发到那里、命令落在哪里：调用方只有凭自己的跨作用域能力，或指名对端保留的目标，才能指名别的作用域；对端固定了租户的类型，不指名租户的命令落在固定租户，指名别的租户则被拒绝；别的租户的调用方不能把命令发进 `(platform)`；框架保留的主体（`service:`、`system:`）被拒绝，除非它是本服务自己的身份。随后命令就是这个调用方的命令，与在对端公开端口上一样：对端记录这个调用方且不带因果，所以聚合的所有者与空间、它的访问策略和命令授权器都针对这个调用方作出决定；读取同样以这个调用方执行，受对端的作用域策略和访问策略约束。公开端口的拒绝同样适用于它，回答也相同：对端没有任何授权器决定的运维命令返回 403，内部命令按公开端口没有路由的路径回答，即 404，调用代码指名的框架命名空间（`wow:`）中的请求 id 视为格式错误，返回 400。对端知道的调用方就是根所携带的：租户、作用域、主体、跨作用域能力和应用，不带角色，也不带其他属性：比较它们的访问策略或授权器规则不会匹配它，所以对端按角色决定时，服务应以用户模式调用它，转发调用方自己的凭证。针对调用方服务编写的授权器从此看到的是这个调用方，`CommandAuthorizer.operational` 按它的规则为这个调用方决定运维命令。CoSec 的命令授权器拒绝它，运维命令也一样：CoSec 决定的是它认证过的请求的主体，而这个调用方没有任何凭证到达对端。`wow.cosec.authorizer.enabled` 关闭时（默认），动作的检查是公开边缘上 CoSec 的过滤器，任何调用都不经过它，所以对端按它的准入（命令落在哪里、它的调用方列表、它公开端口的拒绝）、它自己的命令授权器、内核的守卫和访问策略决定调用方的命令，没有 CoSec 的逐动作检查。对端需要为调用方逐个决定动作时，服务以用户模式转发调用方的凭证，或者由对端用它自己的命令授权器决定这类调用方：CoSec 的授权器会拒绝它们。

有两种调用是服务自己的，仍受信任，作为根所在租户与作用域中的派生命令：saga 的同步调用，以及服务以自己的身份发出的调用，即以本服务自己的名字（其 `wow.service`，未设置时为 `spring.application.name`）调用 `commands.of(Caller.ofService(name))`，客户端发送它时不带请求。其他每个调用都是请求：别的服务的身份、代码拿到的调用方，以及不指定调用方的 `commands`，它以匿名调用方发送。在对端，匿名调用方没有主体，处于默认租户，没有所有者也没有空间，所以内核的守卫在那里不限制它；在对端未保留的目标中，以及在不授予它任何权限的访问策略下，它被拒绝。对端固定到另一个租户的类型，在那个租户里接受它的命令，守卫在那里同样不限制它；固定到 `(platform)` 的类型拒绝它（403）。这正是对端公开端口对匿名调用方的规则：原先依赖受信任调用的宿主，在默认租户或类型的固定租户中看不到拒绝，在未保留的目标中和在 `(platform)` 中得到 403；在这样的访问策略下，它不能读取的聚合得到 404 `wow.aggregate.not-found`，创建或它能读取的聚合得到 403。内部命令只能以服务自己的身份发送：对任何其他调用方，客户端在发送之前就拒绝它。原先不指定调用方、把命令当作服务自己的命令发送的代码，请改为指定本服务自己的身份。用户模式下，目标以 `Wow-Scope` 发送，读与命令都一样。决定函数不带自己的请求 id 发出的命令，取由正在决定的命令派生的 id（[决定函数里的远程调用](./rejections#remote-calls-in-a-decide-function)），它在框架的命名空间中，服务模式把它标记为框架的，用户模式无法标记：用户模式的客户端在发送之前就拒绝这样的命令，正在决定的命令随之失败。请给这个调用一个业务请求 id，在决定的每次尝试中都相同，或以服务模式调用这个对端。

对端只把它在内部端口上认证的身份当作调用方服务本身的根：`service:` 加上本服务在 `Wow-Service` 中声明的名字，即它的 `wow.service`，未设置时为 `spring.application.name`，不论它的 Manifest 写的是什么。订阅处理函数以这个身份、在它所处理的提交所在的租户中读取对端，`context.queries.revealed()` 也一样。

对端的条目按其上下文的名字原样书写。Spring 的绑定只按字母（不分大小写）和数字比较条目的名字，而环境变量写不出短横线或点，所以 `WOW_PEERS_ESHOPORDERING_URL` 列出的是 `eshopordering`。若某个条目没有类路径上的契约声明，而按这种比较它是本服务知道的上下文（本服务自己的、某个契约的，或由 Manifest 描述的），启动会被拒绝，并指出该上下文；一次拒绝列出所有这样的条目。请在应用的配置文件中定义这一条目：之后变量可以用旧形式覆盖它的设置，把键的每个连字符都写成下划线，条目名里的和设置名里的都是（`WOW_PEERS_ESHOP_ORDERING_URL`）。写在 chart 的 `settings` 下时，它以 `SPRING_APPLICATION_JSON` 给出，会覆盖所有变量。条目对应本服务自己的上下文时，请删除它：本服务从不通过 HTTP 调用自己的上下文。条目本身就是本服务知道的上下文，或由 `contract: manifest` 描述时，按写下的名字接受。

没有 `url` 时，客户端按 DNS 找到对端的节点（`wow.peer.discovery: dns`，默认）：按 `wow.peer.dns.name-template` 以对端的服务名查 SRV 记录，即 `_internal._tcp.{service}-cluster.{namespace}.svc`，在 Kubernetes 上是其内部端口的 headless Service，`{service}` 是类路径上对端契约写明的服务，由它的域模块声明（`wow { service }`）；契约没有写明服务时，只能通过 `url` 访问对端。`{namespace}` 是节点自己的命名空间，即 `wow.peer.dns.namespace`（Wow 的 chart 用 Pod 的 `metadata.namespace` 设置它），未设置时取其服务账号的命名空间；运行在其他命名空间的对端按服务名指定所在的命名空间：

```yaml
wow:
  peer:
    dns:
      namespaces:
        eshop-payment-service: payments
```

这些键写在 YAML 文件或 `SPRING_APPLICATION_JSON` 中：环境变量会丢掉服务名里的短横线。需要命名空间而无从得知时（例如不在 Kubernetes 上且未设置），调用失败，错误里写明这些键与对端的 `url`。请求依次发往它的各个节点；不接受连接的节点，或回答自己正在关闭、正在启动或处于待命的节点，会在同一次尝试中跳到下一个。记录每 30 秒重新查询一次，所有节点都不接受连接时立即重查。查询失败，或解析器 5 秒内没有答复时，沿用上次找到的记录；等待它的请求不再等下去，下一次查询等待仍在进行的那次，而不另起一次。解析器对所查找的每个名称都答复没有记录或名称不存在时，查询算作没有找到记录。这些名称依次逐个查询，第一个有记录的名称给出答复；这些名称都没有记录，而解析器在其中某个名称上拒绝、出错或不存在时，查询算作失败。解析器完全没有答复属于上面 5 秒的情形。每种情况分别记录警告：没有找到记录、解析器没有答复，每个对端各一次；查询失败，每次中断一次。只有没有找到记录时的警告写明要设置的键。收下请求却没在时限内答复的节点，会被之后的请求绕开，直到它答复或记录重新读取（[不再答复的对端节点](../operate/kubernetes#a-peer-node-that-stops-answering)）。`wow.peer.discovery: static` 只用 `url`；不在 Kubernetes 上时，`wow.peer.discovery: spring-cloud` 从 Spring Cloud 的注册中心找到节点（[Spring Cloud 服务发现](../operate/spring-cloud)），社区提供的 `PeerDiscovery` 也可以用别的方式找到节点。Saga 的调用同样不必列出：契约在类路径上的上下文都按同样的方式找到。

`wow.peer.timeout` 限制没有等待的请求（查询、读取）的时间，默认 30 秒；到期需要查询对端记录时，这次查询在请求之前进行，不计入其中。命令或 saga 的调用把自己的等待写进 `Wow-Wait-Timeout`，并等待应答这么久再加一段宽限，因为等待用完时对端回答 504。saga 的调用等待调用节点的 `wow.wait.default-timeout`，若它所延续的等待剩余的时间更长，则等待那么久，至多 `wow.peer.timeout` 或该上下文自己的超时：调用是 saga 自己的工作，上游的等待者可以延长它的等待，却不会缩短它，等待者仍在自己的节点上超时。一个没有关闭连接就消失的节点，让一个请求付出的不会更多。到某个节点的连接在这个时限之内没能建立时，请求最多再多花一秒，才转到下一个节点（[不再答复的对端节点](../operate/kubernetes#a-peer-node-that-stops-answering)）。`wow.peer.retry.*` 重试那些重试能够越过的故障。对端从声明了自己的服务那里接受什么，见[保护部署](../operate/security#close-the-internal-port)。

## 按名字调用命令 {#call-a-command-by-name}

控制台、网关或工具可以在没有对端 api jar 的情况下调用对端。它用 `wow.peers.<context>.contract: manifest` 列出对端，并发送一个 `NamedCommand`：命令的完整类型名 `context.aggregate.Command` 及其 JSON 命令体。客户端从 `GET /wow/manifest` 读取对端的 Manifest，在发送任何东西之前拒绝 Manifest 没有声明的命令：`mode: service` 下从对端的内部端口读取，内部端口总是把它提供给集群中的服务；`mode: user` 下从对端的公开端口读取，只有对端设置了 `wow.http.manifest.enabled: true` 时公开端口才提供它。

## 在 Wow 宿主之外 {#outside-a-wow-host}

不是 Wow 服务的应用用 `WowClient.service(name, endpoints, options)`（带上它以哪个服务的名字调用）或 `WowClient.user(credential, endpoints, options)`（带上终端用户的凭据）自己打开客户端，传入每个上下文的服务在哪里（`endpoints`）以及可选的 `WowClientOptions`（超时与重试）。`client.commands` 是同一个 `CommandClient`，对端的契约来自类路径，这样的应用要把每个 api 模块的特性 `contract` 放到类路径上。每种调用方走哪个端口、以什么身份调用、请求带什么，见[从其他服务调用 Wow](./calling-from-other-services)。
