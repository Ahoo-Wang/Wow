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

import { StrictMode } from 'react';
import { act, renderHook, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandResultStatus,
  DatasetActionsClient,
  DatasetClient,
  FrameworkErrorCodes,
  type DatasetEntry,
  type ReferenceActions,
} from '@ahoo-wang/wow-client';
import {
  filter,
  QueryModels,
  QueryValueKind,
  QueryValueTypes,
  type QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { commandResultOf, snapshotOf } from '@ahoo-wang/wow-client/testing';
import {
  useDatasetActions,
  useDatasets,
  useQueryDescriptor,
} from '../src/index.js';
import { deferred, fakeServer, json, problem } from './support/fakeServer.js';

const ORDER_ENTRY: DatasetEntry = {
  name: 'shop.orders',
  context: 'shop',
  dataset: 'orders',
  title: 'Orders',
  path: '/api/datasets/ordering/wow/dataset/shop/orders/query',
  version: 'sha256:o1',
  tags: ['sales'],
  actionsPath: '/api/datasets/ordering/wow/dataset/shop/orders/actions',
};

const READONLY_ENTRY: DatasetEntry = {
  name: 'shop.summary',
  context: 'shop',
  dataset: 'summary',
  title: 'Summary',
  path: '/wow/dataset/shop/summary/query',
};

const ORDER_DESCRIPTOR = {
  model: QueryModels.DATASET,
  version: 'sha256:o1',
  timeZone: 'UTC',
  record: { identity: 'id', paging: ['list'], rootOperators: [] },
  limits: {
    maxListSize: 1000,
    defaultListSize: 100,
    maxPageSize: 200,
    maxPageWindow: 10000,
    maxFilterNodes: 64,
    maxFilterValues: 100,
    maxSortFields: 4,
    aggregation: {
      maxGroups: 32,
      maxMetrics: 64,
      maxElements: 5,
      maxLimit: 10000,
      maxExpressionDepth: 8,
      maxExpressionNodes: 256,
    },
  },
  analysis: {
    metrics: ['count'],
    approximate: [],
    expressions: false,
    having: { metrics: [] },
    sort: { groups: true, metrics: false },
    dense: false,
    dateUnits: [],
    dateParts: [],
    dateDiffUnits: [],
  },
  fields: [
    {
      path: 'id',
      types: [QueryValueTypes.STRING],
      kind: QueryValueKind.SCALAR,
      nullable: false,
      project: true,
      filter: { operators: [] },
      sort: { paged: true, cursor: false },
      aliases: [],
    },
    {
      path: 'amount',
      types: [QueryValueTypes.DECIMAL],
      exactNumber: true,
      kind: QueryValueKind.SCALAR,
      nullable: false,
      project: true,
      filter: { operators: [] },
      sort: { paged: true, cursor: false },
      aliases: [],
    },
  ],
  elements: [],
  dynamic: [],
  constraints: [],
} as QueryModelDescriptor;

const ORDER_ACTIONS: ReferenceActions = {
  dataset: 'shop.orders',
  fields: [
    {
      field: 'order_id',
      label: 'Order',
      context: 'shop',
      aggregate: 'order',
      statePreview: true,
      commands: [{ name: 'ShipOrder', inputs: [] }],
    },
  ],
};

const lastRequest = (server: {
  requests: { url: string; path: string; headers: Headers }[];
}) => server.requests[server.requests.length - 1];

afterEach(() => vi.unstubAllGlobals());

describe('useDatasets', () => {
  it('loads datasets with tag filter, supports ETag 304 reload, and survives StrictMode', async () => {
    const server = fakeServer(request => {
      if (request.headers.get('If-None-Match') === '"list-v1"') {
        return new Response(null, {
          status: 304,
          headers: { ETag: '"list-v1"' },
        });
      }
      return new Response(JSON.stringify({ datasets: [ORDER_ENTRY] }), {
        status: 200,
        headers: {
          'Content-Type': 'application/json',
          ETag: '"list-v1"',
        },
      });
    });
    const client = new DatasetClient({ fetcher: server.fetcher });

    const { result, rerender } = renderHook(
      ({ tag }: { tag?: string }) => useDatasets(client, { tag }),
      {
        initialProps: { tag: 'sales' as string | undefined },
        wrapper: StrictMode,
      },
    );

    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.datasets).toEqual([ORDER_ENTRY]);
    expect(result.current.version).toBe('list-v1');
    expect(result.current.error).toBeUndefined();

    await act(async () => {
      await result.current.reload();
    });
    expect(result.current.datasets).toEqual([ORDER_ENTRY]);
    expect(lastRequest(server)?.headers.get('If-None-Match')).toBe('"list-v1"');

    // Changing tag resets ETag so the new tag is fetched fresh.
    rerender({ tag: 'crm' });
    await waitFor(() => expect(lastRequest(server)?.url).toContain('?tag=crm'));
    expect(lastRequest(server)?.headers.get('If-None-Match')).toBeNull();
  });

  it('skips fetch when client is null or enabled is false and reports WowProblemError on failure', async () => {
    const server = fakeServer(() =>
      problem(FrameworkErrorCodes.AUTH_FORBIDDEN, 'Denied', 403),
    );
    const client = new DatasetClient({ fetcher: server.fetcher });

    const disabled = renderHook(() => useDatasets(client, { enabled: false }));
    expect(disabled.result.current.loading).toBe(false);
    expect(disabled.result.current.datasets).toEqual([]);
    expect(server.requests).toHaveLength(0);

    const nullClient = renderHook(() => useDatasets(null));
    expect(nullClient.result.current.loading).toBe(false);
    expect(server.requests).toHaveLength(0);

    const failed = renderHook(() => useDatasets(client));
    await waitFor(() => expect(failed.result.current.loading).toBe(false));
    expect(failed.result.current.error).toBeInstanceOf(Error);
    expect(failed.result.current.problem?.code).toBe(
      FrameworkErrorCodes.AUTH_FORBIDDEN,
    );
  });

  it('handles requestOptions changes, enabled toggling, network errors, and unmount cancellation cleanly', async () => {
    const slow = deferred<Response>();
    let step = 0;
    const server = fakeServer(() => {
      step += 1;
      if (step === 1) {
        return new Response(JSON.stringify({ datasets: [ORDER_ENTRY] }), {
          status: 200,
          headers: { 'Content-Type': 'application/json', ETag: '"sp1-v1"' },
        });
      }
      if (step === 2) throw new TypeError('network down');
      return slow.promise;
    });
    const client = new DatasetClient({ fetcher: server.fetcher });

    const { result, rerender, unmount } = renderHook(
      ({ enabled, space }: { enabled: boolean; space: string }) =>
        useDatasets(client, { enabled, requestOptions: { space } }),
      { initialProps: { enabled: true, space: 'sp-1' } },
    );

    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.datasets).toEqual([ORDER_ENTRY]);
    expect(server.requests[0]!.headers.get('Wow-Space')).toBe('sp-1');

    // Changing requestOptions triggers a new fetch without reusing the prior option set's ETag (#9889).
    rerender({ enabled: true, space: 'sp-2' });
    await waitFor(() => expect(result.current.error).toBeInstanceOf(Error));
    expect(result.current.problem).toBeUndefined();
    expect(server.requests[1]!.headers.get('Wow-Space')).toBe('sp-2');
    expect(server.requests[1]!.headers.get('If-None-Match')).toBeNull();

    // Re-rendering with identical requestOptions content hits content-stability without refetching.
    rerender({ enabled: true, space: 'sp-2' });
    expect(server.requests).toHaveLength(2);

    // Toggling enabled off while in flight stops loading while keeping last datasets.
    rerender({ enabled: true, space: 'sp-3' });
    await waitFor(() => expect(server.requests).toHaveLength(3));
    rerender({ enabled: false, space: 'sp-3' });
    expect(result.current.loading).toBe(false);
    expect(result.current.datasets).toEqual([ORDER_ENTRY]);

    // Toggling enabled off again when already idle stays idle; late resolution after unmount is ignored.
    rerender({ enabled: false, space: 'sp-3' });
    expect(result.current.loading).toBe(false);
    unmount();
    slow.resolve(json({ datasets: [] }));
  });

  it('wraps non-Error rejections and drops late answers from a superseded client call', async () => {
    const late = deferred<{
      notModified: false;
      version: string;
      list: { datasets: DatasetEntry[] };
    }>();
    const customClient = {
      listTagged: vi
        .fn()
        .mockReturnValueOnce(late.promise)
        .mockRejectedValueOnce('string-failure'),
    } as unknown as DatasetClient;

    const { result, rerender } = renderHook(
      ({ tag }: { tag?: string }) => useDatasets(customClient, { tag }),
      { initialProps: { tag: 'a' as string | undefined } },
    );

    // Supersede the first in-flight call before it settles, then resolve it late.
    rerender({ tag: 'b' });
    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.error).toBeInstanceOf(Error);
    expect(result.current.error?.message).toBe('string-failure');

    await act(async () => {
      late.resolve({
        notModified: false,
        version: 'stale',
        list: { datasets: [ORDER_ENTRY] },
      });
      await Promise.resolve();
    });
    // Late stale response must not overwrite the current state.
    expect(result.current.datasets).toEqual([]);

    // Unmounting while a rejection is settling via toWowProblemError drops the error cleanly.
    const lateReject = deferred<never>();
    const rejectClient = {
      listTagged: vi.fn().mockReturnValue(lateReject.promise),
    } as unknown as DatasetClient;
    const rejecting = renderHook(() => useDatasets(rejectClient));
    lateReject.reject({
      exchange: {
        response: new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.auth.forbidden',
            title: 'Forbidden',
            status: 403,
            code: 'wow.auth.forbidden',
          }),
          {
            status: 403,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        ),
      },
    });
    rejecting.unmount();
    await act(async () => {
      await Promise.resolve();
    });
  });
});

describe('useQueryDescriptor', () => {
  it('loads descriptor, exposes readyClient with withDescriptor auto-applied, and handles 304 reload', async () => {
    const server = fakeServer(request => {
      if (request.method === 'POST') {
        return new Response(
          '{"list":[{"id":"o-1","amount":12.50}],"limited":false}',
          { status: 200, headers: { 'Content-Type': 'application/json' } },
        );
      }
      if (request.headers.get('If-None-Match') === '"sha256:o1"') {
        return new Response(null, {
          status: 304,
          headers: { ETag: '"sha256:o1"' },
        });
      }
      return new Response(JSON.stringify(ORDER_DESCRIPTOR), {
        status: 200,
        headers: {
          'Content-Type': 'application/json',
          ETag: '"sha256:o1"',
        },
      });
    });
    const datasetClient = new DatasetClient({ fetcher: server.fetcher });
    const queryClient = datasetClient.fromEntry<{ id: string; amount: string }>(
      ORDER_ENTRY,
    );

    const { result } = renderHook(() => useQueryDescriptor(queryClient));

    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.descriptor?.version).toBe('sha256:o1');
    expect(result.current.version).toBe('sha256:o1');
    expect(result.current.readyClient).toBeDefined();
    expect(result.current.readyClient?.readsNumberExactly('amount')).toBe(true);

    // Querying via readyClient preserves exact numbers with zero extra GET describe.
    const countBefore = server.requests.length;
    const rows = await result.current.readyClient!.list({
      filter: filter.matchAll(),
    });
    expect(rows.list).toEqual([{ id: 'o-1', amount: '12.50' }]);
    expect(server.requests.slice(countBefore).map(r => r.method)).toEqual([
      'POST',
    ]);

    await act(async () => {
      await result.current.reload();
    });
    expect(lastRequest(server)?.headers.get('If-None-Match')).toBe(
      '"sha256:o1"',
    );
    expect(result.current.descriptor?.version).toBe('sha256:o1');
  });

  it('aborts in-flight descriptor fetch on client change and clears state when client becomes null', async () => {
    const firstResponse = deferred<Response>();
    let calls = 0;
    const server = fakeServer(() => {
      calls += 1;
      return calls === 1 ? firstResponse.promise : json(ORDER_DESCRIPTOR);
    });
    const datasets = new DatasetClient({ fetcher: server.fetcher });
    const first = datasets.fromEntry(READONLY_ENTRY);
    const second = datasets.fromEntry(ORDER_ENTRY);

    const { result, rerender } = renderHook(
      ({ client }: { client: typeof first | null }) =>
        useQueryDescriptor(client),
      { initialProps: { client: first as typeof first | null } },
    );

    await waitFor(() => expect(server.requests).toHaveLength(1));
    rerender({ client: second });
    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(server.requests[0]!.signal?.aborted).toBe(true);
    expect(result.current.readyClient?.path).toBe(ORDER_ENTRY.path);

    rerender({ client: null });
    expect(result.current.descriptor).toBeUndefined();
    expect(result.current.readyClient).toBeUndefined();
    expect(result.current.loading).toBe(false);

    // Works with enabled: false and handles descriptor without ETag header (falls back to descriptor.version).
    const disabled = renderHook(() =>
      useQueryDescriptor(second, { enabled: false }),
    );
    expect(disabled.result.current.loading).toBe(false);
    expect(disabled.result.current.readyClient).toBeUndefined();
    const noTag = renderHook(
      ({ enabled }: { enabled: boolean }) =>
        useQueryDescriptor(second, { enabled }),
      { initialProps: { enabled: true } },
    );
    await waitFor(() => expect(noTag.result.current.loading).toBe(false));
    expect(noTag.result.current.version).toBe('sha256:o1');
    // Re-rendering with unchanged client and descriptor keeps the memoized readyClient.
    const keptReady = noTag.result.current.readyClient;
    noTag.rerender({ enabled: true });
    expect(noTag.result.current.readyClient).toBe(keptReady);
  });
});

describe('useDatasetActions', () => {
  it('skips fetch cleanly with ZERO HTTP requests when entry or actionsPath is absent', async () => {
    const server = fakeServer(() =>
      problem(FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND, 'Not Found', 404),
    );
    const actionsClient = new DatasetActionsClient({ fetcher: server.fetcher });

    const withoutPath = renderHook(() =>
      useDatasetActions(actionsClient, READONLY_ENTRY),
    );
    expect(withoutPath.result.current.loading).toBe(false);
    expect(withoutPath.result.current.actions).toBeUndefined();
    expect(withoutPath.result.current.error).toBeUndefined();

    // reload() is a clean no-op with zero 404 probing.
    await act(async () => {
      await withoutPath.result.current.reload();
    });
    expect(server.requests).toHaveLength(0);

    await expect(
      withoutPath.result.current.send('order_id', 'ShipOrder', {
        target: { id: 'o-1' },
      }),
    ).rejects.toThrow(TypeError);
    await expect(
      withoutPath.result.current.readState('order_id', { id: 'o-1' }),
    ).rejects.toThrow(TypeError);
    expect(server.requests).toHaveLength(0);

    const withoutEntry = renderHook(() =>
      useDatasetActions(actionsClient, undefined),
    );
    expect(withoutEntry.result.current.loading).toBe(false);
    expect(server.requests).toHaveLength(0);
  });

  it('discovers actions, sends commands, reads relative state preview, and clears when actionsPath disappears', async () => {
    const cmdResult = commandResultOf(
      { type: { context: 'shop', name: 'order' }, tenantId: 't-1', id: 'o-1' },
      { status: CommandResultStatus.SUCCEEDED, version: 2 },
    );
    const snap = snapshotOf(
      { type: { context: 'shop', name: 'order' }, tenantId: 't-1', id: 'o-1' },
      { status: 'SHIPPED' },
      { version: 2 },
    );
    const server = fakeServer(request => {
      if (request.method === 'POST') return json(cmdResult);
      if (request.path.endsWith('/state')) return json(snap);
      if (request.headers.get('If-None-Match') === '"act-1"') {
        return new Response(null, {
          status: 304,
          headers: { ETag: '"act-1"' },
        });
      }
      return new Response(JSON.stringify(ORDER_ACTIONS), {
        status: 200,
        headers: { 'Content-Type': 'application/json', ETag: '"act-1"' },
      });
    });
    const actionsClient = new DatasetActionsClient({ fetcher: server.fetcher });

    const { result, rerender } = renderHook(
      ({ entry }: { entry: DatasetEntry | undefined }) =>
        useDatasetActions(actionsClient, entry),
      { initialProps: { entry: ORDER_ENTRY as DatasetEntry | undefined } },
    );

    await waitFor(() => expect(result.current.loading).toBe(false));
    expect(result.current.actions).toEqual(ORDER_ACTIONS);
    expect(result.current.version).toBe('act-1');

    const sent = await result.current.send('order_id', 'ShipOrder', {
      target: { id: 'o-1', tenantId: 't-1' },
      body: {},
    });
    expect(sent).toEqual(cmdResult);
    expect(lastRequest(server)?.path).toBe(
      `${ORDER_ENTRY.actionsPath}/order_id/ShipOrder`,
    );

    const state = await result.current.readState<{ status: string }>(
      'order_id',
      { id: 'o-1', tenantId: 't-1' },
    );
    expect(state).toEqual(snap);
    expect(lastRequest(server)?.url).toContain(
      `${ORDER_ENTRY.actionsPath}/order_id/state?id=o-1&tenantId=t-1`,
    );

    await act(async () => {
      await result.current.reload();
    });
    expect(lastRequest(server)?.headers.get('If-None-Match')).toBe('"act-1"');

    // Switching to an entry without actionsPath clears actions with zero fetch.
    const countBeforeClear = server.requests.length;
    rerender({ entry: READONLY_ENTRY });
    expect(result.current.actions).toBeUndefined();
    expect(result.current.loading).toBe(false);
    expect(server.requests).toHaveLength(countBeforeClear);

    // Accepts a direct actionsPath string and surfaces discovery errors cleanly.
    const byString = renderHook(() =>
      useDatasetActions(actionsClient, ORDER_ENTRY.actionsPath!),
    );
    await waitFor(() => expect(byString.result.current.loading).toBe(false));
    expect(byString.result.current.actions).toEqual(ORDER_ACTIONS);

    server.handle(() =>
      problem(FrameworkErrorCodes.AUTH_FORBIDDEN, 'Forbidden', 403),
    );
    const failed = renderHook(
      ({ enabled }: { enabled: boolean }) =>
        useDatasetActions(actionsClient, ORDER_ENTRY, { enabled }),
      { initialProps: { enabled: true } },
    );
    await waitFor(() => expect(failed.result.current.loading).toBe(false));
    expect(failed.result.current.problem?.code).toBe(
      FrameworkErrorCodes.AUTH_FORBIDDEN,
    );
    failed.rerender({ enabled: false });
    expect(failed.result.current.loading).toBe(false);
  });
});
