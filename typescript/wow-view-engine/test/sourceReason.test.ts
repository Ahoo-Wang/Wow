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

import { describe, expect, it } from 'vitest';
import {
  problemReason,
  problemReasonSync,
  sourceFailure,
  sourceReason,
} from '../src/runtime/failure/sourceReason.js';
import { QueryErrorCodes } from '@ahoo-wang/wow-client/dsl';
import { readProblem, WowProblemError } from '@ahoo-wang/wow-client/errors';

/**
 * A rejection shaped like fetcher's `ExchangeError`: the engine reads an
 * exchange by what it offers, not by its class.
 */
function exchangeError(
  body: unknown,
  status = 400,
  message = 'Request failed with status code 400 for http://svc/x/snapshot/paged',
) {
  return Object.assign(new Error(message), {
    exchange: {
      response: { status },
      extractResult: () =>
        body instanceof Error ? Promise.reject(body) : Promise.resolve(body),
    },
  });
}

describe('sourceReason', () => {
  it('says what the service said, not what the HTTP client said', async () => {
    await expect(
      sourceReason(
        exchangeError({
          type: 'urn:wow:error:wow.query.invalid',
          title: 'Invalid query',
          status: 400,
          code: 'wow.query.invalid',
          detail: 'The page window 12000 exceeds 10000.',
        }),
      ),
    ).resolves.toBe('The page window 12000 exceeds 10000.');
  });

  it('falls back to the problem’s title, then its code', async () => {
    await expect(
      sourceReason(
        exchangeError({ type: 'about:blank', title: 'Not Found', status: 404 }),
      ),
    ).resolves.toBe('Not Found');
    await expect(
      sourceReason(exchangeError({ code: 'wow.query.failed', detail: ' ' })),
    ).resolves.toBe('wow.query.failed');
  });

  it('reads the problem a WowProblemError carries, and its first coded violation', async () => {
    const problem = {
      type: 'urn:wow:error:wow.query.invalid',
      title: 'Invalid query',
      status: 400,
      code: 'wow.query.invalid',
      detail: 'The query failed admission.',
      violations: [
        { path: 'x', code: '', message: 'no code' },
        {
          path: 'state.sku',
          code: QueryErrorCodes.UNKNOWN_FIELD,
          message: ' ',
        },
      ],
    };
    await expect(
      sourceFailure(
        Object.assign(new Error('[wow.query.invalid] …'), {
          problem,
          status: 400,
        }),
      ),
    ).resolves.toEqual({
      reason: 'The query failed admission.',
      violation: {
        code: QueryErrorCodes.UNKNOWN_FIELD,
        path: 'state.sku',
        message: 'The query failed admission.',
      },
      code: 'wow.query.invalid',
      status: 400,
    });
  });

  it('says only the status when the body names nothing — never the URL', async () => {
    for (const body of [null, 'Bad Gateway', {}, new Error('not json')]) {
      const reason = await sourceReason(exchangeError(body, 502));
      expect(reason).toBe('HTTP 502');
      expect(reason).not.toContain('http://');
    }
  });

  // Of an exchange read without wow-client, by the same rule (#10541).
  it.each<[string, number, object, string | undefined]>([
    ['a gateway’s own', 502, { code: 'BAD_GATEWAY' }, undefined],
    ['a gateway’s own on a 429', 429, { code: 'TOO_MANY' }, undefined],
    [
      'a domain’s, beside its retry',
      503,
      { code: 'shop.cart.busy', retry: 'none' },
      'shop.cart.busy',
    ],
    ['a framework one', 503, { code: 'wow.node.closing' }, 'wow.node.closing'],
    ['a refusal’s', 422, { code: 'shop.sold-out' }, 'shop.sold-out'],
    [
      'one only the type names',
      503,
      { type: 'urn:wow:error:shop.cart.busy' },
      'shop.cart.busy',
    ],
    [
      'CoSec’s own, which carries no retry',
      503,
      {
        type: 'https://cosec.ahoo.me/problems/unavailable',
        code: 'UNAVAILABLE',
      },
      undefined,
    ],
  ])(
    'takes a 5xx’s or a 429’s code for the service’s only beside what every Wow problem carries: %s',
    async (_whose, status, body, code) => {
      const failure = await sourceFailure(exchangeError(body, status));
      expect(failure.code).toBe(code);
      expect(failure.status).toBe(status);
    },
  );

  it('reads every code as wow-client reads it, whose rule it writes again', async () => {
    const codes = [undefined, 7, 'BAD_GATEWAY', 'shop.sold-out', 'wow.x'];
    const types = [
      undefined,
      'about:blank',
      'urn:wow:error:shop.sold-out',
      'https://cosec.ahoo.me/problems/unavailable',
    ];
    const retries = [undefined, null, 'none', 'elsewhere'];
    for (const status of [400, 404, 409, 429, 499, 500, 502, 503, 504])
      for (const code of codes)
        for (const type of types)
          for (const retry of retries) {
            // Of words, so that a body without a code is read as well.
            const body = { detail: 'x', code, type, retry };
            const response = new Response(JSON.stringify(body), { status });
            const read = await sourceFailure(exchangeError(body, status));
            expect(read.code, `${status} ${JSON.stringify(body)}`).toBe(
              new WowProblemError(await readProblem(response)).code,
            );
          }
  });

  it('says a gateway’s own code as the reason, though it decides nothing', async () => {
    const response = new Response('{"status":503,"code":"NO_UPSTREAM"}', {
      status: 503,
    });
    const error = new WowProblemError(await readProblem(response));
    await expect(sourceFailure(error)).resolves.toEqual({
      reason: 'NO_UPSTREAM',
      status: 503,
    });
  });

  it('keeps the status of a problem without words, a gateway’s over HTTP/2', async () => {
    const problem = { type: 'about:blank', title: '', status: 502 };
    await expect(
      sourceFailure(Object.assign(new Error('502 '), { problem })),
    ).resolves.toEqual({ reason: 'HTTP 502', status: 502 });
  });

  it('marks fetch’s own TypeError unreachable, bare or as an exchange’s cause', async () => {
    await expect(
      sourceFailure(new TypeError('Failed to fetch')),
    ).resolves.toEqual({ reason: 'Failed to fetch', unreachable: true });
    await expect(
      sourceFailure(
        Object.assign(new Error('Load failed'), {
          cause: new TypeError('Load failed'),
          exchange: { response: undefined },
        }),
      ),
    ).resolves.toEqual({ reason: 'Load failed', unreachable: true });
    // One the service answered is not: it was reached.
    await expect(
      sourceFailure(
        Object.assign(new TypeError('x'), {
          exchange: { response: { status: 502 } },
        }),
      ),
    ).resolves.toEqual({ reason: 'HTTP 502', status: 502 });
    await expect(sourceFailure(new Error('gateway down'))).resolves.toEqual({
      reason: 'gateway down',
    });
    // A pre-send client refusal extends TypeError with name WowRequestError:
    // nothing was sent, so it is never unreachable (#10573).
    const requestError = Object.assign(
      new TypeError('The path /orders/{id} needs id.'),
      { name: 'WowRequestError' },
    );
    await expect(sourceFailure(requestError)).resolves.toEqual({
      reason: 'The path /orders/{id} needs id.',
    });
    await expect(
      sourceFailure(
        Object.assign(new Error('ship failed'), { cause: requestError }),
      ),
    ).resolves.toEqual({ reason: 'ship failed' });
    await expect(
      sourceFailure(
        Object.assign(new Error('ship failed'), {
          cause: requestError,
          exchange: { response: undefined },
        }),
      ),
    ).resolves.toEqual({ reason: 'The path /orders/{id} needs id.' });
  });

  it('reads anything else by its own message', async () => {
    await expect(sourceReason(new Error('gateway down'))).resolves.toBe(
      'gateway down',
    );
    await expect(sourceReason('refused')).resolves.toBe('refused');
    await expect(
      sourceReason(Object.assign(new Error('x'), { exchange: null })),
    ).resolves.toBe('x');
  });

  it('caches problemReason with sourceFailure so one-shot exchange bodies work on repeated reads (#9930)', async () => {
    let reads = 0;
    const oneShot = Object.assign(new Error('HTTP 503'), {
      exchange: {
        response: { status: 503 },
        extractResult: () => {
          reads++;
          if (reads > 1) return Promise.reject(new Error('body used already'));
          return Promise.resolve({
            status: 503,
            title: 'Service Unavailable',
            detail: 'Version catalog is warming up',
          });
        },
      },
    });
    await expect(problemReason(oneShot)).resolves.toBe(
      'Version catalog is warming up',
    );
    await expect(problemReason(oneShot)).resolves.toBe(
      'Version catalog is warming up',
    );
    await expect(sourceReason(oneShot)).resolves.toBe(
      'Version catalog is warming up',
    );
    expect(reads).toBe(1);

    // Calling sourceReason first also populates the cache for problemReason.
    let secondReads = 0;
    const oneShotSecond = Object.assign(new Error('HTTP 503'), {
      exchange: {
        response: { status: 503 },
        extractResult: () => {
          secondReads++;
          if (secondReads > 1)
            return Promise.reject(new Error('body used already'));
          return Promise.resolve({
            status: 503,
            detail: 'Catalog warming',
          });
        },
      },
    });
    await expect(sourceReason(oneShotSecond)).resolves.toBe('Catalog warming');
    await expect(problemReason(oneShotSecond)).resolves.toBe('Catalog warming');
    expect(secondReads).toBe(1);
  });

  it('rejects non-problem 5xx gateway JSON bodies while keeping RFC 9457 problems (#9930)', async () => {
    const gatewayCodeOnly = exchangeError(
      { code: 'ECONNREFUSED', errno: -61, address: '10.0.0.4' },
      502,
    );
    const gatewayWithTitle = exchangeError(
      { title: 'connect ECONNREFUSED 10.0.0.4:8080', code: 'ECONNREFUSED' },
      502,
    );
    await expect(problemReason(gatewayCodeOnly)).resolves.toBeNull();
    await expect(problemReason(gatewayWithTitle)).resolves.toBeNull();
    expect(
      problemReasonSync(
        Object.assign(new Error('502'), {
          status: 502,
          problem: {
            title: 'connect ECONNREFUSED 10.0.0.4:8080',
            code: 'ECONNREFUSED',
          },
        }),
      ),
    ).toBeNull();

    // RFC 9457 problem on 503 still surfaces its detail.
    const rfcProblem = exchangeError(
      {
        status: 503,
        title: 'Service Unavailable',
        detail: 'Catalog service unavailable',
      },
      503,
    );
    await expect(problemReason(rfcProblem)).resolves.toBe(
      'Catalog service unavailable',
    );
  });
});
