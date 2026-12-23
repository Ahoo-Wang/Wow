---
title: Call Other Services
description: Send command objects to any context with the typed command client, in process, through a command topic or over HTTP; configure peers, service and user modes, and call commands by name.
outline: deep
---

# Call Other Services

Application code that sends a command, such as a controller, a job or an integration, uses the command client. It takes the command object and the aggregate it is for, and reaches the aggregate wherever it is served: in this service, in a peer context through its command topic, or in a peer over HTTP. The code is the same in each case. This page shows how to send, how to configure where peers are, and what comes back. A saga derives its commands instead: [Write a Saga](./sagas).

## Send a command

The host provides a `CommandClient` bean. Choose the caller with `of(caller)` (a service route's handler sends through `call.commands` instead, which acts where the call acts: [Service Routes](./service-routes)), then send the command object with the aggregate's id:

<!-- sample: examples/eshop/e2e/src/integrationTest/kotlin/me/ahoo/wow/example/eshop/e2e/EshopClientTest.kt#send -->

```kotlin
val ref = EshopOrderingContract.Order.ref(Caller.DEFAULT_TENANT, "client-alice-1")
val submitted = basket.bean<CommandClient>().of(alice).wait(SubmitOrder(items), "client-alice-1")
submitted.ref.assert().isEqualTo(ref)
```

A command names no path and no type name: the client finds the aggregate type from the command's class, in the service's models and the contracts on the class path. A creation names no id, and the server assigns one.

| Call                  | Answers                                                                                                                                                                                          |
| --------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `send(command, id)`   | The result once the command is accepted; for a peer's command, once its topic acknowledged it, or once it is committed over HTTP in service mode                                                 |
| `wait(command, id)`   | The result of the command's wait plan. Without one, it returns once the snapshot holds the commit; for a peer's command, by default, at the commit ([How far a wait goes](#how-far-a-wait-goes)) |
| `stream(command, id)` | A flow of the results of each hop of the wait, the last one the result `wait` answers; collecting the flow sends the command. Over HTTP in service mode, that one result                         |

These calls are imported from the client package (`import me.ahoo.wow.api.client.wait`). A ref names the aggregate in place of its id, `wait(command, to = ref)`: its type, its id when assigned, and its tenant. A call takes an id or a ref, never both: they are two overloads, so naming both does not compile. Each takes a block, `wait(command, id) { wait(WaitPlan.COMMITTED); requestId(key) }`, which sets the rest of the request by the names of `CommandRequest.Builder`: `to(ref)`, and the aggregate `type` (a lifecycle command such as `DeleteAggregate`, which every aggregate takes, always names it), the `wait` plan and its `timeout`, the `requestId` that makes the command idempotent (a new one when left out), the `expectedVersion` of the aggregate, and, for a caller allowed to act in another scope, the `targetScope` (`TargetScope.of(tenant, scope)`: a scope left out keeps the caller's own) or, in one call, the `targetTenant` alone. The tenant and scope are otherwise the caller's: a target tenant that is the caller's own changes nothing, and a target that names only a tenant acts there in the caller's own scope, in process and over HTTP alike. Each call also takes a request built beforehand, passed as it is: `command.toCommandRequest(id) { … }` (`import me.ahoo.wow.api.client.toCommandRequest`), or `CommandRequest.builder(command)`; a request given with a block fails, since a request is no command.

A command always has an accountable caller: the client sends as the anonymous caller until `of` gives it another, and there is no trusted mode for commands. A system sender passes its own service caller.

## What comes back

`send` and `wait` return only a result that succeeded. Otherwise they throw:

| Exception                  | When                                                                                                                                                                                                            | Retry                                                                                                                                |
| -------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------ |
| `CommandRejectedException` | The aggregate rejected the command, or admission did (unknown, malformed or invalid command, forbidden caller). `code` is the error code, `error` the whole error and `violations` the fields the command broke | No: the same request is rejected again. [What was refused may have come after the command](#when-what-failed-came-after-the-command) |
| `WowProblemException`      | A technical failure: a busy or closing node, a store or broker down, a wait that timed out. `code` and `status` say which, and `violations` the fields the peer refused (a `wow.request.invalid`'s)             | As its `retry` and `retryAfter` say: whether to retry, whether with the same request id, and after how long                          |

To tell a command whose outcome is decided from one whose outcome is unknown, read the exception's `retry` as well as its type. A `CommandRejectedException` is a decided answer, and the same request is rejected again; whether it was the command that was refused, its result says ([below](#when-what-failed-came-after-the-command)). A `WowProblemException` with `retry` `SAME_REQUEST` may have committed (`wow.command.unknown`, `wow.wait.timeout`): send it again with the same request id and a command that did commit is answered as the duplicate it is, never committed twice. One with `NEW_REQUEST` did nothing a retry could repeat, and `NONE` fails alike again (`wow.command.failed` committed nothing). A request without a `requestId` takes a new one on every send, so set it for a retry of your own. Send a changed command under a new `requestId`: the peer recognises a reused request id by its command type alone and does not compare the body, so a same-type retry under the same id is answered with the first outcome whatever its body.

A command sent through a peer's command topic is decided by the peer after `send` answers. A refusal only the peer gives ends it there: `send`, answered `ACCEPTED`, does not see it, and a `wait` for `COMMITTED` does while it lasts. Whether or not anybody waits, the peer counts it in `wow.command.refusals`, by its aggregate and code ([Observability](../operate/observability)), beside a WARN line in its log. An authorizer of the peer that fails gives no answer, so the command is kept: the peer tries it again, and parks it in its failure ledger when the failure lasts ([Commands on a topic](../reference/protocols#commands-on-a-topic)).

`stream` emits every result, whatever its status. [Rejections and Error Codes](./rejections#what-the-caller-receives) shows a rejection caught by its code.

### When what failed came after the command

A wait ends at the first hop that fails, so either exception may speak of something that came after the command. The exception's `result` tells:

- **It speaks of the command itself** when the result's `hop.stage` is `ACCEPTED` or `COMMITTED` and its `commandId` is its `correlationId`.
- **The command has committed** when the stage is `HANDLED`, or when the `commandId` is not the `correlationId`, which marks a command that a saga derived. What was refused or failed is then a handler of the commit, or the derived command.
- **`wow.subscription.parked` never says that the command was refused.** At `HANDLED` it has committed, and a subscription the wait reached is parked. At `COMMITTED` it is held behind an earlier command of its aggregate, and runs once that one is retried or skipped.

Do not send a command of the last two cases again as a new request: it would be carried out twice. Under the request id it was sent with, that is safe: a command that committed is answered as the duplicate it is. Keep that id yourself: a derived command's result names its own.

## Where each command goes

| The aggregate                      | How the client reaches it                                                                        |
| ---------------------------------- | ------------------------------------------------------------------------------------------------ |
| Of this service                    | In process, without encoding the command                                                         |
| Of a peer context, by default      | Through the peer's command topic, `wow.<context>.commands`; `send` answers once the topic has it |
| Of a peer listed under `wow.peers` | Over HTTP, to the peer's service                                                                 |

The client knows a peer from the contract of its api module, which a service finds on its class path, so the application depends on the peer's `*-api` module and nothing more.

### How far a wait goes

| The command goes                       | Without a plan, it returns at                           | A plan may name                                         |
| -------------------------------------- | ------------------------------------------------------- | ------------------------------------------------------- |
| In process                             | The snapshot, or the commit of an aggregate without one | Every stage, and a chain                                |
| Through a peer's command topic         | The peer's commit                                       | `accepted` and `committed`                              |
| Over HTTP in service mode, the default | The peer's commit                                       | `accepted` and `committed`, both answered at the commit |
| Over HTTP in user mode                 | The snapshot, or the commit of an aggregate without one | Every stage, and a chain                                |

A plan that names more than its way allows, `snapshot`, `queryable`, `handled(…)` or a hop in another context than the command's, is refused before the command is sent: `wait` throws a `CommandRejectedException` with the code `wow.wait.invalid`, and `stream` emits the rejected result. To see the write of a command that returned at its commit, read the aggregate's state at the version the result returned, `state(id, minVersion)` ([Read your own write](./reading-state#read-your-own-write)); a list holds it once the peer has written its snapshot.

## Configure a peer over HTTP

A peer listed under `wow.peers.<context>` is reached over HTTP, in one of two modes:

| Mode                   | Reaches                                   | As                                                                                                                                                                                                                                  | Follows a wait                           |
| ---------------------- | ----------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------------------------------------- |
| `service`, the default | The peer's internal port, at `url`        | This service, naming itself, acting for the caller it sends as                                                                                                                                                                      | To the commit; a plan past it is refused |
| `user`                 | The peer's public routes, at `public-url` | The end user, forwarding the headers of the request being served (`wow.peer.forwarded-headers`, `Authorization` by default, and `CoSec-Identity` where the service [believes it](../operate/security#run-services-in-gateway-mode)) | To the plan's end                        |

In service mode the client names this service, its `wow.service`, in the `Wow-Service` header. The internal port is reachable from the platform's own pods alone, so the peer takes the caller this service names; the commands and models the peer lists for this service under its `wow.callers`, if any, limit what it may call and read. The sagas' synchronous calls go to the same `url`, and `wow.peer.mode` (or a peer's own `mode`) picks the mode. Only service mode reaches a peer's internal commands (`@InternalCommand`, [Keep a command internal](./aggregates#keep-a-command-internal)): its public routes, which user mode calls, answer them `404`. The basket service reaches the ordering's internal port this way:

<!-- sample: examples/eshop/basket/basket-server/src/main/resources/application.yaml#calls -->

```yaml
# The checkout saga submits the order to the ordering service synchronously, through its command
# gateway on its internal port (wow.internal.port there; its public port refuses a call), naming this service
# (Wow-Service), which the ordering service lists the commands of (wow.callers there).
peers:
  eshop-ordering:
    url: http://127.0.0.1:9093
```

In service mode the client asserts in `Wow-Call` the caller it sends as: its tenant, owner and space, its subject, its application and whether it may act across scopes, and beside them the target the request names (a command's `targetScope`, the target of `QueryApi.of(caller, target)`, or the `Wow-Scope` a service route's `call.queries` reads in). The peer decides by its own rules whether that caller may send a command there and where it lands: the caller names another scope only with its reach, or a target the peer reserves; a type the peer fixes to a tenant takes a command that names none in that tenant, and refuses one that names another; a caller of another tenant may not send a command into `(platform)`; and a subject the framework reserves (`service:`, `system:`) is refused, unless it is this service's own identity. The command is then that caller's, as it would be at the peer's public port: the peer records the caller and no causation, so the aggregate's owner and space, its access policy and the command authorizer decide it for that caller, and a read runs as the caller under the peer's scope and access policies alike. The public port's refusals apply to it with the same answers: an operational command that none of the peer's authorizers decides is 403, an internal command is answered as a path the public port has no route for, 404, and a request id in the framework's namespace (`wow:`) that the calling code named is malformed, 400. The caller the peer knows is what the root carries (its tenant, scope, subject, reach and application), with no roles and no other attribute: an access policy or an authorizer rule that compares them does not match it, so a service whose peer decides by roles calls it in user mode, forwarding the caller's own credential. An authorizer written against the calling service sees the caller instead, and `CommandAuthorizer.operational` decides an operational command for it by its rule. CoSec's command authorizer denies it, an operational command included: CoSec decides the principal of a request it authenticated, and no credential of this caller reached the peer. With `wow.cosec.authorizer.enabled` off, the default, an action's check is CoSec's filter at the public edge, which no call passes, so the peer decides a caller's command by its admission (where the command lands, its caller list, its public port's refusals), its own command authorizers, the kernel's guard and its access policies, with no per-action check of CoSec's. A service whose peer must decide each action for the caller forwards the caller's credential in user mode, or the peer decides such callers with a command authorizer of its own: CoSec's denies them.

Two calls are the service's own and stay trusted, derived commands in the root's tenant and scope: a saga's synchronous call, and a call the service makes as itself, `commands.of(Caller.ofService(name))` with its own name, its `wow.service`, else its `spring.application.name`, which the client sends with no request. Every other call is a request: another service's identity, a caller the code was handed, and `commands` with no caller, which sends as the anonymous caller. On the peer the anonymous caller has no subject and is in the default tenant with no owner and no space, so the kernel's guard does not restrict it there; it is refused in a target the peer does not reserve and by an access policy that grants it nothing. A type the peer fixes to another tenant takes its command in that tenant, where the guard does not restrict it either, and one fixed to `(platform)` refuses it (403). That is the rule the peer's public port has for an anonymous caller: a host that relied on the trusted call sees no refusal in the default tenant or a type's fixed tenant, and 403 in a target it does not reserve and in `(platform)`; under such a policy, 404 `wow.aggregate.not-found` for an aggregate it may not read, and 403 for a creation or an aggregate it may read. An internal command goes only as the service itself: the client refuses it for any other caller before it is sent. Code that sent a command as the service's own without naming a caller names the service's own identity. In user mode the target goes as `Wow-Scope`, for a read as for a command. A command a decide function sends with no request id of its own takes the id derived from the command being decided ([Remote calls in a decide function](./rejections#remote-calls-in-a-decide-function)), in the framework's namespace, which service mode marks as the framework's and user mode cannot: the user-mode client refuses such a command before it is sent, and the command being decided fails. Give the call a business request id, the same in every attempt of the decision, or call that peer in service mode.

The one root a peer takes as the calling service itself is the identity it authenticated on its internal port: `service:` and the name this service states in `Wow-Service`, its `wow.service`, else its `spring.application.name`, whatever its Manifest names. A subscription handler reads a peer as that identity, in the tenant of the commit it handles, and so does `context.queries.revealed()`.

A peer's entry keeps its context's name as written. Spring's binding compares an entry's name by its letters, in any case, and its digits alone, and an environment variable cannot write a dash or a dot, so `WOW_PEERS_ESHOPORDERING_URL` lists `eshopordering`. An entry that no contract on the class path declares, and that is by this comparison a context the service knows of (its own, a contract's, or one described by its Manifest), refuses the start, naming that context; one refusal names every such entry. Define the entry in the application's file: a variable then overrides its settings in the legacy form, every dash of the key written as an underscore, the entry's and the setting's (`WOW_PEERS_ESHOP_ORDERING_URL`). Under the chart's `settings` it comes as `SPRING_APPLICATION_JSON`, which overrides every variable. An entry that misses a context of this service is removed instead: the service never calls its own contexts over HTTP. An entry that is itself a context the service knows of, or that `contract: manifest` describes, is taken as written.

Without a `url`, the client finds the peer's nodes by DNS (`wow.peer.discovery: dns`, the default): it looks up the SRV records `wow.peer.dns.name-template` names after the peer's service, `_internal._tcp.{service}-cluster.{namespace}.svc`, the headless Service of its internal port on Kubernetes, `{service}` being the service its contract on the class path names, which its domain module declares (`wow { service }`); a contract that names none leaves the peer to its `url`. `{namespace}` is the node's own namespace, `wow.peer.dns.namespace` (the Wow chart sets it from the pod's `metadata.namespace`), else its service account's; a peer that runs in another namespace is placed there by its service's name:

```yaml
wow:
  peer:
    dns:
      namespaces:
        eshop-payment-service: payments
```

Set these in a YAML file or `SPRING_APPLICATION_JSON`: an environment variable loses the dashes of the service's name. A call that needs a namespace when none is known, as off Kubernetes with nothing set, fails, naming these keys and the peer's `url`. The requests go to its nodes in turn; a node that does not take the connection, or that answers it is shutting down, starting or on standby, is passed over for the next one in the same attempt. The records are looked up again every 30 seconds, and at once when no node takes a connection. A lookup that fails, or that the resolver does not answer within 5 seconds, keeps the records found last; the request that waited for it waits no longer, and the next lookup waits for the one still running instead of starting another. A lookup finds no record when the resolver answers, for every name it searches, that the name has none or does not exist. Every name is asked in turn, and the first that has records answers; when none has records and the resolver refused, failed or was not there for one of them, the lookup fails. A resolver that does not answer at all is the 5-second case above. Each case is logged apart: a lookup that finds no record and one the resolver does not answer once per peer, a failure once per outage. Only the no-record warning names the keys to set. A node that takes a request and does not answer it within its bound is passed over by the requests that follow until it answers or the records are read again ([A peer node that stops answering](../operate/kubernetes#a-peer-node-that-stops-answering)). `wow.peer.discovery: static` takes the `url`s alone; off Kubernetes, `wow.peer.discovery: spring-cloud` finds them in a Spring Cloud service registry ([Spring Cloud Discovery](../operate/spring-cloud)), and a community provider of `PeerDiscovery` may find them otherwise. A saga's call needs no listing either: a context whose contract is on the class path is found the same way.

`wow.peer.timeout` bounds each request without a wait, a query or a read (30 seconds by default); a lookup of the peer's records, when one is due, comes before the request and is not counted in it. A command or a saga's call states its wait as `Wow-Wait-Timeout` and waits for its answer that long and a grace after it, since the peer answers 504 when the wait runs out. A saga's call waits the calling node's `wow.wait.default-timeout`, or what the wait it goes on with has left when that is longer, at most `wow.peer.timeout` or the context's own: the call is the saga's own work, so a waiter upstream may lengthen its wait and never shorten it, and still times out at its own node. A node gone without closing its connections costs a request no more than that. A connection to a node that is not made within that bound may take up to a second more before the request fails over to the next node ([A peer node that stops answering](../operate/kubernetes#a-peer-node-that-stops-answering)). `wow.peer.retry.*` retries what a retry may get past. [Secure a Deployment](../operate/security#close-the-internal-port) explains what a peer accepts from a service that names itself.

## Call a command by name

A console, a gateway or a tool may call a peer without its api jar. It lists the peer with `wow.peers.<context>.contract: manifest` and sends a `NamedCommand`: the command's full type name, `context.aggregate.Command`, and its JSON body. The client reads the peer's Manifest from `GET /wow/manifest` and refuses a command the Manifest does not declare before sending anything: in `mode: service` from the peer's internal port, which always serves it to the cluster's services; in `mode: user` from its public port, which serves it only once the peer sets `wow.http.manifest.enabled: true`.

## Outside a Wow host

An application that is not a Wow service opens the clients itself with `WowClient.service(name, endpoints, options)` (the name of the service it calls as) or `WowClient.user(credential, endpoints, options)` (the end user's credential), passing where each context's service is (`endpoints`) and an optional `WowClientOptions` for timeouts and retries. `client.commands` is the same `CommandClient`, and the peers' contracts come from the class path, where such an application puts each api module's feature `contract`. [Call Wow from Other Services](./calling-from-other-services) says which port and identity each kind of caller uses, and what its requests carry.
