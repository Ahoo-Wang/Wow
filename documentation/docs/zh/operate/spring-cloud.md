---
title: Spring Cloud 服务发现
description: 不在 Kubernetes 上时，用 wow-spring-cloud 经 Spring Cloud 的注册中心（CoSky、Consul、Eureka、Nacos、Zookeeper）找到服务的对端，在注册中心登记每个节点的内部地址，并用防火墙挡住内部端口。
outline: deep
---

# Spring Cloud 服务发现

在 Kubernetes 上，Wow 服务通过内部端口的 Headless Service 借助 DNS 发现对端节点（[配置经 HTTP 访问的对端](../guide/calling-services#configure-a-peer-over-http)）。而在部署了服务注册中心的虚拟机或物理机环境中，`wow-spring-cloud` 可直接接入现有注册中心，**无需硬编码对端 URL**：

- 每个节点在注册实例时自动将内部地址写入元数据；
- 调用方只需配置 `wow.peer.discovery: spring-cloud`，即可自动发现对端实例，无需填写 `wow.peers.<context>.url`。

同一套适配层支持所有提供 Spring Cloud Starter 的注册中心——**CoSky、Consul、Eureka、Nacos 与 Zookeeper**，只需引入对应的 Starter 依赖即可切换。本文示例采用与 Wow 同步维护的轻量级注册中心 [CoSky](https://cosky.ahoo.me/zh/)（也是本模块测试套件运行的环境）。注意：同一服务内部节点仍通过数据库租约表互相发现，仅跨服务调用经过注册中心。

> [!NOTE]
> `wow-spring-cloud` 及其对端发现 SPI 目前处于实验阶段（`@ExperimentalWowApi`），接口形态在 10.x 内仍可能调整。

## 添加模块 {#add-the-module}

引入 `wow-spring-cloud`、所用注册中心的 Starter，以及与 Spring Boot 4.2 匹配的 Spring Cloud `2026.0.x` 版本系列 BOM：

<!-- sample: fragment -->

```kotlin
dependencies {
    implementation(platform("org.springframework.cloud:spring-cloud-dependencies:2026.0.0"))
    implementation("me.ahoo.wow:wow-spring-cloud")
    implementation("me.ahoo.cosky:cosky-spring-boot-starter:8.0.1")
}
```

应用连接 CoSky 服务端，由其将注册信息持久化在 Redis 中，部署方式见 [CoSky 部署指南](https://cosky.ahoo.me/zh/guide/deployment)。Wow 10 配套 Spring Boot 4.2、Spring Cloud `2026.0.x` 以及 CoSky `8.0.1`+（或该 Spring Cloud 版本系列兼容的其他注册中心 Starter）。

引入本模块后，只要 Spring Cloud 完成实例注册，节点便会自动上报内部地址。若节点当前仍使用其他对端发现方式，启动时会打印一条提示日志说明如何切换。

## 发现对端服务 {#find-the-peers}

在调用方开启 Spring Cloud 服务发现，声明对端时省略 `url`：

<!-- sample: fragment -->

```yaml
spring:
  application:
    name: eshop-basket-service
cosky:
  endpoints: cosky.internal:9090
wow:
  peer:
    discovery: spring-cloud
  peers:
    eshop-ordering:
      mode: service
```

客户端按类路径上对端契约中声明的服务名查找实例。各类注册中心默认均以 `spring.application.name` 作为服务名，保持该默认值一致即可。

| 阶段 | 行为说明 |
| --- | --- |
| 读取 | 首次请求该对端时通过 `ReactiveDiscoveryClient`（默认由 Spring Cloud 提供）拉取实例列表；此后每 30 秒刷新一次，当所有节点均无法建立连接时立即触发刷新（每 30 秒最多一次）。 |
| 映射 | 将每个实例元数据中的地址拼装为 `http://<wow-internal-host>:<wow-internal-port>`；未设置 `wow-internal-host` 时回退到实例注册主机。 |
| 过滤 | 缺少内部端口、缺少 `wow-service` 或声明了其他服务名的实例会被跳过，每个服务仅记录一次警告日志。 |
| 兜底 | 拉取失败、超过 5 秒超时或返回空列表时，沿用上一次有效实例列表。 |
| 调用 | 请求在各实例间轮询发送。遇到拒连或返回“启动中 / 关闭中 / 待命”的节点时，在同一次调用尝试中立即切换至下一节点，避免注册中心同步延迟拖慢滚动发布期间的调用。 |

若显式配置了 `wow.peers.<context>.url`，仍优先于注册中心生效。

该发现方式无需配置任何 `wow.peer.spring-cloud.*` 参数，但依赖 `ReactiveDiscoveryClient` Bean（各注册中心 Starter 默认提供，除非关闭了 `spring.cloud.discovery.reactive.enabled`）。若缺少该 Bean，配置了 `wow.peer.discovery: spring-cloud` 的节点将拒绝启动并指出对应配置键。

## 节点注册的元数据 {#what-a-node-registers}

| 元数据键 | 含义 |
| --- | --- |
| `wow-service` | 所属服务名：优先取 `wow.service`，未设置时取 `spring.application.name` |
| `wow-node` | 节点 ID（`wow.node.id` 或自动生成的 ID），用于直接定位等待来源而无需查询 `/wow/internal/members` |
| `wow-internal-host` | 节点内部通信地址的主机名或 IP |
| `wow-internal-port` | 节点内部通信端口 |

注册的内部地址与节点写入租约表的地址一致：优先取 `wow.node.address`，否则取内部服务器绑定的主机与端口（未设 `wow.internal.host` 时取主机名解析出的地址）。在多网卡机器上，请将 `wow.node.address`（或 `wow.internal.host`）设为其他主机可达的私网地址，避免注册不可达网卡。

Spring Cloud 在公开端口启动后触发注册，此时内部端口（包括系统随机分配的端口）已完成绑定。CoSky、Consul、Nacos 与 Zookeeper 直接上报注册对象的元数据；Eureka 复制元数据更早，适配器会额外将上述键写入 Eureka 的 `ApplicationInfoManager`。若注册实现不支持元数据，节点将拒绝启动。

对于非 Wow 节点自行注册的实例，可通过各注册中心原生配置写入这些键：`cosky.registry.metadata.*`、`spring.cloud.consul.discovery.metadata.*`、`eureka.instance.metadata-map.*`、`spring.cloud.nacos.discovery.metadata.*` 或 `spring.cloud.zookeeper.discovery.metadata.*`。键名统一使用短横线，因为 Consul 不允许元数据键包含点号。

**健康检查与下线行为：**

- **CoSky** 不做主动健康探测，实例只要持续续租便保持在线。在 CoSky `8.0.0-beta.11` 默认租约配置下实测：正常停机节点在关闭返回前即从对端视图消失；被 `SIGKILL` 强杀的节点约 38 秒后消失（[CoSky 租约机制](https://cosky.ahoo.me/zh/guide/service-discovery#租约)）。自 `8.0.0-rc.1` 起，CoSky Starter 在应用开始关闭、Web 服务器停服之前即主动注销，消费方能更早切离下线节点（[CoSky 8.0.0-rc.1](https://github.com/Ahoo-Wang/CoSky/releases/tag/v8.0.0-rc.1)）；上述实测数据未在该版本复测。在此窗口期，Wow 客户端会自动跳过无响应节点。
- **Consul、Eureka 与 Nacos** 对公开端口执行常规 Spring Boot 健康检查。
- **CoSky 网卡选择：** CoSky 默认注册 Spring Cloud 发现的第一个非回环地址，本身无独立网卡参数，可通过 `spring.cloud.inetutils.preferred-networks`（或 `ignored-interfaces`）控制。该地址仅用于公开端口，内部调用始终走元数据中的内部地址。

## 用防火墙隔离内部端口 {#keep-the-internal-port-behind-a-firewall}

内部端口不校验访问令牌：调用方只需声明自身服务名，内部端口信任网络边界（[关闭内部端口](./security#close-the-internal-port)）。在 Kubernetes 中由 `NetworkPolicy` 守卫边界；离开 Kubernetes 后，必须由宿主机防火墙与云安全组严格隔离——尤其当内部端口写入共享注册中心后，任何能读注册中心的人都能看到这些地址：

1. **仅对平台内主机放行内部端口。** 例如内部端口为 `9093`、平台网段为 `10.0.1.0/24` 时，在每个节点配置：

   ```bash
   iptables -A INPUT -p tcp --dport 9093 -s 10.0.1.0/24 -j ACCEPT
   iptables -A INPUT -p tcp --dport 9093 -j DROP
   ```

   在云环境中，仅允许平台自身安全组访问该端口，切勿向更宽网段放行。
2. **绑定到私有网卡。** 通过 `wow.internal.host` 指定私网地址，绝不在带公网 IP 的机器上绑定所有网卡。未显式配置时，内部端口绑定到主机名解析出的地址；若该地址为公网地址，节点将拒绝启动。
3. **开启注册中心访问控制。** 启用 CoSky 令牌、Consul ACL 或 Nacos 鉴权，把内部地址列表限制在平台内部。已发布事件流中的记录仅携带等待来源的服务名与节点 ID，从不暴露内部地址（[已发布的主题](./security#published-topics)），因此管住注册中心读权限即可守住内部拓扑隐私。
4. **将公开端口置于网关之后**，与 Kubernetes 部署保持一致（[将网关置于前端](./security#put-the-gateway-in-front)）。

## 在非 Wow 应用中解析 `lb://` {#load-balancer}

使用 `WowClient` 调用 Wow 服务的非 Wow 应用，可通过 Spring Cloud LoadBalancer 解析服务实例。引入 `spring-cloud-starter-loadbalancer`，并将 `LoadBalancedEndpoints` 传入客户端，各上下文以 `lb://<service>` 标识：

<!-- sample: fragment -->

```kotlin
import me.ahoo.wow.client.WowClient
import me.ahoo.wow.spring.cloud.LoadBalancedEndpoints
import java.net.URI

val client = WowClient.service(
    "storefront-app",
    LoadBalancedEndpoints.of(loadBalancers, mapOf("eshop-catalog" to URI.create("lb://eshop-catalog-service"))),
)
```

`loadBalancers` 为应用中的 `ReactiveLoadBalancer.Factory<ServiceInstance>` Bean。每次请求尝试都会重新选取实例，重试时可自动避开故障节点：

- **服务模式（`service`）**：访问所选实例元数据中的内部地址。
- **用户模式（`WowClient.user(credential, endpoints)`）**：访问实例自身的公开端口 URI。

仅平台内部可信服务应使用服务模式，调用模式选择见[从其他服务调用 Wow](../guide/calling-from-other-services)。

## Spring Cloud 其他组件适配 {#the-rest-of-spring-cloud}

| 组件 | 与 Wow 的协作方式 |
| --- | --- |
| Spring Cloud Gateway | 部署在公开端口前作为统一网关；CoSec 网关即基于其构建（[将网关置于前端](./security#put-the-gateway-in-front)） |
| Spring Cloud Config / Nacos 配置中心 | 可正常提供 `wow.*` 配置；节点不识别的 `wow.*` 键仍会在启动时快速失败（[写错的配置](./security#mistyped-settings)） |
| 分布式链路追踪 | 与标准 Spring Boot 应用一致：`wow-observability` 的 Span 通过 OpenTelemetry 上报（[指标与追踪](./observability#metrics-and-traces)） |
| Spring Cloud Stream | 不做适配：Wow 的事件与命令主题使用自有传输层（[Kafka](./kafka)） |
| Wow 服务间的 LoadBalancer / OpenFeign | 不用于命令调用：Wow 将每条命令直接路由至分区属主节点，并通过 `CommandClient` 调用对端（[调用其他服务](../guide/calling-services)） |
