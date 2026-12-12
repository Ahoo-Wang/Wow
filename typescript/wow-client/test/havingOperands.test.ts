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

import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { type AggregateType, SnapshotQueryClient } from '../src/index.js';
import { aggregation, filter, type HavingExpression } from '../src/dsl.js';
import { stubFetch, testFetcher } from './fixtures/fetchStub';

/**
 * A `having` operand given as a number's exact text (#9037): the client
 * writes it unquoted, as the number it spells, so the service meets an
 * exact metric with that number; a `number` operand is sent as it always
 * was, byte for byte.
 */

const PAST = '9007199254740993';

/** A type that marks nothing, and one whose `state.id` is int64. */
const PLAIN: AggregateType = { context: 'shop', name: 'order' };
const MARKED: AggregateType = {
  context: 'shop',
  name: 'order',
  textNumbers: { state: { id: true } },
};

/**
 * The body each `having` sent before #9037 with a `number` operand, written
 * by `main`'s own sources: the same queries below must send these bytes.
 */
const MAIN_BODIES = JSON.parse(
  readFileSync(
    fileURLToPath(
      new URL('./fixtures/having-number-bodies.json', import.meta.url),
    ),
    'utf8',
  ),
) as Record<string, string>;

afterEach(() => vi.unstubAllGlobals());

const having = aggregation.having;

/**
 * The text of the body one aggregation of `type` sends with `expression`;
 * with `exactFilter`, beside a filter's exact operand on `state.id`.
 */
async function sent(
  expression: HavingExpression,
  type: AggregateType = PLAIN,
  exactFilter = false,
): Promise<string> {
  const { requests } = stubFetch(
    () =>
      new Response('{"rows":[]}', {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
  );
  await new SnapshotQueryClient(type, { fetcher: testFetcher() }).aggregate(
    aggregation.query({
      ...(exactFilter ? { filter: filter.eq('state.id', PAST) } : {}),
      groupBy: [aggregation.terms('state.status', 'status')],
      metrics: [aggregation.count('m')],
      having: expression,
    }),
  );
  return requests[0]!.text!;
}

/** The `having` member of a body's text, as it went on the wire. */
function havingOf(body: string): string {
  return body.slice(body.indexOf('"having":'), body.indexOf(',"kind":'));
}

describe("a having operand given as a number's exact text", () => {
  it.each([
    ['eq', having.eq],
    ['ne', having.ne],
    ['gt', having.gt],
    ['gte', having.gte],
    ['lt', having.lt],
    ['lte', having.lte],
  ] as const)(
    'reaches the wire unquoted, as the number it spells: %s',
    async (operator, build) => {
      expect(havingOf(await sent(build('m', PAST)))).toBe(
        `"having":{"type":"condition","metric":"m","operator":"${operator}","value":${PAST}}`,
      );
    },
  );

  it('writes a range and a list unquoted, each operand as given, through and and or', async () => {
    expect(havingOf(await sent(having.between('m', PAST, '1e17')))).toBe(
      `"having":{"type":"between","metric":"m","lower":${PAST},"upper":1e17}`,
    );
    expect(
      havingOf(await sent(having.isIn('m', [1, PAST, '12.50', 2.5]))),
    ).toBe(
      `"having":{"type":"in","metric":"m","values":[1,${PAST},12.50,2.5]}`,
    );
    expect(
      havingOf(
        await sent(
          having.or([
            having.and([having.gt('m', PAST), having.isNotNull('m')]),
            having.lt('m', 1),
          ]),
        ),
      ),
    ).toBe(
      `"having":{"type":"or","operands":[{"type":"and","operands":[` +
        `{"type":"condition","metric":"m","operator":"gt","value":${PAST}},` +
        `{"type":"is-null","metric":"m","negated":true}]},` +
        `{"type":"condition","metric":"m","operator":"lt","value":1}]}`,
    );
  });

  it("is written so whatever the records' marks, beside a filter's exact operand", async () => {
    expect(await sent(having.gte('m', PAST), MARKED, true)).toBe(
      `{"filter":{"op":"eq","field":"state.id","value":${PAST}},` +
        `"groupBy":[{"type":"terms","field":"state.status","alias":"status"}],` +
        `"metrics":[{"type":"count","alias":"m"}],` +
        `"having":{"type":"condition","metric":"m","operator":"gte","value":${PAST}},` +
        `"kind":"aggregate"}`,
    );
  });
});

describe('a having operand given as a number', () => {
  it.each([
    ['eq', () => having.eq('m', 2.5)],
    ['ne', () => having.ne('m', 2.5)],
    ['gt', () => having.gt('m', 2.5)],
    ['gte', () => having.gte('m', 2.5)],
    ['lt', () => having.lt('m', 2.5)],
    ['lte', () => having.lte('m', 2.5)],
    ['between', () => having.between('m', 1, 2.5)],
    ['isIn', () => having.isIn('m', [1, 2.5])],
    ['and', () => having.and([having.gt('m', 1), having.lt('m', 1e21)])],
    [
      'or',
      () => having.or([having.eq('m', 9007199254740992), having.isNull('m')]),
    ],
  ] as const)("sends main's bytes: %s", async (name, build) => {
    expect(await sent(build())).toBe(MAIN_BODIES[name]);
  });

  it("sends main's bytes beside a filter's exact operand", async () => {
    expect(await sent(having.gte('m', 9007199254740992), MARKED, true)).toBe(
      MAIN_BODIES['marked filter'],
    );
  });
});
