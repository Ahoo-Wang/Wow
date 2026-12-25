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
 * Problems as a client reads them: retries, Retry-After, codes, extensions, and
 * a status that is no problem.
 */

import { readFileSync } from 'node:fs';
import { describe, expect, expectTypeOf, it } from 'vitest';
import {
  type Problem,
  type RetryAdvice,
  isProblem,
  mayHaveCommitted,
  readProblem,
  retryOf,
  toWowProblemError,
  WowProblemError,
} from '../src/index.js';
import { fromGateway, parseRetryAfter } from '../src/problem.js';

describe('problems', () => {
  it('reads what a retry may do from the problem, else from the catalog', () => {
    const problem = (status: number, members: Record<string, unknown>) => ({
      type: 'about:blank',
      title: 'T',
      status,
      ...members,
    });
    // The member every problem a Wow service writes carries wins.
    expect(
      retryOf(problem(503, { code: 'wow.command.unknown', retry: 'none' })),
    ).toBe('none');
    expect(retryOf(problem(503, { code: 'wow.command.unknown' }))).toBe(
      'same-request',
    );
    expect(retryOf(problem(429, { code: 'wow.query.busy' }))).toBe(
      'new-request',
    );
    // A query that ran out of time would run as long again (decision D254 ③).
    expect(retryOf(problem(504, { code: 'wow.query.timeout' }))).toBe('none');
    expect(retryOf(problem(409, { code: 'wow.aggregate.exists' }))).toBe(
      'none',
    );
    // A framework code a later release added is read by the problem's retry
    // member: the set of codes is open (#8484).
    expect(
      retryOf(
        problem(504, { code: 'wow.command.later', retry: 'same-request' }),
      ),
    ).toBe('same-request');
    expect(
      retryOf(problem(503, { code: 'wow.node.later', retry: 'new-request' })),
    ).toBe('new-request');
    expect(fromGateway(problem(504, { code: 'wow.query.timeout' }))).toBe(
      false,
    );
    const busy = new WowProblemError(
      problem(429, { code: 'wow.query.busy', retry: 'new-request' }) as never,
    );
    expect(busy.retryAfterMs).toBe(1000);
    expect(
      new WowProblemError(
        problem(409, { code: 'wow.aggregate.exists' }) as never,
      ).retryAfterMs,
    ).toBeUndefined();
  });

  // Shared rows with Kotlin `ProblemsTest`, by name: the answer's status and
  // body, what a retry may do, and whether a client itself asks again (here a
  // query's stream alone: a command is never sent again by this package).
  it.each<
    [name: string, status: number, body: string, RetryAdvice, again: boolean]
  >([
    ["a proxy's 500 page", 500, '<html>Oops</html>', 'same-request', false],
    [
      "a gateway's 502 page",
      502,
      '<html>Bad Gateway</html>',
      'same-request',
      false,
    ],
    [
      "a gateway's 504 page",
      504,
      '<html>Gateway Timeout</html>',
      'same-request',
      false,
    ],
    [
      "a CDN's 524 page",
      524,
      '<html>A timeout occurred</html>',
      'same-request',
      false,
    ],
    [
      'a 502 whose body has its own status',
      502,
      '{"status":1,"message":"x"}',
      'same-request',
      false,
    ],
    ["a proxy's 503 page", 503, 'Unavailable', 'same-request', true],
    ["a proxy's 429 page", 429, 'Slow down', 'same-request', true],
    ["a proxy's 403 page", 403, '<html>Forbidden</html>', 'none', false],
    [
      "a service's 500 without a code",
      500,
      '{"type":"about:blank","title":"Internal Server Error","status":500,"retry":"none"}',
      'none',
      false,
    ],
    [
      'a failed command',
      500,
      '{"status":500,"code":"wow.command.failed"}',
      'none',
      false,
    ],
  ])(
    "reads an answer that says nothing of a command's outcome as no decided failure (#10452): %s",
    async (_name, status, body, retry, again) => {
      const error = new WowProblemError(
        await readProblem(new Response(body, { status })),
      );
      expect(error.status).toBe(status);
      expect(error.retry).toBe(retry);
      expect(error.retry !== 'none' && !fromGateway(error.problem)).toBe(again);
    },
  );

  // Shared rows with Kotlin `ProblemsTest`, by name: the answer's status and
  // body, the code and the advice both clients read, and whether a client asks
  // again itself.
  it.each<
    [
      name: string,
      status: number,
      body: string,
      code: string | undefined,
      RetryAdvice,
      again: boolean,
    ]
  >([
    [
      "a gateway's 502 with a code of its own",
      502,
      '{"status":502,"code":"BAD_GATEWAY","message":"upstream reset"}',
      undefined,
      'same-request',
      false,
    ],
    [
      'the same without a status',
      502,
      '{"code":"BAD_GATEWAY"}',
      undefined,
      'same-request',
      false,
    ],
    [
      "a gateway's 503 with a code of its own",
      503,
      '{"status":503,"code":"NO_UPSTREAM"}',
      undefined,
      'same-request',
      true,
    ],
    [
      "a gateway's 429 with a code of its own",
      429,
      '{"code":"TOO_MANY"}',
      undefined,
      'same-request',
      true,
    ],
    [
      "a gateway's 403 with a code of its own",
      403,
      '{"status":403,"code":"BLOCKED"}',
      'BLOCKED',
      'none',
      false,
    ],
    [
      "a domain's 503",
      503,
      '{"status":503,"code":"shop.cart.busy","retry":"none"}',
      'shop.cart.busy',
      'none',
      false,
    ],
    [
      "a domain's 503 a retry may get past",
      503,
      '{"code":"shop.cart.busy","retry":"same-request"}',
      'shop.cart.busy',
      'same-request',
      true,
    ],
    [
      "a domain's 503 with an advice of a later release",
      503,
      '{"code":"shop.cart.busy","retry":"elsewhere"}',
      'shop.cart.busy',
      'none',
      false,
    ],
    [
      'a framework code without an advice',
      503,
      '{"code":"wow.node.closing"}',
      'wow.node.closing',
      'same-request',
      true,
    ],
    [
      'a code only the type names',
      503,
      '{"type":"urn:wow:error:wow.node.closing"}',
      'wow.node.closing',
      'same-request',
      true,
    ],
    [
      "a gateway's 502 whose type names nothing of Wow's",
      502,
      '{"type":"https://gateway.example/reset"}',
      undefined,
      'same-request',
      false,
    ],
    ['an advice alone', 502, '{"retry":"none"}', undefined, 'none', false],
    [
      "a domain's 503 only its type tells as Wow's",
      503,
      '{"type":"urn:wow:error:shop.cart.busy","status":503,"code":"shop.cart.busy"}',
      'shop.cart.busy',
      'none',
      false,
    ],
    [
      "a gateway's 502 whose result is null",
      502,
      '{"code":"SYSTEM_ERROR","message":"x","result":null}',
      undefined,
      'same-request',
      false,
    ],
    [
      'the same with a status',
      502,
      '{"status":502,"code":"SYSTEM_ERROR","message":"x","result":null}',
      undefined,
      'same-request',
      false,
    ],
    [
      "CoSec's own 503",
      503,
      '{"type":"https://cosec.ahoo.me/problems/unavailable","status":503,"code":"UNAVAILABLE"}',
      undefined,
      'same-request',
      true,
    ],
    [
      "CoSec's own 429",
      429,
      '{"type":"https://cosec.ahoo.me/problems/too-many-requests","status":429,"code":"TOO_MANY_REQUESTS"}',
      undefined,
      'same-request',
      true,
    ],
  ])(
    "reads a code as the service's only beside what every Wow problem carries (#10541): %s",
    async (_name, status, body, code, retry, again) => {
      const error = new WowProblemError(
        await readProblem(new Response(body, { status })),
      );
      expect(error.status).toBe(status);
      expect(error.code).toBe(code);
      expect(error.result).toBeUndefined();
      // A body given as it is, an `error` event's say, by the same rule.
      const raw = { ...(JSON.parse(body) as Problem), status };
      expect(retryOf(raw)).toBe(retry);
      expect(new WowProblemError(raw)).toMatchObject({ retry, status });
      expect(new WowProblemError(raw).code).toBe(code);
      expect(error.retry).toBe(retry);
      expect(error.retry !== 'none' && !fromGateway(error.problem)).toBe(again);
    },
  );

  it("keeps a gateway's own code as the detail of a body without one (#10541)", async () => {
    // Shared with Kotlin `ProblemsTest`: it decides nothing, and names the cause.
    const read = async (status: number, body: string) =>
      new WowProblemError(await readProblem(new Response(body, { status })));
    const bare = await read(503, '{"status":503,"code":"NO_UPSTREAM"}');
    expect(bare.code).toBeUndefined();
    expect(bare.problem.detail).toBe('NO_UPSTREAM');
    expect(bare.message).toBe('503 NO_UPSTREAM');
    const told = await read(502, '{"code":"BAD_GATEWAY","detail":"reset"}');
    expect(told.problem.detail).toBe('reset');
    // One that is read as the code is not said twice.
    const refused = await read(403, '{"code":"BLOCKED"}');
    expect(refused.code).toBe('BLOCKED');
    expect(refused.problem.detail).toBeUndefined();
  });

  it.each<[string, object, string | undefined]>([
    ["a gateway's own", { code: 'NOT_FOUND', message: 'no route' }, undefined],
    ["a service's error that is only HTTP's", { retry: 'none' }, undefined],
    ['a framework one', { code: 'wow.query.x' }, 'wow.query.x'],
    ["a domain's, beside its retry", { code: 'a.b', retry: 'none' }, 'a.b'],
    ['one the type names', { type: 'urn:wow:error:a.b' }, 'a.b'],
    [
      "a peer's status passed on",
      { code: 'http.404', retry: 'none' },
      undefined,
    ],
    [
      'one of a context named http',
      { code: 'http.down', retry: 'none' },
      'http.down',
    ],
  ])(
    'tells at any status whether a Wow service wrote the code: %s',
    async (_whose, body, serviceCode) => {
      for (const status of [404, 405, 502]) {
        const error = new WowProblemError(
          await readProblem(new Response(JSON.stringify(body), { status })),
        );
        expect(error.serviceCode).toBe(serviceCode);
      }
    },
  );

  it('reads Retry-After as seconds or a date', () => {
    expect(parseRetryAfter('2')).toBe(2000);
    expect(
      parseRetryAfter(
        'Wed, 21 Oct 2015 07:28:05 GMT',
        Date.UTC(2015, 9, 21, 7, 28, 0),
      ),
    ).toBe(5000);
    expect(parseRetryAfter('soon')).toBeUndefined();
    expect(parseRetryAfter(null)).toBeUndefined();
  });

  it('reads a Retry-After that is neither delay seconds nor an HTTP date as absent, as the Kotlin client does (#9237)', () => {
    const now = Date.parse('2026-10-20T10:00:00Z');
    // Shared table with Kotlin `ProblemsTest` (`Problems.retryAfterOf`):
    // every row must agree between the two clients.
    const table: readonly (readonly [string, number | undefined])[] = [
      ['0', 0],
      ['5', 5000],
      ['+5', undefined],
      ['-5', undefined],
      ['05', 5000],
      [' 7 ', 7000],
      ['5.5', undefined],
      ['1e3', undefined],
      ['2147483648', 2_147_483_648_000],
      ['9007199254740', 9_007_199_254_740_000],
      ['9007199254741', undefined],
      ['4611686018427388', undefined],
      ['1797120000000000000', undefined],
      ['9223372036854775807', undefined],
      ['99999999999999999999', undefined],
      ['9'.repeat(400), undefined],
      ['Tue, 20 Oct 2026 10:00:05 GMT', 5000],
      ['TUE, 20 OCT 2026 10:00:05 GMT', 5000],
      ['tue, 20 oct 2026 10:00:05 gmt', 5000],
      ['Tue, 20 Oct 2026 10:00:05 +0000', 5000],
      ['Tue, 20 Oct 2026 10:00:05 -0000', 5000],
      ['Tue, 20 Oct 2026 09:00:05 -0100', 5000],
      ['Tue, 20 Oct 2026 15:00:05 +0100', 14_405_000],
      ['Tue, 20 Oct 2026 15:00:05 +010001', undefined],
      ['Tue, 20 Oct 2026 15:00:05 -010001', undefined],
      ['Tue, 20 Oct 2026 15:00:05 +01', undefined],
      ['Tue, 20 Oct 2026 10:00:05 +00:00', undefined],
      ['Tue, 20 Oct 2026 10:00:05 Z', undefined],
      ['Tue, 20 Oct 2026 10:00 GMT', 0],
      ['Tue, 20 Oct 2026 10:00:05 GMT ', 5000],
      ['Tue, 20 Oct 2026\t10:00:05 GMT', undefined],
      ['Tue, 20 Oct 2026 5:00:05 GMT', undefined],
      ['Tue, 20 Oct 2026 10:5:05 GMT', undefined],
      ['Tue, 20 Oct 2026 10:00:5 GMT', undefined],
      ['20 Oct 20260 10:00:05 GMT', undefined],
      ['06 Nov +12345 08:49:37 GMT', undefined],
      ['06 Nov +300000000 08:49:37 GMT', undefined],
      ['Tue, 20 Oct 94 10:00:05 GMT', undefined],
      ['Sunday, 06-Nov-94 08:49:37 GMT', undefined],
      ['Sun Nov  6 08:49:37 1994', undefined],
      ['Fri, 31 Dec 9999 23:59:59 GMT', 251_609_810_399_000],
      ['Tue, 20 Oct 2026 10:00:05 UTC', undefined],
      ['20 Oct 2026 10:00:05 GMT', 5000],
      ['20 oct 2026 10:00:05 gmt', 5000],
      ['Tue, 20 Oct 202610:00:05 GMT', undefined],
      ['Tue, 20 Oct 2026 09:00:00 GMT', 0],
      ['Mon, 20 Oct 2026 10:00:05 GMT', undefined],
      ['Tue, 20 Oct 2026 10:00:05 -1900', undefined],
      ['Tue, 20 Oct 2026 10:00:05 +1801', undefined],
      ['Tue, 20 Oct 2026 10:00:05 +0160', undefined],
      ['Tue, 20 Oct 2026 10:00:60 GMT', undefined],
      ['Tue, 20 Oct 2026 10:60:00 GMT', undefined],
      ['Tue, 20 Oct 2026 24:00:00 GMT', undefined],
      ['31 Apr 2026 10:00:05 GMT', undefined],
      ['29 Feb 2026 10:00:05 GMT', undefined],
      ['00 Oct 2026 10:00:05 GMT', undefined],
      ['9_007_199_254_740', undefined],
      ['123a', undefined],
      ['', undefined],
    ];
    for (const [value, expected] of table) {
      expect(parseRetryAfter(value, now), value.slice(0, 40)).toBe(expected);
    }

    // Valid leap day, boundary offsets, and local-vs-UTC weekday across offset (#9349).
    expect(
      parseRetryAfter(
        'Tue, 29 Feb 2028 10:00:05 GMT',
        Date.parse('2028-02-29T10:00:00Z'),
      ),
    ).toBe(5000);
    expect(
      parseRetryAfter(
        'Tue, 20 Oct 2026 00:30:05 +0100',
        Date.parse('2026-10-19T23:30:00Z'),
      ),
    ).toBe(5000);
    expect(
      parseRetryAfter(
        'Tue, 20 Oct 2026 10:00:05 +1800',
        Date.parse('2026-10-19T16:00:00Z'),
      ),
    ).toBe(5000);
    expect(
      parseRetryAfter(
        'Tue, 20 Oct 2026 10:00:05 -1800',
        Date.parse('2026-10-21T04:00:00Z'),
      ),
    ).toBe(5000);
    // Impossible date on a 30-day month at the day before is rejected rather than rolled over.
    expect(
      parseRetryAfter(
        '31 Apr 2026 10:00:05 GMT',
        Date.parse('2026-04-30T10:00:00Z'),
      ),
    ).toBeUndefined();
    expect(
      parseRetryAfter(
        'Tue, 20 Oct 2026 10:00:60 GMT',
        Date.parse('2026-10-20T09:59:00Z'),
      ),
    ).toBeUndefined();

    const earlierNow = Date.UTC(2015, 9, 21, 7, 28, 0);
    // `Date.parse` reads each of these as some date; RFC 9110 reads none.
    for (const value of ['1.5', '-1', '+2', 'March 7', '1e3'])
      expect(parseRetryAfter(value, earlierNow), value).toBeUndefined();
    // RFC 1123's forms, as `DateTimeFormatter.RFC_1123_DATE_TIME` reads them.
    expect(parseRetryAfter('21 Oct 2015 07:28:05 GMT', earlierNow)).toBe(5000);
    expect(parseRetryAfter('Wed, 21 Oct 2015 08:28:05 +0100', earlierNow)).toBe(
      5000,
    );
    // So the catalog's wait applies to a problem whose header says nothing or overflows.
    for (const header of ['1.5', '99999999999999999999', '9'.repeat(400)]) {
      const busy = new WowProblemError(
        {
          type: 'urn:wow:error:wow.query.busy',
          title: 'Query busy',
          status: 429,
          code: 'wow.query.busy',
        },
        { retryAfterMs: parseRetryAfter(header, now) },
      );
      expect(busy.retryAfterMs, header.slice(0, 40)).toBe(1000);
    }
  });

  it.each<[string, Problem, RetryAdvice]>([
    [
      'unknown retry with retryable catalog code falls back to catalog',
      {
        type: 'urn:wow:error:wow.storage.unavailable',
        title: 'T',
        status: 503,
        code: 'wow.storage.unavailable',
        retry: 'after-restart',
      },
      'same-request',
    ],
    [
      'unknown retry with non-retryable catalog code falls back to none',
      {
        type: 'urn:wow:error:wow.aggregate.exists',
        title: 'T',
        status: 409,
        code: 'wow.aggregate.exists',
        retry: 'after-restart',
      },
      'none',
    ],
    [
      'unknown retry on bare gateway status falls back to bare-status rule',
      {
        type: 'about:blank',
        title: 'T',
        status: 502,
        retry: 'after-restart',
      },
      'same-request',
    ],
  ])(
    'reads a retry value this client does not know as absent (%s)',
    async (_label, body, expected) => {
      // Kotlin's RetryAdvice may gain a case in a minor release; Problem.retry
      // stays open while retryOf and WowProblemError.retry normalise it.
      expectTypeOf<Problem['retry']>().toEqualTypeOf<
        RetryAdvice | (string & {}) | undefined
      >();
      expectTypeOf<WowProblemError['retry']>().toEqualTypeOf<RetryAdvice>();
      expect(retryOf(body)).toBe(expected);
      expect(new WowProblemError(body).retry).toBe(expected);
      const read = await readProblem(
        new Response(JSON.stringify(body), { status: body.status }),
      );
      expect(read.retry).toBe('after-restart');
      expect(new WowProblemError(read).retry).toBe(expected);
    },
  );

  it('reads the code from the type when the body names none', async () => {
    const problem = await readProblem(
      new Response(
        JSON.stringify({ type: 'urn:wow:error:wow.node.closing', status: 503 }),
        { status: 503, statusText: 'Service Unavailable' },
      ),
    );
    expect(problem).toMatchObject({
      code: 'wow.node.closing',
      title: 'Service Unavailable',
    });
  });

  it('gathers the extension members of a problem as its extensions', async () => {
    const boards = [{ id: 'b1', title: 'Ops' }];
    const problem = await readProblem(
      new Response(
        JSON.stringify({
          type: 'urn:wow:error:view-store.referenced-by-shared-dashboard',
          title: 'Unprocessable Content',
          status: 422,
          detail: 'Shown by shared dashboards.',
          instance: '/view-store/view/v1/claim-view',
          code: 'view-store.referenced-by-shared-dashboard',
          boards,
        }),
        { status: 422 },
      ),
    );
    expect(problem.extensions).toEqual({ boards });
    expect(problem.detail).toBe('Shown by shared dashboards.');
    const streamed = new WowProblemError({
      type: 'about:blank',
      title: 'Failed',
      status: 500,
      hint: 'x',
    } as Problem);
    expect(streamed.problem.extensions).toEqual({ hint: 'x' });
    const given = { type: 'x', title: 't', status: 500, extensions: { a: 1 } };
    expect(new WowProblemError(given).problem).toBe(given);
    expect(
      new WowProblemError({ type: 'x', title: 't', status: 500 }).problem
        .extensions,
    ).toBeUndefined();
  });

  it("reads the aggregate's version a problem answered as its version, not an extension (#7500)", async () => {
    // A state read below its minimum version answers the current one, as
    // the pages say ("the problem's `version`"), and a rejection the version
    // the next If-Match names (`Problem.version` of edge/http).
    const problem: Problem = await readProblem(
      new Response(
        JSON.stringify({
          type: 'urn:wow:error:wow.query.min-version-not-reached',
          title: 'Conflict',
          status: 409,
          code: 'wow.query.min-version-not-reached',
          retry: 'new-request',
          version: 7,
        }),
        { status: 409 },
      ),
    );
    const version: number | undefined = problem.version;
    expect(version).toBe(7);
    expect(problem.extensions).toBeUndefined();
  });

  it("declares every member a service's problem writes, as edge/http's Problem writes them (#7500)", () => {
    // Written by edge/http's TypeScriptProblemMembersTest from Problem.members().
    const { members } = JSON.parse(
      readFileSync(
        new URL('./fixtures/problem-members.json', import.meta.url),
        'utf8',
      ),
    ) as { members: string[] };
    // Every wire member of Problem (excluding client-derived extensions and
    // resultUnreadable): one the type lacks, or one it declares beyond them,
    // fails to compile.
    const declared = {
      type: true,
      title: true,
      status: true,
      detail: true,
      code: true,
      retry: true,
      violations: true,
      result: true,
      version: true,
    } satisfies Record<
      Exclude<keyof Problem, 'extensions' | 'resultUnreadable'>,
      true
    >;
    expect(Object.keys(declared).sort()).toEqual([...members].sort());
    // And none of them is read as an extension.
    const written = Object.fromEntries(members.map(member => [member, 1]));
    expect(
      new WowProblemError({ ...written, status: 409 } as unknown as Problem)
        .problem.extensions,
    ).toBeUndefined();
  });

  it('makes a problem of a status when the body is not one', async () => {
    const problem = await readProblem(
      new Response('oops', { status: 502, statusText: 'Bad Gateway' }),
    );
    expect(problem).toEqual({
      type: 'about:blank',
      title: 'Bad Gateway',
      status: 502,
    });
    const error = new WowProblemError(problem);
    expect(error.code).toBeUndefined();
    expect(error.isFramework).toBe(false);
    expect(error.message).toBe('502 Bad Gateway');
  });

  it('drops a nested CommandResult of an unsupported format while keeping status, code and retry advice (M3)', async () => {
    const problem = await readProblem(
      new Response(
        JSON.stringify({
          type: 'urn:wow:error:wow.command.busy',
          title: 'Command busy',
          status: 429,
          detail: 'Busy.',
          code: 'wow.command.busy',
          retry: 'same-request',
          result: { format: 2, commandId: 'c-1', status: 'failed' },
        }),
        { status: 429 },
      ),
    );
    expect(problem.status).toBe(429);
    expect(problem.code).toBe('wow.command.busy');
    expect(problem.retry).toBe('same-request');
    expect(problem.result).toBeUndefined();
    expect(problem.resultUnreadable).toBe(true);
    expect(problem.extensions).toBeUndefined();

    // Wire `resultUnreadable` key is stripped and never populates extensions or the flag.
    const spoofed = await readProblem(
      new Response(
        JSON.stringify({
          status: 422,
          code: 'shop.full',
          retry: 'none',
          resultUnreadable: true,
        }),
        { status: 422 },
      ),
    );
    expect(spoofed.resultUnreadable).toBeUndefined();
    expect(spoofed.extensions).toBeUndefined();
  });

  it('drops malformed nested results while keeping valid RefusedResults including null ref.id', async () => {
    const valid = {
      format: 1,
      commandId: 'c-1',
      requestId: 'r-1',
      correlationId: 'c-1',
      ref: {
        type: { context: 'shop', name: 'cart' },
        tenantId: 't1',
        id: null,
      },
      hop: { stage: 'accepted', context: 'shop' },
      function: {
        kind: 'command',
        context: 'shop',
        processor: 'cart',
        name: 'CreateCart',
      },
      status: 'rejected',
      error: { code: 'wow.command.invalid', message: 'Invalid.' },
      signalTime: 1,
    };
    const accepted = await readProblem(
      new Response(
        JSON.stringify({
          status: 400,
          code: 'wow.command.invalid',
          retry: 'none',
          result: valid,
        }),
        { status: 400 },
      ),
    );
    expect(accepted.result).toEqual(valid);

    const malformedCases = [
      { ...valid, ref: undefined },
      { ...valid, ref: {} },
      { ...valid, ref: { ...valid.ref, id: '(none)' } },
      { ...valid, ref: { ...valid.ref, id: '   ' } },
      { ...valid, commandId: ' ' },
      { ...valid, hop: undefined },
      {
        ...valid,
        function: {
          kind: 'command',
          context: '',
          processor: 'cart',
          name: 'CreateCart',
        },
      },
      { ...valid, signalTime: 1.5 },
      { ...valid, error: null },
      { ...valid, error: { code: ' ', message: 'bad' } },
      {
        ...valid,
        error: { code: 'shop.bad', message: 'bad', violations: 'not-array' },
      },
      { ...valid, status: 'succeeded' },
      { status: 'rejected', error: { code: 'shop.bad', message: 'no ref' } },
    ];
    for (const malformed of malformedCases) {
      const read = await readProblem(
        new Response(
          JSON.stringify({
            status: 422,
            code: 'shop.bad',
            retry: 'none',
            result: malformed,
          }),
          { status: 422 },
        ),
      );
      expect(read.result, JSON.stringify(malformed)).toBeUndefined();
      expect(read.code).toBe('shop.bad');
    }
  });

  it('converts only what a server answered', async () => {
    expect(await toWowProblemError(new Error('network'))).toBeUndefined();
    expect(await toWowProblemError(null)).toBeUndefined();
    const known = new WowProblemError({ type: 'x', title: 't', status: 500 });
    expect(await toWowProblemError(known)).toBe(known);
    expect(await toWowProblemError({ cause: known })).toBe(known);
    expect(
      await toWowProblemError({ exchange: { response: new Response('{}') } }),
    ).toBeUndefined();
  });

  it('defends against non-string code and type from reverse proxies or gateways (#8438)', async () => {
    expect(isProblem({ status: 503, code: 503 })).toBe(false);
    expect(isProblem({ status: 502, type: 42 })).toBe(false);
    expect(isProblem({ status: Number.NaN })).toBe(false);
    expect(isProblem([])).toBe(false);
    expect(isProblem({ status: 503 })).toBe(true);
    expect(
      isProblem({ status: 503, type: 'about:blank', code: 'wow.node.closing' }),
    ).toBe(true);

    // Gateway body {"status":503,"code":503}: drops numeric code, keeps same-request retry, isFramework does not throw.
    const numericCodeResponse = new Response(
      JSON.stringify({ status: 503, code: 503, detail: 'Upstream busy' }),
      { status: 503, statusText: 'Service Unavailable' },
    );
    const numericCodeProblem = await readProblem(numericCodeResponse);
    expect(numericCodeProblem.status).toBe(503);
    expect(numericCodeProblem.code).toBeUndefined();
    expect(numericCodeProblem.type).toBe('about:blank');
    expect(numericCodeProblem.detail).toBe('Upstream busy');
    expect(retryOf(numericCodeProblem)).toBe('same-request');
    const numericCodeError = await toWowProblemError({
      exchange: { response: numericCodeResponse },
    });
    expect(numericCodeError).toBeInstanceOf(WowProblemError);
    expect(numericCodeError?.status).toBe(503);
    expect(numericCodeError?.code).toBeUndefined();
    expect(numericCodeError?.retry).toBe('same-request');
    expect(numericCodeError?.isFramework).toBe(false);

    // Gateway body {"status":502,"type":42}: never throws TypeError in readProblem/toWowProblemError.
    const numericTypeResponse = new Response(
      JSON.stringify({ status: 502, type: 42, title: 99, retry: true }),
      { status: 502, statusText: 'Bad Gateway' },
    );
    const numericTypeError = await toWowProblemError({
      exchange: { response: numericTypeResponse },
    });
    expect(numericTypeError).toBeInstanceOf(WowProblemError);
    expect(numericTypeError?.status).toBe(502);
    expect(numericTypeError?.problem.type).toBe('about:blank');
    expect(numericTypeError?.problem.title).toBe('Bad Gateway');
    expect(numericTypeError?.problem.retry).toBeUndefined();
    expect(numericTypeError?.code).toBeUndefined();
    expect(numericTypeError?.retry).toBe('same-request');
    expect(numericTypeError?.isFramework).toBe(false);
    expect(fromGateway(numericTypeError!.problem)).toBe(true);

    // Foreign body without status: {"type":42}
    const bareTypeError = await toWowProblemError({
      exchange: {
        response: new Response(JSON.stringify({ type: 42 }), {
          status: 502,
          statusText: 'Bad Gateway',
        }),
      },
    });
    expect(bareTypeError).toBeInstanceOf(WowProblemError);
    expect(bareTypeError?.status).toBe(502);
    expect(bareTypeError?.retry).toBe('same-request');

    // Direct calls with non-string code still guard retryOf, fromGateway, and isFramework.
    const foreign = {
      type: 'about:blank',
      title: 'T',
      status: 503,
      code: 503,
    } as unknown as Problem;
    expect(retryOf(foreign)).toBe('same-request');
    expect(fromGateway({ ...foreign, status: 502 } as unknown as Problem)).toBe(
      true,
    );
    const directError = new WowProblemError(foreign);
    expect(directError.code).toBeUndefined();
    expect(directError.retry).toBe('same-request');
    expect(directError.isFramework).toBe(false);
  });

  it('validates transformedFrom, chainEnded, and pending shapes on nested problem results', async () => {
    const base = {
      format: 1,
      commandId: 'c-1',
      requestId: 'r-1',
      correlationId: 'c-1',
      ref: { type: { context: 'shop', name: 'cart' }, tenantId: 't1', id: '1' },
      hop: { stage: 'committed', context: 'shop' },
      function: {
        kind: 'command',
        context: 'shop',
        processor: 'cart',
        name: 'Add',
      },
      status: 'rejected',
      error: { code: 'shop.full', message: 'Full.' },
      signalTime: 1,
    };
    const read = (result: unknown) =>
      readProblem(
        new Response(
          JSON.stringify({ status: 422, code: 'shop.full', result }),
          {
            status: 422,
          },
        ),
      );
    expect(
      (
        await read({
          ...base,
          transformedFrom: { command: 'shop.cart.Old', aggregateId: '1' },
        })
      ).result,
    ).toBeDefined();
    expect(
      (
        await read({
          ...base,
          transformedFrom: { command: 'shop.cart.Old', aggregateId: null },
        })
      ).result,
    ).toBeDefined();
    for (const invalid of [
      { ...base, hop: { stage: 123 } },
      { ...base, derived: [123] },
      { ...base, transformedFrom: 'bad' },
      {
        ...base,
        transformedFrom: { command: 'shop.cart.Old', aggregateId: ' ' },
      },
      { ...base, chainEnded: 'yes' },
      { ...base, pending: 'bad' },
      { ...base, chainEnded: true, pending: [] },
      { ...base, chainEnded: false, pending: [{ stage: 'committed' }] },
    ]) {
      const p = await read(invalid);
      expect(p.result).toBeUndefined();
      expect(p.resultUnreadable).toBe(true);
    }

    // Without a nested result, parked subscriptions stay open and request-voided settles.
    expect(
      mayHaveCommitted(
        new WowProblemError({
          type: 'urn:wow:error:wow.subscription.parked',
          title: 'Parked',
          status: 500,
          code: 'wow.subscription.parked',
        }),
      ),
    ).toBe(true);
    expect(
      mayHaveCommitted(
        new WowProblemError({
          type: 'urn:wow:error:wow.command.request-voided',
          title: 'Voided',
          status: 409,
          code: 'wow.command.request-voided',
        }),
      ),
    ).toBe(false);
  });
});
