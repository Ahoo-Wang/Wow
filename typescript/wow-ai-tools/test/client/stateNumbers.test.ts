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
 * number a double does not hold is its text in each, or, where the descriptor
 * that says which numbers may be such cannot be read, the answer says that they
 * may be rounded.
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import type {
  FieldDescriptor,
  QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import { createWowClientTools } from '../../src/client.js';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { REDACTED_VALUE } from '../../src/core/redact.js';
import { jsonResponse, stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

/**
 * A `Long` past 2^53 and a decimal of more digits than a double has, as stored,
 * beside a confidential text, and as every mode shows them.
 */
const VALUES =
  '{"customerNo":9007199254740993,"small":42,"balance":1234567890123456789.25,"taxId":"t-1"}';
const EXACT = {
  customerNo: '9007199254740993',
  small: 42,
  balance: '1234567890123456789.25',
  taxId: REDACTED_VALUE,
};
const ACCESS = '{"level":9007199254740993}';

/** The fields of {@link VALUES} as a server describes them: no `exactNumber`. */
const fields = (at: string, scope?: string): FieldDescriptor[] =>
  [
    ['customerNo', 'integer'],
    ['small', 'integer'],
    ['balance', 'decimal'],
    ['taxId', 'string'],
  ].map(([name, type]) => ({
    ...TEST_DESCRIPTOR.fields[0],
    path: `${at}.${name}`,
    types: [type],
    ...(scope === undefined ? {} : { scope }),
    ...(name === 'taxId' ? { sensitivity: { level: 'confidential' } } : {}),
  })) as FieldDescriptor[];
const LEVEL = {
  ...TEST_DESCRIPTOR.fields[0],
  path: 'access.level',
  types: ['integer'],
} as FieldDescriptor;
type Described = Partial<Record<'snapshot' | 'events', QueryModelDescriptor>>;
const DESCRIPTORS = {
  snapshot: { ...TEST_DESCRIPTOR, fields: [LEVEL, ...fields('state')] },
  events: {
    ...TEST_DESCRIPTOR,
    model: 'events',
    fields: [LEVEL, ...fields('events.body', 'events')],
  },
} satisfies Described;
/** The two before the service was deployed with any of these fields. */
const EARLIER: Described = {
  snapshot: { ...TEST_DESCRIPTOR, version: 'sha256:v0', fields: [] },
  events: {
    ...TEST_DESCRIPTOR,
    model: 'events',
    version: 'sha256:v0',
    fields: [],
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

/**
 * `wow_query` of one host, on a service that describes the models `described`
 * holds when it is asked, one the caller has with 304; another cannot be read.
 */
function host(described: Described) {
  stubFetch(({ url, method, headers }) => {
    const path = new URL(url).pathname;
    if (method === 'GET' && path.endsWith('/query')) {
      const descriptor =
        described[path.endsWith('/events/query') ? 'events' : 'snapshot'];
      if (descriptor === undefined) return new Response(null, { status: 503 });
      return headers.get('If-None-Match') === `"${descriptor.version}"`
        ? new Response(null, { status: 304 })
        : jsonResponse(descriptor);
    }
    return new Response(ANSWERS.find(([at]) => at.test(path))![1], {
      headers: { 'Content-Type': 'application/json' },
    });
  });
  const tool = createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
    defaultService: 'crm',
  }).find(({ name }) => name === 'wow_query')!;
  return async (args: ToolJsonObject) => {
    const name = args.mode === 'own_state' ? 'profile' : 'customer';
    const answer = (await tool.execute(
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
    return { data: answer.data, warnings: answer.warnings ?? [] };
  };
}
type Row = { access: unknown; state: unknown; events: { body: unknown }[] };
type Data = Awaited<ReturnType<ReturnType<typeof host>>>['data'];
type Mode = [
  mode: string,
  args: ToolJsonObject,
  read: (data: Data) => Record<string, unknown>,
];

const STATE = { mode: 'state', aggregateId: 'c1' };
const OWN_STATE = { mode: 'own_state' };
const TRACE = { mode: 'trace', aggregateId: 'c1', includeState: true };
/** The modes that read a state's own route, not a query's. */
const STATE_MODES: Mode[] = [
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
];
const MAY_ROUND = expect.stringContaining('may be rounded');

/** Expects `shown`, what a mode reads of a record, to have every digit. */
function expectExact(shown: Record<string, unknown>) {
  expect(shown).toEqual({
    access: { level: EXACT.customerNo },
    ...('state' in shown ? { state: EXACT } : {}),
    ...('body' in shown ? { body: EXACT } : {}),
  });
}

describe('wow_query shows a stored number', () => {
  it.each<Mode>([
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
    ...STATE_MODES,
  ])('by its digits in the mode %s', async (_mode, args, read) => {
    const { data, warnings } = await host(DESCRIPTORS)(args);
    expectExact(read(data));
    expect(warnings).not.toContainEqual(MAY_ROUND);
  });

  it.each(STATE_MODES)(
    'by its digits once the service describes it, in the mode %s',
    async (_mode, args, read) => {
      const described = { ...EARLIER };
      const ask = host(described);
      await ask(args);
      Object.assign(described, DESCRIPTORS);
      // The second is answered 304: the descriptor read before still holds.
      for (const { data, warnings } of [await ask(args), await ask(args)]) {
        expectExact(read(data));
        expect(warnings).not.toContainEqual(MAY_ROUND);
      }
    },
  );

  it.each(STATE_MODES)(
    'by the descriptor read before, and says that it may be rounded, where the service gives none now, in the mode %s',
    async (_mode, args, read) => {
      const described: Described = { ...DESCRIPTORS };
      const ask = host(described);
      await ask(args);
      delete described.snapshot;
      delete described.events;
      const { data, warnings } = await ask(args);
      expectExact(read(data));
      expect(warnings).toContainEqual(MAY_ROUND);
    },
  );

  it.each<[string, ToolJsonObject, keyof Described]>([
    ['state', STATE, 'snapshot'],
    ['own_state', OWN_STATE, 'snapshot'],
    ['trace, for its states', TRACE, 'snapshot'],
    ['trace, for its event bodies', TRACE, 'events'],
  ])(
    'and says that it may be rounded where no descriptor was read, in the mode %s',
    async (_mode, args, missing) => {
      const { warnings } = await host({ ...DESCRIPTORS, [missing]: undefined })(
        args,
      );
      expect(warnings).toContainEqual(MAY_ROUND);
      // Those modes need the descriptor too: they would be refused.
      expect(warnings.join()).not.toMatch(/"(list|events)"/);
    },
  );
});
