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
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CommandClient,
  CommandRejectedError,
  FrameworkErrorCodes,
  mayHaveCommitted,
  readProblem,
  type RetryAdvice,
  type RoutingManifest,
  WowProblemError,
} from '../src/index.js';
import {
  jsonResponse,
  sseResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub.js';

interface ProblemRow {
  readonly what: string;
  readonly status: number;
  readonly body: unknown;
  readonly hasResult: boolean;
  readonly code: string | null;
  readonly retry: RetryAdvice;
  readonly outcome: 'rejected' | 'problem';
  readonly mayHaveCommitted: boolean;
}

interface ResponseRow {
  readonly what: string;
  readonly body: unknown;
  readonly outcome: 'succeeded' | 'rejected' | 'unknown';
}

interface StreamEvent {
  readonly event: string | null;
  readonly data?: unknown;
  readonly rawData?: string;
}

interface StreamRow {
  readonly what: string;
  readonly events: readonly StreamEvent[];
  readonly stages: readonly string[];
  readonly outcome: 'complete' | 'unknown';
}

const TABLE = JSON.parse(
  readFileSync(
    new URL(
      '../../../edge/client/src/test/resources/command-answers.json',
      import.meta.url,
    ),
    'utf8',
  ),
) as {
  readonly problems: readonly ProblemRow[];
  readonly responses: readonly ResponseRow[];
  readonly streams: readonly StreamRow[];
};

const MANIFEST: RoutingManifest = {
  format: 1,
  contexts: [
    {
      name: 'shop',
      aggregates: [
        {
          name: 'cart',
          commands: [
            {
              name: 'AddItem',
              routes: [
                { method: 'POST', path: '/shop/cart/{id}/add-item' },
                { method: 'POST', path: '/shop/cart/add-item' },
              ],
            },
          ],
        },
      ],
    },
  ],
};

const commands = () =>
  new CommandClient({ fetcher: testFetcher() }, { manifest: MANIFEST });

const REQUEST = {
  command: 'shop.cart.AddItem',
  aggregateId: 'cart-1',
  body: { sku: 'sku-1' },
  requestId: 'r-1',
};

afterEach(() => vi.unstubAllGlobals());

describe('cross-language command and problem answers fixture', () => {
  it.each(TABLE.problems)('problem: $what', async row => {
    const bodyText = JSON.stringify(row.body);
    const problem = await readProblem(
      new Response(bodyText, {
        status: row.status,
        headers: { 'Content-Type': 'application/problem+json' },
      }),
    );
    const wrapped = new WowProblemError(problem);
    expect(problem.result !== undefined).toBe(row.hasResult);
    expect(wrapped.code ?? null).toBe(row.code);
    expect(wrapped.retry).toBe(row.retry);
    expect(mayHaveCommitted(wrapped)).toBe(row.mayHaveCommitted);

    stubFetch(
      () =>
        new Response(bodyText, {
          status: row.status,
          headers: { 'Content-Type': 'application/problem+json' },
        }),
    );
    const thrown = await commands()
      .wait(REQUEST)
      .catch((error: unknown) => error);
    if (row.outcome === 'rejected') {
      expect(thrown).toBeInstanceOf(CommandRejectedError);
    } else {
      expect(thrown).toBeInstanceOf(WowProblemError);
      expect(thrown).not.toBeInstanceOf(CommandRejectedError);
    }
    expect(mayHaveCommitted(thrown)).toBe(row.mayHaveCommitted);
  });

  it.each(TABLE.responses)('2xx response: $what', async row => {
    stubFetch(() => jsonResponse(row.body));
    if (row.outcome === 'succeeded') {
      const result = await commands().wait(REQUEST);
      expect(result.status).toBe('succeeded');
      return;
    }
    const thrown = await commands()
      .wait(REQUEST)
      .catch((error: unknown) => error);
    if (row.outcome === 'rejected') {
      expect(thrown).toBeInstanceOf(CommandRejectedError);
    } else {
      expect(thrown).toBeInstanceOf(WowProblemError);
      expect(thrown).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        retry: 'same-request',
      });
    }
  });

  it.each(TABLE.streams)('SSE stream: $what', async row => {
    const payload = row.events
      .map(ev => {
        const eventLine = ev.event === null ? '' : `event: ${ev.event}\n`;
        const dataText =
          ev.rawData !== undefined ? ev.rawData : JSON.stringify(ev.data);
        return `${eventLine}data: ${dataText}\n\n`;
      })
      .join('');
    stubFetch(() => sseResponse(payload));
    const stream = await commands().stream(REQUEST);
    const emitted: string[] = [];
    let failure: unknown;
    try {
      for await (const result of stream) {
        emitted.push(result.hop.stage);
      }
    } catch (error) {
      failure = error;
    }
    expect(emitted).toEqual(row.stages);
    if (row.outcome === 'complete') {
      expect(failure).toBeUndefined();
    } else {
      expect(failure).toBeInstanceOf(WowProblemError);
      expect(failure).toMatchObject({
        code: FrameworkErrorCodes.COMMAND_UNKNOWN,
        retry: 'same-request',
      });
    }
  });
});
