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
 * One stored record read by every mode of `wow_query` shows the same digits: a
 * number a double does not hold is its text in each, or, where no descriptor
 * says which numbers may be such, the answer says that they may be rounded.
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import type { FieldDescriptor } from '@ahoo-wang/wow-client/dsl';
import { createWowClientTools } from '../../src/client.js';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

/** A `Long` past 2^53 and a decimal of more digits than a double has, as stored. */
const VALUES =
  '{"customerNo":9007199254740993,"small":42,"balance":1234567890123456789.25}';
const EXACT = {
  customerNo: '9007199254740993',
  small: 42,
  balance: '1234567890123456789.25',
};
const ACCESS = '{"level":9007199254740993}';

/** Number fields as a server describes them: their types, and no `exactNumber`. */
const numbers = (at: string, scope?: string): FieldDescriptor[] =>
  [
    ['customerNo', 'integer'],
    ['small', 'integer'],
    ['balance', 'decimal'],
  ].map(([name, type]) => ({
    ...TEST_DESCRIPTOR.fields[0],
    path: `${at}.${name}`,
    types: [type],
    ...(scope === undefined ? {} : { scope }),
  })) as FieldDescriptor[];
const LEVEL = {
  ...TEST_DESCRIPTOR.fields[0],
  path: 'access.level',
  types: ['integer'],
} as FieldDescriptor;
const DESCRIPTORS = {
  snapshot: { ...TEST_DESCRIPTOR, fields: [LEVEL, ...numbers('state')] },
  events: {
    ...TEST_DESCRIPTOR,
    model: 'events',
    fields: [LEVEL, ...numbers('events.body', 'events')],
  },
};

const SNAPSHOT = `{"aggregateId":"c1","version":2,"access":${ACCESS},"state":${VALUES}}`;
const COMMIT = `{"aggregateId":"c1","version":1,"access":${ACCESS},"state":${VALUES},"events":[{"id":"e1","name":"crm.customer.CustomerCreated","revision":1,"body":${VALUES}}]}`;
const ANSWERS: readonly [path: RegExp, answer: string][] = [
  [/\/state\/trace$/, `{"next":null,"commits":[${COMMIT}]}`],
  [/\/state$/, SNAPSHOT],
  [/\/events\/query$/, `{"list":[${COMMIT}],"limited":false}`],
  [/\/query$/, `{"list":[${SNAPSHOT}],"limited":false}`],
];

/** `wow_query` of a service that describes the models of `described`. */
async function ask(
  args: ToolJsonObject,
  described: readonly (keyof typeof DESCRIPTORS)[] = ['snapshot', 'events'],
) {
  stubFetch(({ url, method }) => {
    const path = new URL(url).pathname;
    if (method === 'GET' && path.endsWith('/query')) {
      const model = path.endsWith('/events/query') ? 'events' : 'snapshot';
      return described.includes(model)
        ? jsonResponse(DESCRIPTORS[model])
        : new Response(null, { status: 503 });
    }
    return new Response(ANSWERS.find(([at]) => at.test(path))![1], {
      headers: { 'Content-Type': 'application/json' },
    });
  });
  const name = args.mode === 'own_state' ? 'profile' : 'customer';
  const answer = (await createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
    defaultService: 'crm',
  })
    .find(tool => tool.name === 'wow_query')!
    .execute(
      { target: { kind: 'snapshot', context: 'crm', name }, ...args },
      { signal: new AbortController().signal },
    )) as {
    ok: boolean;
    data: {
      access: unknown;
      state: unknown;
      list: Row[];
      commits: Row[];
    };
    warnings?: string[];
  };
  expect(answer.ok, JSON.stringify(answer)).toBe(true);
  return answer;
}
type Row = { access: unknown; state: unknown; events: { body: unknown }[] };
type Data = Awaited<ReturnType<typeof ask>>['data'];

const STATE = { mode: 'state', aggregateId: 'c1' };
const OWN_STATE = { mode: 'own_state' };
const TRACE = { mode: 'trace', aggregateId: 'c1', includeState: true };
const MAY_ROUND = expect.stringContaining('may be rounded');

describe('wow_query shows a stored number', () => {
  it.each<[string, ToolJsonObject, (data: Data) => Record<string, unknown>]>([
    [
      'list',
      { mode: 'list' },
      ({ list: [{ access, state }] }) => ({ access, state }),
    ],
    [
      'events',
      { mode: 'events' },
      ({ list: [{ access, events }] }) => ({ access, body: events[0].body }),
    ],
    ['state', STATE, ({ access, state }) => ({ access, state })],
    ['own_state', OWN_STATE, ({ access, state }) => ({ access, state })],
    [
      'trace',
      TRACE,
      ({ commits: [{ access, state, events }] }) => ({
        access,
        state,
        body: events[0].body,
      }),
    ],
  ])('by its digits in the mode %s', async (_mode, args, read) => {
    const { data, warnings } = await ask(args);
    const shown = read(data);
    expect(shown).toEqual({
      access: { level: EXACT.customerNo },
      ...('state' in shown ? { state: EXACT } : {}),
      ...('body' in shown ? { body: EXACT } : {}),
    });
    expect(warnings ?? []).not.toContainEqual(MAY_ROUND);
  });

  it.each<[string, ToolJsonObject, 'snapshot' | 'events']>([
    ['state', STATE, 'snapshot'],
    ['own_state', OWN_STATE, 'snapshot'],
    ['trace, for its states', TRACE, 'snapshot'],
    ['trace, for its event bodies', TRACE, 'events'],
  ])(
    'and says that it may be rounded where no descriptor was read, in the mode %s',
    async (_mode, args, missing) => {
      const { warnings } = await ask(
        args,
        (['snapshot', 'events'] as const).filter(model => model !== missing),
      );
      expect(warnings ?? []).toContainEqual(MAY_ROUND);
    },
  );
});
