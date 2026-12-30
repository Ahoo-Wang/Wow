# Hosting: build, modules, Spring Boot, backends

The job: turn a domain into a running service. Wiring lives in the host only; the domain module knows no Spring and no store. Read the keys and defaults from the target's configuration metadata (`META-INF/spring-configuration-metadata.json` of `wow-spring-boot`) or its generated reference, never from memory: a `wow.*` key no property names is reported at startup.

Requirements: Gradle 9+ (there is no Maven build), JDK 21+, Kotlin 2.3+ with KSP, Spring Boot 4.2+ on the server, Jackson 3 (`tools.jackson`) in domain code that touches JSON.

## Module layout and build

| Module | Holds | Depends on |
| --- | --- | --- |
| `<svc>-api` | Commands, events, value types: what other contexts compile against | plugin `me.ahoo.wow.api` (brings `wow-api`), `wowContract(project(":<svc>-domain"))` |
| `<svc>-domain` | Roots, states, `@ErrorCode` constants, processors | `<svc>-api`; plugin `me.ahoo.wow` (brings `wow-kernel`); the query field annotations of `wow-query-api`, which `wow-api` brings; tests `testImplementation("me.ahoo.wow:wow-test")` |
| `<svc>-server` | Spring Boot application, service beans | plugin `me.ahoo.wow.service`; domain, `wow-spring-boot`, a backend (`wow-postgres` or `wow-mongo`), optionally `wow-kafka`, `wow-clickhouse`, `wow-cosec` |

- Apply the plugins by role, all of one version, which add `platform("me.ahoo.wow:wow-bom:<that version>")` so Wow dependencies take no version: `id("me.ahoo.wow")` on the domain module (KSP with `wow-compiler` unless `ksp` declares it, `wow-kernel`, the Manifest fragment), `id("me.ahoo.wow.api")` on the api module, which declares `wowContract(project(":<svc>-domain"))` and carries its contract and generated code (its `wow { schemaOverrides }` also packages type overrides for downstream consumers), and `id("me.ahoo.wow.service")` on the server (the domain role on its own sources, the service's Manifest, the `integrationTest` suite, `checkWowManifest` against `manifest/baseline.json` in `check`, `updateWowManifestBaseline` to rewrite it). A single-module service applies `me.ahoo.wow.service` alone. The domain's `wow { }` block: `context`, `contractPackage` (the package of the generated contract, required once the module has a context), `service` (the service hosting its contexts, named in its contract; the server's Manifest takes the name its contexts' contracts agree on, else the server's project path), `schemaOverrides`, `queryLeaves`, `alignJackson`, `detektPurity`; the service's adds `manifestBaseline`, `autoInitializeBaseline`, `kubernetes`, and `docker`.
- The domain and service plugins fail a module without the Kotlin JVM plugin. No plugin configures another project, so the build may use Gradle's isolated projects.
- A type a custom serializer writes, or whose `@JsonValue` gives something other than a scalar, needs its schema in `schemaOverrides` and a matching reader on states, events, and commands, or the build fails rather than guess.
- Reactor return types in handlers need `wow-reactor` on the class path, or compilation fails.

## What the compiler generates

- `<root>Model(context, services…, configure = {})` beside each root (`Account` gives `accountModel`); the context is always a parameter.
- `<processor>Handlers(services…)` and `<processor>Handlers(dependencies)` per processor: the first takes the constructor's services as named parameters (tests), the second finds them in the host's `Dependencies`.
- One `ModelProvider` per module, named after its bounded context and module (`orders` + `domain` gives `OrdersDomainModelProvider`; `eshop-catalog` + `eshop-catalog-domain` keeps `EshopCatalogDomainModelProvider`), registered in `META-INF/services/me.ahoo.wow.kernel.ModelProvider`. The host serves every provider on its class path unless `wow.contexts.include` / `exclude` select some; an unknown name fails the startup.
- `META-INF/wow/manifest/<context>/<module>.json`: the module's Manifest fragment (`reads.md`).

## The host

`wow-spring-boot` wires everything from the class path: add the server module's dependencies, a `@SpringBootApplication`, and configuration. Common keys (verify each):

- `wow.service` (or `spring.application.name`): the service's name.
- `wow.backend`: `auto` (the default: PostgreSQL or MongoDB by the application's `DataSource` or `MongoClient` bean, refusing to start without either outside a development profile, whatever address the node binds), `memory`, `postgres`, `mongo`. PostgreSQL needs a `DataSource` bean; MongoDB a sync `MongoClient` bean on a replica set; memory is one node, and its snapshot queries are served while `wow.query.memory.enabled` (on by default).
- `wow.internal.port` (9090), `wow.internal.host`. The internal port carries no authentication: keep it on the platform's network, behind a NetworkPolicy, where only the service's own nodes and its trusted peers reach it.
- `wow.log.partitions` (64; a power of two dividing 4096): set once, before the log is created.
- `wow.routing`, `wow.wait.default-timeout`, `wow.subscriptions.[<context>.<name>].start` (a subscription by its context and name), `wow.subscription.retry.*`, `wow.subscription.parked.*`.
- `wow.aggregates.[<context>.<aggregate>].tenant`: every aggregate of the type is in this tenant, whoever the caller is. Fix it before the type has commits: a node refuses to start while the type's log holds commits in other tenants. Never set `.allow-other-tenants: true` just to get past that refusal: with it the node starts with a warning, commands and reads do not find those aggregates, and a create can begin a second one of the same id. Ask the user whether that data is left there on purpose; otherwise fix the tenant the aggregates are in, or take the key out.
- `wow.kafka.bootstrap-servers`, `wow.kafka.command-intake.enabled` (`cross-context.md`); `wow.transport` for local runs without Kafka.
- `wow.http.ops.enabled`, `wow.ops.webhook.*`, `wow.ops.publish.enabled` (`processes.md`).
- `wow.health.*`: the node's health: Actuator's contributor `wow` and the probe groups `readiness` and `liveness`.

## Callers and request facts

- A `CallerResolver` bean (`me.ahoo.wow.http.caller`) is the port an application implements to turn request credentials into a `Caller` (`me.ahoo.wow.api.caller`); without one, the host reads development headers in a development profile (`wow.dev-profiles`) and refuses to start elsewhere (an intentionally anonymous service declares a bean returning `CallerResolver.ANONYMOUS`). A caller reaches its whole tenant only when the resolver states it, on a caller with no owner: `Caller.of(..., tenantLevel = true)`; CoSec's resolver states it for the roles of `wow.cosec.tenant-level.roles`. Application code outside Wow's routes (a `WebFilter`, custom router, or `@RestController`) asks the host's `PublicCallers` bean (`callerOf` / `callerOrNull`, or a `Caller` controller parameter) rather than calling `CallerResolver.resolve` directly, so every caller passes the public port's guardrails. With `wow-cosec` (and CoSec's `cosec-spring-boot` and `cosec-webflux`), CoSec's resolver reads the caller from the security context CoSec's pipeline built: tenant and subject from the principal, the space and `Caller.app` (the request fact `app_id`) from CoSec's scope (`CoSec-Space-Id`, validated by CoSec; the host's `cosec.authorization.scope.app-id`, else the app the credential declares: a token's `aud`, an API key's `app`), and `Caller.credentialKind` (`CredentialKind.PERSON` or `CredentialKind.WORKLOAD`, or `null` when unstated — stored under `Caller.CREDENTIAL_KIND`, selecting lookup/visibility rules and never granting access by itself); on a CoSec host `CoSec-Space-Id` is the host's space header (listed in OpenAPI in place of `Wow-Space`, and `Wow-Space` is refused 400). Behind a CoSec gateway, `wow.cosec.mode: gateway` reads all of it from the `CoSec-Identity` the gateway forwards, so only the gateway may reach the service. CoSec's actions: a command is `<context>:<command>` on `<aggregate>/<id>`, a service route `<context>:<route>` on `route/<route>`; `wow.cosec.authorizer.enabled` authorizes them in the process too, where CoSec decides itself.
- Who authorizes must be stated: outside a development profile the host does not start until commands, reads and, where the service has a `@ServiceRoute`, its routes are each authorized by an authorizer bean of the application's, by CoSec in this service (`cosec.pipeline.mode: enforce`) or at a CoSec gateway (`wow.cosec.mode: gateway`), or by the type's `ALLOW_ALL` as a bean (open to everyone, or another gateway decides). Authorizers of Wow's operational commands alone (`CommandAuthorizer.operational…`) do not state commands. With the query plane off (`wow.query.enabled: false`), any `AccessPolicy` bean or any `ReadAuthorizer` bean other than `ReadAuthorizer.ALLOW_ALL` refuses startup in every mode (including development profiles and CoSec), because state/version/time/trace reads would not ask them.
- Authorization of commands: a `CommandAuthorizer` bean decides per caller and command.
- Authorization of reads: a `ReadAuthorizer` bean decides whether a caller may read a model at all (a role, an application), before anything is read; which rows it sees is the aggregate's `AccessPolicy`, which fields the masks.
- Authorization of service routes: a `ServiceRouteAuthorizer` bean decides per caller and route.
- Request facts: the edge records `app_id`, `remote_ip` and `user_agent` itself (`wow.http.client-facts.enabled: false` records neither: they are personal data that cannot be erased once written); other headers become facts only when listed in `wow.http.request-facts`. A derived command inherits `app_id` only.

## Safety of a deployment

- The internal port carries the cluster: private network only, never exposed.
- Events are permanent: keep personal data out of events and request facts.
- One tenant space across contexts: tenant ids cross as they are.
- Restored logs with apart snapshot stores (different DB from the log): an empty restored log with leftover snapshot rows refuses startup; a non-empty log runs a background `SnapshotAudit` on first start (`Wow-Freshness: unknown` until done, then `rebuilding` while repairing) that retracts ahead rows via `SnapshotRebuildStore.retract` and parks log-absent rows rather than auto-deleting them.
