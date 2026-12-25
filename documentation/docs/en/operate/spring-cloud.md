---
title: Spring Cloud Discovery
description: Off Kubernetes, find a service's peers through a Spring Cloud service registry (CoSky, Consul, Eureka, Nacos, Zookeeper) with wow-spring-cloud, register each node's internal address there, and keep the internal port behind a firewall.
outline: deep
---

# Spring Cloud Discovery

On Kubernetes, Wow services discover peer nodes via DNS through the headless Service on their internal port ([Configure a peer over HTTP](../guide/calling-services#configure-a-peer-over-http)). On virtual machines or bare-metal clusters running a service registry, `wow-spring-cloud` plugs directly into your existing registry with **zero hardcoded peer URLs**:

- Each node automatically publishes its internal address in its registry instance metadata.
- Calling services resolve peer nodes via `wow.peer.discovery: spring-cloud`, without configuring `wow.peers.<context>.url`.

One adapter works with every registry that provides a Spring Cloud starter — **CoSky, Consul, Eureka, Nacos, and Zookeeper** — selected simply by adding its starter dependency. The examples below use [CoSky](https://cosky.ahoo.me/), a lightweight registry maintained alongside Wow on which this module's test suite runs. Nodes belonging to the *same* service still discover each other through the database lease table; only cross-service calls go through the registry.

> [!NOTE]
> `wow-spring-cloud` and its peer-discovery SPI are marked experimental (`@ExperimentalWowApi`), so their API shape may still evolve within 10.x.

## Add the module {#add-the-module}

Add `wow-spring-cloud`, your chosen registry's starter, and the Spring Cloud BOM for the `2026.0.x` release train (matching Spring Boot 4.2):

<!-- sample: fragment -->

```kotlin
dependencies {
    implementation(platform("org.springframework.cloud:spring-cloud-dependencies:2026.0.0"))
    implementation("me.ahoo.wow:wow-spring-cloud")
    implementation("me.ahoo.cosky:cosky-spring-boot-starter:8.0.1")
}
```

Applications connect to the CoSky server, which persists registry state in Redis; see [CoSky's deployment guide](https://cosky.ahoo.me/guide/deployment) for setup instructions. Wow 10 pairs with Spring Boot 4.2, Spring Cloud `2026.0.x`, and CoSky `8.0.1`+ (or any compatible registry starter in that Spring Cloud train).

Every node with `wow-spring-cloud` on the class path publishes its internal address automatically as soon as Spring Cloud registers the instance. If a node still resolves peers through another mechanism, it logs a single startup note showing how to switch.

## Find the peers {#find-the-peers}

Enable Spring Cloud discovery on the calling service and declare each peer without a `url`:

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

The client looks up each peer by the service name declared in the peer's contract on the class path. Because every Spring Cloud registry registers instances under `spring.application.name` by default, keep each service's registry name aligned with that default.

| Step | What happens |
| --- | --- |
| Read | Peer instances are read through `ReactiveDiscoveryClient` (Spring Cloud's default reactive client) on the first request to that peer. They refresh every 30 seconds, or immediately if no node accepts a connection (at most once per 30 seconds). |
| Map | Each instance maps to `http://<wow-internal-host>:<wow-internal-port>` from its metadata. If `wow-internal-host` is omitted, the instance's registered host is used. |
| Skip | Any instance missing an internal port, missing `wow-service`, or advertising a different service is skipped, with one warning logged per service. |
| Retain | If a refresh fails, exceeds 5 seconds, or returns zero instances, the client retains the last known healthy list. |
| Call | Requests round-robin across instances. Any node that refuses a connection or responds that it is starting, shutting down, or on standby is skipped immediately within the same attempt, so registry lag during a rollout does not stall calls. |

An explicit `wow.peers.<context>.url` still takes precedence over registry lookup.

Spring Cloud discovery requires no `wow.peer.spring-cloud.*` properties. It depends on a `ReactiveDiscoveryClient` bean, provided by every registry starter unless `spring.cloud.discovery.reactive.enabled` is set to `false`; if none is present, a node with `wow.peer.discovery: spring-cloud` refuses to start and names that property.

## What a node registers {#what-a-node-registers}

| Metadata key | Value |
| --- | --- |
| `wow-service` | Service name: `wow.service`, falling back to `spring.application.name` |
| `wow-node` | Node ID (`wow.node.id` or generated ID), allowing wait origins to resolve directly without querying `/wow/internal/members` |
| `wow-internal-host` | Host of the node's internal address |
| `wow-internal-port` | Port of the node's internal address |

The registered internal address matches what the node advertises to its own service peers in the lease table: `wow.node.address`, or else the internal server's bind host and port (resolved from the machine's hostname unless `wow.internal.host` is explicitly set). On multi-homed machines, set `wow.node.address` (or `wow.internal.host`) to the private interface reachable by other hosts so the registry does not advertise an unreachable address.

Spring Cloud triggers registration immediately after the public server starts — after the internal port is already bound, even when using an ephemeral port (`0`). CoSky, Consul, Nacos, and Zookeeper publish metadata directly from the registration object; because Eureka snapshots metadata earlier, the adapter also writes these keys to Eureka's `ApplicationInfoManager`. If a registration implementation rejects metadata, the node refuses to start.

For instances registered outside a Wow node, supply these keys via your registry's native metadata configuration: `cosky.registry.metadata.*`, `spring.cloud.consul.discovery.metadata.*`, `eureka.instance.metadata-map.*`, `spring.cloud.nacos.discovery.metadata.*`, or `spring.cloud.zookeeper.discovery.metadata.*`. Hyphens are used in key names because Consul rejects dots in metadata keys.

**Health checks and deregistration:**

- **CoSky** relies on lease renewal rather than active health probes; an instance stays registered while its process renews its lease. Measured on CoSky `8.0.0-beta.11` with default leases, a cleanly stopped node vanished from peer views before shutdown returned, while a `SIGKILL`-terminated node vanished after roughly 38 seconds ([CoSky's leases](https://cosky.ahoo.me/guide/service-discovery#leases)). Starting with `8.0.0-rc.1`, CoSky's starter deregisters as application shutdown begins — before the web server stops accepting requests — so callers leave stopping nodes even sooner ([CoSky 8.0.0-rc.1](https://github.com/Ahoo-Wang/CoSky/releases/tag/v8.0.0-rc.1)); the figures above were not re-measured on that version. In the meantime, Wow's client immediately skips unresponsive nodes.
- **Consul, Eureka, and Nacos** run health checks against the public port, just like any Spring Boot service.
- **CoSky interface selection:** CoSky registers the first non-loopback address discovered by Spring Cloud and exposes no dedicated override; control interface selection with `spring.cloud.inetutils.preferred-networks` (or `ignored-interfaces`). That address serves only the public port — internal traffic always uses the address in metadata.

## Keep the internal port behind a firewall {#keep-the-internal-port-behind-a-firewall}

The internal port accepts calls without bearer tokens: each peer declares its service name and the internal port trusts the network boundary ([Close the internal port](./security#close-the-internal-port)). On Kubernetes, `NetworkPolicy` enforces that boundary. Off Kubernetes, host firewalls and cloud security groups must enforce it — especially because registering internal ports in a shared registry makes them discoverable to anyone who can read the registry:

1. **Restrict the internal port to platform hosts only.** On each node (assuming internal port `9093` and platform subnet `10.0.1.0/24`):

   ```bash
   iptables -A INPUT -p tcp --dport 9093 -s 10.0.1.0/24 -j ACCEPT
   iptables -A INPUT -p tcp --dport 9093 -j DROP
   ```

   In cloud environments, allow the internal port only from the platform's own security group — never from a broader CIDR range.
2. **Bind strictly to the private interface** using `wow.internal.host`; never bind to `0.0.0.0` on a host with a public IP. When unset, the port binds to the address resolved from the machine's hostname, and the node refuses to start if that resolves to a public address.
3. **Require authentication on the service registry** (CoSky tokens, Consul ACLs, Nacos authentication) so internal addresses stay inside the platform. Published stream records carry only a wait origin's service name and node ID — never an internal address ([Published topics](./security#published-topics)) — so locking down registry reads keeps internal topology private.
4. **Keep the public port behind the API gateway**, just as on Kubernetes ([Put the gateway in front](./security#put-the-gateway-in-front)).

## Resolve `lb://` in an application that is no Wow service {#load-balancer}

A non-Wow Spring application calling Wow services through `WowClient` can resolve service instances via Spring Cloud LoadBalancer. Add `spring-cloud-starter-loadbalancer` and pass `LoadBalancedEndpoints` to the client using `lb://<service>` URIs:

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

`loadBalancers` is the application's `ReactiveLoadBalancer.Factory<ServiceInstance>` bean. A fresh instance is picked on every attempt, so retries naturally route away from failing nodes:

- **Service mode** calls the internal address recorded in the chosen instance's metadata.
- **User mode** (`WowClient.user(credential, endpoints)`) calls the instance's standard URI on its public port.

Only trusted platform services should call in service mode; see [Call Wow from Other Services](../guide/calling-from-other-services) for choosing the right mode.

## The rest of Spring Cloud {#the-rest-of-spring-cloud}

| Component | How it works with Wow |
| --- | --- |
| Spring Cloud Gateway | Sits in front of public ports; CoSec's gateway builds directly on it ([Put the gateway in front](./security#put-the-gateway-in-front)) |
| Spring Cloud Config / Nacos Config | Can supply `wow.*` properties as usual; unknown `wow.*` keys still fail startup fast ([Mistyped settings](./security#mistyped-settings)) |
| Distributed tracing | Standard Spring Boot integration: `wow-observability` emits spans through OpenTelemetry ([Metrics and traces](./observability#metrics-and-traces)) |
| Spring Cloud Stream | Not adapted: Wow manages its own event and command transports ([Kafka](./kafka)) |
| LoadBalancer / OpenFeign between Wow services | Not used for commands: Wow routes each command to the partition-owning node and calls peers through `CommandClient` ([Call Other Services](../guide/calling-services)) |
