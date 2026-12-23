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
 * `RequestOptions.wideNumbersAsText`: a number of an answer that a `number`
 * does not hold is its digits wherever it stands, and what is sent, and every
 * other number, is as without it. And a snapshot's schedules, read so by every
 * state client.
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  EventQueryClient,
  OwnStateClient,
  type RequestOptions,
  SnapshotQueryClient,
  StateClient,
  textNumbersBy,
} from '../src/index.js';
import { filter } from '../src/dsl.js';
import { ServiceRoutes } from '../src/routes.js';
import { sseResponse, stubFetch } from './fixtures/fetchStub';
import { client, result } from './fixtures/clients';
import { TEST_MANIFEST } from './fixtures/manifest';

afterEach(() => vi.unstubAllGlobals());

const WIDE = '9007199254740993';
const DECIMAL = '1234567890123456789.25';
/** Values no mark names: beside small ones, in an object, an array, and at both signs. */
const STORED = `{"no":${WIDE},"even":9007199254740994,"small":42,"rate":0.1,"code":"${WIDE}","deep":{"list":[-${WIDE},7,{"sum":${DECIMAL}}]},"marked":5}`;
const DIGITS = {
  no: WIDE,
  // A double holds this one, not its neighbours: past 2^53 each is its digits.
  even: '9007199254740994',
  small: 42,
  rate: 0.1,
  code: WIDE,
  deep: { list: [`-${WIDE}`, 7, { sum: DECIMAL }] },
  marked: '5',
};
const ROUNDED = {
  ...DIGITS,
  no: Number(WIDE),
  even: 9007199254740994,
  deep: { list: [-Number(WIDE), 7, { sum: Number(DECIMAL) }] },
};
/** A type whose marks name one of them, exact whatever its size. */
const TYPE = {
  context: 'c',
  name: 'a',
  textNumbers: {
    state: { marked: true },
    events: { 'c.a.Named': { marked: true } },
  },
} as const;
const EVENT = (name: string) => `{"name":"${name}","body":${STORED}}`;
const json = (text: string) => () =>
  new Response(text, { headers: { 'Content-Type': 'application/json' } });
const page = (row: string) => `{"list":[${row}],"limited":false}`;
const matchAll = { filter: filter.matchAll() };

type Read = (options: RequestOptions) => Promise<unknown>;

describe('a wide number no mark names', () => {
  it.each<[string, () => Response, Read, unknown?]>([
    [
      'a list',
      json(page(`{"state":${STORED}}`)),
      async options =>
        (await new SnapshotQueryClient(TYPE, client()).list(matchAll, options))
          .list[0].state,
    ],
    [
      'a stream of rows',
      () =>
        sseResponse(
          `data: {"state":${STORED}}\n\nevent: end\ndata: {"reason":"complete"}\n\n`,
        ),
      async options => {
        const rows = await new SnapshotQueryClient(TYPE, client()).stream(
          matchAll,
          options,
        );
        return (await rows.getReader().read()).value!.state;
      },
    ],
    [
      'a state',
      json(`{"state":${STORED}}`),
      async options =>
        (await new StateClient(TYPE, client()).get('1', options)).state,
    ],
    [
      'an event its marks name, of a trace',
      json(`{"next":null,"commits":[{"events":[${EVENT('c.a.Named')}]}]}`),
      async options =>
        (await new StateClient(TYPE, client()).trace('1', options)).commits[0]
          .events[0].body,
    ],
    [
      'an event its marks do not name, of a query',
      json(page(`{"events":[${EVENT('c.a.Other')}]}`)),
      async options =>
        (await new EventQueryClient(TYPE, client()).list(matchAll, options))
          .list[0].events[0].body,
      { marked: 5 },
    ],
    [
      'the answer of a service route',
      json(STORED),
      options =>
        new ServiceRoutes(client(), {
          manifest: {
            format: 1,
            contexts: [
              {
                name: 'c',
                routes: [{ name: 'r', route: { method: 'GET', path: '/c/r' } }],
              },
            ],
          },
          textNumbers: { 'c.r': { response: { marked: true } } },
        }).call('c', 'r', {}, options),
    ],
  ])(
    'comes as its digits from %s when asked for, and is rounded when not',
    async (_from, respond, read, other = {}) => {
      stubFetch(respond);
      expect(await read({ wideNumbersAsText: true })).toEqual({
        ...DIGITS,
        ...(other as object),
      });
      expect(await read({})).toEqual({ ...ROUNDED, ...(other as object) });
    },
  );

  it.each(['wait', 'stream'] as const)(
    'comes so in the results of a command, by %s',
    async how => {
      const text = JSON.stringify({ ...result(), results: '#' }).replace(
        '"#"',
        STORED,
      );
      stubFetch(
        how === 'wait'
          ? json(text)
          : () =>
              sseResponse(
                `event: committed\ndata: ${text}\n\nevent: end\ndata: {"reason":"complete"}\n\n`,
              ),
      );
      const commands = new CommandClient(client(), { manifest: TEST_MANIFEST });
      const request = {
        command: 'c.a.X',
        aggregateId: '1',
        wideNumbersAsText: true,
      };
      const { results } =
        how === 'wait'
          ? await commands.wait(request)
          : (await (await commands.stream(request)).getReader().read()).value!;
      expect(results).toEqual({ ...DIGITS, marked: 5 });
    },
  );

  it('does not change what is sent: a text of digits in a filter stays text', async () => {
    const { requests } = stubFetch(json(page('{}')));
    const query = {
      filter: filter.and([
        filter.eq('state.code', WIDE),
        filter.eq('state.marked', '5'),
      ]),
    };
    const snapshots = new SnapshotQueryClient(TYPE, client());
    await snapshots.list(query, { wideNumbersAsText: true });
    await snapshots.list(query);
    expect(requests[0].text).toContain(`"${WIDE}"`);
    expect(requests[0].text).toMatch(/"value":5\b/);
    expect(requests[0].text).toBe(requests[1].text);
  });

  it('comes so in an object that marks tell apart by a member', async () => {
    stubFetch(json(`{"state":{"items":[{"no":${WIDE},"kind":"other"}]}}`));
    const type = {
      ...TYPE,
      textNumbers: {
        state: {
          items: { '*': textNumbersBy('kind', { card: { no: true } }) },
        },
      },
    };
    const { state } = await new StateClient(type, client()).get('1', {
      wideNumbersAsText: true,
    });
    expect(state).toEqual({ items: [{ no: WIDE, kind: 'other' }] });
  });
});

it('a schedule past what a number holds is its digits in every state read, unasked', async () => {
  const last = '9223372036854775807';
  stubFetch(
    json(
      `{"state":{"no":${WIDE}},"schedules":{"expiry":{"type":"after","millis":${last}},"at":{"type":"at","epochMillis":${WIDE}},"soon":{"type":"after","millis":60000}}}`,
    ),
  );
  const type = { context: 'c', name: 'a' };
  for (const { schedules, state } of [
    await new StateClient(type, client()).get('1'),
    await new OwnStateClient(type, client()).getOwn(),
  ]) {
    expect(schedules).toEqual({
      expiry: { type: 'after', millis: last },
      at: { type: 'at', epochMillis: WIDE },
      soon: { type: 'after', millis: 60_000 },
    });
    // The state's own is what the type's marks say, as before.
    expect(state).toEqual({ no: Number(WIDE) });
  }
});
