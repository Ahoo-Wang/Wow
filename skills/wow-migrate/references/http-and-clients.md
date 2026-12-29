# HTTP and TypeScript clients, 9.x to V10

The job: the applications that call a 9.x service keep working against its V10 service. V10 changes the routes, headers, errors and the client packages' API: there is no compatibility layer, so every caller moves with the service. The order is fixed: the service's source migration produces its V10 Manifest first; the TypeScript clients are then regenerated from that Manifest, and the application code is fixed by what the type check reports. Verify every V10 name against the pinned packages (`node_modules/@ahoo-wang/wow-client/dist/*.d.ts`) and the service's Manifest; the 9.x names below are for recognition only.

## Recognize the 9.x side

`@ahoo-wang/fetcher-wow`, `@ahoo-wang/fetcher-generator` (or the script `fetcher-generator`), a 9.x `@ahoo-wang/wow-client` or `@ahoo-wang/wow-generator` (9.x versions), `@ahoo-wang/fetcher-react`'s Wow hooks, `@ahoo-wang/fetcher-viewer`; in code `CommandClient.send<C>(request)`, `commandHeaders`, `waitStrategy`, `CommandStage`, `QueryClientFactory`, `pagedState`, `singleState`, `getStateById`, `EventStreamQueryClient`, `toWowError`, `ErrorCodes`, `bindingErrors`, `@ahoo-wang/wow-client/legacy` (`Condition`), and routes with `/tenant/{tenantId}/`, `/owner/{ownerId}/` or `snapshot/paged`.

## Packages

| 9.x | V10 |
| --- | --- |
| `@ahoo-wang/fetcher-wow`, or a 9.x `@ahoo-wang/wow-client` | `@ahoo-wang/wow-client` of the V10 version (peers `@ahoo-wang/fetcher`, `@ahoo-wang/fetcher-eventstream`; no `fetcher-decorator`) |
| `@ahoo-wang/fetcher-generator`, a 9.x `@ahoo-wang/wow-generator` reading the service's OpenAPI (`/v3/api-docs`, the `x-wow-*` extensions) | `@ahoo-wang/wow-generator` of the V10 version reading the service's **Manifest** (`GET /wow/manifest` or its committed `manifest/baseline.json`). The OpenAPI-to-Wow path, the `fetcher-generator` alias and `fetcher-generator.config.json` are gone; plain OpenAPI-to-TS generation remains for non-Wow APIs. `--emit-schemas` (`emitSchemas: true`) writes `<context>/schemas.ts` (`<Context>Schemas`, `<Context>EnumDefKeys`, `<Context>EnumDefKey`, `<Context>EnumValue<K>`) replacing the removed `<context>/enums.ts`; when a body's input schema differs from its output schema, the generator emits `<Body>Input` |
| `@ahoo-wang/fetcher-react` Wow hooks, or a 9.x `@ahoo-wang/wow-react` | `@ahoo-wang/wow-react` of the V10 version: `use*Query({ query, execute })` over a generated client's method; no hook takes a route |
| `@ahoo-wang/fetcher-viewer` | `@ahoo-wang/wow-view-engine` with a definition and a host, rebuilt, not renamed ($wow-view-definition, $wow-view-host) |
| The 9.x view store (`/view-store/tenant/{tenantId}/owner/{ownerId}/…`) | `@ahoo-wang/wow-view-store`'s `WowViewStore` (`WowViewStoreOptions` extends `WowClientOptions`: `fetcher`, `basePath`, `defaultWaitMs`; adds `Wow-Scope` automatically for reserved owners `(shared)` / `(system)`) on the V10 view store service ($wow-view-host) |
| `@ahoo-wang/fetcher-cosec` (CoSec 6/7) | `@ahoo-wang/cosec-fetcher` (and `@ahoo-wang/cosec-react` for React, CoSec 8), installed with `@ahoo-wang/fetcher-eventbus` and `@ahoo-wang/fetcher-storage`; no `CoSec-App-Id` header (the app comes from the token's `aud` or gateway route) |

Keep every Wow package on one V10 minor (`~` or exact).

## Routes and headers

| 9.x | V10 |
| --- | --- |
| `POST /{context}/[tenant/{tenantId}/][owner/{ownerId}/]{aggregate}/{id}/{command}` | `POST /{context}/{aggregate}/{id}/{command}` (kebab command); tenant and owner come from the caller, never the path |
| `…/snapshot/{single,list,paged,cursor,count,aggregation}` and their `/state` forms; `…/event/…` | `POST /{context}/{aggregate}/{snapshot\|events}/query` with `kind` in the body (`single`, `list`, `paged`, `cursor`, `count`, `aggregate`) |
| A query body with `condition`, or a count's bare condition with `operator`, both still read by 9.x; a `filter` whose words are in capitals (`"op": "EQ"`, `"MATCH_ALL"`) | `filter` beside `kind`, every word of the protocol in lowercase kebab-case (`"eq"`, `"match-all"`). `condition` is 400 `wow.query.malformed` with `unknown-property`, a word in capitals `unknown-type`: rewrite each body a caller writes by hand |
| `GET …/snapshot/schema`, `…/event/schema` | `GET` on the same query route (`ETag` = version) |
| The aggregate-management routes: delete, recover, snapshot regeneration | The system commands each aggregate lists in the Manifest, with their routes: `DELETE /{context}/{aggregate}/{id}`, `POST /{context}/{aggregate}/{id}/wow.lifecycle.<kebab>`, `POST /{context}/{aggregate}/wow.snapshot.rebuild-snapshot` (`{"ids": [...]}`), and a context's jobs `POST /{context}/schedule/{id}/wow.schedule.{enable-job\|reschedule-job\|disable-job}`; a client sends each by its Manifest route, never a path it derives |
| A state by id | `GET /{context}/{aggregate}/{id}/state` (`?version=`, `?at=`, `?minVersion=`, `…/state/trace`) |
| `/dataset/…` | `GET /wow/dataset`, `/wow/dataset/{context}/{dataset}/query` |
| `Command-Wait-Stage`, `-Context`, `-Processor`, `-Function`, `Command-Wait-Tail-*`, `Command-Wait-Timeout` | `Wow-Wait` (a plan: `accepted`, `committed`, `snapshot`, `queryable`, `handled([ctx/]Processor.function)`, chained with `>`), `Wow-Wait-Timeout` |
| `Command-Request-Id` | `Wow-Request-Id` |
| `Command-Aggregate-Version` | `If-Match` |
| `Command-Tenant-Id`, `Command-Owner-Id`, `Command-Aggregate-Id` | From the caller and the route; an allowed caller acts elsewhere with `Wow-Scope`, `Wow-Space` |
| `Command-Local-First`, `Command-Type`, `Command-Header-*` | Gone; request facts the service lists in `wow.http.request-facts` |

Gateways, CoSec policies and API docs keyed on the 9.x paths move too: list every rule that names a 9.x path and its V10 replacement (command routes reject any query parameter as 400 `wow.request.malformed`; state/trace routes reject unknown or duplicate query parameters as 400 `wow.query.invalid`). Where CoSec decides the requests itself, the host gives it the Manifest's route map: a command route is `<context>:<command>` (`shop:AddItem`, `shop:wow.lifecycle.DeleteAggregate`) on `<aggregate>/<id>` (`<aggregate>` alone on a route without `{id}`, `snapshot/<aggregate>` for `wow.snapshot.rebuild-snapshot`, `schedule/<id>` for `wow.schedule.*`; body-`@AggregateId` and `@Unaddressed` commands evaluate on `<aggregate>` at HTTP route admission and `<aggregate>/<id>` in-process under `wow.cosec.authorizer.enabled: true`, so allow both), a service route `<context>:<route>` on `route/<route>`, and query, state/trace, and `/wow/ops/*` routes stay `http:<METHOD>` on their HTTP path; `wow.cosec.authorizer.enabled` authorizes commands and operational actions in-process (and refuses startup when `wow.cosec.mode` is `gateway` or `disabled`). A CoSec gateway loads no route map, so policies there name `http:<METHOD>` on the V10 paths.

## Client code

| 9.x | V10 |
| --- | --- |
| `new CommandClient(…).send<C>({ … headers: commandHeaders({ … }), … })` with `waitStrategy({ stage: CommandStage.SNAPSHOT })` | The generated `<Aggregate>CommandClient.<command>(id, body, { wait: WaitPlan.SNAPSHOT })` (a creation: `<command>(body, { aggregateId?, wait })`; an `idSource: 'owner'` aggregate also emits `<command>Own(body, options)`), or `CommandClient.wait({ command: '<context>.<aggregate>.<Command>', body, aggregateId, wait })` |
| `sendAndWaitStream` | The generated `…Stream` method, or `CommandClient.stream` |
| `QueryClientFactory`, `cartQueryClientFactory` | The generated `<Aggregate>SnapshotQueryClient`, `<Aggregate>EventQueryClient`, `<Aggregate>StateClient` |
| `pagedState`, `listState`, `singleState` (state alone) | `paged`, `list`, `single` answer whole records; read `record.state`, or project with a literal `include` |
| `getStateById(id)` | `<Aggregate>StateClient.get(id)` (`get(id, { minVersion })` or `find(id, { minVersion })` after a command; `read(id, { ifNoneMatch })` for conditional `ETag` `StateReadResult`; `*Own` methods when `idSource: 'owner'`) |
| `EventStreamQueryClient`: records of `body[]` with `bodyType` (a class name) | `EventQueryClient`: records are commits with `events[]` of `{name, revision, body}`; `name` is `<context>.<aggregate>.<Event>` |
| `@ahoo-wang/wow-client/legacy` `Condition` | Gone: `filter.*` from `@ahoo-wang/wow-client/dsl` |
| `DatasetDirectoryClient`, `DatasetQueryClient` | `DatasetClient` (`list()`, `dataset(context, name)`) |
| `abort` argument, `urlParams.path.{ tenantId, ownerId }`, `contextAlias` | `RequestOptions.signal`; nothing (the caller); `WowClientOptions.basePath` for a gateway prefix |
| `toWowError(error)`, `ErrorCodes`, `errorCode`, `errorMsg`, `bindingErrors` | `error instanceof WowProblemError`: `code`, `status`, `problem.detail`, `violations` (`path`, `code`, `message`), `retry`; `FrameworkErrorCodes` and the generated `<Context>Contract.<Aggregate>.Errors` |
| `useFetcher*Query({ url, fetcher })` (fetcher-react, 9.x wow-react) | The `use*Query` hook with `execute: (query, options) => client.<kind>(query, options)` on the generated query client, created once outside the component; a dataset's client is `new DatasetClient(options).dataset(context, name)` |
| `useListStreamQuery`, a stream executor over `stream` | `useStreamQuery` with `execute: (query, options) => client.streamRows(query, options)`; it also returns `position`, which `requestOptions: { resume: { lastEventId } }` resumes after |
| A cursor page through `useSingleQuery` and `setQuery({ ...query, cursor })`; `client.aggregate` in an effect | `useCursorQuery` (`items`, `hasMore`, `fetchNext()`; its query has no `cursor`) and `useAggregateQuery` |
| A hook's error type argument `E` (`useSingleQuery<R, F, MyError>`) | Gone: `error` is an `Error` (a `WowProblemError` when the service answered with a problem), and `problem` the RFC 9457 `Problem` body it answered |
| A failed command resolving with an error code | Every command that did not succeed rejects: a rejected one with `CommandRejectedError` (`code`, `error`, `violations`, `result`), a `failed` result with `retry: 'none'` as `CommandFailedError` when `throwOnFailed: true`, and anything else with `WowProblemError` |

## Behaviour that changes without a type error

- **Error codes:** every code changed: framework codes are `wow.*` (`wow.aggregate.not-found`, `wow.command.busy`, …), a domain rejection is `<context>.<aggregate>.<code>`. Grep the application for every 9.x code string and map each.
- **Exact numbers:** a `Long`, `BigInteger` or `BigDecimal` field is a `string` in the V10 types and read exactly; code that did arithmetic on a `number` now concatenates strings unless it was fixed. Find each such field in the regenerated types and every use.
- **Time zones:** a relative-time filter without a time zone reads calendar days in UTC in V10 (9.x used the server's zone): pass `timeZone` (9.x `zoneId`) wherever the application meant a local day.
- **Event names:** `bodyType` class names become `name` values; saved filters, analytics and screens keyed on the old names change.
- **Cursors:** never hand V10 a `nextCursor` that 9.x gave: a token is bound to the sort, which V10 completes with other fields, so it is refused as `invalid-cursor`. Start again from the first page.
- **Snapshot fields:** 9.x `eventId` and `snapshotTime` are gone; `firstEventTime`, `lastEventTime`, `operator`, `firstOperator` remain, and `tags` is `access`, the aggregate's access attributes by name.
- **React hooks:** a change of `requestOptions` (scope, space, headers) by content runs the query again; a header value rebuilt on every render reruns it on every render.
- **Read freshness:** query responses carry `Wow-Freshness` (`'current' | 'rebuilding' | 'behind' | 'unknown'`); read it via `QueryOptions.onFreshness` (`ReadFreshness`).
- **Waits:** 9.x stages map by meaning: `SENT` → `accepted`, `PROCESSED` → `committed`, `SNAPSHOT` → `snapshot` (the V10 default, or `queryable` when waiting for a separate snapshot query copy such as Elasticsearch), `PROJECTED`, `EVENT_HANDLED`, `SAGA_HANDLED` → `handled('Processor.function')` naming the subscription, which the generated `<Context>Contract.Wait` builders list.

## Steps and gates

1. The service's V10 Manifest exists and passes its own compatibility baseline (the source migration).
2. Replace the packages, regenerate from the Manifest into the same output directory (commit `.wow-generator.json`), delete the 9.x generator configuration and scripts.
3. Run `tsc`: fix each error by the tables above, never with a cast or `any`. Then lint and the application's tests.
4. Search for what the type check cannot see: 9.x error code strings, `bodyType`, hard-coded 9.x paths in fetches, gateway rules, CoSec policies, `zoneId`-less relative times, arithmetic on exact-number fields.
5. Run the application against the V10 service in development or staging: a command with its wait, a state read, a query, a refusal shown to the user. Report each gate with its command and result; what did not run is `MISSING EVIDENCE`.
