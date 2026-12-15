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

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandResultStatus,
  DatasetActionsClient,
  FrameworkErrorCodes,
  Hop,
  requestIdOf,
  WaitPlan,
  WowHeaders,
  WowProblemError,
  type DatasetEntry,
  type ReferenceActions,
  type ReferenceActionsResult,
} from '../src/index.js';
import { commandResultOf, snapshotOf } from '../src/testing.js';
import {
  BASE_URL,
  jsonResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub.js';
import { problemResponse } from './fixtures/clients.js';

const clientOpts = () => ({ fetcher: testFetcher() });

const SAMPLE_ACTIONS: ReferenceActions = {
  dataset: 'shop.orders',
  fields: [
    {
      field: 'order_id',
      label: 'Order',
      context: 'shop',
      aggregate: 'order',
      tenantField: 'tenant_id',
      statePreview: true,
      commands: [
        {
          name: 'ShipOrder',
          description: 'Mark order shipped',
          inputs: [
            {
              name: 'trackingNo',
              type: 'string',
              required: true,
            },
            {
              name: 'shippingFee',
              type: 'number',
              required: false,
              format: 'decimal',
            },
          ],
        },
      ],
    },
  ],
};

const FEDERATED_ENTRY: DatasetEntry = {
  name: 'shop.orders',
  context: 'shop',
  dataset: 'orders',
  path: '/api/datasets/ordering/wow/dataset/shop/orders/query',
  actionsPath: '/api/datasets/ordering/wow/dataset/shop/orders/actions',
};

afterEach(() => vi.unstubAllGlobals());

describe('DatasetActionsClient', () => {
  it('lists reference actions with ETag/304 negotiation and preserves federated BFF prefix', async () => {
    const { requests } = stubFetch(request => {
      if (request.headers.get('If-None-Match') === '"act-v1"') {
        return new Response(null, {
          status: 304,
          headers: { ETag: '"act-v1"' },
        });
      }
      return new Response(JSON.stringify(SAMPLE_ACTIONS), {
        status: 200,
        headers: {
          'Content-Type': 'application/json',
          ETag: '"act-v1"',
        },
      });
    });

    const actionsClient = new DatasetActionsClient(clientOpts());
    const first: ReferenceActionsResult =
      await actionsClient.list(FEDERATED_ENTRY);
    expect(first).toEqual({
      notModified: false,
      version: 'act-v1',
      actions: SAMPLE_ACTIONS,
    });
    expect(
      first.notModified ? undefined : first.actions.fields[0]?.statePreview,
    ).toBe(true);

    const cached = await actionsClient.list(
      `${FEDERATED_ENTRY.actionsPath}/`,
      'act-v1',
    );
    expect(cached).toEqual({ notModified: true, version: 'act-v1' });

    expect(requests.map(r => [r.method, r.url])).toEqual([
      ['GET', `${BASE_URL}${FEDERATED_ENTRY.actionsPath}`],
      ['GET', `${BASE_URL}${FEDERATED_ENTRY.actionsPath}`],
    ]);
    expect(requests[1]!.headers.get(WowHeaders.IF_NONE_MATCH)).toBe('"act-v1"');

    // Responses without ETag omit version on 200 and fall back cleanly on 304.
    stubFetch(() => jsonResponse(SAMPLE_ACTIONS));
    expect(await actionsClient.list(FEDERATED_ENTRY)).toEqual({
      notModified: false,
      actions: SAMPLE_ACTIONS,
    });
    stubFetch(() => new Response(null, { status: 304 }));
    expect(await actionsClient.list(FEDERATED_ENTRY, 'v2')).toEqual({
      notModified: true,
      version: 'v2',
    });
    expect(await actionsClient.list(FEDERATED_ENTRY)).toEqual({
      notModified: true,
      version: '',
    });
  });

  it('refuses missing or blank actionsPath before sending any HTTP request', async () => {
    const { requests } = stubFetch(() => jsonResponse(SAMPLE_ACTIONS));
    const actionsClient = new DatasetActionsClient(clientOpts());

    await expect(
      actionsClient.list({ actionsPath: undefined }),
    ).rejects.toThrow(TypeError);
    await expect(actionsClient.list('   ')).rejects.toThrow(TypeError);
    await expect(
      actionsClient.send({ actionsPath: undefined }, 'order_id', 'ShipOrder', {
        target: { id: 'o-1' },
      }),
    ).rejects.toThrow(TypeError);
    await expect(
      actionsClient.readState({ actionsPath: undefined }, 'order_id', {
        id: 'o-1',
      }),
    ).rejects.toThrow(TypeError);

    expect(requests).toHaveLength(0);
  });

  it('rejects invalid 2xx shape on list() with wow.query.failed', async () => {
    stubFetch(() => jsonResponse({ wrong: true }));
    await expect(
      new DatasetActionsClient(clientOpts()).list(FEDERATED_ENTRY),
    ).rejects.toMatchObject({
      status: 502,
      code: FrameworkErrorCodes.QUERY_FAILED,
    });
  });

  it('sends reference commands to POST {actionsPath}/{field}/{command} with target/body and forwarded headers', async () => {
    const commandResult = commandResultOf(
      {
        type: { context: 'shop', name: 'order' },
        tenantId: 't-1',
        id: 'ord-42',
      },
      { status: CommandResultStatus.SUCCEEDED, version: 3 },
    );
    const { requests } = stubFetch(() => jsonResponse(commandResult));

    const actionsClient = new DatasetActionsClient(clientOpts());
    const result = await actionsClient.send(
      FEDERATED_ENTRY,
      'order_id',
      'ShipOrder',
      {
        target: { id: 'ord-42', tenantId: 't-1' },
        body: { trackingNo: 'SF123', shippingFee: '19.50' },
      },
      {
        requestId: 'req-001',
        wait: WaitPlan.of(Hop.committed()).within(5000),
        expectedVersion: 2,
        textNumbers: { shippingFee: true },
        space: 'sp-1',
      },
    );

    expect(result).toEqual(commandResult);
    expect(requests).toHaveLength(1);
    const sent = requests[0]!;
    expect(sent.method).toBe('POST');
    expect(sent.url).toBe(
      `${BASE_URL}${FEDERATED_ENTRY.actionsPath}/order_id/ShipOrder`,
    );
    expect(sent.headers.get(WowHeaders.REQUEST_ID)).toBe('req-001');
    expect(sent.headers.get(WowHeaders.WAIT)).toBe('committed');
    expect(sent.headers.get(WowHeaders.WAIT_TIMEOUT)).toBe('5s');
    expect(sent.headers.get(WowHeaders.IF_MATCH)).toBe('"2"');
    expect(sent.headers.get(WowHeaders.SPACE)).toBe('sp-1');
    expect(sent.body).toEqual({
      target: { id: 'ord-42', tenantId: 't-1' },
      body: { trackingNo: 'SF123', shippingFee: 19.5 },
    });
    // Exact number written unquoted with trailing scale preserved.
    expect(sent.text).toContain('"shippingFee":19.50');
  });

  it('preserves owning service Problem and generated requestId on send() failure', async () => {
    const { requests } = stubFetch(() =>
      problemResponse(403, FrameworkErrorCodes.AUTH_FORBIDDEN),
    );
    const actionsClient = new DatasetActionsClient(clientOpts());

    const error = await actionsClient
      .send(FEDERATED_ENTRY, 'order_id', 'ShipOrder', {
        target: { id: 'ord-42' },
      })
      .catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(WowProblemError);
    expect((error as WowProblemError).status).toBe(403);
    expect((error as WowProblemError).code).toBe(
      FrameworkErrorCodes.AUTH_FORBIDDEN,
    );
    expect(requestIdOf(error)).toBe(
      requests[0]!.headers.get(WowHeaders.REQUEST_ID),
    );
    expect(requests[0]!.body).toEqual({
      target: { id: 'ord-42' },
      body: {},
    });

    // Also supports timeout alone (default plan: no Wow-Wait header, only Wow-Wait-Timeout).
    const okResult = commandResultOf(
      {
        type: { context: 'shop', name: 'order' },
        tenantId: 't-1',
        id: 'ord-42',
      },
      { status: CommandResultStatus.SUCCEEDED, version: 4 },
    );
    const timeoutStub = stubFetch(() => jsonResponse(okResult));
    await actionsClient.send(
      FEDERATED_ENTRY,
      'order_id',
      'ShipOrder',
      { target: { id: 'ord-42' } },
      { timeout: 1500 },
    );
    expect(timeoutStub.requests[0]!.headers.get(WowHeaders.WAIT)).toBeNull();
    expect(timeoutStub.requests[0]!.headers.get(WowHeaders.WAIT_TIMEOUT)).toBe(
      '1500ms',
    );
  });

  it('reads live state via relative subpath GET {actionsPath}/{field}/state?id=...&tenantId=... without absolute statePath', async () => {
    const snapshot = snapshotOf(
      {
        type: { context: 'shop', name: 'order' },
        tenantId: 't-9',
        id: 'ord/1',
      },
      { status: 'PAID', total: 120 },
      { version: 4 },
    );
    const { requests } = stubFetch(() => jsonResponse(snapshot));

    const actionsClient = new DatasetActionsClient(clientOpts());
    const readWithTenant = await actionsClient.readState<{
      status: string;
      total: number;
    }>(FEDERATED_ENTRY, 'order_id', { id: 'ord/1', tenantId: 't-9' });
    expect(readWithTenant).toEqual(snapshot);

    await actionsClient.readState(FEDERATED_ENTRY.actionsPath!, 'order_id', {
      id: 'ord-2',
    });

    expect(requests.map(r => [r.method, r.url])).toEqual([
      [
        'GET',
        `${BASE_URL}${FEDERATED_ENTRY.actionsPath}/order_id/state?id=ord%2F1&tenantId=t-9`,
      ],
      [
        'GET',
        `${BASE_URL}${FEDERATED_ENTRY.actionsPath}/order_id/state?id=ord-2`,
      ],
    ]);
  });

  it('rejects invalid path segments or empty target.id before sending', async () => {
    const { requests } = stubFetch(() => jsonResponse({}));
    const actionsClient = new DatasetActionsClient(clientOpts());

    await expect(
      actionsClient.send(FEDERATED_ENTRY, '..', 'ShipOrder', {
        target: { id: 'ord-1' },
      }),
    ).rejects.toThrow(TypeError);
    await expect(
      actionsClient.send(FEDERATED_ENTRY, 'order_id', '.', {
        target: { id: 'ord-1' },
      }),
    ).rejects.toThrow(TypeError);
    await expect(
      actionsClient.send(FEDERATED_ENTRY, 'order_id', 'ShipOrder', {
        target: { id: '' },
      }),
    ).rejects.toThrow(TypeError);
    await expect(
      actionsClient.readState(FEDERATED_ENTRY, '..', { id: 'ord-1' }),
    ).rejects.toThrow(TypeError);
    await expect(
      actionsClient.readState(FEDERATED_ENTRY, 'order_id', { id: '' }),
    ).rejects.toThrow(TypeError);

    expect(requests).toHaveLength(0);
  });
});
