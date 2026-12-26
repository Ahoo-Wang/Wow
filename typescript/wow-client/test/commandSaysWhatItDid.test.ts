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

/** A call says what it did: a command failed or refused before sending, a read of pages what it read. */

import { afterEach, describe, expect, it, vi } from 'vitest';
import { filter } from '../src/dsl.js';
import {
  CommandClient,
  CommandResultStatus,
  isCommandFailedError,
  isWowProblemError,
  isWowRequestError,
  SnapshotQueryClient,
  type RoutingManifest,
} from '../src/index.js';
import { commandResultOf } from '../src/testing.js';
import { readAllPages } from '../src/readAllPages.js';
import { stubFetch, testFetcher } from './fixtures/fetchStub.js';
import { problemResponse } from './fixtures/clients.js';

afterEach(() => vi.unstubAllGlobals());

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

const FAILED = commandResultOf(
  { type: { context: 'shop', name: 'order' }, id: 'order-1', tenantId: 't1' },
  {
    requestId: 'req-failed-1',
    commandId: 'cmd-1',
    status: CommandResultStatus.FAILED,
    error: { code: 'shop.order.boom', message: 'Downstream unavailable' },
  },
);

describe('#9882 a failed command rejects as the flag says, on the shape the service sends', () => {
  const commands = () => {
    stubFetch(() =>
      problemResponse(500, 'wow.command.failed', { result: FAILED }),
    );
    return new CommandClient(
      { fetcher: testFetcher() },
      { manifest: MANIFEST },
    );
  };

  it('rejects with CommandFailedError when throwOnFailed is true', async () => {
    const error = await commands()
      .wait({
        command: 'shop.order.CreateOrder',
        body: {},
        requestId: 'req-failed-1',
        throwOnFailed: true,
      })
      .catch((e: unknown) => e);
    expect(isCommandFailedError(error)).toBe(true);
    if (!isCommandFailedError(error)) return;
    expect(error.code).toBe('shop.order.boom');
    expect(error.requestId).toBe('req-failed-1');
    expect(error.problem?.status).toBe(500);
  });

  it.each([
    ['a wait that timed out', 504, 'wow.wait.timeout'],
    ['a busy node', 429, 'wow.command.busy'],
  ])(
    'keeps %s a WowProblemError with its retry advice, the flag set',
    async (_n, status, code) => {
      stubFetch(() =>
        problemResponse(
          status,
          code,
          { result: { ...FAILED, error: { code, message: 'm' } } },
          { 'Retry-After': '2' },
        ),
      );
      const error = await new CommandClient(
        { fetcher: testFetcher() },
        { manifest: MANIFEST },
      )
        .wait({
          command: 'shop.order.CreateOrder',
          body: {},
          throwOnFailed: true,
        })
        .catch((e: unknown) => e);
      expect(isCommandFailedError(error)).toBe(false);
      expect(isWowProblemError(error)).toBe(true);
      if (!isWowProblemError(error)) return;
      expect(error.retry).toBe('same-request');
    },
  );

  it('keeps the problem error for a failed result that names no aggregate', async () => {
    stubFetch(() =>
      problemResponse(500, 'wow.command.failed', {
        result: { status: CommandResultStatus.FAILED },
      }),
    );
    const error = await new CommandClient(
      { fetcher: testFetcher() },
      { manifest: MANIFEST },
    )
      .wait({
        command: 'shop.order.CreateOrder',
        body: {},
        throwOnFailed: true,
      })
      .catch((e: unknown) => e);
    expect(isWowProblemError(error)).toBe(true);
  });

  it('rejects with a WowProblemError carrying the result otherwise', async () => {
    const error = await commands()
      .wait({ command: 'shop.order.CreateOrder', body: {} })
      .catch((e: unknown) => e);
    expect(isCommandFailedError(error)).toBe(false);
    expect(isWowProblemError(error)).toBe(true);
    if (!isWowProblemError(error)) return;
    expect(error.result?.status).toBe(CommandResultStatus.FAILED);
  });
});

describe('#9883 a header a request cannot carry is refused before anything is sent', () => {
  it.each([
    ['a space beyond Latin-1', { space: '华东' }],
    ['a request id with a line break', { requestId: 'id\n1' }],
    ['a header with a NUL', { headers: { 'X-Trace': 'a\u0000b' } }],
    ['a header named with a space', { headers: { 'X Trace': 'a' } }],
    ['a request id with a control character', { requestId: 'a\u0001b' }],
    ['a space with a DEL', { space: 'a\u007fb' }],
    ['a header with an escape', { headers: { 'X-Trace': 'a\u001bb' } }],
    ['a body JSON cannot write', { body: { n: 10n } }],
  ])('refuses %s, and sends nothing', async (_n, extra) => {
    const fetch = vi.fn(async () => new Response(null, { status: 500 }));
    stubFetch(fetch);
    const commands = new CommandClient(
      { fetcher: testFetcher() },
      { manifest: MANIFEST },
    );
    const error = await commands
      .wait({ command: 'shop.order.CreateOrder', body: {}, ...extra })
      .catch((e: unknown) => e);
    expect(isWowRequestError(error)).toBe(true);
    expect(error).toBeInstanceOf(TypeError);
    expect(String((error as Error).message)).toContain('nothing was sent');
    expect(fetch).not.toHaveBeenCalled();
  });

  it('refuses an exact-number body with a bigint or cycle as WowRequestError while keeping invalid-number errors (#10573)', async () => {
    const fetch = vi.fn(async () => new Response(null, { status: 500 }));
    stubFetch(fetch);
    const commands = new CommandClient(
      { fetcher: testFetcher() },
      {
        manifest: MANIFEST,
        textNumbers: { 'shop.order.CreateOrder': { amount: true } },
      },
    );

    const cyclic: Record<string, unknown> = { amount: '12.50' };
    cyclic.self = cyclic;

    for (const body of [{ amount: '12.50', n: 10n }, cyclic]) {
      const error = await commands
        .wait({ command: 'shop.order.CreateOrder', body })
        .catch((e: unknown) => e);
      expect(isWowRequestError(error)).toBe(true);
      expect(String((error as Error).message)).toContain('nothing was sent');
    }

    const badNumber = await commands
      .wait({
        command: 'shop.order.CreateOrder',
        body: { amount: 'not-a-number' },
      })
      .catch((e: unknown) => e);
    expect(isWowRequestError(badNumber)).toBe(true);
    expect(String((badNumber as Error).message)).toContain('Not a JSON number');
    expect(fetch).not.toHaveBeenCalled();
  });
});

describe('#11177 outer HTTP whitespace (SP / HTAB) on headers is refused before sending', () => {
  const outerWhitespaceValues: Array<[string, string]> = [
    ['leading space', ' east'],
    ['trailing space', 'east '],
    ['leading and trailing space', ' east '],
    ['single space', ' '],
    ['leading tab', '\teast'],
    ['trailing tab', 'east\t'],
    ['leading and trailing tab', '\teast\t'],
    ['single tab', '\t'],
    ['mixed outer space and tab', ' \teast\t '],
  ];

  it.each(outerWhitespaceValues)(
    'refuses %s in Wow-Space, configured spaceHeader, and caller-supplied headers without sending or echoing the value',
    async (_label, value) => {
      const fetch = vi.fn(async () => new Response(null, { status: 500 }));
      stubFetch(fetch);

      const defaultSpaceCommands = new CommandClient(
        { fetcher: testFetcher() },
        { manifest: MANIFEST },
      );
      const customSpaceCommands = new CommandClient(
        { fetcher: testFetcher(), spaceHeader: 'CoSec-Space-Id' },
        { manifest: MANIFEST },
      );
      const queries = new SnapshotQueryClient(
        { context: 'shop', name: 'order' },
        { fetcher: testFetcher() },
      );

      const cases: Array<[string, string, () => Promise<unknown>]> = [
        [
          'Wow-Space',
          value,
          () =>
            defaultSpaceCommands.wait({
              command: 'shop.order.CreateOrder',
              body: {},
              space: value,
            }),
        ],
        [
          'CoSec-Space-Id',
          value,
          () =>
            customSpaceCommands.wait({
              command: 'shop.order.CreateOrder',
              body: {},
              space: value,
            }),
        ],
        [
          'X-Trace',
          value,
          () =>
            defaultSpaceCommands.wait({
              command: 'shop.order.CreateOrder',
              body: {},
              headers: { 'X-Trace': value },
            }),
        ],
        [
          'Authorization',
          value.includes('east')
            ? value.replace('east', 'Bearer secret')
            : value,
          () =>
            queries.count(
              { filter: filter.matchAll() },
              {
                headers: {
                  Authorization: value.includes('east')
                    ? value.replace('east', 'Bearer secret')
                    : value,
                },
              },
            ),
        ],
      ];

      for (const [headerName, rawValue, invoke] of cases) {
        const error = await invoke().catch((e: unknown) => e);
        expect(isWowRequestError(error), headerName).toBe(true);
        expect(error, headerName).toBeInstanceOf(TypeError);
        const message = (error as Error).message;
        expect(message, headerName).toContain(headerName);
        expect(message, headerName).toContain('nothing was sent');
        // Never echo header values (such as Authorization tokens) in error messages.
        if (rawValue.includes('secret')) {
          expect(message, headerName).not.toContain('secret');
        }
      }

      expect(fetch).not.toHaveBeenCalled();
    },
  );

  it('allows internal spaces, internal tabs, and empty header values unchanged', async () => {
    const { requests } = stubFetch(
      () =>
        new Response('{"count":0,"exact":true}', {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
    );
    const queries = new SnapshotQueryClient(
      { context: 'shop', name: 'order' },
      { fetcher: testFetcher(), spaceHeader: 'CoSec-Space-Id' },
    );

    await queries.count(
      { filter: filter.matchAll() },
      {
        space: 'east west',
        headers: {
          'X-Inner-Tab': 'a\tb',
          'X-Empty': '',
        },
      },
    );

    expect(requests).toHaveLength(1);
    expect(requests[0].headers.get('CoSec-Space-Id')).toBe('east west');
    expect(requests[0].headers.get('X-Inner-Tab')).toBe('a\tb');
    expect(requests[0].headers.get('X-Empty')).toBe('');
  });
});

describe('#9884 a read of all pages is the offset pages it says it reads', () => {
  it('misses a record when one before it leaves the set between pages, as its doc says', async () => {
    let rows = Array.from({ length: 150 }, (_, at) => ({
      aggregateId: String(at + 1).padStart(3, '0'),
    }));
    let asked = 0;
    const read = await readAllPages(
      async query => {
        asked += 1;
        const { index, size } = query.pagination!;
        const page = rows.slice((index - 1) * size, index * size);
        // Record 007 leaves the set after the first page is read.
        if (asked === 1) rows = rows.filter(row => row.aggregateId !== '007');
        return { list: page };
      },
      {},
      { pageSize: 100 },
    );
    expect(read).toHaveLength(149);
    expect(read.map(row => row.aggregateId)).not.toContain('101');
  });
});
