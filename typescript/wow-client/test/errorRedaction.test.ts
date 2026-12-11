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
 * Redaction of fetcher exchanges, request headers and token attributes from
 * thrown errors and their `cause` chains (#8458).
 */

import {
  ExchangeError,
  Fetcher,
  FetchExchange,
  FetchTimeoutError,
} from '@ahoo-wang/fetcher';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { filter } from '../src/dsl.js';
import {
  CommandClient,
  CommandRejectedError,
  fetchManifest,
  requestIdOf,
  SnapshotQueryClient,
  StateClient,
  toWowProblemError,
  WowProblemError,
} from '../src/index.js';
import { ServiceRoutes } from '../src/routes.js';
import { sanitizeCause } from '../src/sanitizeError.js';
import { commandResultOf, problemOf, problemResponse } from '../src/testing.js';
import {
  BASE_URL,
  readAll,
  sseResponse,
  stubFetch,
} from './fixtures/fetchStub';
import { TEST_MANIFEST } from './fixtures/manifest';

const ACCESS_TOKEN = 'eyJhbGciOiJIUzI1NiJ9.secret-access-token-8458';
const REFRESH_TOKEN = 'secret-refresh-token-8458';
const COOKIE_SECRET = 'sid=secret-cookie-8458';
const PROXY_AUTH_SECRET = 'Basic c2VjcmV0LXByb3h5LWF1dGg=';
const IDENTITY_SECRET = 'secret-cosec-identity-8458';
const DEFAULT_HEADER_SECRET = 'Bearer default-fetcher-secret-8458';

const SECRETS = [
  ACCESS_TOKEN,
  REFRESH_TOKEN,
  COOKIE_SECRET,
  PROXY_AUTH_SECRET,
  IDENTITY_SECRET,
  DEFAULT_HEADER_SECRET,
];

const PRODUCT = { context: 'eshop-catalog', name: 'product' };
const REF = { type: { context: 'c', name: 'a' }, tenantId: 't', id: '1' };

const ROUTE_MANIFEST = {
  format: 1,
  contexts: [
    {
      name: 'shop',
      routes: [
        { name: 'summary', route: { method: 'GET', path: '/shop/summary' } },
      ],
    },
  ],
};

/**
 * A Fetcher configured like CoSec's AuthorizationRequestInterceptor: writes
 * Authorization, Cookie, Proxy-Authorization, CoSec-Identity headers and
 * stores composite access/refresh tokens in `exchange.attributes`.
 */
function authenticatedFetcher(timeout?: number): Fetcher {
  const fetcher = new Fetcher({
    baseURL: BASE_URL,
    headers: { Authorization: DEFAULT_HEADER_SECRET },
    ...(timeout === undefined ? {} : { timeout }),
  });
  fetcher.interceptors.request.use({
    name: 'TestAuthInterceptor',
    order: 0,
    intercept(exchange: FetchExchange) {
      const headers = exchange.ensureRequestHeaders();
      headers['Authorization'] = `Bearer ${ACCESS_TOKEN}`;
      headers['Cookie'] = COOKIE_SECRET;
      headers['Proxy-Authorization'] = PROXY_AUTH_SECRET;
      headers['CoSec-Identity'] = IDENTITY_SECRET;
      exchange.attributes.set('cosec.token', {
        accessToken: ACCESS_TOKEN,
        refreshToken: REFRESH_TOKEN,
      });
    },
  });
  return fetcher;
}

/**
 * Deeply serializes `root` the way an error reporter or log shipper would:
 * walks every own property (enumerable and non-enumerable via
 * `Object.getOwnPropertyNames` and `Object.getOwnPropertySymbols`), `Map`,
 * `Set`, `Headers`, `Array`, and `JSON.stringify`.
 */
function deepSerialize(root: unknown): string {
  const seen = new Set<object>();
  const parts: string[] = [];

  function walk(value: unknown): void {
    if (value === null || value === undefined) return;
    if (typeof value === 'string') {
      parts.push(value);
      return;
    }
    if (typeof value !== 'object') return;
    if (seen.has(value)) return;
    seen.add(value);

    if (value instanceof Headers) {
      for (const [k, v] of value.entries()) {
        parts.push(`${k}:${v}`);
      }
      return;
    }
    if (value instanceof Map) {
      for (const [k, v] of value.entries()) {
        walk(k);
        walk(v);
      }
    }
    if (value instanceof Set) {
      for (const item of value.values()) {
        walk(item);
      }
    }
    for (const key of Object.getOwnPropertyNames(value)) {
      parts.push(key);
      walk((value as Record<string, unknown>)[key]);
    }
    for (const sym of Object.getOwnPropertySymbols(value)) {
      walk((value as Record<symbol, unknown>)[sym]);
    }
  }

  walk(root);
  const json = JSON.stringify(root, (_key, val: unknown) => {
    if (val instanceof Error) {
      const out: Record<string, unknown> = {
        name: val.name,
        message: val.message,
        stack: val.stack,
      };
      for (const key of Object.getOwnPropertyNames(val)) {
        out[key] = (val as unknown as Record<string, unknown>)[key];
      }
      return out;
    }
    if (val instanceof Map) return Object.fromEntries(val.entries());
    return val;
  });
  return `${parts.join('\n')}\n${json}`;
}

function expectNoSecretLeak(error: unknown): void {
  const serialized = deepSerialize(error);
  for (const secret of SECRETS) {
    expect(serialized).not.toContain(secret);
  }
  expect(serialized).not.toContain('Authorization');
  expect(serialized).not.toContain('Proxy-Authorization');
  expect(serialized).not.toContain('CoSec-Identity');
  expect(serialized).not.toContain('cosec.token');
}

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('error cause redaction (#8458)', () => {
  it('leaks no Authorization header or token attributes through CommandClient errors', async () => {
    const commands = new CommandClient(
      { fetcher: authenticatedFetcher() },
      { manifest: TEST_MANIFEST },
    );

    // 1. Server problem response (500)
    stubFetch(() => problemResponse(problemOf(500, 'wow.command.failed')));
    const problemError = await commands
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'cmd-500' })
      .catch((error: unknown) => error);
    expect(problemError).toBeInstanceOf(WowProblemError);
    const problemCause = (problemError as WowProblemError).cause as Error & {
      status?: number;
      cause?: Error & { status?: number };
    };
    expect(problemCause).toBeInstanceOf(Error);
    expect(problemCause.status).toBe(500);
    // Fetcher 5 wraps HttpStatusValidationError in an outer ExchangeError; Fetcher 8 throws it directly.
    if (problemCause.name === 'ExchangeError') {
      expect(problemCause.cause?.name).toBe('HttpStatusValidationError');
      expect(problemCause.cause?.status).toBe(500);
    } else {
      expect(problemCause.name).toBe('HttpStatusValidationError');
    }
    expectNoSecretLeak(problemError);

    // 2. Admission rejection (422 -> CommandRejectedError wrapping WowProblemError)
    stubFetch(() =>
      problemResponse(
        problemOf(422, 'c.a.invalid', {
          result: commandResultOf(REF, {
            status: 'rejected',
            error: { code: 'c.a.invalid', message: 'Invalid' },
          }),
        }),
      ),
    );
    const rejectedError = await commands
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'cmd-422' })
      .catch((error: unknown) => error);
    expect(rejectedError).toBeInstanceOf(CommandRejectedError);
    expectNoSecretLeak(rejectedError);

    // 3. Transport failure before head -> wow.command.unknown
    stubFetch(() => Promise.reject(new TypeError('ECONNRESET')));
    const transportError = await commands
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'cmd-net' })
      .catch((error: unknown) => error);
    expect(transportError).toBeInstanceOf(WowProblemError);
    expect(transportError).toMatchObject({ code: 'wow.command.unknown' });
    expect(requestIdOf(transportError)).toBe('cmd-net');
    expectNoSecretLeak(transportError);

    // 4. Fetcher timeout (FetchTimeoutError holds `request` with Authorization header)
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    stubFetch(() => new Promise<Response>(() => undefined));
    const timedOutCommands = new CommandClient(
      { fetcher: authenticatedFetcher(500) },
      { manifest: TEST_MANIFEST },
    );
    const timedOutPromise = timedOutCommands
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'cmd-timeout' })
      .catch((error: unknown) => error);
    await vi.advanceTimersByTimeAsync(500);
    const timedOutError = await timedOutPromise;
    expect(timedOutError).toBeInstanceOf(WowProblemError);
    expect(timedOutError).toMatchObject({ code: 'wow.command.unknown' });
    expect(
      ((timedOutError as WowProblemError).cause as { cause?: Error }).cause
        ?.name,
    ).toBe('FetchTimeoutError');
    expectNoSecretLeak(timedOutError);

    // 5. Command stream admission error (401)
    vi.useRealTimers();
    stubFetch(() =>
      problemResponse(problemOf(401, 'wow.auth.unauthenticated')),
    );
    const streamError = await commands
      .stream({ command: 'c.a.X', aggregateId: '1' })
      .catch((error: unknown) => error);
    expect(streamError).toBeInstanceOf(WowProblemError);
    expectNoSecretLeak(streamError);
  });

  it('leaks no Authorization header or token attributes through query, stream resume, state, route and manifest errors', async () => {
    const options = { fetcher: authenticatedFetcher() };

    // Query problem error (500)
    stubFetch(() => problemResponse(problemOf(500, 'wow.query.failed')));
    const queries = new SnapshotQueryClient(PRODUCT, options);
    const queryProblem = await queries
      .list({ filter: filter.matchAll() })
      .catch((error: unknown) => error);
    expect(queryProblem).toBeInstanceOf(WowProblemError);
    expectNoSecretLeak(queryProblem);

    // Query transport error
    stubFetch(() => Promise.reject(new TypeError('Failed to fetch')));
    const queryTransport = await queries
      .list({ filter: filter.matchAll() })
      .catch((error: unknown) => error);
    expect(queryTransport).toBeInstanceOf(Error);
    expect((queryTransport as Error).name).toBe('ExchangeError');
    expectNoSecretLeak(queryTransport);

    // Query stream resume failure
    let call = 0;
    stubFetch(() => {
      call++;
      if (call === 1) {
        return sseResponse(
          'id:p1\nevent:row\ndata:{"id":"p1"}\n\nevent:end\ndata:{"reason":"hold-expired","resumable":true}\n\n',
        );
      }
      return Promise.reject(new TypeError('connection refused'));
    });
    const stream = await queries.stream(
      { filter: filter.matchAll() },
      { resume: { maxAttempts: 2, backoffMs: 0 } },
    );
    const streamResumeError = await readAll(stream).catch(
      (error: unknown) => error,
    );
    expect(streamResumeError).toBeInstanceOf(WowProblemError);
    expect(streamResumeError).toMatchObject({ code: 'wow.peer.unavailable' });
    expectNoSecretLeak(streamResumeError);

    // State read problem and transport errors
    const states = new StateClient(PRODUCT, options);
    stubFetch(() => problemResponse(problemOf(500, 'wow.storage.unavailable')));
    const stateProblem = await states
      .get('p1')
      .catch((error: unknown) => error);
    expect(stateProblem).toBeInstanceOf(WowProblemError);
    expectNoSecretLeak(stateProblem);

    stubFetch(() => Promise.reject(new TypeError('network down')));
    const stateTransport = await states
      .get('p1')
      .catch((error: unknown) => error);
    expect(stateTransport).toBeInstanceOf(Error);
    expectNoSecretLeak(stateTransport);

    // ServiceRoutes problem and transport errors
    const routes = new ServiceRoutes(options, { manifest: ROUTE_MANIFEST });
    stubFetch(() => problemResponse(problemOf(500, 'wow.route.failed')));
    const routeProblem = await routes
      .call('shop', 'summary', {}, { requestId: 'route-500' })
      .catch((error: unknown) => error);
    expect(routeProblem).toBeInstanceOf(WowProblemError);
    expectNoSecretLeak(routeProblem);

    stubFetch(() => Promise.reject(new TypeError('network down')));
    const routeTransport = await routes
      .call('shop', 'summary', {}, { requestId: 'route-net' })
      .catch((error: unknown) => error);
    expect(routeTransport).toBeInstanceOf(Error);
    expect(requestIdOf(routeTransport)).toBe('route-net');
    expectNoSecretLeak(routeTransport);

    // Manifest 404 (wrapped by unserved) and timeout
    stubFetch(() => problemResponse(problemOf(404)));
    const manifest404 = await fetchManifest(options).catch(
      (error: unknown) => error,
    );
    expect(manifest404).toBeInstanceOf(WowProblemError);
    expectNoSecretLeak(manifest404);

    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    stubFetch(() => new Promise<Response>(() => undefined));
    const manifestCmd = new CommandClient({
      fetcher: authenticatedFetcher(500),
    })
      .wait({ command: 'c.a.X', aggregateId: '1', requestId: 'mf-timeout' })
      .catch((error: unknown) => error);
    await vi.advanceTimersByTimeAsync(500);
    const manifestTimeout = await manifestCmd;
    expect(manifestTimeout).toBeInstanceOf(Error);
    expectNoSecretLeak(manifestTimeout);
  });

  it('redacts without mutating the original fetcher error and preserves debugging metadata', async () => {
    const fetcher = authenticatedFetcher();
    const request = {
      url: `${BASE_URL}/c/a/1/x`,
      method: 'POST',
      timeout: 500,
      headers: {
        Authorization: `Bearer ${ACCESS_TOKEN}`,
        Cookie: COOKIE_SECRET,
      },
    };
    const timeoutError = new FetchTimeoutError(request);
    const exchange = new FetchExchange({
      fetcher,
      request,
      error: timeoutError,
      attributes: new Map([
        [
          'cosec.token',
          { accessToken: ACCESS_TOKEN, refreshToken: REFRESH_TOKEN },
        ],
      ]),
    });
    const original = Object.assign(new ExchangeError(exchange), {
      code: 'ETIMEDOUT',
    });

    const sanitized = sanitizeCause(original) as Error & {
      code?: string;
      cause?: Error;
    };
    expect(sanitized).toBeInstanceOf(Error);
    expect(sanitized).not.toBe(original);
    expect(sanitized.name).toBe('ExchangeError');
    expect(sanitized.message).toBe(original.message);
    expect(sanitized.stack).toBe(original.stack);
    expect(sanitized.code).toBe('ETIMEDOUT');
    expect(sanitized.cause).toBeInstanceOf(Error);
    expect(sanitized.cause?.name).toBe('FetchTimeoutError');
    expect(sanitized.cause?.message).toBe(timeoutError.message);
    expectNoSecretLeak(sanitized);

    // Original objects are NOT mutated in place.
    expect(original.exchange).toBe(exchange);
    expect(original.exchange.request.headers?.['Authorization']).toBe(
      `Bearer ${ACCESS_TOKEN}`,
    );
    expect(original.exchange.attributes.get('cosec.token')).toEqual({
      accessToken: ACCESS_TOKEN,
      refreshToken: REFRESH_TOKEN,
    });
    expect(timeoutError.request.headers?.['Authorization']).toBe(
      `Bearer ${ACCESS_TOKEN}`,
    );

    // Clean errors and primitives are returned as-is.
    const clean = new TypeError('plain failure');
    expect(sanitizeCause(clean)).toBe(clean);
    expect(sanitizeCause(null)).toBeNull();
    expect(sanitizeCause('oops')).toBe('oops');

    // Outer clean error wrapping a sensitive cause is copied without mutating the outer error.
    const wrapper = Object.assign(new Error('outer'), { cause: original });
    const sanitizedWrapper = sanitizeCause(wrapper) as Error & {
      cause?: unknown;
    };
    expect(sanitizedWrapper).not.toBe(wrapper);
    expect(sanitizedWrapper.message).toBe('outer');
    expect(wrapper.cause).toBe(original);
    expectNoSecretLeak(sanitizedWrapper);

    // AggregateError-shaped error with sensitive inner errors.
    const aggregate = Object.assign(new Error('multiple'), {
      name: 'AggregateError',
      errors: [original, clean],
    });
    const sanitizedAggregate = sanitizeCause(aggregate) as Error & {
      errors?: unknown[];
    };
    expect(sanitizedAggregate).not.toBe(aggregate);
    expect(sanitizedAggregate.name).toBe('AggregateError');
    expect(sanitizedAggregate.errors).toHaveLength(2);
    expect(sanitizedAggregate.errors?.[1]).toBe(clean);
    expectNoSecretLeak(sanitizedAggregate);

    // Preserves primitive status directly on an error carrying sensitive headers.
    const withStatus = Object.assign(new Error('gateway'), {
      status: 502,
      headers: { Authorization: `Bearer ${ACCESS_TOKEN}` },
    });
    const sanitizedStatus = sanitizeCause(withStatus) as Error & {
      status?: number;
    };
    expect(sanitizedStatus.status).toBe(502);
    expectNoSecretLeak(sanitizedStatus);

    // Preserves status from a direct response property while stripping the response object.
    const withDirectResponse = Object.assign(new Error('upstream timeout'), {
      response: {
        status: 504,
        headers: new Headers({ Authorization: `Bearer ${ACCESS_TOKEN}` }),
      },
    });
    const sanitizedDirectResponse = sanitizeCause(
      withDirectResponse,
    ) as Error & { status?: number };
    expect(sanitizedDirectResponse.status).toBe(504);
    expect('response' in sanitizedDirectResponse).toBe(false);
    expectNoSecretLeak(sanitizedDirectResponse);

    // Direct Map (e.g. exchange.attributes) or Headers in cause / errors are redacted.
    const mapCause = Object.assign(new Error('with map'), {
      cause: new Map([
        [
          'cosec.token',
          { accessToken: ACCESS_TOKEN, refreshToken: REFRESH_TOKEN },
        ],
      ]),
    });
    expectNoSecretLeak(sanitizeCause(mapCause));

    const headersCause = Object.assign(new Error('with headers'), {
      cause: new Headers({
        Authorization: `Bearer ${ACCESS_TOKEN}`,
        Cookie: COOKIE_SECRET,
      }),
    });
    expectNoSecretLeak(sanitizeCause(headersCause));

    const mixedErrors = Object.assign(new Error('mixed'), {
      name: 'AggregateError',
      errors: [
        new Map([['cosec.token', REFRESH_TOKEN]]),
        new Headers({ Authorization: `Bearer ${ACCESS_TOKEN}` }),
      ],
    });
    expectNoSecretLeak(sanitizeCause(mixedErrors));

    // Circular cause chain does not recurse infinitely.
    const cyclic = new Error('cycle') as Error & { cause?: unknown };
    cyclic.cause = cyclic;
    const sanitizedCyclic = sanitizeCause(cyclic) as Error & {
      cause?: unknown;
    };
    expect(sanitizedCyclic).toBeInstanceOf(Error);
    expect(sanitizedCyclic.message).toBe('cycle');
    expect(sanitizedCyclic.cause).toBeUndefined();

    // Plain object with exchange passed directly to toWowProblemError is redacted.
    const rawProblem = await toWowProblemError({
      exchange: {
        response: problemResponse(problemOf(503, 'wow.storage.unavailable')),
        request,
        attributes: exchange.attributes,
      },
    });
    expect(rawProblem).toBeInstanceOf(WowProblemError);
    expect((rawProblem?.cause as { status?: number }).status).toBe(503);
    expectNoSecretLeak(rawProblem);
  });
});
