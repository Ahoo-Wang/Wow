---
title: The Ops Service and Console
description: Deploy the ops service, connect every service's failure ledger to it, and use its console to find, retry and skip parked aggregates.
---

# The Ops Service and Console

When a subscription keeps failing on an aggregate, it parks that aggregate in its service's failure ledger ([Subscriptions, failures and replay](../concepts/subscriptions#failures-park-one-aggregate)). The ops service collects the ledgers of all services in one place, and its console is where operators see what is parked and decide what to do about it. This page explains how it fits together, how to deploy it, and how to work with it.

## How it fits together

```mermaid
sequenceDiagram
    autonumber
    participant S as Owning service
    participant K as Kafka
    participant O as Ops service
    actor Op as Operator
    S->>S: park an aggregate in its own ledger
    S->>K: record it (wow.ops.commands)
    K->>O: the entry's parked aggregate
    Op->>O: retry, skip, mark recoverable, apply a retry spec
    O->>K: system command wow.ledger.* (wow.<context>.commands)
    K->>S: run it on its ledger
    S->>K: record the outcome
    K->>O: the entry is resolved, or the refusal recorded
```

- **The ledger, and its retries, stay with the service.** Parking must be as reliable as the checkpoint beside it, so each service keeps its failure ledger in its own store and retries its parked aggregates itself, whether or not the ops service is deployed. The node that owns an entry's partition looks for due retries every 10 seconds (`wow.subscription.parked.scan-interval`). An entry gets 10 retries by default (`max-retries`), the first 3 minutes after the failure (`initial-backoff`), each next one twice as long after the one before. A retry claims its entry for 2 minutes (`claim-ttl`), so that no other node, such as the partition's next owner, starts it again meanwhile; the claim cancels nothing. A subscription's own values go under `wow.subscriptions.[<context>.<processor.function>].parked.*` ([Parked aggregates](../guide/failures#parked-aggregates)). The ops service retries nothing: it sums up the parked entries of every service and is where operators act on them, not where failures live.
- **Services publish their ledgers.** A service sends each entry to the ops context as a command when it parks, when it spends its retries and after an operator's action on it, and again on a scan every 30 seconds (`wow.ops.publish.interval`), so the ops service catches up after an outage. It does so by itself once the ops service is deployed: with `wow.ops.publish.enabled` at `auto`, the default, it publishes while its topic transport (Kafka, or the in-memory topics in development) has the ops command topic, which the ops service creates, and checks at start and every `wow.kafka.topics.partition-refresh-interval` (30 seconds). It logs `ops takes the failure ledger now: <service> publishes it (the ops publication).` when it starts, and `ops does not take the failure ledger: <service> stops publishing it.` when the topic goes away. Without a transport, `auto` publishes nothing; `true` publishes whatever it finds, and refuses to start without a transport; `false` never publishes.
- **Ops never acts itself.** An operator's action is recorded on the entry, and the ops saga sends it to the owning service as one of the ledger's system commands, `wow.ledger.*`, on that service's command topic. The owning service runs it on its own ledger and records what came of it. The entry shows the action as asked until then: until the service publishes the entry again, as the action left it, changed or not, or refuses the action. An action on a parking the service no longer holds is answered as resolved for that parking alone, so a later parking the ops service holds stays open. A service that publishes its ledger takes these commands from its command topic by itself, even when it takes no other command there (`wow.kafka.command-intake.enabled` off): its subscription `wow.ledger.commands` runs the ledger's commands alone, from the end of the topic. It accepts them only from the saga of the context `wow.ops.publish.context` names, `ops` by default, and warns of any other.

Each entry in the ops service is one parked aggregate of one subscription, with its status:

| Status | Meaning |
| --- | --- |
| `scheduled` | Parked; the owning service will retry it automatically, with backoff. |
| `exhausted` | Its automatic retries are spent; it waits for an operator. |
| `unrecoverable` | Marked as not worth retrying automatically, or skip-only (`skipOnly`): its source no longer holds what it is parked at, so it is never retried, only skipped, whatever it is marked. A skip-only entry's error type is `skip-only`. |
| `resolved` | No longer parked: retried successfully, or skipped. Only the ops service shows it; the owning service has no entry left. Its `failedAt` is the latest parking resolved, which may be one whose record never reached the ops service; a record of that parking or an earlier one arriving late does not reopen it, a later parking does. |

## Deploy it

The ops service is a Wow service on MongoDB and Kafka (or PostgreSQL), behind CoSec, which serves its console as static files. [`deploy/ops`](https://github.com/Ahoo-Wang/Wow/tree/main/deploy/ops) holds its values for Wow's chart, two nodes on the same choices as the eShop services ([Kubernetes](./kubernetes)):

1. Build the image with the console in it, or use a released image.
2. Provide MongoDB and Kafka; for PostgreSQL instead, pass `values-postgres.yaml` after `values.yaml`.
3. Create the topics the ops context owns: `wow.ops.commands`, `wow.ops.receipts` and `wow.ops.parked.state`. The command topic has exactly as many partitions as the ops context's log.
4. Put the CoSec gateway in front, and route the console and the ops routes through it: the gateway verifies each operator's access token, and the service reads the identity it forwards (`CoSec-Identity`), with no secret of its own ([Secure a Deployment](./security#put-the-gateway-in-front)).

Then each service on the same Kafka starts publishing its ledger by itself within `wow.kafka.topics.partition-refresh-interval` of the ops command topic appearing, and sends the entries it parked meanwhile; a service that should not appear in the console sets `wow.ops.publish.enabled: false`. The operators' actions arrive on each owning service's own command topic, which a service that publishes its ledger reads for them by itself.

## Who may do what

The operator signs in to the console with a CoSec access token. The service reads the operator's tenant, subject and roles from the identity the gateway verified:

<!-- sample: platform/ops/ops-server/src/main/resources/application.yaml#roles -->

```yaml
wow:
  cosec:
    mode: gateway
    # The operators and viewers, tenant-level callers (their scope has no owner): an operator acts on the entries, a
    # viewer reads them, and a principal with neither role reads nothing (403 wow.auth.forbidden). An entry is its
    # tenant's, so no caller's owner restricts its reads: the roles do. The services' ledgers publish every tenant's
    # entries to the platform's tenant, (platform), CoSec's too: the two roles are platform roles, which the edge
    # refuses to a principal of any other tenant.
    tenant-level:
      roles: ops.operator, ops.viewer
```

- `ops.operator` reads the entries and acts on them.
- `ops.viewer` only reads them.
- A principal with neither reads nothing: its queries of the entries and its state reads are refused with 403 `wow.auth.forbidden`. A request without a valid token is answered 401, and the console signs out.

The services' ledgers publish every tenant's entries to the platform's tenant, `(platform)` ([Platform roles](./security#platform-roles)), whatever the tenant of the aggregate that parked. The two roles are platform roles: they count only for a principal of `(platform)`, and a principal of another tenant that holds one is refused 403 `wow.auth.forbidden` on every route, so a tenant's role administrator cannot open every tenant's entries by giving one. Where CoSec decides the ops service's requests itself, with `wow.cosec.authorizer.enabled: true` (not behind the gateway, where the service has no CoSec decision), CoSec's documents decide who is an operator instead of the roles, each action by its command's action: `ops:Retry`, `ops:Skip`, `ops:MarkRecoverable` and `ops:ApplyRetrySpec` on `parked/<id>` ([Action names](./security#action-names)). A read is decided by its query route's path in CoSec's documents first, and a reader still needs `ops.viewer` or `ops.operator`: every read of the entries is of the one tenant that holds every tenant's, so CoSec's policies alone would open them to a principal of any tenant they permit. Bind the ops policies in the tenant document of `(platform)`, not in CoSec's platform document. A service that serves its own operator routes (`/wow/ops/parked`, below) judges them as its `wow.ledger.*` commands. Write a policy for each route you expose. Whoever decides, no caller may send the records (`ops.parked.RecordParked`, `RecordResolved`, `RecordActionRefused`): only the services' ledgers and the ops saga produce them. They are internal commands ([Keep a command internal](../guide/aggregates#keep-a-command-internal)): the public port answers their routes `404`, as any unknown path, and on the internal port the ops service refuses them to every caller, another service too.

## Work with the console

- **Overview.** The home page: how many entries are parked in a time window and overall, how many need attention, have a retry scheduled, are unrecoverable or resolved; parked entries over time; the top failure clusters, contexts and failing subscriptions. Each number opens the queue it counts. It refreshes every 15 seconds.
- **Queues.** The parked entries as record views: _Needs attention_ (exhausted or unrecoverable), _Scheduled_ (a retry is due), _Unrecoverable_, _Resolved_, _Parked_ and _All_, and analyses of every parked entry: _Parked by context_, _Failure clusters_ (grouped by error type, context and subscription), _Top failing subscriptions_ and _Parked over time_. Every field can be filtered, sorted and grouped. By default (`wow.console.view-store.enabled: false`), saved views stay in this browser: nobody else sees them, and the console offers no link to one. Enable `wow.console.view-store.enabled: true` on the ops server to store views and preferences in `view-store-service` instead (see below).
- **Detail.** One entry: the error type and message as the owning service recorded them (its class name and a description without the values it failed on: [What a parked aggregate records](../guide/failures#what-a-parked-aggregate-records)), the aggregate and the version it parked at, its attempts against its retry spec, the last operator request and how it was resolved, then its history as a timeline.
- **Actions.** Retry with a reason, skip with a reason, mark recoverable, apply a retry spec (the entry's most retries, initial backoff and claim TTL, its durations as `PT3M`, `3m` or `1h 30m`). The ops service checks a retry spec as the command's input: a negative count or a duration Kotlin's `Duration.parse` does not read as finite and not negative is refused with `wow.command.invalid` (400), each under its field in `violations`, and a count past a 32-bit integer as `wow.command.malformed`. The console checks the same before sending, and when the service refuses what was typed anyway, the form comes back with it and the reason under the field. Each asks for confirmation and works on one entry or a selection. Once the ops service has recorded the request, the console says it was sent to the owning service; what the owning service made of it arrives as the entry's next record, a resolved entry or a new status, or as a refusal shown with its error code. A resolved entry takes no action. Every action names the parking the console showed: when the aggregate was resolved and parked again meanwhile, the ops service refuses it as `ops.parked.stale`, and the owning service as `wow.ledger.stale`, so an action never skips events nobody looked at, nor marks or changes the retries of a parking nobody saw. Read the entry again and act on what it shows now. Through the ops service's own routes, a skip names its parking too, `{"failedAt": <epoch ms>}` beside its `reason`, and one without it is refused with 400 `wow.command.malformed`; a retry, a mark and a retry spec may leave it out and act on the parking the entry holds.

Retrying re-reads the aggregate's events from the version it stopped at and hands them to the subscription again, including events it had not reached yet. Skipping moves past them. Choose skip only when you know the subscription's effect for those events is not needed, or you have made up for it some other way.

The console does not show stack traces: a service records a failure as its error type and a description without the values it failed on ([What a parked aggregate records](../guide/failures#what-a-parked-aggregate-records)), which is what an operator groups and searches by.

To share saved views and preferences across browsers in `view-store-service`, set `wow.console.view-store.enabled: true` on the ops server (the browser reads it from `GET /console-config.json`): either route `/view-store/**` through your gateway (optionally under a same-origin `wow.console.view-store.base-path`), or set `wow.console.view-store.upstream-url` to enable the server-side `/view-store/**` relay (bounded by `wow.console.view-store.timeout`, 15 seconds by default).

## Without the ops service

A single service can expose its own parked entries: `wow.http.ops.enabled: true` serves `/wow/ops/parked` on its public port, with the same four actions, `retry`, `skip`, `mark-recoverable` and `apply-retry-spec`. It is off by default. Every route is a `POST` whose path holds no data, so a gateway carries it whatever the length of the tenant and the id: `/wow/ops/parked/list` (`{"subscription", "after", "limit"}`, each optional) pages the entries, `/wow/ops/parked/entry` reads one, and `/wow/ops/parked/retry`, `skip`, `mark-recoverable` and `apply-retry-spec` act on one. The body names the entry with the members of a ledger command, its subscription by its key, `<context>.<processor.function>`, as the listing writes it: `{"subscription": "eshop-payment.PaymentGatewaySaga.onPaymentRequested", "context": "eshop-payment", "aggregate": "payment", "tenantId": "(0)", "id": "…"}`, beside each action's own members (`failedAt`, `recoverable`, the retry spec's). Reading is authorized as the system command `wow.ledger.Read`, and each action as its `wow.ledger.*` command, by the application's `CommandAuthorizer`: without one, the reads and the actions are all refused with 403, and the host warns at startup.

### Query indexes {#query-indexes}

A build leaves the index it replaces in place, since a node of an earlier version of the application may still read it ([PostgreSQL](./postgresql#manage-the-schema), [MongoDB](./mongodb)). The operator drops those indexes: with `wow.http.ops.enabled: true`, `POST /wow/ops/query-indexes/drop-unplanned` with `{"aggregate": "<context>.<aggregate>"}` drops that aggregate type's managed query indexes that the calling node's plan no longer names, its snapshots' and its log's, and answers `{"dropped": [...]}`. It drops only once every planned index of the type stands on that node; while one does not, it drops nothing and answers 409 `wow.query.indexes-unsettled`, naming what is missing, invalid or building, and a later identical call may pass. A type the node manages no query index of is a 404. Run it once no node of an earlier version of the application runs: the calling node's plan decides what is unplanned, and the route cannot know what another version still reads. A node names the indexes its plan no longer names in its log at start, and its readiness' `queryIndexes` detail counts them; they never make it not ready. On PostgreSQL, this lists every managed index of a schema: `SELECT tablename, indexname FROM pg_indexes WHERE schemaname = current_schema() AND indexname ~ '__wq_[0-9a-f]{16}$'`. The drop is authorized as the system action `wow.query.DropUnplannedIndexes` on the aggregate type, an operational one: without an authorizer that decides operational commands it is refused with 403. Under `validate` and `none`, where the stores drop nothing, the route is not served.

- **A skip names the parking it skips**: its body is `{"failedAt": <epoch ms>}`, the entry's `failedAt` as the operator read it, and a skip without it is refused with 400. A skip discards what was parked, so it must be what someone looked at.
- **A retry may leave `failedAt` out** and act on the entry as it is parked now, since it only hands the parked events to the subscription again.
- **Marking an entry and applying a retry spec take `failedAt` too**, beside their own members (`{"recoverable": "unrecoverable", "failedAt": <epoch ms>}`): named, the change applies only to that parking, checked in the ledger's own write; left out, it applies to whichever parking is there, which a caller accepts it may not have seen. The ops console always sends it.
- **A request belongs to its parking.** One left for the owner of the entry's partition is dropped if, before the owner takes it, the aggregate is parked anew at another time (an automatic retry that failed again): it was asked of a parking that is no longer there. The entry is published without it, and the operator asks again. An entry moved to another partition, with the same failure time, keeps its request.
- **Either is refused as 409 `wow.ledger.stale`** when the entry it names was parked again since, at another time: resolved and parked anew, or parked anew by a retry that failed again. A skip the node runs at once checks it again as it acts, a subscription's as it runs in the aggregate's lane, a timer's or an access walk's or snapshot rewrite's just before it cancels or resolves, so a parking made meanwhile is not discarded either: it stays parked, and the skip answers 409.
- **Where it runs.** A retry or a skip answers 200 when this node ran it, with the outcome `resolved` or `parked`. On a node that does not own the entry's partition, or whose partition moves to another node while it acts, it leaves the request on the entry and answers 202 with the outcome `requested`: the owner runs it on its next scan of the parked entries, every 10 seconds by default. A skip is never resolved behind the owner's back. The request stays on the entry, its `request` shown, until what it asks is done: the owner claims it for the entry's `claimTtl` (`wow.subscription.parked.claim-ttl`, two minutes by default) as it starts it, so another owner does not start it meanwhile, and a node that stops or dies first leaves it to the next owner, which runs it once the claim has lapsed: at most `claimTtl` after the claim. Marking an entry and applying a retry spec write the ledger at once; the owner retries by them from its next scan.
- **A parking resolved elsewhere.** An entry removed behind the node that runs its partition, by an old owner that stalled past its lease and finished a skip late (the ledger does not fence its writes by the lease) or by hand, is noticed by that node at its next scan of the parked entries once the aggregate holds back an entry, and, while the aggregate stays parked, at least every 30 scans after that (5 minutes at the default scan interval), so a removal after the last check is noticed too though no further entry comes. That costs one ledger read per such aggregate per check, and nothing per entry. It warns, naming the subscription, the aggregate and the version, and replays the aggregate from there with the entries it held back, as a retry. A replay that fails again parks the aggregate anew, published to the console at once as a new parking is. One it cannot read again (skip-only, parked in an earlier incarnation of its topic, or no longer retained by its source) is cleared instead, and the entries it held back before the check are not handled.

Values on the wire are lowercase, as everywhere in Wow: the outcome, and an entry's `status`, `request` and `recoverable`.

The same switch serves `GET /wow/ops/subscriptions`, a read-only view of the node's subscriptions: each by its key, with the group it runs in, its source (`log` or `topic`), its parked count, and per partition its position and, where this node runs it, its head, lag, and whether it is paused or throttled. It lists too the checkpoints its groups hold under names no subscription has any more (`orphans`), what a rename leaves behind ([Rename and rewind](#rename-and-rewind)). A group is given by its parts, as the stores keep them: `service`, `group`, its name within the service (`<context>` for a context's log, `topic:<topic>` for another context's topic, `intake:<context>` for the context's command intake), and `incarnation`, the id of the topic it reads, left out when it reads none. The parked routes and the webhooks give an entry's group the same way. The view is the whole service's, so its caller must reach every tenant (403 otherwise); a route authorizer then decides it as the route `ops.subscriptions` of the context `wow` (`wow:ops.subscriptions` in CoSec), and without one every such caller reads it.

## Rename and rewind

A subscription's name is its identity: its context, its processor's name and its handler's, `<context>.<processor.function>`, the processor's `@Name` or class name and the handler's `@Name` or function name. Its checkpoint, its parked entries and its settings are kept under that name.

- **A rename is a new subscription.** Renaming the class or the function, or moving the processor to another context, gives the handler a new name with no checkpoint: it starts where a new subscription of its kind starts, a saga or a reactor at the end of what is already there (it reads nothing it missed), a projection at the beginning (it rebuilds its read model). The old name's entries stay parked under it, and nothing reads them again.
- **To keep the position, pin the name**: give the renamed class or function the old name with `@Name`. There is no alias.
- **Each node warns at its first start** of the checkpoints it finds under names it has no subscription of, with each name's positions and how many entries are parked under it: `Subscription group <group> has checkpoints of subscriptions it no longer has: …`. `GET /wow/ops/subscriptions` lists them as `orphans`. Pin the name if the rename was not meant to restart the subscription; otherwise leave them.
- **A new name is the only rewind.** A checkpoint only moves forward: Wow has no operation that sets it back. To handle a stream again from an earlier point, deploy the handler under a new name and set where it starts, `wow.subscriptions.[<context>.<processor.function>].start`: `beginning`, `end` or an instant ([Rebuild and Replay](./replay)). Mind its effects: a saga or a reactor under a new name sends its commands and effects again for what it reads.

## Webhooks

Each service can also notify a webhook when an aggregate parks or spends its retries: set `wow.ops.webhook.url`, with `wow.ops.webhook.format` `generic` for Wow's JSON or `wecom` for a WeCom (WeChat Work) robot, and `wow.ops.webhook.events` to choose between `parked` and `exhausted`.

Wow's JSON is `{"event", "service", "group", "incarnation", "at", "entry", "text"}`: `event` is `parked` or `exhausted`, `service`, `group` and `incarnation` the group the subscription runs in, as `GET /wow/ops/subscriptions` gives it (`incarnation` left out when it reads no topic's), `at` the time of the event in epoch milliseconds, as every time in `entry` is, `entry` the parked entry as the service's operator routes write it, and `text` a Markdown summary, which writes its times for people.

The message's Markdown summary (the whole of a WeCom message, the `text` of Wow's JSON) writes the aggregate and the parked reason as text. A reason may quote what a client sent, through a rejection's message, as it is: do not put a sensitive value into a rejection's message. Each is written on one line, and CommonMark's markup characters within a line (`` \ ` * _ ~ [ ] < ``) are escaped with a backslash. A `<` is also followed by a zero-width space, so it starts none of WeCom's markup either, a mention (`<@all>`) or a `<font>`. So a client's text adds no line, mention, link, emphasis or HTML to the alert. A bare URL in it may still be linked by a renderer that links URLs, and then shows as the URL it is. Wow's JSON also carries the entry as it is, in `entry`: an id copied from the summary carries the zero-width space after each `<`.
