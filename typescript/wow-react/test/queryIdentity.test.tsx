/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/**
 * What makes a query hook run again: the controlled `query` and
 * `requestOptions`, both compared by content, and `autoExecute` — the request
 * identity of `docs/design/architecture.md` §4. Written as a characterization
 * of fetcher-react 5.1.3 before the 2026-09 refactor; it now pins the
 * package's own state machine.
 *
 * D353 (V3) made `requestOptions` part of what identifies a request: the
 * scope, the space and the headers can change the answer. The cells it
 * changed carry a `D353 changed this` comment naming the value before.
 */

import { describe, expect, it } from 'vitest';
import { act, renderHook, waitFor } from '@testing-library/react';
import { QueryModelClient } from '@ahoo-wang/wow-client';
import {
  filter,
  listQuery,
  pagedQuery,
  type CountQuery,
  type ListQuery,
  type PagedQuery,
} from '@ahoo-wang/wow-client/dsl';
import {
  useCountQuery,
  useListQuery,
  usePagedQuery,
  useStreamQuery,
} from '../src';
import { fakeServer, json, sse, type FakeServer } from './support/fakeServer';

interface Props {
  query: ListQuery | undefined;
  requestOptions?: { headers: Record<string, string> };
  autoExecute?: boolean;
}

interface Hook {
  status: string;
  /** What a request hook shows. */
  result?: unknown;
  /** What a stream hook shows. */
  items?: unknown[];
  execute(): Promise<void>;
  getQuery(): ListQuery | undefined;
  setQuery(query: ListQuery): void;
}

const paidQuery = listQuery({
  filter: filter.eq('state.status', 'PAID'),
  limit: 10,
});
const shippedQuery = listQuery({
  filter: filter.eq('state.status', 'SHIPPED'),
  limit: 10,
});

/** Answers a list query with no rows, as JSON or as an event stream. */
function listServer(): FakeServer {
  return fakeServer(request =>
    request.headers.get('Accept')?.includes('text/event-stream')
      ? sse()
      : json({ list: [], limited: false }),
  );
}

const PAID_ROW = { id: 'o1', status: 'PAID' };

/** Answers a list query with one row, as JSON or as an event stream. */
function rowServer(): FakeServer {
  return fakeServer(request =>
    request.headers.get('Accept')?.includes('text/event-stream')
      ? sse({ data: PAID_ROW })
      : json({ list: [PAID_ROW], limited: false }),
  );
}

/** What a hook shows: a list hook's rows, a stream hook's rows. */
function shown(hook: Hook): unknown {
  return (
    hook.items ??
    (hook.result as { readonly list?: unknown[] } | undefined)?.list
  );
}

interface Family {
  name: string;
  render(
    server: FakeServer,
    initialProps: Props,
  ): {
    result: { current: Hook };
    rerender(props: Props): void;
  };
}

const families: Family[] = [
  {
    name: 'useListQuery (query client as execute)',
    render(server, initialProps) {
      const client = new QueryModelClient<unknown>(
        '/shop/order/snapshot/query',
        { fetcher: server.fetcher },
      );
      return renderHook(
        ({ query, requestOptions, autoExecute }: Props) =>
          useListQuery<unknown>({
            query,
            requestOptions,
            autoExecute,
            execute: (q, options) => client.list(q, options),
          }),
        { initialProps },
      );
    },
  },
  {
    name: 'useStreamQuery (query client as execute)',
    render(server, initialProps) {
      const client = new QueryModelClient<unknown>(
        '/shop/order/snapshot/query',
        { fetcher: server.fetcher },
      );
      return renderHook(
        ({ query, requestOptions, autoExecute }: Props) =>
          useStreamQuery<unknown>({
            query,
            requestOptions,
            autoExecute,
            execute: (q, options) => client.streamRows(q, options),
          }),
        { initialProps },
      );
    },
  },
];

/** Lets any request the last render started go out and settle. */
function settle() {
  return act(() => new Promise(resolve => setTimeout(resolve, 10)));
}

/** A value as the server receives it: JSON drops the `undefined` fields. */
function wire(value: unknown): unknown {
  return JSON.parse(JSON.stringify(value));
}

describe.each(families)('what runs $name again', family => {
  async function mounted(props: Partial<Props> = {}) {
    const server = listServer();
    const hook = family.render(server, { query: paidQuery, ...props });
    await waitFor(() => expect(hook.result.current.status).toBe('success'));
    expect(server.requests).toHaveLength(1);
    return { server, ...hook };
  }

  describe('the controlled query, compared by content', () => {
    it('a new object with the same content does not run it again', async () => {
      const { server, rerender } = await mounted();
      rerender({ query: structuredClone(paidQuery) });
      await settle();
      expect(server.requests).toHaveLength(1);
    });

    it('the same content with its keys in another order does not run it again', async () => {
      const { server, rerender } = await mounted();
      const { filter: f, ...rest } = structuredClone(paidQuery);
      rerender({ query: { ...rest, filter: f } });
      await settle();
      expect(server.requests).toHaveLength(1);
    });

    it('other content runs it again with the new query', async () => {
      const { server, rerender, result } = await mounted();
      rerender({ query: shippedQuery });
      await waitFor(() => expect(server.requests).toHaveLength(2));
      expect(server.requests[1].body).toEqual({
        ...(wire(shippedQuery) as object),
        kind: 'list',
      });
      expect(result.current.getQuery()).toEqual(shippedQuery);
    });

    it('setQuery() overrides it until the option changes content', async () => {
      const { server, rerender, result } = await mounted();
      act(() => result.current.setQuery(shippedQuery));
      await waitFor(() => expect(server.requests).toHaveLength(2));
      rerender({ query: structuredClone(paidQuery) });
      await settle();
      expect(server.requests).toHaveLength(2);
      expect(result.current.getQuery()).toEqual(shippedQuery);
      const third = listQuery({ filter: filter.id('o3') });
      rerender({ query: third });
      await waitFor(() => expect(server.requests).toHaveLength(3));
      expect(result.current.getQuery()).toEqual(third);
    });
  });

  // Review 2026-09 round 2, P1-6: `id ? singleQuery(…) : undefined` used to
  // run the previous query again when the id was cleared.
  describe('the controlled query cleared to undefined', () => {
    it('after an answer: goes idle, keeps what it showed, sends nothing', async () => {
      const server = rowServer();
      const hook = family.render(server, { query: paidQuery });
      await waitFor(() => expect(hook.result.current.status).toBe('success'));
      expect(shown(hook.result.current)).toEqual([PAID_ROW]);
      hook.rerender({ query: undefined });
      await settle();
      expect(server.requests).toHaveLength(1);
      expect(hook.result.current.status).toBe('idle');
      expect(shown(hook.result.current)).toEqual([PAID_ROW]);
      expect(hook.result.current.getQuery()).toBeUndefined();
      await act(() => hook.result.current.execute());
      expect(server.requests).toHaveLength(1);
      expect(hook.result.current.status).toBe('idle');
    });

    it('while a request is in flight: aborts it and goes idle', async () => {
      const server = fakeServer(() => new Promise<Response>(() => {}));
      const hook = family.render(server, { query: paidQuery });
      await waitFor(() => expect(server.requests).toHaveLength(1));
      expect(hook.result.current.status).toBe('loading');
      hook.rerender({ query: undefined });
      await settle();
      expect(server.requests[0].signal?.aborted).toBe(true);
      expect(server.requests).toHaveLength(1);
      expect(hook.result.current.status).toBe('idle');
    });

    it('a query given again runs it', async () => {
      const server = rowServer();
      const hook = family.render(server, { query: paidQuery });
      await waitFor(() => expect(hook.result.current.status).toBe('success'));
      hook.rerender({ query: undefined });
      await settle();
      hook.rerender({ query: shippedQuery });
      await waitFor(() => expect(server.requests).toHaveLength(2));
      expect(server.requests[1].body).toEqual({
        ...(wire(shippedQuery) as object),
        kind: 'list',
      });
      await waitFor(() => expect(hook.result.current.status).toBe('success'));
    });

    it('with autoExecute off: goes idle and sends nothing', async () => {
      const server = rowServer();
      const hook = family.render(server, {
        query: paidQuery,
        autoExecute: false,
      });
      await act(() => hook.result.current.execute());
      expect(hook.result.current.status).toBe('success');
      hook.rerender({ query: undefined, autoExecute: false });
      await settle();
      expect(server.requests).toHaveLength(1);
      expect(hook.result.current.status).toBe('idle');
      expect(shown(hook.result.current)).toEqual([PAID_ROW]);
    });
  });

  describe('requestOptions, compared by content', () => {
    function tenants(server: FakeServer) {
      return server.requests.map(request => request.headers.get('X-Tenant'));
    }

    it('other content runs it again with the new ones', async () => {
      const server = listServer();
      const hook = family.render(server, {
        query: paidQuery,
        requestOptions: { headers: { 'X-Tenant': 't1' } },
      });
      await waitFor(() => expect(hook.result.current.status).toBe('success'));
      hook.rerender({
        query: paidQuery,
        requestOptions: { headers: { 'X-Tenant': 't2' } },
      });
      // D353 changed this (V3): was 1 request until the next execute().
      await waitFor(() => expect(server.requests).toHaveLength(2));
      expect(tenants(server)).toEqual(['t1', 't2']);
      await settle();
      expect(server.requests).toHaveLength(2);
    });

    it('a new object with the same content does not run it again', async () => {
      const server = listServer();
      const hook = family.render(server, {
        query: paidQuery,
        requestOptions: { headers: { 'X-Tenant': 't1' } },
      });
      await waitFor(() => expect(hook.result.current.status).toBe('success'));
      hook.rerender({
        query: paidQuery,
        requestOptions: { headers: { 'X-Tenant': 't1' } },
      });
      await settle();
      expect(server.requests).toHaveLength(1);
    });

    it('a change while a request is in flight aborts it', async () => {
      const server = fakeServer(() => new Promise<Response>(() => {}));
      const hook = family.render(server, {
        query: paidQuery,
        requestOptions: { headers: { 'X-Tenant': 't1' } },
      });
      await waitFor(() => expect(server.requests).toHaveLength(1));
      hook.rerender({
        query: paidQuery,
        requestOptions: { headers: { 'X-Tenant': 't2' } },
      });
      await waitFor(() => expect(server.requests).toHaveLength(2));
      expect(server.requests[0].signal?.aborted).toBe(true);
      expect(tenants(server)).toEqual(['t1', 't2']);
      expect(hook.result.current.status).toBe('loading');
    });
  });

  describe('autoExecute', () => {
    it('turning it on runs the query; turning it off again does not', async () => {
      const server = listServer();
      const hook = family.render(server, {
        query: paidQuery,
        autoExecute: false,
      });
      await settle();
      expect(server.requests).toHaveLength(0);
      hook.rerender({ query: paidQuery, autoExecute: true });
      await waitFor(() => expect(server.requests).toHaveLength(1));
      hook.rerender({ query: paidQuery, autoExecute: false });
      await settle();
      expect(server.requests).toHaveLength(1);
    });
  });
});

describe('manual setQuery invalidates in-flight runs when autoExecute is false', () => {
  it('invalidates an in-flight count query so a late response for query A never succeeds as query B', async () => {
    let resolveFirst!: (response: Response) => void;
    const server = fakeServer(
      () =>
        new Promise<Response>(resolve => {
          resolveFirst = resolve;
        }),
    );
    const client = new QueryModelClient<unknown>('/shop/order/snapshot/query', {
      fetcher: server.fetcher,
    });
    const queryA: CountQuery = { filter: filter.eq('state.status', 'PAID') };
    const queryB: CountQuery = { filter: filter.eq('state.status', 'SHIPPED') };
    const successes: number[] = [];

    const { result } = renderHook(() =>
      useCountQuery({
        initialQuery: queryA,
        autoExecute: false,
        execute: (q, options) => client.count(q, options),
        onSuccess: value => {
          successes.push(value.count);
        },
      }),
    );

    act(() => {
      void result.current.execute();
    });
    await waitFor(() => expect(server.requests).toHaveLength(1));
    expect(result.current.status).toBe('loading');

    // Change query manually before query A finishes.
    act(() => {
      result.current.setQuery(queryB);
    });
    expect(result.current.getQuery()).toEqual(queryB);
    expect(server.requests[0].signal?.aborted).toBe(true);
    expect(result.current.status).toBe('idle');

    // Even if query A's response resolves late, it must never land as query B's result.
    resolveFirst(json({ count: 42, exact: true }));
    await settle();
    expect(result.current.status).toBe('idle');
    expect(result.current.result).toBeUndefined();
    expect(successes).toEqual([]);
  });

  it('invalidates an in-flight paged query so a late response for query A never succeeds as query B', async () => {
    let resolveFirst!: (response: Response) => void;
    const server = fakeServer(
      () =>
        new Promise<Response>(resolve => {
          resolveFirst = resolve;
        }),
    );
    const client = new QueryModelClient<unknown>('/shop/order/snapshot/query', {
      fetcher: server.fetcher,
    });
    const queryA: PagedQuery = pagedQuery({
      filter: filter.eq('state.status', 'PAID'),
    });
    const queryB: PagedQuery = pagedQuery({
      filter: filter.eq('state.status', 'SHIPPED'),
    });
    const successes: unknown[] = [];

    const { result } = renderHook(() =>
      usePagedQuery<unknown>({
        initialQuery: queryA,
        autoExecute: false,
        execute: (q, options) => client.paged(q, options),
        onSuccess: page => {
          successes.push(page);
        },
      }),
    );

    act(() => {
      void result.current.execute();
    });
    await waitFor(() => expect(server.requests).toHaveLength(1));
    expect(result.current.status).toBe('loading');

    act(() => {
      result.current.setQuery(queryB);
    });
    expect(result.current.getQuery()).toEqual(queryB);
    expect(server.requests[0].signal?.aborted).toBe(true);
    expect(result.current.status).toBe('idle');

    resolveFirst(json({ total: 1, exact: true, list: [PAID_ROW] }));
    await settle();
    expect(result.current.status).toBe('idle');
    expect(result.current.result).toBeUndefined();
    expect(successes).toEqual([]);
  });

  it('preserves settled success and error states when setQuery runs inside sync or async callbacks', async () => {
    const queryA: PagedQuery = pagedQuery({
      filter: filter.eq('state.status', 'PAID'),
    });
    const queryB: PagedQuery = pagedQuery({
      filter: filter.eq('state.status', 'SHIPPED'),
    });
    let releaseSuccess!: () => void;
    const successGate = new Promise<void>(resolve => {
      releaseSuccess = resolve;
    });
    const okServer = fakeServer(() =>
      Promise.resolve(json({ total: 1, exact: true, list: [PAID_ROW] })),
    );
    const okClient = new QueryModelClient<unknown>(
      '/shop/order/snapshot/query',
      { fetcher: okServer.fetcher },
    );

    const okHook = renderHook(() =>
      usePagedQuery<unknown>({
        initialQuery: queryA,
        autoExecute: false,
        execute: (q, options) => okClient.paged(q, options),
        onSuccess: async () => {
          await successGate;
        },
      }),
    );

    act(() => {
      void okHook.result.current.execute();
    });
    await waitFor(() => expect(okHook.result.current.status).toBe('success'));
    act(() => {
      okHook.result.current.setQuery(queryB);
    });
    expect(okHook.result.current.status).toBe('success');
    expect(okHook.result.current.result?.total).toBe(1);
    releaseSuccess();
    await settle();
    expect(okHook.result.current.status).toBe('success');

    // Same for onError with a deferred promise.
    let releaseError!: () => void;
    const errorGate = new Promise<void>(resolve => {
      releaseError = resolve;
    });
    const errServer = fakeServer(() =>
      Promise.reject(new Error('backend down')),
    );
    const errClient = new QueryModelClient<unknown>(
      '/shop/order/snapshot/query',
      { fetcher: errServer.fetcher },
    );

    const errHook = renderHook(() =>
      usePagedQuery<unknown>({
        initialQuery: queryA,
        autoExecute: false,
        execute: (q, options) => errClient.paged(q, options),
        onError: async () => {
          await errorGate;
        },
      }),
    );

    act(() => {
      void errHook.result.current.execute();
    });
    await waitFor(() => expect(errHook.result.current.status).toBe('error'));
    act(() => {
      errHook.result.current.setQuery(queryB);
    });
    expect(errHook.result.current.status).toBe('error');
    expect(errHook.result.current.error).toBeDefined();
    releaseError();
    await settle();
    expect(errHook.result.current.status).toBe('error');
    expect(errHook.result.current.error).toBeDefined();
  });
});
