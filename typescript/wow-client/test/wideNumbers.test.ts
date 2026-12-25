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
 * other number, is as without it. And what is read so unasked: the rule of a
 * schedule, by every reader of a record, and what a rejection gives.
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  type CommandRejectedError,
  type CommittedEvent,
  type CommandRequest,
  EventQueryClient,
  OwnStateClient,
  type QueryModelClient,
  type RequestOptions,
  type Snapshot,
  SnapshotQueryClient,
  StateClient,
  textNumbersBy,
  type WowProblemError,
} from '../src/index.js';
import { filter, type QueryModelDescriptor } from '../src/dsl.js';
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
          `event: row\ndata: {"state":${STORED}}\n\nevent: end\ndata: {"reason":"complete"}\n\n`,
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

  // A command's `results` are read so without being asked (#10330): what
  // the option adds is told by a number of the framework's own.
  it.each(['wait', 'stream'] as const)(
    'comes so in every place of a command’s result, by %s',
    async how => {
      const text = JSON.stringify({ ...result(), seq: '#' }).replace(
        '"#"',
        WIDE,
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
      const seqOf = async (options: RequestOptions) => {
        const request = { command: 'c.a.X', aggregateId: '1', ...options };
        const answer =
          how === 'wait'
            ? await commands.wait(request as CommandRequest)
            : (
                await (
                  await commands.stream(request as CommandRequest)
                )
                  .getReader()
                  .read()
              ).value!;
        return (answer as unknown as { seq: unknown }).seq;
      };
      expect(await seqOf({ wideNumbersAsText: true })).toBe(WIDE);
      expect(await seqOf({})).toBe(Number(WIDE));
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

describe('the rule of a schedule, whose shape is the framework’s (#10547)', () => {
  const LAST = '9223372036854775807';
  const RULES = {
    expiry: { type: 'after', millis: LAST },
    at: { type: 'at', epochMillis: WIDE },
    soon: { type: 'after', millis: 60_000 },
  };
  const rule = (of: object) =>
    JSON.stringify(of).replace(/"(\d+)"/, (_, digits: string) => digits);
  const SCHEDULES = `{${Object.entries(RULES)
    .map(([key, of]) => `"${key}":${rule(of)}`)
    .join()}}`;
  const RECORD = `{"state":{"no":${WIDE}},"schedules":${SCHEDULES}}`;
  const rows = (row: string) => () =>
    sseResponse(
      `event: row\ndata: ${row}\n\nevent: end\ndata: {"reason":"complete"}\n\n`,
    );
  /** A type of which nothing is known, one that has marks, as a generated one, and one that marks all its events alike. */
  const TYPES = [
    { context: 'c', name: 'a' },
    TYPE,
    { ...TYPE, textNumbers: { events: { '*': { marked: true } } } },
  ] as const;
  const field = (path: string) => ({ path, types: ['integer'] });
  /** As a service describes both models: no rule of an event's. */
  const DESCRIPTOR = {
    snapshot: {
      model: 'snapshot',
      fields: [field('version')],
      dynamic: ['epochMillis', 'millis'].map(name => ({
        ...field(''),
        pattern: `schedules.{key}.${name}`,
      })),
    },
    events: {
      model: 'events',
      fields: [field('version')],
      elements: [{ path: 'events' }],
      dynamic: [],
    },
  } as unknown as Record<'snapshot' | 'events', QueryModelDescriptor>;
  /** As one on Elasticsearch does, which lists no key of `schedules`. */
  const KEYLESS = { ...DESCRIPTOR.snapshot, dynamic: [] };

  type Type = (typeof TYPES)[number];
  const first = async <R>(read: Promise<{ list: readonly R[] }>) =>
    (await read).list[0]!;

  it.each<[string, () => Response, (type: Type) => Promise<Snapshot>]>([
    ['a state', json(RECORD), type => new StateClient(type, client()).get('1')],
    [
      'the caller’s own state',
      json(RECORD),
      type => new OwnStateClient(type, client()).getOwn(),
    ],
    [
      'a list',
      json(page(RECORD)),
      type => first(new SnapshotQueryClient(type, client()).list(matchAll)),
    ],
    [
      'a list, once described',
      json(page(RECORD)),
      type =>
        first(
          new SnapshotQueryClient(type, client())
            .withDescriptor(DESCRIPTOR.snapshot)
            .list(matchAll),
        ),
    ],
    [
      'a list, once described by a store that lists no key of a map',
      json(page(RECORD)),
      type =>
        first(
          new SnapshotQueryClient(type, client())
            .withDescriptor(KEYLESS)
            .list(matchAll),
        ),
    ],
    [
      'a page',
      json(`{"list":[${RECORD}],"total":1}`),
      type => first(new SnapshotQueryClient(type, client()).paged(matchAll)),
    ],
    [
      'a page of a cursor',
      json(`{"list":[${RECORD}],"nextCursor":null}`),
      type => first(new SnapshotQueryClient(type, client()).cursor(matchAll)),
    ],
    [
      'one record',
      json(RECORD),
      async type =>
        (await new SnapshotQueryClient(type, client()).single(matchAll))!,
    ],
    [
      'a stream',
      rows(RECORD),
      async type =>
        (
          await (
            await new SnapshotQueryClient(type, client()).stream(matchAll)
          )
            .getReader()
            .read()
        ).value!,
    ],
  ])('is its digits past a number in %s', async (_from, respond, read) => {
    stubFetch(respond);
    for (const type of TYPES) {
      const { schedules, state } = await read(type);
      expect(schedules).toEqual(RULES);
      // The state's own is what the type's marks say.
      expect(state).toEqual({ no: Number(WIDE) });
    }
  });

  const SET = `{"name":"wow.schedule.ScheduleSet","revision":1,"body":{"key":"at","rule":${rule(RULES.at)},"commandType":"c.a.X","command":${STORED}}}`;
  const SET_BODY = {
    rule: RULES.at,
    // No schema of the event describes the command it holds.
    command: { ...DIGITS, marked: 5 },
  };
  const COMMIT = `{"events":[${SET},${EVENT('c.a.Named')}]}`;
  it.each<
    [string, () => Response, (type: Type) => Promise<readonly CommittedEvent[]>]
  >([
    [
      'a trace',
      json(`{"next":null,"commits":[${COMMIT}]}`),
      async type =>
        (await new StateClient(type, client()).trace('1')).commits[0]!.events,
    ],
    [
      'a list',
      json(page(COMMIT)),
      async type =>
        (await first(new EventQueryClient(type, client()).list(matchAll)))
          .events,
    ],
    [
      'a list, once described',
      json(page(COMMIT)),
      async type =>
        (
          await first(
            new EventQueryClient(type, client())
              .withDescriptor(DESCRIPTOR.events)
              .list(matchAll),
          )
        ).events,
    ],
  ])(
    'is its digits past a number in the event that sets it, as its command is, of %s',
    async (_from, respond, read) => {
      stubFetch(respond);
      for (const type of TYPES) {
        const [set, named] = await read(type);
        expect(set!.body).toMatchObject(SET_BODY);
        // The type's own events are what its marks say.
        expect(named!.body).toMatchObject({
          no: Number(WIDE),
          marked: type === TYPES[0] ? 5 : '5',
        });
      }
    },
  );

  it('leaves the rest of a type that has no marks to its descriptor', async () => {
    const [type] = TYPES;
    const describing = (
      model: 'snapshot' | 'events',
      ...paths: readonly string[]
    ) => ({
      ...DESCRIPTOR[model],
      fields: paths.map(field) as unknown as QueryModelDescriptor['fields'],
    });
    stubFetch(
      json(
        page(
          `{"state":{"no":${WIDE}},"access":{"level":${WIDE}},"events":[{"name":"c.a.Named","body":{"no":${WIDE}}},${SET}]}`,
        ),
      ),
    );
    const snapshots = new SnapshotQueryClient(type, client());
    const { state } = await first(
      snapshots
        .withDescriptor(describing('snapshot', 'state.no'))
        .list(matchAll),
    );
    expect(state).toEqual({ no: WIDE });
    const commits = new EventQueryClient(type, client());
    const { access, events } = await first(
      commits
        .withDescriptor(describing('events', 'events.body.no', 'access.level'))
        .list(matchAll),
    );
    expect(access).toEqual({ level: WIDE });
    expect(events[0]!.body).toEqual({ no: WIDE });
    expect(events[1]!.body).toMatchObject(SET_BODY);
  });

  it('keeps what a descriptor says of a schedule beyond the framework’s own', async () => {
    const newer = {
      ...DESCRIPTOR.snapshot,
      dynamic: [
        ...DESCRIPTOR.snapshot.dynamic,
        { ...field(''), pattern: 'schedules.{key}.periodMillis' },
      ],
    } as unknown as QueryModelDescriptor;
    const rule = `{"type":"every","periodMillis":${WIDE},"millis":${WIDE}}`;
    stubFetch(json(page(`{"schedules":{"a":${rule}}}`)));
    const { schedules } = await first(
      new SnapshotQueryClient(TYPES[0], client())
        .withDescriptor(newer)
        .list(matchAll),
    );
    expect(schedules).toEqual({
      a: { type: 'every', periodMillis: WIDE, millis: WIDE },
    });
  });

  it('goes back in a filter as the number it spells', async () => {
    const { requests } = stubFetch(json(page(RECORD)));
    for (const type of TYPES) {
      const snapshots: QueryModelClient<Snapshot> = new SnapshotQueryClient(
        type,
        client(),
      );
      for (const each of [snapshots, snapshots.withDescriptor(KEYLESS)]) {
        await each.list({
          filter: filter.eq('schedules.at.epochMillis', WIDE),
        });
      }
    }
    expect(requests).toHaveLength(2 * TYPES.length);
    for (const { text } of requests) expect(text).toContain(`"value":${WIDE}`);
  });

  it('leaves the digits a filter compares a text of another event with as text', async () => {
    const { requests } = stubFetch(json(page(COMMIT)));
    for (const type of TYPES) {
      for (const path of ['body.rule', 'body.command.code']) {
        await new EventQueryClient(type, client()).list({
          filter: filter.elementMatch('events', filter.eq(path, '42')),
        });
      }
    }
    expect(requests).toHaveLength(2 * TYPES.length);
    for (const { text } of requests) expect(text).toContain('"value":"42"');
  });
});

describe('what a rejection gives beside its code, which no schema describes', () => {
  const EXTENSIONS = `"ledgerId":${WIDE},"seats":7,"rate":0.1,"deep":{"sum":${DECIMAL},"nos":[${WIDE}]}`;
  const READ = {
    ledgerId: WIDE,
    seats: 7,
    rate: 0.1,
    deep: { sum: DECIMAL, nos: [WIDE] },
  };
  const rejected = JSON.stringify({
    ...result('rejected'),
    error: { code: 'c.a.full', message: 'full', extensions: '#' },
  }).replace('"#"', `{${EXTENSIONS}}`);
  const PROBLEM = `{"type":"urn:wow:error:c.a.full","title":"Full","status":422,"code":"c.a.full","version":3,"violations":[{"path":"a","code":"max","message":"m"}],${EXTENSIONS},"result":${rejected}}`;
  const problem = () =>
    new Response(PROBLEM, {
      status: 422,
      headers: { 'Content-Type': 'application/problem+json' },
    });
  const commands = () =>
    new CommandClient(client(), { manifest: TEST_MANIFEST });
  const COMMAND = { command: 'c.a.X', aggregateId: '1' };

  it.each<[string, () => Response, () => Promise<unknown>]>([
    [
      'the result of a rejected command',
      problem,
      () =>
        commands()
          .wait(COMMAND)
          .catch((error: CommandRejectedError) => error.error.extensions),
    ],
    [
      'the problem of one',
      problem,
      () =>
        commands()
          .wait(COMMAND)
          .catch((error: CommandRejectedError) => error.problem!.extensions),
    ],
    [
      'the last result of a stream',
      () =>
        sseResponse(
          `event: committed\ndata: ${rejected}\n\nevent: end\ndata: {"reason":"complete"}\n\n`,
        ),
      async () =>
        (await (await commands().stream(COMMAND)).getReader().read()).value!
          .error!.extensions,
    ],
    [
      'the problem of a query',
      problem,
      () =>
        new SnapshotQueryClient(TYPE, client())
          .list(matchAll)
          .catch((error: WowProblemError) => error.problem.extensions),
    ],
    [
      'the error event of a query stream',
      () => sseResponse(`event: error\ndata: ${PROBLEM}\n\n`),
      async () =>
        (await new SnapshotQueryClient(TYPE, client()).stream(matchAll))
          .getReader()
          .read()
          .catch((error: WowProblemError) => error.problem.extensions),
    ],
  ])(
    'comes with every digit from %s, and a small number as one (#10629)',
    async (_from, respond, read) => {
      stubFetch(respond);
      expect(await read()).toEqual(READ);
    },
  );

  it('leaves what Wow names in a problem as it was', async () => {
    const refusedBy = async (body: string) => {
      stubFetch(
        () =>
          new Response(body, {
            status: 403,
            headers: { 'Content-Type': 'application/json' },
          }),
      );
      return (await new SnapshotQueryClient(TYPE, client())
        .list(matchAll)
        .catch((caught: unknown) => caught)) as WowProblemError;
    };
    for (const other of [`"other":${WIDE}`, `"extensions":{"other":${WIDE}}`]) {
      const { problem } = await refusedBy(
        `{"status":403,"version":${WIDE},${other}}`,
      );
      expect(problem).toMatchObject({
        version: Number(WIDE),
        extensions: { other: WIDE },
      });
    }
    // A gateway's own code is a number, and no code of Wow's.
    const foreign = await refusedBy(`{"status":403,"code":${WIDE}}`);
    expect(foreign.code).toBeUndefined();
  });
});
