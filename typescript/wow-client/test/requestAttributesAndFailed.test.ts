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

import { Fetcher, type FetchExchange } from '@ahoo-wang/fetcher';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  CommandFailedError,
  CommandResultStatus,
  isCommandFailedError,
  QueryModelClient,
  type RoutingManifest,
  StateClient,
  WaitPlan,
  WowProblemError,
} from '../src/index.js';
import * as errorsEntry from '../src/errors.js';
import { filter } from '../src/dsl.js';
import { commandResultOf } from '../src/testing.js';
import {
  BASE_URL,
  jsonResponse,
  sseResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub.js';

const MANIFEST: RoutingManifest = {
  format: 1,
  contexts: [
    {
      name: 'shop',
      aggregates: [
        {
          name: 'order',
          commands: [
            {
              name: 'CreateOrder',
              routes: [{ method: 'POST', path: '/shop/order/create' }],
            },
          ],
        },
      ],
    },
  ],
};

const ORDER_REF = {
  type: { context: 'shop', name: 'order' },
  id: 'order-1',
  tenantId: 't1',
};

function failedResult(withError = true) {
  const res = commandResultOf(ORDER_REF, {
    requestId: 'req-failed-1',
    commandId: 'cmd-1',
    status: CommandResultStatus.FAILED,
    ...(withError
      ? {
          error: {
            code: 'shop.order.boom',
            message: 'Downstream unavailable',
            violations: [
              { path: 'items', code: 'NotEmpty', message: 'must not be empty' },
            ],
          },
        }
      : { error: undefined }),
  });
  return withError ? res : { ...res, error: undefined };
}

function mockFetcher(body: unknown) {
  const seenInits: Array<Record<string, unknown> | undefined> = [];
  const seenOptions: Array<Record<string, unknown> | undefined> = [];
  const argCounts: number[] = [];
  const fetcher = new Fetcher({ baseURL: 'http://localhost' });
  const spy = vi
    .spyOn(fetcher, 'fetch')
    .mockImplementation(async function (_u, init, options) {
      argCounts.push(arguments.length);
      seenInits.push(init as Record<string, unknown> | undefined);
      seenOptions.push(options as Record<string, unknown> | undefined);
      return new Response(JSON.stringify(body), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
  return { fetcher, spy, seenInits, seenOptions, argCounts };
}

describe('per-call RequestOptions.attributes', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('passes attributes in fetcher.fetch 3rd arg (options), not 2nd arg (init), without mutating input', async () => {
    const { fetcher, seenInits, seenOptions, argCounts } = mockFetcher({
      list: [],
      limited: false,
    });
    const queries = new QueryModelClient('/shop/order/snapshot/query', {
      fetcher,
    });
    const attrs = { silent: true, traceTag: 'v1' };

    await queries.list({ filter: filter.matchAll() }, { attributes: attrs });

    expect(argCounts[0]).toBe(3);
    expect(seenInits[0]).not.toHaveProperty('attributes');
    expect(seenOptions[0]?.attributes).toEqual({
      silent: true,
      traceTag: 'v1',
    });
    expect(seenOptions[0]?.attributes).not.toBe(attrs);

    await queries.list({ filter: filter.matchAll() });
    expect(argCounts[1]).toBe(2);
    expect(seenOptions[1]).toBeUndefined();

    const stateRes = mockFetcher({ id: 'order-1' });
    const states = new StateClient(ORDER_REF.type, {
      fetcher: stateRes.fetcher,
    });
    const attrMap = new Map<string, unknown>([['silent', true]]);
    await states.get('order-1', { attributes: attrMap });
    expect(stateRes.argCounts[0]).toBe(3);
    expect(stateRes.seenInits[0]).not.toHaveProperty('attributes');
    expect(stateRes.seenOptions[0]?.attributes).toBeInstanceOf(Map);
    expect(stateRes.seenOptions[0]?.attributes).not.toBe(attrMap);
    expect(
      (stateRes.seenOptions[0]?.attributes as Map<string, unknown>).get(
        'silent',
      ),
    ).toBe(true);
  });

  it('forwards per-call attributes on CommandClient.wait via fetcher.fetch options', async () => {
    const { fetcher, seenInits, seenOptions, argCounts } = mockFetcher(
      commandResultOf(ORDER_REF, {
        requestId: 'req-ok',
        commandId: 'cmd-ok',
        status: CommandResultStatus.SUCCEEDED,
      }),
    );
    const commands = new CommandClient({ fetcher }, { manifest: MANIFEST });

    await commands.wait({
      command: 'shop.order.CreateOrder',
      body: {},
      wait: WaitPlan.COMMITTED,
      attributes: { skipErrorToast: true },
    });

    expect(argCounts[0]).toBe(3);
    expect(seenInits[0]).not.toHaveProperty('attributes');
    expect(seenOptions[0]?.attributes).toEqual({ skipErrorToast: true });
  });

  it('populates real FetchExchange.attributes in request and error interceptors for CommandClient (send, wait, stream)', async () => {
    const okResult = commandResultOf(ORDER_REF, {
      requestId: 'req-real-ok',
      commandId: 'cmd-real-ok',
      status: CommandResultStatus.SUCCEEDED,
    });
    const { fetchMock, requests } = stubFetch(req => {
      if (req.headers.get('X-Trigger-Error') === 'true') {
        return new Response(
          JSON.stringify({
            type: 'urn:wow:error:test.conflict',
            title: 'Conflict',
            status: 409,
            code: 'test.conflict',
          }),
          {
            status: 409,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        );
      }
      if (req.headers.get('Accept') === 'text/event-stream') {
        return sseResponse(
          `event:committed\ndata:${JSON.stringify(okResult)}\n\nevent:end\ndata:{"reason":"complete"}\n\n`,
        );
      }
      return jsonResponse(okResult);
    });

    const seenRequestAttrs: Array<Map<string, unknown>> = [];
    const seenErrorAttrs: Array<Map<string, unknown>> = [];
    const fetcher = testFetcher();
    fetcher.interceptors.request.use({
      name: 'capture-request-attrs',
      order: 0,
      intercept(exchange: FetchExchange) {
        seenRequestAttrs.push(new Map(exchange.attributes));
      },
    });
    fetcher.interceptors.error.use({
      name: 'capture-error-attrs',
      order: 100,
      intercept(exchange: FetchExchange) {
        seenErrorAttrs.push(new Map(exchange.attributes));
      },
    });

    const commands = new CommandClient({ fetcher }, { manifest: MANIFEST });

    // Error interceptor sees attributes on CommandClient.send (#9231 repro)
    const sendErr = await commands
      .send({
        command: 'shop.order.CreateOrder',
        body: { sku: 'book-1' },
        headers: { 'X-Trigger-Error': 'true', 'X-Trace': 'trace-1' },
        attributes: { 'app.error-silent': true, retries: 0 },
      })
      .catch(error => error);
    expect(sendErr).toBeInstanceOf(WowProblemError);
    expect(seenErrorAttrs).toHaveLength(1);
    expect(seenErrorAttrs[0]?.get('app.error-silent')).toBe(true);
    expect(seenErrorAttrs[0]?.get('retries')).toBe(0);
    expect(requests[0]?.method).toBe('POST');
    expect(requests[0]?.headers.get('X-Trace')).toBe('trace-1');
    expect(requests[0]?.body).toEqual({ sku: 'book-1' });
    expect(fetchMock.mock.calls[0]?.[1]).not.toHaveProperty('attributes');

    // Request interceptor sees Map attributes on CommandClient.wait
    const waitAttrs = new Map<string, unknown>([
      ['app.error-silent', false],
      ['trace.id', 'tr-wait'],
    ]);
    const waited = await commands.wait({
      command: 'shop.order.CreateOrder',
      body: { sku: 'book-2' },
      wait: WaitPlan.COMMITTED,
      headers: { 'X-Trace': 'trace-2' },
      attributes: waitAttrs,
    });
    expect(waited.status).toBe(CommandResultStatus.SUCCEEDED);
    expect(seenRequestAttrs[1]?.get('app.error-silent')).toBe(false);
    expect(seenRequestAttrs[1]?.get('trace.id')).toBe('tr-wait');
    expect(requests[1]?.method).toBe('POST');
    expect(requests[1]?.headers.get('X-Trace')).toBe('trace-2');
    expect(requests[1]?.body).toEqual({ sku: 'book-2' });
    expect(fetchMock.mock.calls[1]?.[1]).not.toHaveProperty('attributes');

    // Request interceptor sees Record attributes on CommandClient.stream
    const stream = await commands.stream({
      command: 'shop.order.CreateOrder',
      body: { sku: 'book-3' },
      attributes: { 'stream.tag': 's1' },
    });
    const events: unknown[] = [];
    for await (const event of stream) {
      events.push(event);
    }
    expect(events).toHaveLength(1);
    expect(seenRequestAttrs[2]?.get('stream.tag')).toBe('s1');
    expect(fetchMock.mock.calls[2]?.[1]).not.toHaveProperty('attributes');
  });

  it('populates real FetchExchange.attributes for QueryModelClient and StateClient with Record and Map while preserving headers, signal, and timeout', async () => {
    const { fetchMock, requests } = stubFetch(req => {
      if (req.signal?.aborted) {
        return Promise.reject(req.signal.reason);
      }
      if (req.url.endsWith('/shop/order/snapshot/query')) {
        return jsonResponse({ list: [], limited: false });
      }
      return jsonResponse({
        aggregateId: 'order-1',
        tenantId: 't1',
        version: 1,
        state: { id: 'order-1' },
      });
    });

    const seen: Array<Map<string, unknown>> = [];
    const seenTimeouts: Array<number | undefined> = [];
    const fetcher = new Fetcher({
      baseURL: BASE_URL,
      headers: {},
      timeout: 5000,
    });
    fetcher.interceptors.request.use({
      name: 'capture-attrs-and-timeout',
      order: 0,
      intercept(exchange: FetchExchange) {
        seen.push(new Map(exchange.attributes));
        seenTimeouts.push(exchange.request.timeout);
      },
    });

    const queries = new QueryModelClient('/shop/order/snapshot/query', {
      fetcher,
    });
    const controller = new AbortController();
    const recordInput = { 'app.error-silent': true, source: 'query' };
    await queries.list(
      { filter: filter.matchAll() },
      {
        headers: { 'X-Custom': 'q1' },
        signal: controller.signal,
        attributes: recordInput,
      },
    );
    expect(seen[0]?.get('app.error-silent')).toBe(true);
    expect(seen[0]?.get('source')).toBe('query');
    expect(seenTimeouts[0]).toBe(5000);
    expect(requests[0]?.method).toBe('POST');
    expect(requests[0]?.headers.get('X-Custom')).toBe('q1');
    expect(requests[0]?.signal).toBeDefined();
    expect(fetchMock.mock.calls[0]?.[1]).not.toHaveProperty('attributes');

    const states = new StateClient(ORDER_REF.type, { fetcher });
    const mapInput = new Map<string, unknown>([
      ['app.error-silent', true],
      ['source', 'state'],
    ]);
    await states.get('order-1', {
      headers: { 'X-Custom': 's1' },
      attributes: mapInput,
    });
    expect(seen[1]?.get('app.error-silent')).toBe(true);
    expect(seen[1]?.get('source')).toBe('state');
    expect(seenTimeouts[1]).toBe(5000);
    expect(requests[1]?.method).toBe('GET');
    expect(requests[1]?.headers.get('X-Custom')).toBe('s1');
    expect(fetchMock.mock.calls[1]?.[1]).not.toHaveProperty('attributes');

    // Aborted signal still aborts when attributes are also passed
    const abortedController = new AbortController();
    const abortReason = new Error('cancelled by caller');
    abortedController.abort(abortReason);
    await expect(
      states.get('order-1', {
        signal: abortedController.signal,
        attributes: { 'app.error-silent': true },
      }),
    ).rejects.toBeDefined();
  });
});

describe('CommandFailedError and throwOnFailed', () => {
  it('re-exports the same CommandFailedError and isCommandFailedError from ./errors', () => {
    expect(errorsEntry.CommandFailedError).toBe(CommandFailedError);
    expect(errorsEntry.isCommandFailedError).toBe(isCommandFailedError);
  });

  it('resolves FAILED results by default and rejects with CommandFailedError when throwOnFailed is true', async () => {
    const payload = failedResult(true);
    const { fetcher } = mockFetcher(payload);
    const commands = new CommandClient({ fetcher }, { manifest: MANIFEST });

    const resolved = await commands.wait({
      command: 'shop.order.CreateOrder',
      body: {},
    });
    expect(resolved.status).toBe(CommandResultStatus.FAILED);

    await expect(
      commands.wait({
        command: 'shop.order.CreateOrder',
        body: {},
        requestId: 'req-failed-1',
        throwOnFailed: true,
      }),
    ).rejects.toSatisfy((err: unknown) => {
      expect(isCommandFailedError(err)).toBe(true);
      if (!isCommandFailedError(err)) return false;
      expect(err.code).toBe('shop.order.boom');
      expect(err.requestId).toBe('req-failed-1');
      expect(err.violations).toHaveLength(1);
      expect(err.message).toContain('shop.order/order-1 failed the command');
      return true;
    });
  });

  it('handles FAILED results without an error object and rejects non-failed status in constructor', () => {
    const noErr = new CommandFailedError(failedResult(false) as never);
    expect(noErr.code).toBe('wow.command.failed');
    expect(noErr.error).toBeUndefined();
    expect(noErr.violations).toEqual([]);
    expect(noErr.message).toBe('shop.order/order-1 failed the command.');

    expect(
      () =>
        new CommandFailedError({
          ...failedResult(true),
          status: CommandResultStatus.SUCCEEDED,
        } as never),
    ).toThrow(TypeError);
  });
});
