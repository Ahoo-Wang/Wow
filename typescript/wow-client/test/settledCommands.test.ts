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
import { describe, expect, it } from 'vitest';
import {
  CommandFailedError,
  CommandRejectedError,
  failedAfterCommand,
  mayHaveCommitted,
  readProblem,
  settlesCommand,
  WowProblemError,
} from '../src/errors.js';
import {
  CommandResultStatus,
  type RefusedResult,
  Stage,
} from '../src/index.js';
import { commandResultOf } from '../src/testing.js';

/** One answer, and what it says of the attempt before it and of its own; a `result` holds what differs from the table's. */
interface Row {
  readonly earlier: 'settled' | 'failed-after' | 'unknown';
  readonly mayHaveCommitted: boolean;
  readonly what: string;
  readonly status: number;
  readonly body: { readonly result?: object };
}

/** The one table of both clients, which Kotlin's `ProblemsTest` reads too (#10749). */
const TABLE = JSON.parse(
  readFileSync(
    new URL(
      '../../../edge/client/src/test/resources/settled-commands.json',
      import.meta.url,
    ),
    'utf8',
  ),
) as { readonly result: object; readonly answers: readonly Row[] };

/** What `send` and `wait` reject with for an answer of a rejected or failed result, beside its problem. */
function thrownFor(answer: WowProblemError): Error[] {
  const { problem, result, cause } = answer;
  if (result?.status === CommandResultStatus.REJECTED)
    return [answer, new CommandRejectedError(result, { problem, cause })];
  return result?.status === CommandResultStatus.FAILED
    ? [answer, new CommandFailedError(result, { problem, cause })]
    : [answer];
}

describe('what an answer says of an earlier attempt', () => {
  it.each(TABLE.answers)('is $earlier for $what', async row => {
    const { body, status, earlier } = row;
    const sent = body.result
      ? { ...body, result: { ...TABLE.result, ...body.result } }
      : body;
    const answer = new WowProblemError(
      await readProblem(new Response(JSON.stringify(sent), { status })),
    );
    for (const error of thrownFor(answer)) {
      expect(settlesCommand(error)).toBe(earlier === 'settled');
      expect(failedAfterCommand(error)).toBe(earlier === 'failed-after');
      expect(mayHaveCommitted(error)).toBe(row.mayHaveCommitted);
    }
    // A stream emits the result alone: it is judged as the problem it would have been answered with.
    if (answer.result !== undefined) {
      expect(settlesCommand(answer.result)).toBe(earlier === 'settled');
      expect(failedAfterCommand(answer.result)).toBe(
        earlier === 'failed-after',
      );
      expect(mayHaveCommitted(answer.result)).toBe(row.mayHaveCommitted);
    }
  });

  it.each([
    [Stage.ACCEPTED, false],
    [Stage.COMMITTED, true],
    [Stage.HANDLED, true],
  ])('is settled by a result that succeeded at %s: %s', (stage, settles) => {
    const succeeded = commandResultOf(
      { type: { context: 'shop', name: 'cart' }, tenantId: 't1', id: 'c1' },
      {
        hop:
          stage === Stage.HANDLED
            ? { stage, context: 'shop', subscription: 'wow.snapshot' }
            : { stage, context: 'shop' },
      },
    );
    expect(settlesCommand(succeeded)).toBe(settles);
    expect(failedAfterCommand(succeeded)).toBe(false);
    expect(mayHaveCommitted(succeeded)).toBe(true);
  });

  it('takes a succeeded result without a hop, which no service writes, for nothing settled', async () => {
    const body = JSON.stringify({ result: { status: 'succeeded' } });
    const problem = await readProblem(new Response(body, { status: 502 }));
    expect(settlesCommand(new WowProblemError(problem))).toBe(false);
    expect(mayHaveCommitted(new WowProblemError(problem))).toBe(true);
  });

  /** A failed result the client threw on its own, no problem beside it. */
  const failed = (code: string, more: Partial<RefusedResult> = {}) =>
    new CommandFailedError({
      ...commandResultOf(
        { type: { context: 'shop', name: 'cart' }, tenantId: 't1', id: 'c1' },
        {
          status: CommandResultStatus.FAILED,
          error: { code, message: 'Said' },
        },
      ),
      ...more,
    } as RefusedResult);

  it.each<[boolean, string, unknown]>([
    [true, 'a failure at the commit', failed('wow.command.failed')],
    // One of no correlation id says nothing of a saga.
    [true, 'no correlation id', failed('a.b', { correlationId: undefined })],
    [false, 'contended writers', failed('wow.command.contended')],
    [
      false,
      'a refusal at admission',
      failed('a.b', { hop: { stage: Stage.ACCEPTED, context: 'shop' } }),
    ],
    [
      false,
      'a result that is null',
      new WowProblemError({
        type: 'about:blank',
        title: 'x',
        status: 422,
        code: 'a.b',
        result: null as unknown as RefusedResult,
      }),
    ],
    [false, 'a lost answer', new TypeError('Failed to fetch')],
    [false, 'nothing', undefined],
  ])('is settled: %s, for %s', (settles, _what, error) => {
    expect(settlesCommand(error)).toBe(settles);
    expect(failedAfterCommand(error)).toBe(false);
    // Each says that nothing was carried out, or is no answer to judge.
    expect(mayHaveCommitted(error)).toBe(false);
  });
});
