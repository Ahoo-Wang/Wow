---
title: Secure a Deployment
description: How to authenticate callers, authorize commands, close the internal port, Kafka and the stores to everyone but the system's own services, and keep personal data out of a log that is never changed.
---

# Secure a Deployment

A Wow service has two doors: the public port, where callers send commands and queries, and the internal port, where the system's own nodes and services talk to each other. **Declare tenant, owner, access policies, and `@Sensitive` masking once in the domain model**, and Wow enforces them uniformly across commands, snapshot/event queries, ClickHouse datasets, and consoles—while keeping a hard network boundary around both ports. [Identity, tenancy and access](../concepts/identity) explains the model behind it.

## Recommended production boundary

```mermaid
flowchart LR
    EXT["External Clients / Browsers"] -->|"HTTPS + Token / Cookie"| GW["CoSec Gateway<br/>AuthN · Route AuthZ · Strip Spoofed Headers"]
    GW -->|"NetworkPolicy: onlyGateway<br/>CoSec-Identity"| PUB["Public Port (server.port)<br/>wow.cosec.mode: gateway"]
    PEERS["Cluster Peers / Platform Services"] -->|"NetworkPolicy: wow.ahoo.me/platform<br/>Wow-Service + wow.callers"| INT["Internal Port (wow.internal.port)<br/>Never Exposed Externally"]
    PUB & INT --> KERNEL["Kernel & Query Engine<br/>Scope · AccessPolicy · Masking"]
```

**3-step production setup (CoSec Gateway Mode):**
1. **Put CoSec Gateway in front** and restrict the public port via Kubernetes `NetworkPolicy` (`networkPolicy.public.onlyGateway: true`), setting `wow.cosec.mode: gateway` and `server.request.header.forwarded.strategy: web-server`.
2. **Close the internal port, Kafka, and stores** to everything outside the platform with `NetworkPolicy` / firewall rules, and explicitly allowlist peer commands via `wow.callers`.
3. **Add `CommandAuthorizer.operational` / `ReadAuthorizer` beans** where tenant-wide actions or sensitive tenant-owned reads need role checks beyond the gateway.

## Checklist

- The public port is reachable from the gateway alone, unless CoSec decides in the service itself ([Where CoSec decides](#where-cosec-decides)).
- The internal port, Kafka and the stores are never reachable from outside the platform: network policies let only the platform's own pods reach them. Those in `deploy/` cover MongoDB and migrate-data (`deploy/mongodb/networkpolicy.yaml`, `deploy/migrate-data/networkpolicy.yaml`), and the chart writes each service's own; Kafka's and the other stores' are the platform's to provide.
- The gateway writes the forwarded headers itself and removes any `CoSec-Identity` a client sends; it never passes a client's on. Services behind it opt in to `server.request.header.forwarded.strategy: web-server` (the default is `none`).
- If your public API schema is not meant to be public, restrict `GET /wow/openapi` at the gateway or Ingress or set `wow.http.openapi.enabled: false` (`GET /wow/manifest` is off on the public port by default).
- The gateway or the Ingress in front of the ops console and the analytics catalog console sets their security response headers; the services set none ([Put the gateway in front](#put-the-gateway-in-front)).
- A caller resolver authenticates every request to the public port; CoSec provides one.
- The service states who authorizes its commands, reads and `@ServiceRoute` routes ([Say who authorizes](#say-who-authorizes)).
- CoSec's documents are published, to a Redis that runs with `maxmemory-policy noeviction`, before the first request.
- Commands are authorized per action, not only per route, where routes alone are not enough.
- Each service lists the system commands other services may call on its internal port, and, where it helps catch a mistake, the domain commands and models.
- A service whose `DISPLAY` values must not reach its peers turns `wow.query.sensitivity.display-shared` off: otherwise whoever reaches its internal port reads them raw ([`DISPLAY` values on the internal port](#display-values-on-the-internal-port)), and so does every reader of a stream it declares revealing ([Sensitive values](../guide/published-streams#sensitive-values)).
- Only a service's own nodes, the services that send it commands, and ops write its command topic, and only the contexts its sagas send commands to write its receipts topic: each writer of a command topic can make its context write a receipt into any receipts topic that context may write ([Restrict the command topics](#restrict-the-command-topics)).
- A published stream's records never carry a node's internal `host:port` address (only service and node id when a wait continues to another context; [Published topics](#published-topics)); a topic's `Read` ACL still bounds who reads its events and state.
- Database and broker passwords are secrets.
- Events hold no personal data you may have to erase.
- The CORS policy in front of the public port allows your own pages' origins alone, and a cookie that authenticates is sent cross-site (`SameSite=None`) only where it must be ([Cross-site requests](#cross-site-requests)).
- Only principals of the platform's tenant, `(platform)`, hold a platform role: the analytics catalog's roles, `view-store.system-writer`, the ops service's `ops.operator` and `ops.viewer`, and the roles of `wow.cosec.cross-scope`. A deployment with one tenant moves its operators there ([Platform roles](#platform-roles)).

## Authenticate callers

The host turns each request into a caller with its `CallerResolver`. Without one, a node in a development profile (a profile of `wow.dev-profiles`) takes the caller from the `Wow-User`, `Wow-Owner`, `Wow-Roles`, `Wow-Tenant` and `Wow-App` headers any client sets, a request without `Wow-User` being the anonymous caller of the default tenant ([Who the caller is](../guide/http#who-the-caller-is)). It logs a warning; any other node refuses to start, whatever address it binds: a loopback `wow.internal.host` states no development, since the public port it would serve anonymously is reachable beyond it. The public port listens where Spring Boot binds it (`server.address`, every interface when not set), and a node in a development profile says so at startup when that is not the loopback interface: any machine that reaches it names its caller. A service that is anonymous on purpose says so with a `CallerResolver` bean returning `CallerResolver.ANONYMOUS`. A resolver never returns a service identity (`Caller.ofService`, `service = true`): a service names itself on the internal port alone, and the public routes, the operator's routes and the subscription routes answer such a caller 403 `wow.auth.forbidden`, so nothing a client sends is trusted as a service. A machine client of the public port is an ordinary caller, with its roles (`Caller.of(subject = "billing-job", roles = listOf("operator"))`).

Two subject prefixes are reserved for the framework's own: `service:`, a service identity, and `system:`, a component of the framework that issues a command on its own. A caller that is not a service identity whose subject starts with either, in any letter case (`System:importer` too), is answered 403 `wow.auth.forbidden` on every route, naming the rule, whichever resolver gave it; the node's admission refuses it too, so an application's own code that sends a command through the gateway with a caller it built under one of them is refused, and so does the read side: a read through the node's own `QueryApi` as such a caller is refused with the same answer, whatever it reads, before anything is read. A command no end user sent, a service's own or a timer's, records no subject for the caller a decision reads as (`Command.recordedCaller`), so its decision reads as the anonymous caller in the command's tenant and scope, and a peer it reads or sends a command to as that caller sees one too: no operator in the root a service-mode client asserts. Give such a client this service's own identity (`Caller.ofService` of its `wow.service`, else its `spring.application.name`), which a peer takes as the calling service, or another subject: a peer refuses a root under a reserved prefix that is not the calling service's own. An identity system that issues such subjects renames them.

::: warning wow-cosec is experimental in 10.0
`wow-cosec` requires CoSec 8.1.0 or newer, with every CoSec module on the same version: a service whose classpath carries an older or incomplete CoSec refuses to start when `CoSecCallerResolver` initializes. `wow-cosec` stays experimental in 10.0: it may change within 10.x, as its surface has not yet been reviewed as stable API. Its types (`CoSecCallerResolver`, `CoSecCallerOptions`, `CoSecCommandAuthorizer`, `CoSecServiceRouteAuthorizer`, `CoSecActions`) and the host's `CoSecAutoConfiguration`, `CoSecRouteMapAutoConfiguration` and `CoSecAuthorizersAutoConfiguration` are `@ExperimentalWowApi` ([API Levels](../reference/api-levels)), and the `wow.cosec.*` keys may change with them. A service that turns CoSec on with its dependencies and keys alone needs nothing more; Kotlin code that names one of these types opts in with `@OptIn(ExperimentalWowApi::class)`. A 10.x minor release drops the marker. A service without CoSec is not affected: the rest of the API keeps its level.
:::

With `wow-cosec` and CoSec's starter and WebFlux module (`me.ahoo.cosec:cosec-spring-boot`, `me.ahoo.cosec:cosec-webflux`) on the classpath, CoSec's resolver is the host's, unless the application defines a `CallerResolver` of its own. CoSec's pipeline authenticates each request and resolves its scope, the app and space the request is decided in; the resolver turns the security context CoSec built into the caller:

- **Tenant and subject** come from the principal; CoSec's default tenant, `(0)`, is `wow.tenant.default`. A request without a security context, or whose principal no credential proved, is answered 401. A principal whose id is blank, empty or white space alone, proves no identity: CoSec refuses the credential that names one before any route runs, and a security context of one that the application's own code makes is answered 401, whatever its roles. An id is taken as it is, never trimmed.
- **Owner.** A principal is an owner-level caller, acting on its own aggregates, unless it has one of the roles of `wow.cosec.tenant-level` in the request's scope: then it is a tenant-level caller, acting on every aggregate of its tenant, such as a member of staff who ships every buyer's orders. A resolver of your own states it with `Caller.of(..., tenantLevel = true)`, on a caller with no owner; a caller with no owner that it does not name so reaches only the aggregates that record no owner.
- **Space** is the space of CoSec's scope. The client names it in `CoSec-Space-Id`, and CoSec accepts it only when the principal has a role in that space; without it, the request is in CoSec's default space, which is no Wow space. On a CoSec host `CoSec-Space-Id` is the host's own-space header: the OpenAPI document lists `CoSec-Space-Id` in place of `Wow-Space`, and a request carrying `Wow-Space` is answered 400 `wow.request.malformed`, naming `CoSec-Space-Id`.
- **Application.** The caller's application (`Caller.app`), recorded as the commit's request fact `app_id`, is the app of CoSec's scope: the host's own (`cosec.authorization.scope.app-id`), else the app the request's credential declares (a token's `aud`, an API key's `app`), else, behind a CoSec gateway, the app the gateway forwarded. A client declares no app of its own: CoSec reads no `CoSec-App-Id`. A scope without an app gives the caller none.
- **Roles and attributes.** `Caller.roles` lists the principal's roles in the scope's space (`Caller.hasRole` checks membership, returning `null` when `roles` is `null`), separate from `Caller.attributes`: `"roles"` is never an attribute and cannot be read via `caller.claim("roles")` / `caller.claims("roles")`. Each of the principal's other attributes is a claim under its own name, which an access policy reads (`caller.claims("departments")`). CoSec tells an application no principal's policies, so `wow.cosec.tenant-level` and `wow.cosec.cross-scope` name roles alone. Behind a CoSec gateway the claims are those the gateway forwards (`cosec.gateway.identity.claims`). A `DecoratingCallerResolver` that narrows or enriches a caller derives it with `caller.toBuilder()` so `roles` (including `null`), `tenantLevel` and other authenticated fields are preserved.
- **Credential kind.** `Caller.credentialKind` (the reserved attribute `Caller.CREDENTIAL_KIND`) reports whether CoSec verified a human sign-in (`CredentialKind.PERSON`) or a workload / API key credential (`CredentialKind.WORKLOAD`), or `null` when the authenticator stated no credential; any principal claim of the same name is ignored. Because CoSec defaults tokens without an explicit `cosec.kind` claim (or forwarded headers without `auth.kind`) to `WORKLOAD`, use `credentialKind` to pick lookup or visibility rules (for example, skipping per-person member narrowing in a `DecoratingCallerResolver`), never as an access grant by itself.
- **Acting elsewhere.** Only a principal of the platform's tenant, `(platform)`, with a role of `wow.cosec.cross-scope` may name another tenant or scope in `Wow-Scope`. The same role held in another tenant grants nothing, and the edge refuses its holder ([Platform roles](#platform-roles)).
- **Services.** A CoSec principal is never a service identity. A service names itself on the internal port alone ([Close the internal port](#close-the-internal-port)).

CoSec's guide describes how it authenticates a request and how it checks the app and space a client declares: [Authentication](https://cosec.ahoo.me/integration/authentication), [App and space](https://cosec.ahoo.me/integration/web#app-and-space).

Wow sets no time limit on the application's `CallerResolver` or its authorizers (`CommandAuthorizer`, `ReadAuthorizer`, `ServiceRouteAuthorizer`). One that never answers holds its request past `Wow-Wait-Timeout`, so any remote client it calls needs a timeout of its own.

## Record the client address

Each command records the client's `User-Agent` and address (`user_agent`, `remote_ip`), each cut to 512 characters. By default the host sets Spring Boot's `server.request.header.forwarded.strategy` to `none` so a directly reached node (without a gateway, or behind a proxy that appends rather than overwrites) records the connection's peer address and cannot have `X-Forwarded-For` spoofed into event streams, and it logs the strategy in effect at startup. Outside a development profile (`wow.dev-profiles`) with client facts enabled (`wow.http.client-facts.enabled`, on by default), relying on that host default without configuring either `server.request.header.forwarded.strategy` or `server.forward-headers-strategy` logs at `WARN`, because behind a gateway it permanently records the gateway's address in the append-only event log; set `web-server` behind a trusted gateway or `none` explicitly for a directly reached service to end the warning. Behind a trusted gateway that overwrites `X-Forwarded-For` (enforced by a network policy so clients cannot bypass the gateway), opt in by setting `server.request.header.forwarded.strategy: web-server` (`SERVER_REQUEST_HEADER_FORWARDED_STRATEGY=web-server`); the `wow-service` chart sets it for you when it states that only the gateway reaches the service (`networkPolicy.public.onlyGateway: true`), unless `config`, `settings` or `env` set a strategy. An application that sets the key Spring Boot 4.2 deprecates, `server.forward-headers-strategy` (where `native` is `web-server`), keeps its value: the host then sets neither key, since Spring Boot does not start with both, and its startup line names the key to move to. Not `framework`: CoSec does not start under it, as Spring's forwarded-header transformer would make an address the client wrote its own ([Client IP behind proxies](https://cosec.ahoo.me/integration/web#client-ip-behind-proxies)); under `web-server`, CoSec reads `X-Forwarded-For` itself, one proxy deep (`cosec.authorization.remote-ip.max-trusted-index`).

## Cross-site requests {#cross-site-requests}

When the caller resolver authenticates a request by a cookie (CoSec's `cosec.pipeline.allow-cookie-token`, or a resolver of the application's own), a page of another site can make the user's browser send a request to the public port, cookies included, and act as the user: cross-site request forgery (CSRF). A browser sends a request cross-site without asking first only when it is a simple one: a `GET`, `HEAD` or `POST` that carries none but a few headers and, with a body, a `text/plain`, `application/x-www-form-urlencoded` or `multipart/form-data` one. Anything else is preceded by a preflight, an `OPTIONS` request that the CORS policy of the service, or of the gateway in front of it, answers; the browser sends the request only when the policy allows the page's origin.

So the routes that change state take nothing a simple request can be:

- **A `POST`** to a command (an aggregate's command, a lifecycle command, a job command) or to a service route takes `Content-Type: application/json` (or `application/<name>+json`), with a body or without one: without it, it is answered `415`. A `POST` that carries that type is no simple request. `POST` is the only method of the three that changes state, which is why the rule is the `POST`'s.
- **A body** of another type, or with no type, is `415` on every route that takes one.
- **`PUT`, `PATCH` and `DELETE`** always get a preflight, so their body-less requests need no type: `DELETE` of an aggregate stays as it is.
- **`GET`** is a read, and a page can always make a browser send one (an image, a link). A service route's `GET` handler must not change state.

This holds on Wow's own routes and on service routes (`@ServiceRoute`). An application's own `@RestController` has none of it: its `POST` is taken without a JSON type, and a request that carries the internal port's headers (`Wow-Service`, `Wow-Call`, `Wow-Reveal`) is not refused there. Such a controller checks the type itself, and trusts none of the three headers.

Keep the CORS policy to your own pages' origins. Wow's clients send the type on every `POST`, generated ones included; a client of your own does so too.

## Say who authorizes {#say-who-authorizes}

Outside a development profile (`wow.dev-profiles`), the public port starts only once the service states who authorizes each kind of request it serves: commands, reads and, where it declares one, the routes of a `@ServiceRoute`. None of those kinds is open to everyone by omission, and the node's refusal names every kind left unstated. (`GET /wow/ops/subscriptions`, action `wow:ops.subscriptions`, is also decided by `ServiceRouteAuthorizer` when `wow.http.ops.enabled: true`, even without a `@ServiceRoute`.) Each of these states it:

| Who authorizes | What states it | Kinds |
| --- | --- | --- |
| The service's own authorizers | A `CommandAuthorizer`, `ReadAuthorizer` or `ServiceRouteAuthorizer` bean | Its own |
| CoSec at the service's entrance | CoSec's starter and WebFlux module in the service, in `cosec.pipeline.mode: enforce`, its default | All |
| A CoSec gateway in front | `wow.cosec.mode: gateway`, or `cosec.pipeline.mode: gateway` | All |
| Another gateway, or nobody: the port is open to everyone | The kind's `ALLOW_ALL` as its bean | Its own |

```kotlin
@Bean
fun commands(): CommandAuthorizer = CommandAuthorizer.ALLOW_ALL

@Bean
fun reads(): ReadAuthorizer = ReadAuthorizer.ALLOW_ALL

@Bean
fun serviceRoutes(): ServiceRouteAuthorizer = ServiceRouteAuthorizer.ALLOW_ALL
```

Three settings state less than they may seem to:

- An authorizer of Wow's operational commands alone (`CommandAuthorizer.operational`, `operationalAuthenticated`, `operationalTenant`, or `allOf` of them) does not state who authorizes commands: every other command passes it. Give another beside it, `CommandAuthorizer.ALLOW_ALL` included.
- A `ReadAuthorizer` of your own and an `AccessPolicy` are asked by the query plane. With the plane off (`wow.query.enabled: false`) the state, version, time and trace reads are still served and nothing would ask them, so a node with either refuses to start in every mode: in a development profile, where CoSec decides the requests, and with an `ALLOW_ALL` beside them too. `ReadAuthorizer.ALLOW_ALL` alone states the reads of a node without the plane.
- A host whose callers come from a forwarded identity (`cosec.pipeline.caller: forwarded-identity`) does not decide at its entrance: it states who does one of the other ways.

CoSec at the entrance authorizes by route; an action's check of each command takes `wow.cosec.authorizer.enabled` as well ([Where CoSec decides](#where-cosec-decides)).

## Authorize commands

Authorization happens at admission, before the command runs:

- **Per route.** Where CoSec decides a request, its pipeline authorizes it, by an action on a resource, before the route runs.
- **Per action.** With `wow.cosec.authorizer.enabled: true`, CoSec also authorizes every command and service route call of a request as its caller ([Where CoSec decides](#where-cosec-decides)). A `CommandAuthorizer` of your own does the same. Both are asked again at the service's intake about a caller's request another service relays to it through its command topic ([below](#where-cosec-decides)). Off, the default, an action's check is CoSec's pipeline at the public edge, which a service's call on the internal port does not pass: the node decides a service-mode request's caller by its admission, its caller list, its own command authorizers, the kernel's guard and the access policies, with no per-action check of CoSec's ([Call Other Services](../guide/calling-services#configure-a-peer-over-http)).
- **Per scope.** Whatever the authorizer says, the kernel refuses a command on an aggregate outside the caller's scope, as if the aggregate did not exist (`404 wow.aggregate.not-found`), and queries only return what the caller may see ([Authorize reads](#authorize-reads)).
- **Per access policy.** An aggregate with an access policy of its own (an `AccessPolicy` bean of its state) takes a command only when the policy's `write` lets the caller change it, in place of the scope. The kernel answers a refused caller `404 wow.aggregate.not-found` when the policy's `read` hides the aggregate from it too and `403 wow.aggregate.forbidden` when it may read it, and checks a creation, and a change of the aggregate's access attributes, again on the aggregate it leaves. Commands the service derives, and a service sending as itself, are trusted; the in-process client's default caller is anonymous and is refused ([Where a policy applies](../guide/ownership#where-a-policy-applies), [What is trusted](../guide/ownership#what-is-trusted)).

The operator's routes over parked aggregates, `/wow/ops/parked`, the drop of unplanned query indexes, `/wow/ops/query-indexes/drop-unplanned`, and immediate schedule triggers, `/wow/ops/schedules/run-job` and `/wow/ops/schedules/fire-timer`, are off by default (`wow.http.ops.enabled`). Turned on, their actions and reads are authorized as the system commands `wow.ledger.*` and the system actions `wow.query.DropUnplannedIndexes`, `wow.schedule.RunJob`, and `wow.schedule.FireTimer`, Wow's operational commands. Unless an authorizer decides them (below), every one of them is refused (403 `wow.auth.forbidden`), never allowed by default, and the host warns at startup. What concerns every tenant is refused to a caller confined to one, whatever an authorizer says ([below](#whole-service-actions)).

An operator's action opens no aggregate its caller could not reach itself. The routes under `/wow/ops/parked` and `/wow/ops/schedules` hold the caller to the boundary of the aggregate the entry, the timer or the `TENANT` job is of, before an authorizer is asked:

- **Owner and space.** A read takes an aggregate the caller may read, an action one it may change. So an operator of the whole tenant is a tenant-level caller, by a role of `wow.cosec.tenant-level.roles` with CoSec and by `tenantLevel = true` from the `CallerResolver` without; an operator of every tenant has `crossScope = true`. A job's instance belongs to its tenant: its space is compared, and no owner is.
- **Access policy.** An aggregate with an `AccessPolicy` is reached by what the policy grants, its `read` for a read and its `write` for an action, by a tenant-level or cross-scope caller too.
- **No state.** An aggregate without a state, because its creation parked or its history does not read, has no owner or space to compare. A cross-scope caller reaches it, and so does a tenant-level caller that acts in no space; where the aggregate belongs to its tenant, any caller of the tenant that acts in no space does. Under an access policy, no caller reaches it on these routes.
- **Another context.** The entry of another context's aggregate is shown when the node's `NodeQueryApi` shows the caller the aggregate — Wow's own reads the contexts the node hosts and every peer whose `*-api` contract is on the classpath (as well as any peer `wow.peers` lists), as the peer itself decides for the caller (an outage or timeout on any such peer — listed or unlisted — fails the read or listing with `503`/`504` rather than omitting its entries, while an aggregate whose history the peer cannot read is hidden, like a local one under an access policy). Such an entry is never acted on here: retry or skip it from the [Ops Console](./ops-console).

What the caller may not read is answered `404`, as an entry or an aggregate that is not there, and a listing leaves it out; an action on an aggregate the caller may read but not change answers `403 wow.auth.forbidden`. An action answers what the entry holds only to a caller that may also read it, by the boundary above and by the authorizer's `wow.ledger.Read`. To any other, `retry` and `skip` leave `entry` out, `mark-recoverable` and `apply-retry-spec` answer `200` with only the `subscription` and `aggregate` the request named, and a stale action (`409 wow.ledger.stale`) does not tell when the entry was parked.

A listing page may hold fewer entries than its `limit`, or none, and still have a `next`: pass it back as `after` until it is null. A `next` is encrypted, so it names nothing of where the listing stands or of what it left out (and each page draws its scan budget at random, making probing expensive), telling only that the listing goes on. It belongs to its listing: made up, altered, or sent for another `subscription` or by a caller of another tenant, it is a `400`. Any node of the service takes it, across load-balanced requests and restarts, for at least 30 minutes after it was given; past that it is a `400` too, and the listing starts again. There is nothing to configure: the nodes share their keys in the lease store ([PostgreSQL](./postgresql), [MongoDB](./mongodb)). While a release that adds or removes a subscription rolls out, a node that does not serve all that is left of a listing answers `503` with `Retry-After`: send the same request again.

The system commands of Wow's built-in aggregates follow the same rule on the public port: a scheduled job's commands (`POST /<context>/schedule/{id}/wow.schedule.enable-job`, `wow.schedule.reschedule-job` and `wow.schedule.disable-job`) and the snapshot rebuild of an aggregate type (`POST /<context>/<aggregate>/wow.snapshot.rebuild-snapshot`). The public port refuses them to every caller (403 `wow.auth.forbidden`), the anonymous one included, unless one of the service's authorizers decides them, and the host says so at startup. An authorizer of another concern, which allows what it does not know, does not open them: one that decides them says so (`CommandAuthorizer.decidesOperational`). CoSec's authorizer (`wow.cosec.authorizer.enabled`) decides them, a policy granting their actions ([below](#action-names)) to the operators. A service in gateway mode, which has no CoSec authorizer, gives an authorizer of its own with `CommandAuthorizer.operational`. The public port refuses them, and so does the internal port to a caller's request made through a call: the jobs' own commands, the sagas' and a service's own calls on the internal port, such as ops', are sent as before. An aggregate's lifecycle commands (`wow.lifecycle.*`) are on the aggregate itself, authorized and scope-checked as its domain commands are.

`CommandAuthorizer.operational` makes the authorizer that decides them: it is asked about Wow's operational commands alone (`CommandAction.isOperational`: a scheduled job's commands, the snapshot rebuild, an operator's actions on parked entries with their read `wow.ledger.*`, `wow.query.DropUnplannedIndexes`, `wow.schedule.RunJob` and `wow.schedule.FireTimer`) and has no objection to any other action. A service identity (`caller.service`) is not asked about: a call between services is trusted, and the internal port serves a system command only to a service its `wow.callers.<service>.commands` names it for. A caller's roles are `caller.roles` (`null` when unknown, as on a `Wow-Call` carrying no roles), `caller.hasRole("operator") == true`, whichever resolver gave them: the development callers from `Wow-Roles`, CoSec's from the principal's roles in the request's scope, an application's own resolver via `Caller.of(..., roles = ...)` or `caller.toBuilder()` (`"roles"` is never an attribute). The service's other authorizers are asked too, each about its own concern; an authorizer tells commands apart by what the framework knows of them, not by their names' prefixes. `CommandAction.isSystem` is true for every system command, the lifecycle commands among them, so a rule such as "only an employee sends it" put on `isSystem` keeps an owner from deleting its own aggregate too; `action.commandIs<ShipOrder>()` compares the command's class, a marker interface several commands share included:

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

A test names a caller with roles as `Caller.of(subject = "olivia", roles = listOf("operator"))`.

A command no client should ever send, such as a payment gateway's answer that a saga records, is marked `@InternalCommand` instead of being guarded by a policy alone, which one missing rule would undo. The public port serves no route of it: a request to one is answered as any unknown path is, `404` to an authenticated caller and `401` without credentials, whatever the policies, and the CoSec route map leaves it out ([Keep a command internal](../guide/aggregates#keep-a-command-internal)). The internal port still takes it from the services `wow.callers.<service>.commands` permits, and the node's authorizers decide it as any command.

### Actions that concern every tenant {#whole-service-actions}

Some of an operator's actions concern the whole service rather than one tenant. Each is refused to a caller confined to one tenant, 403 `wow.auth.forbidden`, before an authorizer is asked, and the detail says that it takes a caller that may act across scopes:

| Action | Where |
| --- | --- |
| Any run of a `SYSTEM` or `SHARDED` job, with a `tenantId` or without | `POST /wow/ops/schedules/run-job` |
| The timer of a `SYSTEM` or `SHARDED` job's instance (`aggregate` `schedule`, `key` `tick`) | `POST /wow/ops/schedules/fire-timer` |
| A command to a `SYSTEM` or `SHARDED` job: `enable-job`, `reschedule-job`, `disable-job` | `POST /<context>/schedule/{id}/wow.schedule.<command>` on the public port, and a caller's request made through a call on the internal one |
| An action on the parked entry of a `SYSTEM` or `SHARDED` job's instance: `retry`, `skip`, `mark-recoverable`, `apply-retry-spec` | `POST /wow/ops/parked/<action>` |
| The drop of unplanned query indexes | `POST /wow/ops/query-indexes/drop-unplanned` |
| The read of the node's subscriptions | `GET /wow/ops/subscriptions` |

The instances of those jobs are in the default tenant, `(0)`, so a caller of that tenant is confined to it like any other. An instance there of a job the node does not know is taken as one of them. A `TENANT` job and every other aggregate's timer concern one tenant, and a caller of that tenant acts on them when an authorizer allows it. A run of a `SYSTEM` or `SHARDED` job that names a `tenantId` still concerns every tenant: of the commands its handlers return, those for that tenant alone are sent, but the handlers run whole, what they do themselves included, and the job's regular tick waits for the run. So a caller confined to one tenant cannot run such a job by naming its own; a caller that may act across scopes names a `tenantId` to send one tenant's commands alone.

A deployment with one tenant needs such a caller too. With CoSec, its operators are principals of `(platform)` with a role of `wow.cosec.cross-scope.roles` ([Platform roles](#platform-roles)), and a job command names the tenant the job is in: `Wow-Scope: tenant="(0)"`; `fire-timer` and the parked entries' actions take it as the body's `tenantId`. Retrying or skipping the parked entry of such a job, the way back for one that failed, is therefore that operator's too; a caller of `(0)` still reads the entry. In the ops service, an `ops.operator` of `(platform)` acts on every service's entries, these among them, and needs no other role for it: its `cosec` profile lists `ops.operator` and `ops.viewer` as cross-scope roles ([Ops Console](./ops-console#who-may-do-what)). Without CoSec, the application's `CallerResolver` gives the operator `crossScope = true`. The host's development callers never act across scopes, so a development profile needs such a resolver for every action of the table.

### Action names {#action-names}

A command and a service route have one CoSec name, whether CoSec decides the HTTP request or the authorizer decides the command in the process, so one policy guards both:

| What | Action | Resource |
| --- | --- | --- |
| A command | `<context>:<command>`, its name as the Manifest lists it: `eshop-ordering:CreateOrder`, `shop:wow.lifecycle.DeleteAggregate` | `<aggregate>/<id>`: `order/o-1` |
| A command route whose path carries no aggregate id (a creation, a mounted or `@Unaddressed` command, or a command whose `@AggregateId` is in its body) | `<context>:<command>` | `<aggregate>`: `order` |
| The snapshot rebuild of an aggregate type | `<context>:wow.snapshot.RebuildSnapshot` | `snapshot/<aggregate>` |
| A scheduled job's command | `<context>:wow.schedule.EnableJob` and the other job commands | `schedule/<job>` |
| A service route | `<context>:<route>`: `analytics-catalog:publications` | `route/<route>`: `route/publications` |
| A query or state route | `http:<METHOD>` | its path |
| Standalone `/wow/ops/*` routes (`wow.http.ops.enabled: true`, outside the route map) | HTTP pipeline: `http:<METHOD>` on `/wow/ops/…`; in-process (`wow.cosec.authorizer.enabled` / `CommandAuthorizer` / `ServiceRouteAuthorizer`): `<context>:wow.ledger.*` (incl. `wow.ledger.Read`), `<context>:wow.query.DropUnplannedIndexes`, `<context>:wow.schedule.RunJob`, `<context>:wow.schedule.FireTimer`, `wow:ops.subscriptions` | HTTP pipeline: `/wow/ops/…`; in-process: `<aggregate>/<id>` (`wow.ledger.*`, `FireTimer`), `<aggregate>/(none)` (`DropUnplannedIndexes`), `schedule/<job>` (`RunJob`), `route/ops.subscriptions` |

A route whose path carries no aggregate id is evaluated on the aggregate type alone at HTTP route admission, while the command in the process is evaluated on `<aggregate>/<id>` (the id its `@AggregateId` body field names, or `<aggregate>/(none)` before the server chooses an id for a creation, so a refused creation reads and writes nothing in the store). A policy for any such command names the aggregate type both with and without an id. A policy on `http:` actions never covers the command and service routes: they are in their context's namespace.

CoSec's documents, the platform's, each app's and each tenant's, say who may do what. Write them with CoSec's guide rather than from this page: [Policy language](https://cosec.ahoo.me/policies/language), [Role permissions](https://cosec.ahoo.me/policies/role-permissions), [Testing policies](https://cosec.ahoo.me/policies/testing).

### Where CoSec decides {#where-cosec-decides}

- **In a service that decides for itself** (`cosec.pipeline.mode` `enforce`, CoSec's default), CoSec's pipeline reads the route map the host builds from the service's Manifest: its command and service routes, under the names above, in place of a `cosec-routes.json`. An internal command's routes are not in it, as the public port does not serve them. An application that declares a `RouteMap` bean of its own keeps it. Such a service holds CoSec's signing secret and reads its documents from CoSec's Redis ([CoSec's quick start](https://cosec.ahoo.me/guide/quick-start)). Its probes pass through CoSec too, on every port: Actuator's readiness and liveness answer 503 until the platform document is installed, so the kubelet restarts a pod whose documents are not yet published, and 401 after it, unless a statement permits `GET` on `/actuator/health/readiness` and `/actuator/health/liveness` for anyone. Publish the documents, with that statement, before the service is deployed ([Actuator on an application](https://cosec.ahoo.me/integration/web#actuator-on-an-application)). Behind a gateway a probe is anonymous and passes.
- **Behind a CoSec gateway** (`wow.cosec.mode: gateway`), the gateway decides. It loads no route map, so its policies name `http:<METHOD>` actions on the request's path, and the service decides nothing by policy ([Run services in gateway mode](#run-services-in-gateway-mode)).

With `wow.cosec.authorizer.enabled: true`, `CoSecCommandAuthorizer` and `CoSecServiceRouteAuthorizer` authorize each command and service route call in the process, whichever way it reached the command gateway, by its action above, for the principal and in the scope of the request it came from. They are wired only where CoSec decides for itself, which needs CoSec's `AuthorizationChecker`: a service in gateway mode, or with CoSec off, has none, and the switch set there refuses the node's start, saying why, rather than doing nothing. The switch is off by default: without it, and without an authorizer of your own, a command that passed its route is allowed where such a node starts ([Say who authorizes](#say-who-authorizes)), except the built-in aggregates' system commands above. A `CommandAuthorizer` of your own is asked beside CoSec's, and a command needs both to allow it ([the composition rule](../guide/spring-boot#beans-the-application-gives)); an authorizer of your own roles that should decide only without CoSec takes `ObjectProvider<CoSecCommandAuthorizer>` and has no objection when there is one, as the platform services' do.

A command that no request carries gets no objection from the CoSec authorizers: a command a saga, a timer or a compensation sends, a scheduled job's command, and a service's own call on the internal port, a saga's or one the service makes as itself. CoSec has no request of theirs to decide. A saga's, a timer's or a compensation's command carries the scope and operator of the root command its own service admitted; sent in the process or through its own command topic, no authorizer is asked about it, CoSec's or any other: it is the service's own code, and who may cause it was decided where the request or the event that led to it was admitted. A saga's call on another service's internal port is authorized there, as the calling service. A service's calls on the internal port are what its caller list allows ([Close the internal port](#close-the-internal-port)). A service-mode request is none of them: its caller is its principal, whom no credential proved to this node, so the CoSec authorizers deny it as below, an operational command included. The internal port runs no CoSec pipeline: with the switch off, the node decides such a caller's command by its admission, its caller list, its own command authorizers, the kernel's guard and its access policies.

A caller of a request that is not the principal CoSec authenticated for it is denied, Wow's operational commands included (403 `wow.auth.forbidden`): CoSec cannot evaluate it. That is a caller a `CallerResolver` of your own maps to another subject or tenant, the anonymous caller it answers for a request without a credential, a caller your code sends a command as while it handles a request (`CommandClient.of(caller)`), or the caller a service vouches for in a service-mode request. Send such a command as the request's caller, or decide such callers with an authorizer of your own instead of the switch. A service identity is taken on the internal port alone, which CoSec does not run on, and is not asked about.

A caller's request another service relays to this service through its command topic is authorized at both ends: by the relaying service's authorizers, where the caller's credential was proved, and again by this service's at its intake, before the body is read. There, as at its port, a caller of another tenant holding one of this service's platform roles is refused first ([Platform roles](#platform-roles)), then the caller is admitted by this service's own policy, then authorized. This service's authorizers are told that the caller is one a calling service vouches for (`CommandAction.vouched`), with the roles and attributes that the relaying service resolved, in the tenant and scope this service decided; a denial is the command's answer, through its wait, with the authorizer's code and words. An authorizer that fails gives no answer, which neither refuses the request nor allows it: the command stays on the topic and is tried again, as any technical failure of the intake `wow.commands`. A store's outage pauses the partition, parking nothing, and it goes on once a command of it succeeds; a busy store backs the command off; any other failure, and an attempt past the subscription's timeout, is retried within its budget and then parks the aggregate in the failure ledger, where the command can be retried or skipped, its later commands waiting behind it. A wait for the command ends `FAILED`, `wow.subscription.parked`, once it is parked, or with its own deadline before that; a plan that ends at `ACCEPTED` sees neither. The CoSec authorizers deny such a caller, as they deny a service-mode request's: with the switch on, every caller's request relayed to this service is refused, `403 wow.auth.forbidden`, and a wait that ends at `ACCEPTED` does not see it, though the command does not run. Have such callers call this service in user mode with their credential, or decide them with an authorizer of your own instead of the switch, which may allow them on the relaying service's word. An authorizer that decides by roles reads `vouched` for such a caller: its roles are the relaying service's word, not a credential this service saw. The relaying service's own commands, sent as itself, a saga's and a timer's, and this service's own topic-routed commands carry no mark of a caller's request and are not authorized at the intake; neither is a marked record that carries no caller. The mark is its writer's word, so who may write the command topic decides who is authorized here ([Restrict the command topics](#restrict-the-command-topics)).

### CoSec's refusals {#cosec-refusals}

A request CoSec refuses is answered before any route, by CoSec: its status, its headers (`CoSec-Request-Id`, `Retry-After` and the `RateLimit-*` headers where it sets them) and its problem, `https://cosec.ahoo.me/problems/<type>` with CoSec's `code` (`TOKEN_EXPIRED`, …). That is the default, `wow.cosec.problems: cosec`. With `wow.cosec.problems: wow`, the body is Wow's problem instead, its status and headers still CoSec's:

| CoSec's refusal | Wow's `code` |
| --- | --- |
| `invalid-request` (400) | `wow.request.malformed` |
| `unauthorized`, `token-invalid`, `token-expired`, `token-revoked` (401) | `wow.auth.unauthenticated` |
| `forbidden`, `scope-rejected` (403) | `wow.auth.forbidden` |
| `too-many-requests` (429) | `wow.request.rate-limited` |
| `unavailable` (503) | `wow.auth.unavailable`, with no `Retry-After`: CoSec sets none on it |
| `internal-error` (500) | none, `about:blank`, as Wow's own unexpected failures |

CoSec's `type` and `code` stay in the member `cosec`, and its `requestId` and `traceId` under their names. A refusal of a type CoSec adds later keeps CoSec's body. An application that declares its own `ProblemRenderer` (CoSec's) writes the bodies itself, whatever the switch; the startup log says which renderer writes them.

Two things decide whether to turn it on:

1. **It is for a service that decides its requests itself.** In the recommended deployment, the CoSec gateway in front answers most 401s and 403s, and its bodies keep CoSec's shape, since the switch is the service's. A service behind it that turns the switch on gives its clients two shapes, CoSec's from the gateway and Wow's from the service, where they had one.
2. **CoSec's TypeScript client stops reading these refusals.** With `wow`, the top-level `type` and `code` are Wow's, and `@ahoo-wang/cosec-fetcher` no longer tells an expired token from another refusal. An application that calls the service directly and refreshes its tokens with it reads `cosec.code`, or leaves the switch at `cosec`.

## Authorize reads {#authorize-reads}

A query, a state read and a trace are authorized in layers, each narrowing what the one before allowed:

- **Per route.** Where CoSec decides a request, a policy on the `http:<METHOD>` action of the route's path admits or refuses it ([Action names](#action-names)). Behind a CoSec gateway, the gateway's policies do.
- **Per reader.** A `ReadAuthorizer` bean of the service's own says whether a caller may read a model at all: given the caller and what it reads (the aggregate type or dataset, the model, the operation, the entry, and whether a calling service vouches for the caller), it allows the read or denies it, before anything is read, so a refused caller learns nothing, not even whether a state exists. A model's descriptor (the `GET` of its query route, its fields, operators and budget) is asked about too, as the operation `DESCRIBE`: a caller refused it sees none of the model. A denial is answered `403 wow.auth.forbidden`, or another code the authorizer names — a framework code from the [error code table](../reference/error-codes), such as `wow.query.malformed` for a request without an application, or an application code resolved through the host's error status table. It refuses for who is reading, a role, an application, never for what is asked. Every caller is asked, on every entry, the in-process `QueryApi.of(caller)` included; trusted in-process code, which reads with no caller, is not. A peer's read for a caller's request, a service-mode read on the internal port, is asked as the caller the calling service vouches for, and the authorizer is told so (`ReadAction.vouched`, as `CommandAction.vouched` tells a command's): no credential of that caller was proved on this node, and it carries the caller's tenant, scope, subject, reach across scopes and application, no roles or other attribute. An authorizer that decides by what a credential proves denies such a caller. The calling service's own read, as itself, is not vouched for. The per-route layer does not apply to such a read: the internal port runs no CoSec pipeline and no gateway stands before it, so past the models the calling service may read (`wow.callers.<service>.reads`, [Close the internal port](#close-the-internal-port)), the read authorizers alone decide the caller.
- **Per scope.** Query admission adds the caller's scope to every query, and a state read checks it: the tenant always; the owner only on an aggregate of `Ownership.OWNER`; the space whenever the caller acts in one. A tenant-level caller has no owner to compare and reads its whole tenant; any other caller with no owner reads only what records no owner. A space the caller does not act in is not added. A filter in the query cannot widen this. On the events, the owner and space are the aggregate's current ones, which each stream records ([Who sees what](../guide/event-queries#who-sees-what)).
- **Per access policy.** An aggregate with an access policy of the service's own is read by what the policy's `read` grants the caller, compared with each aggregate's access attributes, in place of the scope's owner and space: pushed down to every query, evaluated on a state read, and applied to the datasets of the aggregate ([Where a policy applies](../guide/ownership#where-a-policy-applies)).

**A tenant-owned aggregate is read by every caller of its tenant.** `Ownership.TENANT` records no owner, so the scope adds none: a shopper reads the products as staff does, and an owner-level caller reads every such aggregate of its tenant and space. That is right for a catalog, and wrong for an aggregate only some roles may read. Wow has no read role of its own, so such a service brings a read authorizer that refuses a caller without the role. The platform's services do: the ops service's `ReaderRole` admits only a viewer or operator, and the analytics catalog's `AnalyticsCatalogReaderRole` only its readers. The ops service's roles decide every read of its entries, CoSec deciding there or not: where CoSec decides in the ops service itself, its `http:` policies on the query routes decide first ([Ops console](./ops-console)).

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

Register it as a bean of type `ReadAuthorizer`; the host asks every one, in bean order, before anything is read. Two things to get right:

- **It refuses who is reading, never what is asked.** A refusal is `403 wow.auth.forbidden`, or another code that `Denied` names (a framework code such as the view store's `wow.query.malformed` for a request without an application, or an application code). Which rows a caller sees is an access policy's to decide: an aggregate it hides reads as missing, its state 404 `wow.aggregate.not-found`.
- **Trusted code is not asked.** Trusted code (`NodeQueryApi.trusted()`) and the handlers of subscriptions read with no caller, the whole tenant, as the node's own code: no read authorizer is asked for them.

A read authorizer authorizes reads only. Who may change a tenant-owned aggregate is the command authorizer's to decide ([Authorize commands](#authorize-commands)): without one, any caller its route admits may send its commands.

## Put the gateway in front

Wow trusts the identity the gateway forwards, so the gateway is a boundary of its own. Two requirements hold for every deployment:

1. **The public port is reachable from the gateway alone.** A client that reached the public port around the gateway could send a `CoSec-Identity` of its own, and be anyone. The deploy manifests' network policies let only the gateway's pods reach it, where the cluster's network plugin enforces them and the public Service is `ClusterIP`.
2. **The gateway overwrites the headers the service trusts.** It sets the forwarded headers, `X-Forwarded-For` and `Forwarded`, from the connection it accepted, instead of passing a client's on or appending to them, and it removes any `CoSec-Identity` the client sent, forwarding only the identity it verified; the CoSec gateway does the latter on every route, whatever its configuration. Otherwise a client chooses its own address or identity.

The host cannot see the network, so it does not check either at startup.

**The consoles' security response headers are the gateway's or the Ingress's.** The [ops console](./ops-console) and the [analytics catalog console](./analytics-catalog-console) are single-page applications their services serve as static files, from the distribution's `ui/` folder. Neither service sets a security response header, and neither does the view store or any other Wow service: no `Content-Security-Policy`, no `Strict-Transport-Security`, no `X-Content-Type-Options`, no frame options (`X-Frame-Options` or a policy's `frame-ancestors`). Set them where the consoles are reached, on the gateway or the Ingress in front of them.

**Keep `GET /wow/openapi` off the public Internet where your API schema is internal.** `GET /wow/openapi` is served on the public port by default (`wow.http.openapi.enabled: true`) so API tooling and Swagger UI work out of the box; it omits `@InternalCommand` routes, while `GET /wow/manifest` (which lists internal commands and full schemas) is off on the public port by default (`wow.http.manifest.enabled: false`). In production deployments that do not expose API schemas publicly, block `/wow/openapi` at the gateway or Ingress (or require authentication on that route), or set `wow.http.openapi.enabled: false`.

A command sent again is the same command only under the same request id. A client that resends a command after losing its answer sends it with the same `Wow-Request-Id`, and the service answers it as a duplicate instead of running it twice. With CoSec on, a command without `Wow-Request-Id` takes the request's `CoSec-Request-Id`; with CoSec off (`wow.cosec.mode: disabled`), no header of CoSec's is read. The CoSec gateway sets it once on each request it forwards, and a retry of the request, such as Spring Cloud Gateway's after a connection reset, resends the same one, so the service answers a retried command as a duplicate. That deduplication holds for a command alone: a service route's handler runs again on a retry, with its commands through `call.commands` deduplicated under `call.requestId` ([Service Routes](../guide/service-routes)). `Wow-Request-Id` wins when a request carries both.

### Run services in gateway mode {#run-services-in-gateway-mode}

Behind a CoSec gateway, a service need not verify a token again, nor hold CoSec's documents. `wow.cosec.mode: gateway` sets CoSec's defaults for it: `cosec.enabled=true`, `cosec.pipeline.mode=gateway` and `cosec.jwt.enabled=false`. A `cosec.*` key the application sets still wins. In this mode CoSec raises the server's request-header limit, `server.max-http-request-header-size`, from 8 KB to 16 KB unless the application sets it: room for the identity the gateway forwards (`cosec.pipeline.identity.max-size`, 8 KB) beside the request's other headers. Its startup log states the limit in effect, and a request past it is answered 431 naming it ([What the server refuses](../reference/http#server-refusals)).

```yaml
wow:
  cosec:
    mode: gateway
```

The gateway authenticates and authorizes each request and forwards what it verified in `CoSec-Identity`: the principal, its tenant, and the app, space and roles of its scope. The service reads the caller from it. It holds no signing secret, no documents and no Redis of CoSec's, and has no `AuthorizationChecker`: what a caller may do beyond the gateway's decision is for the service's own authorizers to say. `wow.cosec.mode: disabled` turns CoSec off (`cosec.enabled=false`) for a service run without a gateway. The eShop's services and Wow's platform services, the ops service, the view store and the analytics catalog, run in gateway mode in their `cosec` profile.

**Only the gateway may reach a service in gateway mode.** It believes any `CoSec-Identity` it receives: anyone else who can send it a request is whoever they claim. Enforce it in the network, with a network policy that admits only the gateway's pods, as the deploy manifests do, then state it: the service does not start until `cosec.pipeline.identity.only-gateway-can-reach: true` (`COSEC_PIPELINE_IDENTITY_ONLYGATEWAYCANREACH=true`) says that only the gateway can reach it, and it does not start with a hidden-method filter (`spring.webflux.hiddenmethod.filter.enabled`). The `wow-service` chart writes the statement only when you set `networkPolicy.public.onlyGateway: true` (off by default) with its public NetworkPolicy on (`networkPolicy.enabled`, the default): by it you vouch that the cluster's network plugin enforces NetworkPolicy and that nothing reaches the pods around the pod network, and that `networkPolicy.public.from`, which that policy admits, names the gateway's pods alone. Until then a service in gateway mode does not start: CoSec refuses, naming `cosec.pipeline.identity.only-gateway-can-reach`; set `onlyGateway: true` once those facts hold. The eShop's and the platform services' deploy values set it. Each pod `from` admits can claim any identity to the service: the chart refuses the statement for an entry of `from` that names no pods by their labels (an empty or no `podSelector`, an `ipBlock`), which admits every pod it reaches, and for an entry that names no namespace: pod labels are their namespace's owner's to set, so a rule by labels in any namespace lets each namespace's owner pass as the gateway. An entry names the gateway's namespace by `kubernetes.io/metadata.name` in its `namespaceSelector`, or has none for the release's own namespace, and the chart's default names none, so it does not render until you name it ([Network policies](./kubernetes#network-policies)); when `from` admits anything else, leave `onlyGateway` off, and the service does not start until you state it where it is true or change its mode. The chart refuses the statement too for a `publicService.type` other than `ClusterIP`, since a NodePort or a LoadBalancer forwards what reaches a node's port or the load balancer around the gateway, and for a monitor that scrapes the HTTP port, whose scraper would have to be admitted there: serve the meters on a port of their own. The statement also rests on what the chart cannot see: a network plugin that enforces NetworkPolicy; no other policy that admits more to these pods (NetworkPolicies add up); no second network attached to them; nothing on the pods' own nodes you do not trust as the gateway (NetworkPolicy always admits a pod's own node); and no one the cluster's RBAC lets port-forward to the pods or exec into them. A plugin that does not enforce NetworkPolicy ignores the policy, and then whoever reaches the port can claim any identity. The chart's install notes say what it checked and what it rests on. When `config`, `settings` or `env` names the key itself, that statement is yours, and the chart checks none of it and sets no `SERVER_REQUEST_HEADER_FORWARDED_STRATEGY`. A service deployed otherwise writes it once its network makes it true. A request without the header is anonymous, which the resolver answers 401; CoSec answers an unreadable header 400, and one older than `cosec.pipeline.identity.max-age` (60 seconds) 401. CoSec's guide has the details: [Services behind the gateway](https://cosec.ahoo.me/integration/web#services-behind-the-gateway), [Trust boundaries](https://cosec.ahoo.me/guide/security-model#trust-boundaries).

**A service forwards the header only where it believes it.** In gateway mode, or as a host whose callers come from a forwarded identity (`cosec.pipeline.caller: forwarded-identity`), the user-mode calls a service makes for a request, its calls to resolve another service's access policy, the Wow Insights portal's dataset BFF and the platform consoles' view-store relay carry the request's `CoSec-Identity` on. Where CoSec verifies a token itself, or is off, a `CoSec-Identity` in a request is the client's own, and none of them carries it. A host without CoSec's module cannot tell who wrote the header, and carries none either. Where a gateway in front of such a host writes it, `wow.peer.forwarded-headers: Authorization, CoSec-Identity` says so, and the peers' calls and the Wow Insights portal's dataset BFF carry it. So a dataset source governed by another service's access policy resolves behind a gateway, or where the service that owns the policy reads its caller from another forwarded header, with a `CallerResolver` or an `AccessResolveCallerResolver` of its own; elsewhere it answers as refused.

### Configure the CoSec Gateway {#configure-the-cosec-gateway}

The CoSec Gateway (`cosec-gateway-server`, the image `ghcr.io/ahoo-wang/cosec-gateway`), built on Spring Cloud Gateway, is the gateway Wow's end-to-end tests run in front of the eShop and the platform services, with the settings below. They are the requirements above in that gateway's terms:

- **It is the edge.** `server.request.header.forwarded.strategy: none` (Spring Boot 4.2's key; the image runs on Spring Boot 4.2 from CoSec 8.0.0-beta.6): it never takes a client's `Forwarded` or `X-Forwarded-For` as its own remote address, as Spring Boot's default on Kubernetes would.
- **It writes the client's address once.** From Spring Cloud Gateway 4.1, the X-Forwarded headers filter writes nothing unless `trusted-proxies` matches the peer, so `for-append: false` alone does nothing. `trusted-proxies: ".*"` with `for-append: false` writes the peer it accepted as the one `X-Forwarded-For`, replacing a client's, and `forwarded.enabled: false` sends no `Forwarded` header, which a service would prefer.
- **It retries a lost connection, never an answer.** The `Retry` filter resends a request once on an `IOException` or a `TimeoutException`, `POST` included: the retry carries the same `CoSec-Request-Id`, or the client's `Wow-Request-Id`, so the service answers a retried command as a duplicate; a service route's handler runs again, with its commands deduplicated under `call.requestId` ([Service Routes](../guide/service-routes)). `series: INFORMATIONAL` matches no final status, so no response is retried. Pooled connections idle at most 15 seconds, so one to a pod that has gone is rarely reused.
- **It decides with CoSec's documents in its Redis.** The gateway reads CoSec 8's documents (schema 2: the platform document, and one per app and per tenant) from a Redis that must run with `maxmemory-policy noeviction`: it checks the policy at startup and does not start otherwise. Publish the documents before traffic arrives, with `cosec-migrate publish --to-redis`: until a platform document exists, the gateway answers every routed request 503 and reports itself not ready. No Wow service connects to this Redis. How many documents it keeps in memory follows from its heap, a quarter of it, not from a setting: about 14,500 typical tenant documents at a 2 GiB heap, so give it more heap to hold more; the gauge `cosec.snapshot.bound` and its startup line say what it came to. A Redis with ACL users gives the gateway's user the keys CoSec's [Storage](https://cosec.ahoo.me/operations/storage#redis-keys) lists for the data plane; one that lacks them fails the gateway's start with `NOPERM`.
- **It forwards the identity only to the routes that say so.** `CoSec-Identity` goes to a route to a registered service (`lb://`), or to one whose metadata says `cosec-identity: true`. The routes below target a Kubernetes Service's URL, so each carries that metadata; a service behind a route without it reads no caller and answers 401. Do not add it to a route to a third party.
- **It forwards no credentials.** By default it removes the `Authorization` header, the API key header, the `authorization` query parameter and the `authorization` cookie from every request it forwards. A service in gateway mode reads none of them.
- **Its probes are on its own port, the actuator on another.** The image serves `/livez` and `/readyz` on 8080, the port clients use, and Actuator (`/actuator/health`, `/actuator/prometheus`) on its management port 8081, which nothing in CoSec authorizes: keep 8081 inside the cluster. A gateway that decides with documents does not start while an Actuator endpoint other than `health` is exposed over HTTP on the application port. The end-to-end manifest probes `/livez` and `/readyz`; readiness waits for the platform document and the prewarmed tenants'.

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

Each route sends a context's path prefix to its service:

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

The gateway verifies each request's token with CoSec's signing secret (`cosec.jwt.secret`), decides it by the documents and forwards the identity. Its settings and the documents' format are CoSec's: [Deploying the gateway server](https://cosec.ahoo.me/operations/deployment), [The first documents](https://cosec.ahoo.me/operations/storage#the-first-documents), [Configuration](https://cosec.ahoo.me/operations/configuration). A coarse document at the gateway, such as one that lets any authenticated principal through, leaves what each caller may do to the services' own authorizers.

The gateway's pods carry `app.kubernetes.io/component: gateway`, the label the services' public network policy admits in the gateway's namespace, which each service's values name.

## Close the internal port

The internal port carries forwarded commands, wait signals, synchronous calls and reads between the platform's nodes and services. The inside of the platform is trusted: the internal port takes no token, and its boundary is the network. Whoever can send a signal can fake the result of any command, so:

1. **Keep it inside the platform.** No public load balancer, ingress or port mapping points at it, and a network policy lets only the platform's own pods reach it. The same holds for Kafka and the stores.
2. **Bind it to the private interface** with `wow.internal.host`. Unset, a node in a development profile binds `127.0.0.1`, and any other the address its host name resolves to, refusing to start when that is a public address; an address you name is taken as written, once it is a host and a port the other nodes reach. A node's internal address is a host and a port and nothing else: a DNS name, an IPv4 literal or an IPv6 literal in brackets, and a port from 1 to 65535. A `wow.node.address` with a path, a query, a fragment or user info, and a `wow.internal.host` that is no such host (a name with an underscore), refuse the start, naming the key; so does the address derived when neither is set, when this host's name resolves to an IPv6 address scoped to an interface whose name its peers cannot read (a `-` or a space in it). A development profile's `127.0.0.1` is always one.
3. **Every request names its service.** A node or service puts its service name, `wow.service` or else `spring.application.name`, in the `Wow-Service` header of each forward, signal, call and read. A service name is letters, digits, `.`, `_` and `-`, starting with a letter or a digit, at most 253 characters; a node whose service name is not such a name does not start. The header is a statement, not a credential: it catches a misconfiguration, such as a call a service's list does not allow, or a forward sent to another service's node.
4. **Each route takes the services it serves.** A forward, and the standby and activate routes (`GET /wow/node/standby`, `POST /wow/node/activate`), are taken only from a node of the same service: without the header the answer is 401 `wow.auth.unauthenticated`, from another service 403 `wow.auth.forbidden`. A wait signal and the internal member table (`GET /wow/internal/members`) are taken from any service that names itself, and 401 without the header. A synchronous call (`Wow-Call`) or a read is taken from any service that names itself, as that service's identity (subject `service:<name>`), and 403 for a request that names none. A saga's call is that service's own derived command. A call's wait names only the originating node's service and node id — never an internal `host:port` address: a call whose wait names an origin of another service goes on without the wait. Each signalling node resolves `(service, node)` to an internal `host:port` on its own side (from its live lease memberships within the same service, or from peer discovery and `GET /wow/internal/members` across services), checking that any resolved address is a host and a port with no path, query, fragment or user info before dialling. A service-mode client's request is the caller it asserts: the peer decides it as that caller's, the aggregate's owner and space, its access policy and the authorizer included, refuses it what its public port refuses (an operational command no authorizer decides, an internal command, a request id in the framework's namespace), and records that caller ([Call Other Services](../guide/calling-services#configure-a-peer-over-http)). The public port refuses `Wow-Service` and `Wow-Call` with 403, and refuses a caller its resolver returns as a service identity with 403: a service identity, which access policies, the operational authorizer (`CommandAuthorizer.operational`) and a revealed read trust, is taken on the internal port alone.
5. **List what each service may call, where it helps.** Under `wow.callers.<service>`, keyed by the name the caller declares, `commands` lists the commands that service may call and `reads` the models it may read. Both are optional: without `reads` a service may read every model, and `commands` is two lists in one. Every domain command is open until an entry names a domain command, and then only those named are; a system command (`wow.*`, such as delete, restore or rebuild a snapshot) is never called unless an entry names it. So `commands` that name system commands alone leave every domain command open. A context's command intake enforces the same `commands` permits on any non-relayed command record carrying another service's identity (`caller.service = true`), refusing disallowed commands (including `@InternalCommand` and unlisted `wow.*` system commands) with `wow.call.command-forbidden` before reading the body. The lists catch a mistake; they are no boundary against a pod that lies about its name. Write a service's name as it names itself. Spring's binding compares an entry's name by its letters, in any case, and its digits alone, and an environment variable cannot write a dash or a dot, so `WOW_CALLERS_ORDERINGSERVICE_COMMANDS_0` writes the entry `orderingservice`. While a service has no entry of its own and an entry that is its name by this comparison lists commands or reads (`ordering-service` beside `orderingservice`, either way round, or beside `Ordering_Service`), every command it calls and every model it reads is refused with 403, naming those entries, and the node warns once of each such entry; the service still reads the Manifest. An entry that lists nothing restricts no one, so it shuts no one out. Write the service's entry in the configuration. Two services so named each take an entry of their own in brackets, which Spring compares as written; an entry without lists counts, and leaves its service every domain command and every model:

   ```yaml
   wow:
     callers:
       "[ordering-service]": {}
       "[orderingservice]":
         commands: [Checkout]
   ```

   When `wow.callers` holds two or more entries that share one binding name (such as `ordering-service` and `orderingservice`), the node logs a startup warning naming them, because each is treated as a service of its own and an environment variable reaches only the unbracketed entry.

The eShop's ordering service puts it together. Its basket service calls one command synchronously, and nothing else; its inventory and payment services signal waits that crossed into them, which needs no entry:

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

Its Kubernetes network policies, which Wow's chart renders, are the boundary. The first lets only the gateway's pods reach the HTTP port; the second lets only the service's own nodes, the shop's other pods and its peers reach the internal port:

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

A network plugin that does not enforce network policies ignores them. Then keep the internal port off every network but the platform's by other means, such as the nodes' firewall, because nothing else closes it. The same holds for the public port: no policy keeps it to the gateway, and a service in gateway mode must not state that only the gateway reaches it.

**Encryption.** The internal port speaks plaintext HTTP/1.1 and HTTP/2 (h2c) by design. When traffic inside the platform must be encrypted, run the services in a service mesh with mutual TLS, such as Istio or Linkerd. Wow has no native TLS on the internal port, and none is planned.

### `DISPLAY` values on the internal port {#display-values-on-the-internal-port}

A service reads a peer's `@Sensitive(DISPLAY)` values raw by asking for them: a subscription handler's `context.queries.revealed()` sends `Wow-Reveal: display` with each read of a peer's model. The peer answers them raw when the read's root is the calling service's own and it shares its `DISPLAY` values (`wow.query.sensitivity.display-shared`, on by default). It refuses with 403 a read on behalf of an end caller, whoever relays it, and the public port refuses the header. `CONFIDENTIAL` values stay masked for every reader.

Wow does not authenticate services on the internal port. A workload that can reach a service's internal port can declare any service name in `Wow-Service`, assert a service's own root in `Wow-Call`, and with `Wow-Reveal` read that service's `DISPLAY` values raw. Restricting who reaches the internal port, with the network policies above or a service mesh that authenticates its workloads, is the operator's control.

A service whose `DISPLAY` values must not leave it turns `wow.query.sensitivity.display-shared` off. It then reveals them to no peer, whatever service the peer names, and refuses a read that asks with 403. It also masks them on every stream it publishes, one its contract declares revealing included. Its own revealing reads in process are unchanged. That control does not depend on who asks. A deployment that leaves `wow.query.sensitivity.display-comparable` off (the default), so that no filter approaches a `DISPLAY` value by range conditions either, has a barrier around its `DISPLAY` values without service authentication.

Masking a `DISPLAY` value is a display control, not secrecy: filters do not compare its raw value by default, and turning `wow.query.sensitivity.display-comparable` on allows range conditions to approach it. `@Sensitive` governs what queries and reads return, not what Wow stores, and it is not encryption at rest ([Where masking stops](../guide/queries#where-masking-stops)).

## Restrict the command topics

Kafka is inside the platform too, and a command topic is an entrance: a record on `wow.<context>.commands` is executed without the port's checks of a request: the intake checks a non-relayed record carrying another service's identity against `wow.callers`, admits a record that carries a caller by the context's own tenant policy and reserved targets, and holds one a relaying service marked as a caller's request to the service's platform roles and authorizes it, but whoever can write the topic writes the caller, the mark, a commit's causation and the operator, tenant and scope as it likes. Records are not signed. Use Kafka's own authentication and ACLs so that only the services that send the context commands write its command topic: its own nodes, the contexts whose sagas and timers send it commands, the services that relay their callers' requests to it, and ops, which sends the operators' actions. For the eShop's ordering context, whose payment service sends it commands:

```bash
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:ordering --operation Write --topic wow.eshop-ordering.commands
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:payment --operation Write --topic wow.eshop-ordering.commands
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:ops --operation Write --topic wow.eshop-ordering.commands
```

Every other principal gets no `Write` ACL on the topic. With an authorizer and `allow.everyone.if.no.acl.found=false`, the broker's default, a principal without an ACL is refused. [Kafka](kafka#topics) lists the topics each context owns and who writes them. To let a service check the durability of its own command, receipts, and published state topics at startup (`describeConfigs`), also grant its principal `DescribeConfigs` (`DESCRIBE_CONFIGS`) on those topics: `Read` and `Write` imply `Describe` only, not `DescribeConfigs` ([Durability](kafka#durability)).

**A command topic's writers also write receipts.** A record's `replyTo` names the context its receipt goes back to, with the saga execution and the aggregate the receipt is for. The context that takes the command writes the receipt, a rejection or, when the record asks, a commit, to that context's receipts topic, `wow.<context>.receipts`, whichever context, execution and aggregate the record names. So `Write` on a context's command topic includes making that context write a receipt, rejected or committed, for any execution and aggregate, into any receipts topic its principal may write.

A receipt is not signed, and the context that reads it cannot tell the receipt of a command its saga sent from one of a command it never sent: what names a receipt's subject, the command's id and type, the saga execution, the causation, the operator, scope and headers, comes from the record the command topic's writer wrote; only the outcome is the serving context's own (the error or the commit's result, the version, the aggregate of a command it decided). Its saga handles the receipt as it handles any:

- its `@OnRejected` handler compensates, and its `@OnCommitted` handler goes on, in the tenant of the execution's aggregate, `replyTo.ref`, which nothing at the serving intake checks, with the operator, scope and headers the receipt carries;
- a rejection that names a subscription its sagas do not have, or a command class the named saga takes no rejection of, parks the aggregate it names, and so does a receipt of a command type its contracts do not know;
- receipts are deduplicated by command id and kind, in memory: a forged receipt that reuses the id of a command the saga did send, read first, makes the genuine receipt dropped as its copy.

The record's wait context is its writer's too: the serving node sends the wait's signals to the node it names, over the internal port ([Close the internal port](#close-the-internal-port)), and a committed receipt carries the rest of the chain on to the receiving context's `@OnCommitted` hop. So is a ledger action's: the intake takes a `wow.ledger.*` command, an action on one of its context's parked entries (a retry, a skip, a mark as recoverable, a retry spec), when the record carries a `causation` and its `replyTo` names the ops context, both its writer's word. A writer of a context's command topic so acts on that context's parked entries as an operator would, the commands parked for their receipts among them (a skip drops the receipt). The operator's routes refuse these actions unless an authorizer decides them; on the topic, its ACLs are the only check.

The receipts topics' ACLs are what bound this. Give a serving context's principal `Write` on the receipts topics of the contexts that send it commands, and on no other. For the eShop's ordering context, which takes commands from the payment context's sagas and, since it publishes its failure ledger, the ops context's actions:

```bash
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:ordering --operation Write --topic wow.eshop-payment.receipts
kafka-acls.sh --bootstrap-server kafka:9092 --add --allow-principal User:ordering --operation Write --topic wow.ops.receipts
```

And give `Write` on a command topic only to principals trusted that far. That includes trusting each other: each writer of a command topic reaches, through it, the receipts topics of the topic's other senders, since the serving context may write each of them. Above, `payment` and `ops` each reach the other's receipts through `wow.eshop-ordering.commands`.

A receipt a context's node cannot write while the broker answers it, the topic missing, without the partition `replyTo` names, refusing its writes or with a partition that takes none, parks that command at the intake, naming the topic: the aggregate's later commands on the topic are held behind it, their waits ending `FAILED`, until it is retried or skipped, and the partition's other aggregates go on ([Kafka](kafka#topics)). A writer of the command topic can do that to an aggregate of its choice, by naming a receipts topic, or a partition of one, the context cannot write.

A record also says whether a commit derived the command (`causation`): writing one asserts a command the server derived, trusted as a saga's is. One no commit derived says who sent it (`caller`), whose claims the target's access policy compares. A writer of the topic writes either as easily as an operator, so the topic's ACLs are the only boundary. Under an access policy, a record with neither is refused. A record also says whether a relaying service wrote it for a caller's request (`relayed`): the service's command authorizers are asked about such a record at its intake, and about no other, so a writer that leaves the mark off, or writes no caller, is not authorized there; like the rest of the record, the mark is its writer's word. So is `assigned`, which says admission chose a creation's id: a record that sets it on a request committed on another aggregate is answered with that commit, as one that names that aggregate is, and only if its caller may reach it. The callers' claims stay in the topic's records for its retention ([Commands on a topic](../reference/protocols#commands-on-a-topic)).

## Published topics {#published-topics}

A published stream's records go to every reader of its topic, a system outside the platform included. They hold no client address ([Personal data in events](#personal-data-in-events)) and no internal node address. A record carries a caller's wait, naming only the originating service and node id (`service`, `node`), when the wait is not past its deadline and the hop it waits for next is a subscription of another context than the stream's, or names no context. The publishing node decides from the wait and its own context alone. It reads no contract of the other context, whose copy may be older than that context. A reader inside the platform resolves `(service, node)` to the origin's internal port on its own side through its peer discovery (or `wow.peer.services.<service>`) and `GET /wow/internal/members`; an external reader never sees internal `host:port` addresses. A wait that goes on or ended in the publishing context, or is past its deadline, stays off the record.

The topic's `Read` ACL still bounds which principals may read the stream's events, state and service/node identifiers.

## Mistyped settings

A mistyped security setting would silently leave its default in place, and some defaults allow everything. So the host refuses to start when any `wow.*` key is unknown; under `wow.callers` and `wow.peers`, each entry's keys are checked too.

## Personal data in events

Events are facts. The log keeps them for good, and Wow offers neither erasing events nor crypto-shredding. Plan for that in the model:

- Keep personal data, such as names, addresses, phone numbers and free text about a person, out of events where you can. Keep it in a read model you can delete from, such as a projection's table or another service, and put an opaque id in the event.
- When decide needs personal data, let it read the data through a domain service instead of carrying it in an event.
- A [reserved key](../guide/unique-keys), such as an email address that must be unique, is stored as a digest, in the log and in the reservations alike, never as its text. The digest cannot be erased from the log either. It is pseudonymous, not anonymous: whoever can read the store and guesses a value can confirm it, so it is still personal data ([What is stored of a key](../guide/unique-keys#what-is-stored-of-a-key)). An aggregate id is not such a key: it is stored and logged as its text, so hash a personal value before you make it an id.
- The operator of a commit is recorded as an opaque id. Request facts are recorded with every commit: the authenticated application and, for requests on the public port, the client's remote address and user agent, `remote_ip` and `user_agent`. An IP address and a user agent are personal data, and once written they cannot be erased. They stay with the service the request reached: the records it publishes on its state topics, which other contexts read, and the ClickHouse sink's history rows by default (`wow.clickhouse.sink.include-client-facts: false`) leave both out, while `app_id` and the host's request facts go on. A sink of your own (`SinkProvider`) receives both, and every `@Sensitive` value unmasked: the runtime masks and strips only the published streams, so such a sink leaves out itself what its destination must not hold ([Where masking stops](../guide/queries#where-masking-stops)). Treat the event log, and the service logs that show these facts, as holding personal data, and set the logs' retention for it. `wow.http.client-facts.enabled` (default `true`) switches the address and user agent off: with `false`, the public port records neither. Do not add further personal data to `wow.http.request-facts`. CoSec's device id, `CoSec-Device-Id`, which CoSec's TypeScript client sends from every browser, is such data: Wow records it only when the application lists it there.
- Snapshots, the warehouse and search indexes are derived from the log: deleting a row there does not delete the fact.

## Platform roles {#platform-roles}

A platform role is a role by whose name a service grants platform-wide power: the analytics catalog's four roles (`analytics.catalog.admin`, `analytics.catalog.approver`, `analytics.catalog.editor`, `analytics.catalog.viewer`), the view store's `view-store.system-writer`, which writes the system views every tenant reads, the ops service's `ops.operator` and `ops.viewer`, which act on and read the parked entries of every service and every tenant ([Ops console](./ops-console)), and CoSec's cross-scope roles (`wow.cosec.cross-scope.roles`). An identity service may let a tenant's administrator give a role of any name, so a role's name proves nothing by itself: a platform role counts only for a caller of the platform's tenant, `(platform)` (`Caller.PLATFORM_TENANT`).

- **Refused at the edge.** A request of a caller of another tenant that holds a platform role is answered 403 `wow.auth.forbidden` on every route, whichever caller resolver gave the caller, before the route reads it. The detail names the rule ("The caller of tenant acme holds view-store.system-writer, a platform role, which counts only for a caller of tenant (platform)."). The role is refused rather than dropped, so its holder learns why.
- **Refused at the intake too.** A caller's request another service relays to this service through its command topic is held to this service's platform roles at its command intake, as at its port: a caller of another tenant that holds one is refused with the same code and detail, before this service's admission of the caller and its authorizers are asked, through the command's wait; a wait that ends at `ACCEPTED` does not see it, and the command does not run. This service's platform roles decide, whatever the relaying service declares: a role it declares grants power by its own authorizers and access policies. A record no relaying service marked as a caller's request, this service's own topic-routed commands among them, is not held to them there; the mark is its writer's word ([Restrict the command topics](#restrict-the-command-topics)). A caller a service vouches for on the internal port carries no roles, and a caller the service's own code builds for its `CommandClient` is not held to them: the rule stands where a caller enters the service, at its edge and its intake.
- **Declared in code.** A service declares its platform roles as a `PlatformRoles` bean, and the host unites every such bean; no configuration key names them. CoSec's integration adds its configured cross-scope roles: a configured name only adds a refusal. A tenant's own roles stay its own, `view-store.shared-writer` among them.
- **The platform's tenant is reserved.** `(platform)` is the tenant of the platform's own callers. An aggregate type fixed to it takes commands only from callers of that tenant and from the service's own code: a caller of another tenant whose command lands there is refused 403 `wow.auth.forbidden` by the kernel, whatever its roles, behind the edge's rule. A command a transformer makes of a caller's request is that caller's, and is asked for the type it becomes, so a transformer cannot carry a caller of another tenant there. A saga's derived command, a timer's and a job's are the service's own code and are not asked; a service-mode client's command is its caller's, and is.
- **No exemption.** A deployment with a single tenant moves the accounts that hold these roles to `(platform)`, in CoSec or whichever identity service issues them.
- **Development callers.** The host's development callers never act across scopes: `Wow-Roles` sets roles, and a platform role among them counts only with `Wow-Tenant: (platform)`.

A service may also reserve targets (`ReservedTargets`, `@ExperimentalWowApi`), as the view store reserves its owner `(shared)` and the system views of `(platform)`: any caller its resolver gives may name one in `Wow-Scope`. That is all a reserved target grants. It gives no reach, since only a cross-scope caller reaches every tenant, on the operator's routes as anywhere, and no other target; who may write there is the authorizer's to decide. A reserved target that names another tenant than the caller's opens there only the aggregates its owner restricts for the caller, who acts in the target's scope. That means an aggregate of `Ownership.OWNER` that no access policy governs, or a governed one whose policy requires that owner: `ownerAndSpace(caller)`, alone, as a conjunct of `allOf`, or in every branch of `anyOf`, as the view store's policies do. An aggregate of `Ownership.TENANT` records no owner, so neither the default rule nor `ownerAndSpace(caller)`, which compares its space alone, holds the caller to one, and a policy on claims alone holds the caller to no owner either, so the target would open that tenant's aggregates to any caller whose claims it accepts. Their reads and their commands are refused 403 `wow.auth.forbidden` on every entry, a service route's `call.queries` and `call.commands` included. A policy's refusal says what to write: for an aggregate of `Ownership.OWNER`, add `ownerAndSpace(caller)` to the policy or do not reserve the target; for one of `Ownership.TENANT`, do not reserve the target. A policy there that compares the attribute `OWNER` with the target's owner itself is not refused so, but it grants nothing, since no such aggregate has an owner: a read finds none of them, and a command is refused. A dataset not bound to an aggregate of this service, whose main table is an aggregate's with an access policy, is judged by that policy in the same way. When the aggregate is another service's, its policy must read by a declarative rule, which the dataset carries: one that reads by a closure is decided in that service, and the dataset is not opened. The dataset listing leaves out a dataset the target does not open. The check is made only for such a request: a caller without cross-scope reach naming a reserved target of another tenant. A node without the query engine reads no access policy: its state reads are held to the default rule, which the target's owner restricts. So a reserved target that names a tenant names its owner too: a service that reserves one naming a tenant and no owner does not start, and the message says to name the owner or to name no tenant.

## Tenants

All the services of a system share one tenant space: a tenant id means the same customer in every service, and crosses services as it is. Resolve the caller's tenant the same way in every service. An aggregate type can be given a fixed tenant, `wow.aggregates.[<context>.<aggregate>].tenant`, which puts all its commands and reads in that tenant whoever the caller is, a saga's, a timer's and a job's commands included. Its owners are then compared by their ids alone, so its owner ids must be unique across the callers' tenants ([A fixed tenant](../guide/ownership#a-fixed-tenant)).
