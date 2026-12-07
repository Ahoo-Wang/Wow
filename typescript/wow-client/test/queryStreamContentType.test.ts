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

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { filter } from '../src/dsl.js';
import {
  EventQueryClient,
  SnapshotQueryClient,
  WowProblemError,
} from '../src/index.js';
import {
  readAll,
  sseResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub';

const PRODUCT = { context: 'eshop-catalog', name: 'product' };
const client = () => ({ fetcher: testFetcher() });
const query = { filter: filter.matchAll() };

function row(id: string): string {
  return `id:${id}\nevent:row\ndata:{"id":"${id}"}\n\n`;
}

function end(reason: string, resumable = reason !== 'complete'): string {
  return `event:end\ndata:${JSON.stringify({ reason, resumable })}\n\n`;
}

function bytes(text: string): Uint8Array<ArrayBuffer> {
  return new TextEncoder().encode(text) as Uint8Array<ArrayBuffer>;
}

/** A held-open response body of `contentType` that records whether it was cancelled. */
function heldOpen(
  text: string,
  contentType: string | null,
  status = 200,
  cancelError?: Error,
) {
  let cancelled = false;
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      if (text.length > 0) controller.enqueue(bytes(text));
    },
    cancel() {
      cancelled = true;
      if (cancelError) throw cancelError;
    },
  });
  const headers: Record<string, string> =
    contentType === null ? {} : { 'Content-Type': contentType };
  return {
    response: new Response(body, { status, headers }),
    cancelled: () => cancelled,
  };
}

describe('streamed list query answered 2xx with non-event-stream (#8146)', () => {
  const delays: number[] = [];
  beforeEach(() => {
    delays.length = 0;
    const real = globalThis.setTimeout;
    vi.spyOn(globalThis, 'setTimeout').mockImplementation(((
      handler: () => void,
      ms?: number,
    ) => {
      delays.push(ms ?? 0);
      return real(handler, 0);
    }) as typeof setTimeout);
  });
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  const secret = 'SECRET-ROW-BODY-8146';
  const jsonRows = JSON.stringify([{ id: 'p1', secret }]);
  const realSse = row('p1') + end('complete');

  it.each<[string, () => Response, string]>([
    [
      '200 application/json',
      () =>
        new Response(jsonRows, {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      'application/json',
    ],
    [
      '200 text/html; charset=utf-8',
      () =>
        new Response(`<html>${secret}</html>`, {
          status: 200,
          headers: { 'Content-Type': 'text/html; charset=utf-8' },
        }),
      'text/html',
    ],
    [
      '200 text/plain (non-SSE)',
      () =>
        new Response(`plain ${secret}`, {
          status: 200,
          headers: { 'Content-Type': 'text/plain' },
        }),
      'text/plain',
    ],
    [
      '200 text/event-stream+json',
      () =>
        new Response(jsonRows, {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream+json' },
        }),
      'text/event-stream+json',
    ],
    [
      '200 text/event-stream-v2',
      () =>
        new Response(realSse, {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream-v2' },
        }),
      'text/event-stream-v2',
    ],
    [
      '200 missing Content-Type',
      () => new Response(bytes(jsonRows), { status: 200 }),
      'no content type',
    ],
    [
      '200 blank media type before parameter',
      () =>
        new Response(realSse, {
          status: 200,
          headers: { 'Content-Type': '; charset=utf-8' },
        }),
      'no content type',
    ],
    [
      '200 comma-folded Content-Type with parameter',
      () =>
        new Response(realSse, {
          status: 200,
          headers: {
            'Content-Type':
              'text/event-stream; charset=utf-8, application/json',
          },
        }),
      'text/event-stream; charset=utf-8, application/json',
    ],
    [
      '200 duplicate Content-Type headers (SSE + JSON)',
      () => {
        const headers = new Headers();
        headers.append('Content-Type', 'text/event-stream; charset=utf-8');
        headers.append('Content-Type', 'application/json');
        return new Response(realSse, { status: 200, headers });
      },
      'text/event-stream; charset=utf-8, application/json',
    ],
    [
      '200 duplicate identical Content-Type headers',
      () => {
        const headers = new Headers();
        headers.append('Content-Type', 'text/event-stream');
        headers.append('Content-Type', 'text/event-stream');
        return new Response(realSse, { status: 200, headers });
      },
      'text/event-stream, text/event-stream',
    ],
    [
      '204 No Content',
      () => new Response(null, { status: 204 }),
      'no content type',
    ],
  ])(
    'fails immediately without retrying on %s (stream and streamRows)',
    async (_, makeResponse, expectedType) => {
      for (const method of ['stream', 'streamRows'] as const) {
        const { requests } = stubFetch(() => makeResponse());
        const queries = new SnapshotQueryClient(PRODUCT, client());
        const failure = await queries[method](query).then(
          () => undefined,
          error => error,
        );
        expect(failure).toBeInstanceOf(WowProblemError);
        expect(failure).toMatchObject({
          code: 'wow.query.failed',
          status: 502,
          retry: 'none',
        });
        expect((failure as WowProblemError).retryAfterMs).toBeUndefined();
        expect((failure as Error).message).toContain(expectedType);
        expect((failure as Error).message).toContain('text/event-stream');
        expect((failure as Error).message).not.toContain(secret);
        expect(requests).toHaveLength(1);
        expect(delays).toEqual([]);
      }
    },
  );

  describe('a real event stream whose content type did not reach the client (accepted worse than main)', () => {
    it.each<[string, () => Response, string]>([
      [
        'relabelled text/plain',
        () =>
          new Response(realSse, {
            status: 200,
            headers: { 'Content-Type': 'text/plain' },
          }),
        'text/plain',
      ],
      [
        'missing Content-Type',
        () => new Response(bytes(realSse), { status: 200 }),
        'no content type',
      ],
    ])(
      'fails immediately with wow.query.failed on %s',
      async (_, makeResponse, expectedType) => {
        const { requests } = stubFetch(() => makeResponse());
        const failure = await new SnapshotQueryClient(PRODUCT, client())
          .stream(query)
          .then(
            () => undefined,
            error => error,
          );
        expect(failure).toBeInstanceOf(WowProblemError);
        expect(failure).toMatchObject({
          code: 'wow.query.failed',
          status: 502,
          retry: 'none',
        });
        expect((failure as WowProblemError).retryAfterMs).toBeUndefined();
        expect((failure as Error).message).toContain(expectedType);
        expect(requests).toHaveLength(1);
      },
    );
  });

  it('cancels a held-open non-event-stream body immediately and does not let cancel rejection mask the problem', async () => {
    const held = heldOpen(jsonRows, 'application/json');
    const { requests } = stubFetch(() => held.response);
    await expect(
      new SnapshotQueryClient(PRODUCT, client()).stream(query),
    ).rejects.toMatchObject({
      code: 'wow.query.failed',
      status: 502,
      retry: 'none',
    });
    expect(held.cancelled()).toBe(true);
    expect(requests).toHaveLength(1);

    const brokenCancel = heldOpen(
      jsonRows,
      'application/json',
      200,
      new Error('cancel failed'),
    );
    stubFetch(() => brokenCancel.response);
    await expect(
      new SnapshotQueryClient(PRODUCT, client()).stream(query),
    ).rejects.toMatchObject({
      code: 'wow.query.failed',
      status: 502,
      retry: 'none',
    });
    expect(brokenCancel.cancelled()).toBe(true);
  });

  it('fails immediately on a resumed request answered 2xx non-event-stream without looping retries', async () => {
    const second = heldOpen(jsonRows, 'application/json');
    let attempt = 0;
    const { requests } = stubFetch(() =>
      ++attempt === 1
        ? sseResponse(row('p1') + end('hold-expired'))
        : second.response,
    );
    const stream = await new EventQueryClient(PRODUCT, client()).stream(query);
    const read: unknown[] = [];
    const failure = await (async () => {
      for await (const item of stream) read.push(item);
    })().catch(error => error);
    expect(read).toEqual([{ id: 'p1' }]);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure).toMatchObject({
      code: 'wow.query.failed',
      status: 502,
      retry: 'none',
    });
    expect((failure as Error).message).toContain('application/json');
    expect((failure as Error).message).not.toContain(secret);
    expect(second.cancelled()).toBe(true);
    expect(requests).toHaveLength(2);
    expect(requests.map(r => r.headers.get('Last-Event-ID'))).toEqual([
      null,
      'p1',
    ]);
    expect(delays).toEqual([]);
  });

  it('sanitizes control characters and bounds huge Content-Type values in the error detail', async () => {
    const huge = `application/${'x'.repeat(200)}`;
    stubFetch(
      () =>
        new Response('{}', {
          status: 200,
          headers: { 'Content-Type': huge },
        }),
    );
    const hugeFailure = await new SnapshotQueryClient(PRODUCT, client())
      .stream(query)
      .then(
        () => undefined,
        error => error,
      );
    expect(hugeFailure).toBeInstanceOf(WowProblemError);
    expect((hugeFailure as Error).message).not.toContain('x'.repeat(100));

    // Stub headers to carry a control character that Headers rejects on construction.
    const fakeResponse = new Response('{}', { status: 200 });
    vi.spyOn(fakeResponse.headers, 'get').mockImplementation(name =>
      name.toLowerCase() === 'content-type'
        ? 'text/plain\u0007\u001b\u007f\u0085[31m'
        : null,
    );
    stubFetch(() => fakeResponse);
    const ctrlFailure = await new SnapshotQueryClient(PRODUCT, client())
      .stream(query)
      .then(
        () => undefined,
        error => error,
      );
    expect(ctrlFailure).toBeInstanceOf(WowProblemError);
    expect(ctrlFailure).toMatchObject({
      code: 'wow.query.failed',
      status: 502,
      retry: 'none',
    });
    expect((ctrlFailure as WowProblemError).retryAfterMs).toBeUndefined();
    expect((ctrlFailure as Error).message).toContain('text/plain????[31m');
    // eslint-disable-next-line no-control-regex -- verifying control chars are sanitized
    const controlChars = /[\u0000-\u001f\u007f-\u009f]/;
    expect((ctrlFailure as Error).message).not.toMatch(controlChars);
  });

  it.each([
    'text/event-stream',
    'TEXT/EVENT-STREAM',
    'Text/Event-Stream; charset=utf-8',
    'text/event-stream;charset=utf-8',
    '  text/event-stream ; charset=UTF-8',
    'text/event-stream; note="a,b"',
    'text/event-stream; note="a\\",b"',
  ])('streams rows normally for valid Content-Type %s', async contentType => {
    const { requests } = stubFetch(
      () =>
        new Response(realSse, {
          status: 200,
          headers: { 'Content-Type': contentType },
        }),
    );
    const rows = await readAll(
      await new SnapshotQueryClient(PRODUCT, client()).stream(query),
    );
    expect(rows).toEqual([{ id: 'p1' }]);
    expect(requests).toHaveLength(1);
  });

  it('rejects a 2xx text/event-stream with no body as wow.peer.unavailable', async () => {
    stubFetch(
      () =>
        new Response(null, {
          status: 204,
          headers: { 'Content-Type': 'text/event-stream' },
        }),
    );
    const failure = await new SnapshotQueryClient(PRODUCT, client())
      .stream(query)
      .then(
        () => undefined,
        error => error,
      );
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure).toMatchObject({
      code: 'wow.peer.unavailable',
      status: 503,
      retry: 'new-request',
    });
  });
});
