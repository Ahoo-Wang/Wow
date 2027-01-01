---
title: Retry, Idempotency, and Failure Handling Matrix
description: Cross-layer specification for Wow-Request-Id deduplication, unknown-outcome settlement, kernel conflict retries, client/saga/timer/intake retries, failure classification, and per-aggregate parking.
outline: deep
---

# Retry, Idempotency, and Failure Handling Matrix

Wow's first two constitutional guarantees — **Write** (at-most-once state change per `Wow-Request-Id`) and **Deliver** (at-least-once ordered delivery with per-aggregate parking) — are enforced consistently across every layer. This reference consolidates the exact retry, deduplication, and failure-classification contracts.

For task-oriented guides, see [Failures and Retries](../guide/failures), [Serve and Call the HTTP API](../guide/http), [Call Other Services](../guide/calling-services), and [Write a Saga](../guide/sagas).

## `Wow-Request-Id` deduplication and idempotency {#wow-request-id-deduplication-and-idempotency}

Every command carries a `Wow-Request-Id` (defaulting to its `commandId` when omitted).

- **Kernel deduplication:** if a request ID was already committed for the same aggregate type in the same tenant, the kernel skips deciding and returns the recorded commit (`duplicate: true`, original `version`, without transient `putResult` entries).
- **Compared by command type, not body:** retrying the same command type (or a known `@Alias`) with the same request ID returns the original outcome regardless of body changes — always use a **new** request ID for a modified command. Reusing a request ID for a different known command type or a different aggregate of the same type fails with `409 wow.command.request-id-reused` (on MongoDB, uniqueness is per partition). If the committed command (or transformer input) was written under a name this release does not know — such as during a rolling upgrade across an `@Alias` rename — an older node cannot rule out an alias and answers `503 wow.command.unknown` (`retry: same-request`) instead of a final rejection; retrying against an upgraded node returns the duplicate commit.
- **Visibility on duplicate:** a duplicate answer is returned only to a caller who could reach the aggregate as it existed before that commit (e.g. before an ownership transfer). Another owner in the same tenant reusing the request ID receives `404 wow.aggregate.not-found` and learns nothing about the aggregate or commit. If even request-ID existence must not be inferable within a tenant, generate request IDs from `SecureRandom` rather than relying on UUIDv7 / CosId defaults.
- **Reserved namespace:** caller-supplied request IDs may never start with `wow:` (reserved for deterministic saga, timer, and framework-derived IDs).
- **Stale validation on retry:** for external requests carrying a `Wow-Request-Id`, admission looks up an already-committed request ID before Bean Validation rejects it (except for commands relayed to a peer context and sharded schedule jobs), so a retry after a time-dependent constraint expires still returns its original duplicate commit; while an earlier attempt is still in flight, external retries receive `400` at `ACCEPTED` (which clients treat as unsettled and keep retrying with the same `Wow-Request-Id`). For server-owned commands (sagas, timers, command intake, and authorized own `context.call`), locatable non-transformed, non-sharded validation refusals route into the aggregate's lane as a refusal probe so the kernel proves them at `COMMITTED` behind any attempt already in that lane (and atomically voids an id-less creation via `voidRequest`). `CommandTransformer` `RejectedException`, post-transform validation refusals (when no prior commit is found), sharded schedule job refusals, and unlocatable refusals stay at `ACCEPTED` (treated as `wow.command.unknown` by own calls). **Boundary:** an earlier attempt that has not entered the lane yet (such as one still in admission before `call()`, on a stalled former owner, a lost append answer, or a multi-node `Routing.LOCAL` cluster) may still commit afterward.
- **Stale format on retry:** a server-owned command (a saga's, a timer's, a topic intake record without a caller, or an authorized own `context.call`) refused for its form (unreadable body, oversized ids, tenant conflict, or dropped command type) routes into the aggregate's lane to prove the refusal at `COMMITTED` or return an earlier commit (when unlocatable, denied by an authorizer, a sharded schedule job, or a dropped command type with an authorizer configured, the refusal stays at `ACCEPTED` or fails with `wow.command.unknown`, so the saga retries and parks instead of running `@OnRejected`; if either the sent or recorded command name is unknown to this release and differs from the other, it also fails with `wow.command.unknown`; does not cover added/removed transformers or dropped transformer input types; the same stalled-former-owner / lost-append / multi-node `Routing.LOCAL` boundary applies). A caller's malformed request is refused at `ACCEPTED` without a lookup.

## Unknown outcomes and retry settlement

When a response is lost or an attempt fails with an uncertain outcome, **keep the same `Wow-Request-Id`**.

### Error `retry` advice

| `retry` field | Typical codes | What the caller does |
| --- | --- | --- |
| `same-request` | `504 wow.wait.timeout`, `503 wow.command.unknown`, `503 wow.storage.unavailable`, `503 wow.node.closing`, `429 wow.command.busy`, `409 wow.command.contended` | Retry with the **same** `Wow-Request-Id` (after `Retry-After` if present). |
| `new-request` | `409 wow.command.request-voided`, `wow.peer.unavailable` (when no earlier attempt is open), `wow.request.rate-limited` | This attempt committed nothing; safe to send a new request **only** if no earlier attempt for the same command is still unknown. |
| `none` | Domain rejections (`422`/`409`), `400 wow.command.invalid`, `403`, `404`, `500 wow.command.failed`, `wow.subscription.parked` | Do not retry as-is. **Check the result first** before assuming the command did not commit (see below). |

### When an answer settles an earlier unknown attempt

After a lost answer (gateway 5xx without a Wow problem body, CoSec 5xx/429 without `retry`, `504 wow.wait.timeout`, `503 wow.command.unknown`, or an SSE stream ending without an `end` event):

1. **Still unknown (keep the same `Wow-Request-Id`):**
   - Any refusal at admission (`result.hop.stage == ACCEPTED`, including `wow.command.invalid` or `403` at admission), or any error without a `result` (`401`, parse error, gateway 4xx/5xx, `wow.peer.unavailable`, `wow.request.rate-limited`).
   - Any response advising `same-request` (`429`, `503`, `504`).
   - Any unknown `wow.*` error code, unrecognized status/stage, or unreadable / newer-format JSON object `result` from a newer service (leaves `mayHaveCommitted` true and never settles an earlier attempt, except when `409 wow.command.request-voided` settles alone; a `null`, scalar, or array `result` counts as absent).
   - `wow.aggregate.not-found` under an access policy if the caller's claims may have changed.
2. **Settled as committed or still pending downstream (NEVER resend under a new ID):**
   - `result.hop.stage == HANDLED`, or `result.commandId != result.correlationId` (what failed was a downstream handler or saga-derived command; the root command already committed).
   - `wow.subscription.parked` (at `HANDLED`: root command committed; at `COMMITTED`: command is queued behind an earlier parked command and will still run).
3. **Settled as definitely not committed (safe to fix and send a new request ID):**
   - `result.hop.stage == COMMITTED` with `commandId == correlationId`, `retry != same-request`, and code not `wow.subscription.parked`; OR
   - `409 wow.command.request-voided` (the attempt was explicitly voided in the log).

In TypeScript (`@ahoo-wang/wow-client`), `mayHaveCommitted(error)` and `settlesCommand(error)` implement this exact state machine. In Kotlin, `CommandClient.stream` fails with the earlier unknown attempt's problem rather than emitting a non-settling retry refusal.

## Kernel write-path retries and compensations

Before answering a command, the kernel handles transient write-path hazards internally:

- **Version conflicts:** on optimistic append conflict, the kernel runs `onAppendFailure` compensations (latest-first, awaited unconditionally without timeout; failing compensations are logged and counted in `wow.command.hook.failures` without blocking remaining ones), reloads state, and re-decides — up to **3 attempts** (fixed), then fails with `409 wow.command.contended` (`Retry-After: 1`).
- **Stale cached state:** a command rejected or returning `Decision.NoOp` on a cached state is verified against the log; if newer events exist, the kernel compensates and re-decides without spending a conflict attempt.
- **Lost append / forward timeout:** on an uncertain append, the kernel reads back the target version (resolving success, duplicate, or conflict) before answering `503 wow.command.unknown` (`Retry-After: 1`). When a forwarded command receives no reply from the partition owner, it is never run locally (only commands guaranteed never to have reached the owner fall back locally): with `wow.cluster.forward-timeout` unset (the default), a waited command answers `504 wow.wait.timeout` when its own wait ends, and a command without a wait settles as `wow.command.unknown` after `wow.wait.default-timeout + 2 s` for its source to retry; with an explicit `wow.cluster.forward-timeout` whose `forward-timeout + 2 s` expires before the caller's wait ends, the caller receives `503 wow.command.unknown`.
- **Decide timeout:** I/O decide functions (`suspend`, `@Blocking`, Reactor) + after hooks share `wow.executor.decide-timeout` (default 2 min, overridable per aggregate; `0` disables). Timeout interrupts `@Blocking` virtual threads and answers `504 wow.command.decide-timeout` with nothing committed. Note: interrupting a `@Blocking` thread closes any open `FileChannel` (affecting embedded file DBs like H2) and aborts in-flight JDBC sockets. Plain non-I/O decide functions are not bounded.

### Derived request IDs in decide functions and service routes

- **Standing calls (not undone on retry):** Wow clients called inside a decide function or `@ServiceRoute` automatically derive deterministic request IDs from the enclosing command/route context and call order. In a decide function, if a retry on newer state changes target, command type, or body at the same call slot, the command fails (`wow.command.failed`). Send multiple calls to the same aggregate sequentially (not concurrently) or supply explicit `CommandRequest.requestId`. Coroutines launched outside the handler's scope/thread (or user-mode peer calls, which forbid `wow:` IDs) do not inherit derived IDs — pass an explicit business ID or use service mode.
- **Undone calls (`onAppendFailure`):** always key with `scope.attemptKey()` (unique per attempt) so a retry after compensation does not receive the voided call's cached response.

## Retry matrix by command source

| Source | Retried by | Mechanics & limits |
| --- | --- | --- |
| **HTTP caller** | Caller (or node when answered `accepted` without a command topic) | When the caller waits past `accepted`, the server never retries HTTP requests — retry `409 wow.command.contended`, `429`, `503`, `504`, and non-Wow gateway 5xx with the same `Wow-Request-Id`. When answered `202` at `accepted` without a Kafka command topic, the running node retries non-unrecoverable failures (never rejections) with the same request ID for up to 60 s (jittered 200 ms → 5 s, max 1,024 concurrent, holding no lane while backing off) and parks unrecovered ones as `skipOnly` under `wow.commands.accepted`. |
| **Kotlin `CommandClient` / `WowClient`** | Client | Automatically retries `409 wow.command.contended`, `429`, and `503` (leaves `504 wow.wait.timeout`, `504 wow.command.decide-timeout`, and non-Wow 5xx to caller): **5 attempts**, 200 ms doubling, honoring `Retry-After` ≤ 5 s (`wow.peer.retry.*`). Fails over across peer nodes without spending attempts on connect errors or closing/starting/standby nodes. |
| **Saga derived command** | Subscription | Request ID derived deterministically from `(subscription, source ref@version, eventIndex, target, commandType, businessKey)`. Proven rejections (`COMMITTED`/`HANDLED` or `wow.command.request-voided`) route to `@OnRejected` (unhandled rejections park the source aggregate); unproven admission refusals (`ACCEPTED`) are treated as `wow.command.unknown` and retried within `@Retry` budget, then parked. A target that holds the request from another source commit is a conflict: the saga's other commands and their receipts settle first, then the source aggregate parks at the first attempt ([after a restore](../operate/backup#when-a-timers-command-parks-after-a-restore)). Busy targets trigger backpressure. |
| **Scheduled timer** | Timer loop | Request ID is `wow:` and a UUID, the same for every send of one occurrence. A target that holds it from another source commit is a conflict, parked at the first attempt ([How a scheduled command is delivered](../guide/scheduling#how-a-scheduled-command-is-delivered)). Proven rejections settle the timer (never retried, no `@OnRejected`). Unproven admission refusals and technical failures (and unreadable cron rules on an older node) retry from 1 s doubling to 5 min, **10 attempts** (`wow.timers.max-attempts`), then park under `wow.timers.sends`. Busy targets retry after 1 s up to 20 consecutive times without spending attempts. |
| **Kafka command intake** | Subscription | Duplicates return original commit. Proven rejections return receipts (never retried/parked). A saga's or a timer's command whose target holds its request from another source commit parks at once, with no receipt. Unproven refusals with `replyTo` set and technical failures spend subscription retry budget and park the target aggregate at that offset, holding later commands for that aggregate. Busy targets trigger backpressure. |

## Deterministic saga request IDs

Every command a saga derives must reproduce the exact same request ID on retry or replay:

- A handler sending **one** command of a type to a target needs no explicit key (`@OnEvent` per-event handlers include `eventIndex` automatically).
- A handler sending **several** commands of the same type to the same target in one call must key each with a business `requestId` (`toCommandRequest(id) { requestId(key) }`); omitting it parks the aggregate unrecoverable immediately.
- Calling `context.ids.next()` to name a derived/scheduled/cancelled/called command's **target ID** is refused immediately (unrecoverable park), because retries would address a new aggregate every time. Use the source ID, an event business key, `context.ids.deterministic(type, key, …)` (`Ids.deterministic(...)`), or omit the ID on a creating command and continue from `@OnCommitted`.

## Subscription failure classification, backoff, and parking

### Handler retry budget (`@Retry` / `wow.subscription.retry.*`) {#handler-retry-budget-retry-wow-subscription-retry}

Defaults: `maxAttempts = 5`, `initialBackoff = 100ms`, `multiplier = 2`, `maxBackoff = 5s`, `timeout = 5m` (`0` disables; cancelled within `timeout + max(100ms, 10%)`), `max-in-place-duration = 5m` (`0` disables; host keys `wow.subscription.retry.max-in-place-duration`, `wow.subscriptions.[<context>.<name>].retry.max-in-place-duration`, and `wow.schedules.<job>.retry.max-in-place-duration`).

- **In-place time budget:** an entry's own failed attempts (including an unpaced failed shared run with zero completed entries), retry/backpressure backoffs (including `Retry-After`), and its systemic attempts plus capped share of pauses ended by other aggregates count toward `max-in-place-duration`; waiting for a real total outage, a pause probe, or a throttle never counts. A running attempt always finishes; once spent — or when the next backoff would reach the bound — the aggregate parks immediately.
- **Stall detection:** any attempt running longer than `wow.subscription.stalled-after` (default 1 min; overridable per subscription or job) marks the partition stalled and degrades health.
- **Keep timeout above transport bounds:** Kafka sends can wait ~3 min (`delivery.timeout.ms`/`max.block.ms`); store calls time out around 30 s and peer calls around 35 s. Setting handler `timeout` below those converts broker/store outages into per-aggregate timeouts instead of systemic pauses.
- **Structured concurrency:** run concurrent work inside `coroutineScope { }` and await it; background coroutines launched on an external scope can leak rejections or lose schedules. A handler that catches timeout cancellation and returns normally is still treated as timed out and retried.
- **Virtual-thread interruption (`@Blocking`):** timeout and node stop interrupt the virtual thread (aborting blocking sockets/JDBC and closing `FileChannel`s). Uninterruptible monitors (`synchronized`, `Lock.lock`) hold the aggregate until they return.

### Failure classes and classification precedence

| Class | Meaning | Runtime behavior |
| --- | --- | --- |
| **Unrecoverable** | Bug, misuse, rejected data, `@Retry(unrecoverable = …)`, `UnrecoverableHandlingException` | Parks aggregate immediately; skipped by automatic parked retries (operator retry/skip only). |
| **Recoverable** | Default for ordinary exceptions, handler timeouts, version gaps, undecodable records | Retried within `@Retry` budget, then parked. |
| **Systemic** | Downstream/store/broker outage, bad broker credentials, `@Retry(systemic = …)`, or 3 distinct aggregates failing within 10 s with no success between (`wow.subscription.systemic.*`) | Pauses the whole partition; probes one attempt at a time (1 s → 30 s) without spending aggregate budgets during a real outage where nothing succeeds, until a call succeeds or `wow.subscription.systemic.max-inferred-pause` (1 min) elapses with no explicit systemic failure; an entry that keeps failing systemic while other aggregates resume the partition parks once its own attempts and capped pause share reach `max-in-place-duration`. |
| **Backpressure** | `wow.command.busy`, query bulkhead, wait timeout, HTTP 429 with `Retry-After` | Retries 100 ms → 10 s with jitter (≥ `Retry-After`) without spending handler budget; halves live or parked-retry concurrency separately on refusal and raises it on success; parks after 20 refusals (`wow.subscription.backpressure.max-attempts`) or once elapsed retries/waits reach `max-in-place-duration`. |

**Classification precedence:**
1. Wow's own framework failures (misuse/undeclared `@Sends` → unrecoverable; busy executor → backpressure; handler timeout, version gap, undecodable record, peer revision mismatch, decide timeout on command intake → recoverable without pausing the partition).
2. Handler `@Retry(recoverable, unrecoverable, systemic)` (most specific class wins; tie breaks `recoverable` > `systemic`).
3. Application `FailureClassifier` beans, then module classifiers (Postgres, client, etc.), then built-in SPI rules (walking exception causes). A throwing classifier is skipped and rate-limited WARN-logged (only non-`StackOverflowError` `VirtualMachineError` propagates).
4. Unclassified defaults to **Recoverable**.

Note: handler timeouts never count toward systemic inferred pauses, and a hung aggregate occupying a paused partition's probe spends one attempt per timeout until parked. Give downstream clients explicit timeouts shorter than the handler timeout and classify those timeouts as `systemic` so downstream hangs pause the partition cleanly.

### Parked aggregates, long-horizon retries, and version gaps

- **Automatic parked retries (`wow.subscription.parked.*`):** `max-retries = 10`, `initial-backoff = 3m` (doubling, ~2 days total), `claim-ttl = 2m`. Each retry runs the full handler budget. Unrecoverable entries, parked timers (`wow.timers.sends`), access walks (`wow.access.walk`), snapshot rewrites (`wow.snapshot.rewrite`, or `wow.snapshot.rewrite:<store>` for non-default snapshot stores), and detached `accepted` commands (`wow.commands.accepted`, `skipOnly`) are never retried automatically.
- **Bounded streaming:** parked retries stream at most 512 entries per page on logs, a 512-version reorder window on state topics, or one broker poll batch on command/receipt topics, bounded by `wow.subscription.max-in-flight`. Retries wait until the subscription has processed earlier commits of that aggregate.
- **Multi-node rejection receipts:** a cross-context rejection arriving while its source aggregate is already parked mints a fresh `parkingId` and updates the park timestamp (and reason if at the rejected version), invalidating stale operator skip requests referencing the earlier parking. Duplicate receipts on the same node are ignored within a 4,096-entry memory window.
- **State-topic version gaps:** subscriptions track the last seen version of the 4,096 most recent aggregates per partition. A gap parks the aggregate immediately (`VersionGapException`, `wow.subscription.version-gap`): automatic retries wait/buffer up to 512 out-of-order versions; an operator's manual retry accepts the gap and continues from the next available version; skip drops all held commits.
- **No-PII parked reasons (`FailureDescriber`):** parked reasons record `<ExceptionClass>: <structured description>` (up to 3 causes) and **never** raw exception messages (except caller-facing `WowProblemException` / rejections). Use dedicated exception classes or register a `FailureDescriber` bean returning structured `FailureDescription` fields; full messages and stack traces remain in the node log.
