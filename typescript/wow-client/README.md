# `@ahoo-wang/wow-client`

[![npm version](https://img.shields.io/npm/v/@ahoo-wang/wow-client.svg)](https://www.npmjs.com/package/@ahoo-wang/wow-client)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
[![Docs](https://img.shields.io/badge/docs-wow.ahoo.me-4f46e5.svg)](https://wow.ahoo.me/typescript/)

**Eliminate hand-written REST wrappers, async polling loops, duplicate submits and IEEE-754 rounding bugs.** `@ahoo-wang/wow-client` is the TypeScript runtime of Wow v10's Manifest-driven stack—built on Fetcher for causal commands with cross-context `WaitPlan`s (and hop-by-hop SSE streams), UUIDv7 `Wow-Request-Id` idempotency, state reads, typed snapshot/event/dataset queries, exact `int64`/`decimal` serialization and RFC 9457 problems. The HTTP-free query DSL (`filter`, `aggregation`, sort, projection, pagination) lives at `@ahoo-wang/wow-client/dsl`.

Node `>=22.12.0` or a current browser. ES modules only (CommonJS code on
Node.js `>=22.12.0` can still `require('@ahoo-wang/wow-client')` through
Node's `require(esm)`). TypeScript 6 or later: CI tests 6.0 through the latest
7.x. Released with Wow, from the same tag and with the same version.

## Install

```bash
pnpm add @ahoo-wang/fetcher @ahoo-wang/fetcher-eventstream @ahoo-wang/wow-client
```

What a minor release may change is on the page [Compatibility and Versions](https://wow.ahoo.me/typescript/compatibility#versions). Keep the Wow packages on one minor with `save-prefix=~` or `--save-exact`, as [version ranges](https://wow.ahoo.me/typescript/compatibility#version-ranges) explains.

Peer dependencies: `@ahoo-wang/fetcher` and `@ahoo-wang/fetcher-eventstream`.

Most applications use the clients `wow-generator` writes from a service's
Manifest, which build on the classes below; every class also serves any
route by hand.

## Query

An aggregate's snapshots are queried at `/{context}/{aggregate}/snapshot/query`.
The body names the operation in its `kind`; the client sets it.

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { SnapshotQueryClient } from '@ahoo-wang/wow-client';
import { filter, listQuery } from '@ahoo-wang/wow-client/dsl';

interface CartState {
  status: 'ACTIVE' | 'CHECKED_OUT';
}

const fetcher = new Fetcher({ baseURL: 'https://api.example.com' });
const carts = new SnapshotQueryClient<CartState>(
  { context: 'shop', name: 'cart' },
  { fetcher },
);

const active = await carts.list(
  listQuery({ filter: filter.eq('state.status', 'ACTIVE'), limit: 50 }),
);
```

`single`, `list`, `paged`, `cursor`, `count` and `aggregate` each answer one
operation; `stream` reads a list as server-sent events and resumes a
stream the service cut off where it stopped. `describe(version?)` reads the
query model's capability descriptor (`GET` on the same route): the fields
with the operators, sorts and aggregation each admits, and the limits;
pass the version you hold and a 304 answers `{ notModified: true, version }`.
`EventQueryClient` queries an aggregate's event streams the same way,
`QueryModelClient` any query route, and `DatasetClient` lists the service's
datasets (`GET /wow/dataset`).

Every method takes `RequestOptions` last: the `scope` and `space` to act in,
more `headers` (never one the client writes from a request's own fields,
such as `Wow-Request-Id`: set the field), and the `signal` that cancels the
request.

Relative time is resolved by the server, never by the browser's clock:

```ts
import { filter } from '@ahoo-wang/wow-client/dsl';

const overdue = filter.beforeNow('state.timeoutAt');
const lastHalfHour = filter.afterNow('state.createTime', '-PT30M');
```

## Send a command

<!-- typecheck-context
import { Fetcher } from '@ahoo-wang/fetcher';
declare const fetcher: Fetcher;
-->

```ts
import { CommandClient, WaitPlan } from '@ahoo-wang/wow-client';

const commands = new CommandClient({ fetcher });
const result = await commands.wait({
  command: 'shop.cart.AddCartItem',
  body: { productId: 'p-1', quantity: 1 },
  aggregateId: 'cart-42',
  wait: WaitPlan.SNAPSHOT,
  timeout: 10_000,
});
```

`command` is the full type name, `context.aggregate.Command`. The command is
sent by its route as the service's Manifest lists it: the Manifest the client
is given (`new CommandClient(options, { manifest })`, a whole Manifest or a
generated client's `manifest.ts`, its routes alone), else the service's,
fetched once (`GET /wow/manifest`) for every command waiting on it; a
command's `signal` ends its own wait, and a failed fetch rejects each command
with an error of its own, carrying its request id. A command that
may create its aggregate leaves `aggregateId` out and goes by the route without one. As with Kotlin's `CommandClient`,
`send` answers once the command is accepted, `wait` with the result its plan
ends with (the server's default plan when there is none), and `stream` one
`CommandResult` per hop. `wait` is a `WaitPlan`, as Kotlin's:
`WaitPlan.ACCEPTED`, `COMMITTED`, `SNAPSHOT`, or `WaitPlan.of(...hops)` of
`Hop`s, built as Kotlin's are (`Hop.accepted()`, `committed`, `snapshot`,
`queryable`, or a subscription's `handled`, also across a saga's derived
commands), `.within(ms)` its timeout;
`timeout` is in milliseconds and overrides it; every plan states its timeout
(`Wow-Wait-Timeout`), as Kotlin's client does. `parseWaitPlan` and
`formatWaitPlan` read and write the `Wow-Wait` header. `targetScope`
(`{ tenantId?, ownerId?, spaceId? }`) acts in another tenant, owner or space. Every command carries a request id
(`Wow-Request-Id`), given or generated: a retry with the same one is answered
as the first commit's duplicate, and `requestIdOf(error)` hands back the one
a failure was sent with. A system command, such as a lifecycle
command an aggregate lists (`LifecycleCommands.DELETE_AGGREGATE`, …), also
names the aggregate's `type: { context, name }`, and a lifecycle command its
`aggregateId`.

`StateClient` reads an aggregate's state, at a version or a time, and its
trace; `find(id, options?)` answers `undefined` for an aggregate that does
not exist (404 `wow.aggregate.not-found`), where `get` and `read` reject, and
any other 404 still rejects; `fetchManifest` reads the service's Manifest (`GET /wow/manifest`).

## Errors

`send` and `wait` resolve only a result that succeeded, and map the rest by
the result's status, as Kotlin's `CommandClient`: a rejected command, by its
aggregate or at admission, rejects with a `CommandRejectedError` (its `code`,
its `error`, its `violations`, its `result`, and the `problem` when the service answered one); anything
else with a `WowProblemError`: the RFC 9457 `problem` as written, its
`status`, its Wow `code`, its `violations`, and the `result` when the
service sent one. `stream` emits every result after admission, whatever
its status; a command refused at admission rejects the `stream` call itself
with a `WowProblemError` whose `result.status` is `rejected`. A stream that
fails midway errors with the same error, so a `for await` throws it. A 2xx
answer that is not `text/event-stream`, one JSON document a gateway sent
whole, is read whole, as the Kotlin client reads it: its result is the
stream's one result; anything else in it errors with `wow.command.unknown`.
So the stream's content type has to reach the client: an event stream an
intermediary relabels is read as one document, and errors the same way. A
streamed list query answered 2xx with a content type other than
`text/event-stream` is not retried and never read as an empty list: its body is
discarded and it fails at once with a non-retryable `wow.query.failed` (502)
`WowProblemError`, as the Kotlin client answers it.

Either error may speak of what came after the command: a handler of its commit,
or a command a saga derived from it. The command itself has then committed: the
result's `hop.stage` is `handled`, or its `commandId` is not its
`correlationId`. `wow.subscription.parked` never says that the command was
refused, at any hop. Do not send such a command again as a new request; under
the request id it was sent with, it is answered as a duplicate.

```ts
import { FrameworkErrorCodes, WowProblemError } from '@ahoo-wang/wow-client';

declare const error: unknown;
if (
  error instanceof WowProblemError &&
  error.code === FrameworkErrorCodes.AGGREGATE_NOT_FOUND
) {
  // …
}
```

A rejected query names the rule it broke in each violation: `code` one of
`QueryErrorCodes` (from `/dsl`), `path` the JSON path or the field, and a
`message`. The list of codes only grows, so fall back to the problem's
`detail` for one you do not handle. An error's `retry` says whether and
when the request may be retried, and whether with the same request id.

## Build queries without HTTP: `@ahoo-wang/wow-client/dsl`

`filter`, `aggregation`, sort, projection, pagination, cursor queries, the
query factories, the capability descriptor's types and `QueryErrorCodes`,
without the clients: no Fetcher, and none of the stream patches
`fetcher-eventstream` installs. Use it where a bundle only builds queries.
`aggregation.query()` admits a whole aggregation against the rules Wow
enforces on arrival, so a bad query fails where it was built.

## Test against a service: `@ahoo-wang/wow-client/testing`

A development run of a Wow service reads its caller from headers
(`DevelopmentCallerHeaders`); `developmentCaller` sends them on every request
of a fetcher. `commandResultOf`, `problemOf`, `problemResponse` and
`snapshotOf` build the service's answers for a fake. The entry loads no test
runner.

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import {
  commandResultOf,
  developmentCaller,
  problemOf,
  problemResponse,
} from '@ahoo-wang/wow-client/testing';

const fetcher = new Fetcher({ baseURL: 'http://localhost:8080' });
fetcher.interceptors.request.use(
  developmentCaller({ user: 'alice', owner: 'alice', tenant: 'acme' }),
);

const mug = {
  type: { context: 'eshop-catalog', name: 'product' },
  tenantId: 'acme',
  id: 'mug',
};
const refused = problemResponse(
  problemOf(409, 'wow.command.refused', {
    result: commandResultOf(mug, { status: 'rejected' }),
  }),
);
```

## Documentation

- [TypeScript overview](https://wow.ahoo.me/typescript/)
- [Generate typed clients from a Manifest](https://wow.ahoo.me/typescript/generate)
- [Send commands and WaitPlan](https://wow.ahoo.me/typescript/commands)
- [Read and query snapshots, events & datasets](https://wow.ahoo.me/typescript/queries)
- [AI tools (`@ahoo-wang/wow-ai-tools`)](https://wow.ahoo.me/typescript/ai-tools)
- [wow-client API reference](https://wow.ahoo.me/reference/typescript/wow-client/)
- [Interactive query stories (Storybook)](https://wow.ahoo.me/storybook/)

[中文](./README.zh-CN.md) · [License](https://github.com/Ahoo-Wang/Wow/blob/main/LICENSE)
