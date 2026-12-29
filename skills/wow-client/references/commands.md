# Commands

A command is sent to `POST /{context}/{aggregate}/{id}/{command}` (a command that may create its aggregate also has the route without `{id}`, where the server generates the id; every command of an aggregate whose id is its owner's, such as the eShop's basket, has it too, meaning the caller's own aggregate, and nothing is generated; a command whose body names its aggregate, `@AggregateId` on the server and `idProperty` in the Manifest, has only the route without `{id}`, and acts on the aggregate its body names). The call answers when the command reaches the stage its wait plan names, with a `CommandResult`, or rejects: a rejected command with a `CommandRejectedError`, anything else with a `WowProblemError`.

## The generated client

```ts
import { Fetcher } from '@ahoo-wang/fetcher';
import { WaitPlan } from '@ahoo-wang/wow-client';
import { BasketCommandClient } from './generated/index.js';

const fetcher = new Fetcher({ baseURL: 'https://api.example.com', timeout: 30_000 });
const basket = new BasketCommandClient({ fetcher });

// The basket's id is its buyer's: the caller's own, by no id (addBasketItem('buyer-1', body) addresses it by id).
const result = await basket.addBasketItemOwn(
  { productId: 'p-1', quantity: 2, unitPrice: '10.00' },
  { wait: WaitPlan.SNAPSHOT, timeout: 10_000 },
);
// result.version: the aggregate's version after the commit.
```

- Methods take the aggregate's `id` first for a command with an id route, then the body, then options (`CommandOptions`; a creation's `CreateCommandOptions` adds `aggregateId`, the id to create): `wait` (a `WaitPlan`), `timeout` (milliseconds, over the plan's own), `requestId`, `expectedVersion` (`If-Match`), `targetScope` (`{ tenantId?, ownerId?, spaceId? }`, `Wow-Scope`), `space`, `headers`, `signal`. A method answers as `CommandClient.wait` does: the server's default plan unless `wait` is given; `wait: WaitPlan.ACCEPTED` answers once accepted.
- `CommandClient` (`@ahoo-wang/wow-client`) is what the generated clients build on, Kotlin's `CommandClient`: each method takes one `CommandRequest` `{ command, body?, aggregateId?, type?, wait?, timeout?, … }` (Kotlin's `aggregateId`), `command` the full type name `context.aggregate.Command` the route is found by, in the Manifest the client was given (`new CommandClient(options, { manifest })`; a generated client passes its context's `manifest.ts`), else in the service's, fetched once. `send(request)` answers once accepted, `wait(request)` with the result its plan ends with, `stream(request)` one result per hop. A lifecycle command (`LifecycleCommands.DELETE_AGGREGATE`, …) also needs `type: { context, name }` and `aggregateId`. For a command whose body names its aggregate, an `aggregateId` must be the body's: the client writes it into a body that names none, and throws a `TypeError` for a body that names another, sending nothing; a computed id is the service's, so an `aggregateId` given for it is ignored: leave it out. A hand-written client passes `textNumbers` in its options, by full command name (the aggregate's `textNumbers.commands[<Command>]`), for exact numbers.
- `<Context>Client` (generated `client.ts`) holds a `CommandClient` (`.commands`), `.routes` when the context declares `@ServiceRoute` routes, and every aggregate's clients (`.basket.commands`, `.basket.snapshots`, …) over one set of options.

## How far to wait

`wait` is a `WaitPlan` (`Wow-Wait`): `WaitPlan.DEFAULT` (`DEFAULT_TIMEOUT = 10000`), `WaitPlan.ACCEPTED`, `COMMITTED`, `SNAPSHOT`, or `WaitPlan.of(...hops)` of these hops, in order, `.within(ms)` its timeout:

| Hop | Answers when | Use for |
| --- | --- | --- |
| `Hop.accepted()` | The command passed admission (202) | Fire and forget, with a later read |
| `Hop.committed()` | Its events are in the log | The write is durable; reads may lag |
| `Hop.snapshot()` (the default when snapshots are on) | The primary snapshot holds the commit | Read your own write right after (when `snapshot` is disabled on the aggregate, the default wait falls back to `committed`, while an explicit `WaitPlan.SNAPSHOT` is rejected) |
| `Hop.queryable(context?)` | The store the snapshot queries read holds the commit | Reload a list whose queries read a copy on another store (e.g. Elasticsearch) |
| `Hop.handled('Processor.function', context?)` | That subscription handled the commit | A saga's next step, a projection the screen reads |

A plan may follow a saga across contexts: `WaitPlan.of(Hop.committed(), Hop.handled('BasketCheckoutSaga.onBasketCheckedOut'), Hop.committed('eshop-ordering'))`; the generated `<Context>Contract.Wait` builders name the subscriptions. `timeout` bounds it, in milliseconds (`Wow-Wait-Timeout`). The `…Stream` methods answer one `CommandResult` per hop as server-sent events; `chainEnded` with `pending` says the chain stopped early (a saga derived nothing).

## Retries

Every command carries a request id (`Wow-Request-Id`), given (non-empty printable ASCII `0x20..0x7E` with no space at either end; other values fail with `WowRequestError` before sending) or generated. A retry with the same id is answered as the first commit's duplicate (`duplicate: true`), never applied twice. On a failure, `requestIdOf(error)` gives the id it was sent with, and `error.retry` says what a retry may do (`none`, `same-request` with the same id, or `new-request`), and `error.retryAfterMs` when. In particular:

- `wow.wait.timeout` (504): the command may have committed. Read the state (or retry with the same id); never send it again with a new id.
- `wow.command.unknown` (503), `wow.command.contended` (409), `wow.storage.unavailable` (503): retry with the same id.
- `wow.aggregate.version-mismatch` (409, 412 with `expectedVersion`): reload and decide again; a blind retry repeats the conflict.
- `wow.command.busy` (429): back off by `Retry-After` and retry with the same id (`same-request`).
- `mayHaveCommitted(error)`: the outcome is unknown (including an unreadable or newer-format JSON object `result`, unless `wow.command.request-voided` settles it alone), or something after the command failed. Keep its id until `settlesCommand(error)` is `true` of what the retry failed with. Only a `result` at `committed` (a 403 too) that does not ask for the same request again, or `wow.command.request-voided`, settles it; a refusal at admission (`result` at `accepted`), a 401, a gateway's 400, a busy node or a store out of reach says nothing of the attempt before it, and the outcome is still unknown.
- `failedAfterCommand(error)`: a handler or a derived command failed after the commit, or `wow.subscription.parked` holds the command back. It was carried out or still may be: send it again with the same id or not at all.

## Errors

```ts
import {
  CommandRejectedError,
  FrameworkErrorCodes,
  WowProblemError,
} from '@ahoo-wang/wow-client';
import { EshopBasketContract } from './generated/index.js';

declare const error: unknown;
if (error instanceof CommandRejectedError) {
  if (error.code === EshopBasketContract.Basket.Errors.EMPTY) {
    // the domain refused: say so in the audience's words
  } else if (error.code === FrameworkErrorCodes.AGGREGATE_NOT_FOUND) {
    // a rejected result too, as are wow.aggregate.exists, deleted and version-mismatch
  }
} else if (error instanceof WowProblemError) {
  // not rejected: busy, unavailable, a timed-out wait…; retry as error.retry says
}
```

- The two errors are mapped by the result's status, as Kotlin's: a rejected result (the aggregate's refusal, or an admission refusal: unknown, invalid or forbidden) is a `CommandRejectedError` with its `code`, its `error`, its `violations`, its `result` (`ref.id` `null` when no id was decided) and the `problem` when one came; anything else (refused before admission, a technical failure, a failed result) is a `WowProblemError` with the RFC 9457 `problem`, its `status`, the Wow `code`, `violations` (field-level reasons, `path` and `message`), `retry`, and the `result` when the service sent one. Passing `throwOnFailed: true` on `send`/`wait` maps a failed result (`status: 'failed'`) with `retry: 'none'` to `CommandFailedError` (`code`, `error`, `violations`, `result`, `problem`), while retryable failures stay `WowProblemError`; `stream` emits every result.
- Either error may speak of what came after the command, a handler of its commit or a command a saga derived: `error.result.hop.stage` is `handled`, or `error.result.commandId` is not its `correlationId`. The command itself has then committed. `wow.subscription.parked` is never a refusal either: at `committed` the command is held and runs later. Tell the user it may be done and read the state; send it again only under the id you sent it with (a derived command's result names its own).
- A domain rejection's code is `<context>.<aggregate>.<code>`, listed in the generated `<Context>Contract.<Aggregate>.Errors` (the same object as `<Aggregate>Aggregate.Errors`; context-level codes in `<Context>Contract.Errors`); show the problem's `detail` for a code the screen does not handle.
- A stream that fails midway errors with the same error, so a `for await` throws it.

## Lifecycle commands

An aggregate lists the lifecycle commands it accepts (`LifecycleCommands`: delete, restore, transfer owner, transfer space); the generated client has a method for each (`deleteAggregate(id)` sends `DELETE /{context}/{aggregate}/{id}`). Who else may read or change an aggregate follows its access attributes and the service's access policy: a grant is a command of the aggregate's own (`shareDocument`), never a lifecycle command.
