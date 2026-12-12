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

import { Fetcher } from '@ahoo-wang/fetcher';
import { describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  CommandFailedError,
  CommandResultStatus,
  isCommandFailedError,
  QueryModelClient,
  type RoutingManifest,
  StateClient,
  WaitPlan,
} from '../src/index.js';
import * as errorsEntry from '../src/errors.js';
import { filter } from '../src/dsl.js';
import { commandResultOf } from '../src/testing.js';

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
  const fetcher = new Fetcher({
    baseURL: 'http://localhost',
    fetch: vi.fn(
      async () => new Response(JSON.stringify(body), { status: 200 }),
    ),
  });
  const spy = vi
    .spyOn(fetcher, 'fetch')
    .mockImplementation(async (_u, init) => {
      seenInits.push(init as Record<string, unknown> | undefined);
      return new Response(JSON.stringify(body), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      });
    });
  return { fetcher, spy, seenInits };
}

describe('per-call RequestOptions.attributes', () => {
  it('forwards plain-object attributes on QueryModelClient and StateClient without mutating input', async () => {
    const { fetcher, seenInits } = mockFetcher({ list: [], limited: false });
    const queries = new QueryModelClient('/shop/order/snapshot/query', {
      fetcher,
    });
    const attrs = { silent: true, traceTag: 'v1' };

    await queries.list({ filter: filter.matchAll() }, { attributes: attrs });

    expect(seenInits[0]?.attributes).toEqual({ silent: true, traceTag: 'v1' });
    expect(seenInits[0]?.attributes).not.toBe(attrs);

    const stateRes = mockFetcher({ id: 'order-1' });
    const states = new StateClient(ORDER_REF.type, {
      fetcher: stateRes.fetcher,
    });
    await states.get('order-1', { attributes: new Map([['silent', true]]) });
    expect(stateRes.seenInits[0]?.attributes).toBeInstanceOf(Map);
    expect(
      (stateRes.seenInits[0]?.attributes as Map<string, unknown>).get('silent'),
    ).toBe(true);
  });

  it('forwards per-call attributes on CommandClient.send and wait', async () => {
    const { fetcher, seenInits } = mockFetcher(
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

    expect(seenInits[0]?.attributes).toEqual({ skipErrorToast: true });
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
