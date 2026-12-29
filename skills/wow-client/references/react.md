# React: `@ahoo-wang/wow-react`

Hooks that keep a query, its result, loading and error as React state, on the query types of `@ahoo-wang/wow-client`. React 19 or later (the package imports `react/compiler-runtime`); `@ahoo-wang/wow-client` of the same minor.

## With a query client

`useSingleQuery`, `useListQuery`, `usePagedQuery`, `useCountQuery`, `useAggregateQuery`, `useCursorQuery`, `useStreamQuery` take an `execute` function receiving the query and the run's request options (its `signal` included); a generated client's method fits exactly:

```tsx
import type { Snapshot } from '@ahoo-wang/wow-client';
import { filter, pagedQuery } from '@ahoo-wang/wow-client/dsl';
import { usePagedQuery } from '@ahoo-wang/wow-react';
import { type OrderState, type OrderStateField, OrderSnapshotQueryClient } from './generated/index.js';

export function PaidOrders({ client, page }: { client: OrderSnapshotQueryClient; page: number }) {
  const { result, loading, error } = usePagedQuery<Snapshot<OrderState>, OrderStateField>({
    query: pagedQuery({ filter: filter.eq('state.status', 'PAID'), pagination: { index: page, size: 20 } }),
    execute: (query, options) => client.paged(query, options),
  });
  if (error) return <p role="alert">Orders are unavailable</p>;
  if (loading || !result) return <p>Loading…</p>;
  return <ul>{result.list.map(o => <li key={o.aggregateId}>{o.state.status}</li>)}</ul>;
}
```

- Pass the client's fields type as the second type argument: TypeScript does not infer it from `execute` once the first is written.
- Hand the options on and a newer query, `abort()`, `reset()` or an unmount cancels the request; pass a method through an arrow function, or it loses its `this`.
- Create the client once, outside the component or memoized; never build one inside `execute`.
- `requestOptions` (`Omit<O, 'signal' | 'onFreshness'>`) adds the scope, the space or headers to every run; a change by content runs the query again, so keep header values stable across renders.
- Query hooks take `QueryHookOptions` (`autoExecute?`, `execute`, `initialQuery?`, `onError?`, `onSuccess?`, `query?`, `requestOptions?`) and return `QueryHookReturn` (`abort`, `error`, `execute`, `getQuery`, `loading`, `problem`, `reset`, `result`, `setQuery`, `status`: `'idle' | 'loading' | 'success' | 'error'`).
- `useSingleQuery` keeps `R | undefined` as `result`, `useCountQuery` keeps `CountResult` (`{ count, exact }`), `usePagedQuery` keeps `PagedList<R>` (`{ list, total, exact }`), `useListQuery` keeps `ListResult<R>` (`{ list, limited }`), and `useAggregateQuery` keeps `AggregationResult<ROW>` (`{ rows }`).
- `error` is an `Error`, a `WowProblemError` (`code`, `status`, `retryAfterMs`) when the service answered with a problem; `problem` is that error's RFC 9457 body (`code`, `status`, `detail`, `violations`), else `undefined`. An `AbortError` the run's own signal did not cause is a failure, not an abort.
- A change of `query` or `requestOptions` aborts the request in flight, `autoExecute` or not; a cursor hook's `hasMore` is false while its controlled query is `undefined`.

## Cursor pages and aggregations

`useCursorQuery` owns the cursor: its query has none (`Omit<CursorQuery<FIELDS>, 'cursor'>`), `execute: (query, options) => client.cursor(query, options)` receives `Q & { cursor: string | null }` for each page, and it returns `{ abort, error, execute, fetchNext, getQuery, hasMore, items, loading, problem, reset, setQuery, status }` (no `result`; `items` holds every page read).

## Streams

`useStreamQuery` takes `execute: StreamExecutor<Q, R>` (`(query, options: StreamOptions & { readonly signal: AbortSignal }) => Promise<ReadableStream<Positioned<R>>>`, matching `client.streamRows(query, options)`) and returns `{ abort, done, error, execute, getQuery, items, loading, position, problem, reset, setQuery, status }` (no `result`). To resume after a remount, save `position` and pass `requestOptions: { resume: { lastEventId: saved } }`.

## Datasets and descriptors

A dataset has no generated client: `const sales = new DatasetClient(options).dataset('eshop-ordering', 'sales')`, created once, then `execute: (query, options) => sales.paged(query, options)`.
- `useDatasets(client: DatasetClient | null | undefined, options?: { enabled?, key?, requestOptions?: Omit<RequestOptions, 'signal'>, tag? })` returns `{ datasets, error, loading, missing, problem, reload, version }`.
- `useQueryDescriptor(client: QueryModelClient<R, FIELDS> | null | undefined, options?: { enabled?, key?, requestOptions?: Omit<RequestOptions, 'signal'> })` returns `{ descriptor, error, loading, problem, readyClient, reload, version }` — use `readyClient` when passing the described model to a query hook.

## Gaps

- Commands have no hook: call the command client from the event handler, await it, and handle `CommandRejectedError` (domain or admission rejections) and `WowProblemError` (technical or pre-admission failures).
