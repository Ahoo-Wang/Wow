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
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { filter } from '../src/dsl.js';
import {
  EventQueryClient,
  SnapshotQueryClient,
  WowProblemError,
} from '../src/index.js';
import { retryDelayMs } from '../src/queryStreams.js';
import {
  hangUntilAborted,
  jsonResponse,
  readAll,
  type SentRequest,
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

/** A stream that sends `text`, then fails as a dropped connection does. */
function dropped(text: string): Response {
  let sent = false;
  const body = new ReadableStream<Uint8Array>({
    pull(controller) {
      if (sent) {
        controller.error(new TypeError('network error'));
        return;
      }
      sent = true;
      controller.enqueue(new TextEncoder().encode(text));
    },
  });
  return new Response(body, {
    status: 200,
    headers: { 'Content-Type': 'text/event-stream' },
  });
}

/** A stream the test feeds and fails by hand, in the order it chooses. */
function controlled() {
  let feed!: ReadableStreamDefaultController<Uint8Array>;
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      feed = controller;
    },
  });
  return {
    response: new Response(body, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' },
    }),
    send: (text: string) => feed.enqueue(new TextEncoder().encode(text)),
    fail: (error: Error) => feed.error(error),
  };
}

function busy(retryAfter = '2'): Response {
  return new Response(
    JSON.stringify({
      type: 'urn:wow:error:wow.query.busy',
      title: 'Too Many Requests',
      status: 429,
      code: 'wow.query.busy',
    }),
    {
      status: 429,
      headers: {
        'Content-Type': 'application/problem+json',
        'Retry-After': retryAfter,
      },
    },
  );
}

/** Answers the requests in turn. */
function answers(
  ...responses: Array<(request: SentRequest) => Response | Promise<Response>>
) {
  let index = 0;
  return stubFetch(request => {
    const next = responses[index++];
    if (!next) throw new Error('No more answers.');
    return next(request);
  });
}

/**
 * A response that sends `text` and keeps its body open, as a peer, a proxy
 * or a fetcher of the caller's may after the event that ends the stream:
 * `cancelled()` says whether the stream released it.
 */
function heldOpen(text: string) {
  let cancelled = false;
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(new TextEncoder().encode(text));
    },
    cancel() {
      cancelled = true;
    },
  });
  return {
    response: new Response(body, {
      status: 200,
      headers: { 'Content-Type': 'text/event-stream' },
    }),
    cancelled: () => cancelled,
  };
}

const lastEventIds = (requests: SentRequest[]) =>
  requests.map(r => r.headers.get('Last-Event-ID'));

const ids = (rows: unknown[]) => rows.map(r => (r as { id: string }).id);

describe('resumable query streams (decision D253)', () => {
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

  it('resumes at once after a hold that expired, from the last id', async () => {
    const { requests } = answers(
      () => sseResponse(row('p1') + row('p2') + end('hold-expired')),
      () => sseResponse(row('p3') + end('complete')),
    );
    const products = new SnapshotQueryClient(PRODUCT, client());
    expect(ids(await readAll(await products.stream(query)))).toEqual([
      'p1',
      'p2',
      'p3',
    ]);
    expect(lastEventIds(requests)).toEqual([null, 'p2']);
    expect(requests[1].body).toEqual(requests[0].body);
    expect(requests[1].headers.get('Accept')).toBe('text/event-stream');
    expect(delays).toEqual([]);
  });

  it('resumes with a backoff after a reclaimed permit, a stopping node, a cut-off and a dropped connection', async () => {
    const { requests } = answers(
      () => sseResponse(row('p1') + end('permit-reclaimed')),
      () => sseResponse(end('node-stopping')),
      () => sseResponse(row('p2')),
      () => dropped(row('p3')),
      // A drop may lose what arrived but was not read yet: the stream resumes after the last record read.
      request =>
        sseResponse(
          (request.headers.get('Last-Event-ID') === 'p3' ? '' : row('p3')) +
            row('p4') +
            end('complete'),
        ),
    );
    const stream = await new EventQueryClient(PRODUCT, client()).stream(query, {
      resume: { backoffMs: 100, maxRetryAfterMs: 150 },
    });
    expect(ids(await readAll(stream))).toEqual(['p1', 'p2', 'p3', 'p4']);
    expect(lastEventIds(requests).slice(0, 4)).toEqual([
      null,
      'p1',
      'p1',
      'p2',
    ]);
    expect(['p2', 'p3']).toContain(lastEventIds(requests)[4]);
    // Doubled while no record arrives, and from the start again after one.
    expect(delays.slice(0, 3)).toEqual([100, 150, 100]);
    // 100 when p3 was read before the drop, else the second retry in a row.
    expect([100, 150]).toContain(delays[3]);
  });

  it('waits the Retry-After of a 429 before resuming', async () => {
    const { requests } = answers(
      () => sseResponse(row('p1') + end('permit-reclaimed')),
      () => busy('2'),
      () => sseResponse(row('p2') + end('complete')),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
      { resume: { backoffMs: 10 } },
    );
    expect(ids(await readAll(stream))).toEqual(['p1', 'p2']);
    expect(lastEventIds(requests)).toEqual([null, 'p1', 'p1']);
    expect(delays).toEqual([10, 2000]);
  });

  it("fails at once with the problem of a resume whose Retry-After is beyond the longest wait between retries, as the Kotlin client's resume does", async () => {
    const { requests } = answers(
      () => sseResponse(row('p1') + end('permit-reclaimed')),
      () => busy('30'),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    const read: unknown[] = [];
    const failure = await (async () => {
      for await (const r of stream) read.push(r);
    })().catch(e => e);
    expect(ids(read)).toEqual(['p1']);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure.code).toBe('wow.query.busy');
    expect(delays).not.toContain(30_000);
    expect(requests).toHaveLength(2);

    // A longest wait that holds it waits it out.
    answers(
      () => sseResponse(row('p1') + end('permit-reclaimed')),
      () => busy('30'),
      () => sseResponse(row('p2') + end('complete')),
    );
    const patient = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
      { resume: { maxRetryAfterMs: 60_000 } },
    );
    expect(ids(await readAll(patient))).toEqual(['p1', 'p2']);
    expect(delays).toContain(30_000);
  });

  it('gives up after its retries, with what stopped it', async () => {
    answers(
      () => sseResponse(row('p1') + end('permit-reclaimed')),
      () => busy('0'),
      () => busy('0'),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
      { resume: { maxAttempts: 3 } },
    );
    const read: unknown[] = [];
    const failure = await (async () => {
      for await (const r of stream) read.push(r);
    })().catch(e => e);
    expect(ids(read)).toEqual(['p1']);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure.code).toBe('wow.query.busy');
  });

  it('fails at once on a resume the server refuses, such as an invalid position', async () => {
    answers(
      () => sseResponse(row('p1') + end('hold-expired')),
      () =>
        jsonResponse(
          {
            type: 'urn:wow:error:wow.query.invalid',
            title: 'Bad Request',
            status: 400,
            code: 'wow.query.invalid',
          },
          400,
        ),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    await expect(readAll(stream)).rejects.toMatchObject({
      code: 'wow.query.invalid',
    });
  });

  it("fails at once on a gateway's bare 5xx, which the caller resends, and resumes on a bare 503", async () => {
    for (const status of [500, 502, 504, 524]) {
      answers(
        () => sseResponse(row('p1') + end('hold-expired')),
        () => new Response('<html>Bad Gateway</html>', { status }),
      );
      const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
        query,
      );
      // A query that outran the gateway would run as long again: not resumed.
      await expect(readAll(stream)).rejects.toMatchObject({
        status,
        retry: 'same-request',
      });
    }
    answers(
      () => sseResponse(row('p1') + end('hold-expired')),
      () => new Response('Unavailable', { status: 503 }),
      () => sseResponse(row('p2') + end('complete')),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    expect(ids(await readAll(stream))).toEqual(['p1', 'p2']);
  });

  it('resumes an error event that is retryable, and fails on one that is not', async () => {
    const storage =
      'event:error\ndata:{"type":"about:blank","title":"t","status":503,"code":"wow.storage.unavailable"}\n\n';
    const { requests } = answers(
      () => sseResponse(row('p1') + storage),
      () => sseResponse(row('p2') + end('complete')),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    expect(ids(await readAll(stream))).toEqual(['p1', 'p2']);
    expect(lastEventIds(requests)).toEqual([null, 'p1']);
    // One without a code says nothing a retry could get past: it ends it.
    const bare = answers(() =>
      sseResponse(row('p1') + 'event:error\ndata:{"status":500}\n\n'),
    );
    await expect(
      readAll(await new SnapshotQueryClient(PRODUCT, client()).stream(query)),
    ).rejects.toMatchObject({ status: 500 });
    expect(bare.requests).toHaveLength(1);
    // A stream without positions cannot be resumed: the problem ends it.
    answers(() => sseResponse('event:row\ndata:{"id":"x"}\n\n' + storage));
    await expect(
      readAll(await new SnapshotQueryClient(PRODUCT, client()).stream(query)),
    ).rejects.toMatchObject({ code: 'wow.storage.unavailable' });
  });

  it('starts again from the first record when dropped before any', async () => {
    const { requests } = answers(
      () => dropped(''),
      () => sseResponse(row('p1') + end('complete')),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    expect(ids(await readAll(stream))).toEqual(['p1']);
    expect(lastEventIds(requests)).toEqual([null, null]);
  });

  it('counts a limit across resumes, and stops once it is read', async () => {
    const { requests } = answers(
      () => sseResponse(row('p1') + row('p2') + end('hold-expired')),
      () => sseResponse(row('p3') + end('hold-expired')),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream({
      ...query,
      limit: 3,
    });
    expect(ids(await readAll(stream))).toEqual(['p1', 'p2', 'p3']);
    expect(requests.map(r => (r.body as { limit: number }).limit)).toEqual([
      3, 1,
    ]);
  });

  it('exposes each position, and starts after a position given', async () => {
    const { requests } = answers(() =>
      sseResponse(row('p8') + row('p9') + end('complete')),
    );
    const rows = await readAll(
      await new SnapshotQueryClient(PRODUCT, client()).streamRows(query, {
        resume: { lastEventId: 'p7' },
      }),
    );
    expect(rows).toEqual([
      { row: { id: 'p8' }, position: 'p8' },
      { row: { id: 'p9' }, position: 'p9' },
    ]);
    expect(lastEventIds(requests)).toEqual(['p7']);
  });

  it('never resumes when told not to, and fails a stream without positions that did not complete', async () => {
    answers(() => sseResponse(row('p1') + end('hold-expired')));
    const once = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
      { resume: false },
    );
    await expect(readAll(once)).rejects.toThrow('hold-expired');
    answers(() =>
      sseResponse('event:row\ndata:{"id":"x"}\n\n' + end('complete')),
    );
    const rows = await readAll(
      await new SnapshotQueryClient(PRODUCT, client()).streamRows(query),
    );
    expect(rows).toEqual([{ row: { id: 'x' } }]);
    // A list whose sort cannot order a cursor ends its hold unresumable: the stream fails.
    answers(() =>
      sseResponse(
        'event:row\ndata:{"id":"x"}\n\n' + end('hold-expired', false),
      ),
    );
    await expect(
      readAll(await new SnapshotQueryClient(PRODUCT, client()).stream(query)),
    ).rejects.toThrow('hold-expired');
    // So does one cut off after records without positions, as the stream
    // the peer lost: `wow.peer.unavailable`, as the Kotlin client answers it.
    answers(() => sseResponse('event:row\ndata:{"id":"x"}\n\n'));
    await expect(
      readAll(await new SnapshotQueryClient(PRODUCT, client()).stream(query)),
    ).rejects.toMatchObject({
      code: 'wow.peer.unavailable',
      retry: 'new-request',
      message: expect.stringContaining('cut off'),
    });
  });

  it('errors a stream cut off, or whose connection is lost, past its resumes with wow.peer.unavailable, as the Kotlin client does', async () => {
    // HttpQueryApi's `lost(...)`: the stream that lost its connection, or
    // ended without its `end`, is the peer's, `retry` new-request.
    answers(() => sseResponse(row('p1')));
    const cut = await failureOf(
      await new SnapshotQueryClient(PRODUCT, client()).stream(query, {
        resume: { maxAttempts: 1 },
      }),
    );
    expect(cut).toBeInstanceOf(WowProblemError);
    expect(cut).toMatchObject({
      code: 'wow.peer.unavailable',
      status: 503,
      retry: 'new-request',
    });
    answers(() => dropped(row('p1')));
    const lost = await failureOf(
      await new SnapshotQueryClient(PRODUCT, client()).stream(query, {
        resume: { maxAttempts: 1 },
      }),
    );
    expect(lost).toBeInstanceOf(WowProblemError);
    expect(lost).toMatchObject({ code: 'wow.peer.unavailable' });
    expect((lost as WowProblemError).cause).toEqual(
      new TypeError('network error'),
    );
    // A stream that could not be asked for again, past its resumes, too.
    let first = true;
    stubFetch(() => {
      if (first) {
        first = false;
        return dropped(row('p1'));
      }
      throw new TypeError('connection refused');
    });
    const refused = await failureOf(
      await new SnapshotQueryClient(PRODUCT, client()).stream(query, {
        resume: { maxAttempts: 2, backoffMs: 0 },
      }),
    );
    expect(refused).toMatchObject({ code: 'wow.peer.unavailable' });
    // The fetcher's own error of the request, which names the refusal.
    expect((refused as WowProblemError).cause).toMatchObject({
      message: 'connection refused',
    });
  });

  it('fails a stream that drops after records without positions, and one told not to resume', async () => {
    // The drop is driven explicitly, once the record was read, so no record can be lost to it.
    for (const options of [{}, { resume: false } as const]) {
      const body = controlled();
      const { requests } = answers(() => body.response);
      const reader = (
        await new SnapshotQueryClient(PRODUCT, client()).stream(query, options)
      ).getReader();
      body.send('event:row\ndata:{"id":"x"}\n\n');
      expect((await reader.read()).value).toEqual({ id: 'x' });
      const next = reader.read();
      body.fail(new TypeError('network error'));
      await expect(next).rejects.toMatchObject({
        code: 'wow.peer.unavailable',
        cause: new TypeError('network error'),
      });
      expect(requests).toHaveLength(1);
    }
    // Told not to resume, a drop after a position fails too.
    const body = controlled();
    const { requests } = answers(() => body.response);
    const reader = (
      await new SnapshotQueryClient(PRODUCT, client()).stream(query, {
        resume: false,
      })
    ).getReader();
    body.send(row('p1'));
    expect((await reader.read()).value).toEqual({ id: 'p1' });
    const next = reader.read();
    body.fail(new TypeError('network error'));
    await expect(next).rejects.toMatchObject({
      code: 'wow.peer.unavailable',
      cause: new TypeError('network error'),
    });
    expect(requests).toHaveLength(1);
  });

  it('stops waiting to resume once aborted', async () => {
    vi.mocked(globalThis.setTimeout).mockImplementation(((
      _handler: () => void,
      ms?: number,
    ) => {
      delays.push(ms ?? 0);
      return 0;
    }) as typeof setTimeout);
    const controller = new AbortController();
    answers(() => sseResponse(row('p1') + end('permit-reclaimed')));
    const reader = (
      await new SnapshotQueryClient(PRODUCT, client()).stream(query, {
        signal: controller.signal,
      })
    ).getReader();
    await reader.read();
    const next = reader.read();
    await vi.waitFor(() => expect(delays).toContain(200));
    controller.abort(new Error('left while waiting'));
    await expect(next).rejects.toThrow('left while waiting');
  });

  it('retries a resume that failed without an answer, and ends a dropped stream whose limit was read', async () => {
    let failed = false;
    const { requests } = stubFetch(request => {
      if (requests.length === 1)
        return sseResponse(row('p1') + end('hold-expired'));
      if (!failed) {
        failed = true;
        throw new TypeError('connection refused');
      }
      expect(request.headers.get('Last-Event-ID')).toBe('p1');
      return sseResponse(row('p2') + end('complete'));
    });
    expect(
      ids(
        await readAll(
          await new SnapshotQueryClient(PRODUCT, client()).stream(query),
        ),
      ),
    ).toEqual(['p1', 'p2']);
    expect(requests).toHaveLength(3);
    // Dropped once its limit was read: nothing to resume.
    // A drop may lose the record read last: then the stream asks for it again.
    const limited = answers(
      () => dropped(row('p1')),
      () => sseResponse(row('p1') + end('complete')),
    );
    const rows = await readAll(
      await new SnapshotQueryClient(PRODUCT, client()).stream({
        ...query,
        limit: 1,
      }),
    );
    expect(ids(rows)).toEqual(['p1']);
    expect(limited.requests.length).toBeLessThanOrEqual(2);
  });

  it('stops resuming once aborted while asking again', async () => {
    const controller = new AbortController();
    const { requests } = answers(
      () => sseResponse(row('p1') + end('hold-expired')),
      hangUntilAborted,
    );
    const reader = (
      await new SnapshotQueryClient(PRODUCT, client()).stream(query, {
        signal: controller.signal,
      })
    ).getReader();
    await reader.read();
    const next = reader.read();
    await vi.waitFor(() => expect(requests).toHaveLength(2));
    controller.abort(new Error('left while asking'));
    await expect(next).rejects.toThrow();
  });

  it('stops resuming once aborted, and cancels the current read', async () => {
    const controller = new AbortController();
    answers(() => sseResponse(row('p1') + end('hold-expired')));
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
      { signal: controller.signal },
    );
    const reader = stream.getReader();
    expect(ids([(await reader.read()).value])).toEqual(['p1']);
    controller.abort(new Error('left'));
    await expect(reader.read()).rejects.toThrow('left');
    answers(() => sseResponse(row('p1') + row('p2')));
    const cancelled = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    const cancelling = cancelled.getReader();
    await cancelling.read();
    await cancelling.cancel('done');
  });

  it('asks for nothing again once cancelled while a read is in flight', async () => {
    const live = controlled();
    const { requests } = answers(() => live.response);
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    const reader = stream.getReader();
    const reading = reader.read();
    await reader.cancel('left');
    await expect(reading).resolves.toEqual({ done: true, value: undefined });
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(requests).toHaveLength(1);
  });

  it('sends nothing more once cancelled while waiting to resume', async () => {
    const waiting: Array<() => void> = [];
    vi.mocked(globalThis.setTimeout).mockImplementation(((
      handler: () => void,
    ) => {
      waiting.push(handler);
      return 0;
    }) as typeof setTimeout);
    const { requests } = answers(
      () => sseResponse(row('p1') + end('permit-reclaimed')),
      () => sseResponse(row('p2') + end('complete')),
    );
    const reader = (
      await new SnapshotQueryClient(PRODUCT, client()).stream(query, {
        resume: { backoffMs: 750 },
      })
    ).getReader();
    await reader.read();
    void reader.read().catch(() => undefined);
    await vi.waitFor(() => expect(waiting).toHaveLength(1));
    await reader.cancel('left the page');
    // The wait would have ended now: nothing is asked for again.
    waiting.forEach(handler => handler());
    // Asking again takes only promise steps: they have all run by the next turn.
    await new Promise(resolve => setImmediate(resolve));
    expect(requests).toHaveLength(1);
  });

  it('aborts the request asking again once cancelled while it is in flight', async () => {
    const { requests } = answers(
      () => sseResponse(row('p1') + end('hold-expired')),
      hangUntilAborted,
    );
    const reader = (
      await new SnapshotQueryClient(PRODUCT, client()).stream(query)
    ).getReader();
    await reader.read();
    void reader.read().catch(() => undefined);
    await vi.waitFor(() => expect(requests).toHaveLength(2));
    await reader.cancel('left the page');
    expect(requests[1].signal?.aborted).toBe(true);
    expect(requests).toHaveLength(2);
  });

  it('cancels a response that answers the request asking again after the stream was cancelled', async () => {
    let answer!: (response: Response) => void;
    let cancelled: unknown;
    const { requests } = answers(
      () => sseResponse(row('p1') + end('hold-expired')),
      () => new Promise<Response>(resolve => (answer = resolve)),
    );
    const reader = (
      await new SnapshotQueryClient(PRODUCT, client()).stream(query)
    ).getReader();
    await reader.read();
    void reader.read().catch(() => undefined);
    await vi.waitFor(() => expect(requests).toHaveLength(2));
    await reader.cancel('left the page');
    answer(
      new Response(
        new ReadableStream<Uint8Array>({
          cancel: reason => void (cancelled = reason),
        }),
        { headers: { 'Content-Type': 'text/event-stream' } },
      ),
    );
    await vi.waitFor(() => expect(cancelled).toBe('left the page'));
    expect(requests).toHaveLength(2);
  });

  it('releases a response it resumes from, though its body stays open (#6271)', async () => {
    const first = heldOpen(row('p1') + end('hold-expired'));
    const { requests } = answers(
      () => first.response,
      () => sseResponse(row('p2') + end('complete')),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    expect(ids(await readAll(stream))).toEqual(['p1', 'p2']);
    expect(requests).toHaveLength(2);
    expect(first.cancelled()).toBe(true);
  });

  it('releases a response that completed, though its body stays open (#6271)', async () => {
    const only = heldOpen(row('p1') + end('complete'));
    answers(() => only.response);
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    expect(ids(await readAll(stream))).toEqual(['p1']);
    expect(only.cancelled()).toBe(true);
  });

  it('releases a response that ended in an error it cannot retry, though its body stays open (#6271)', async () => {
    const only = heldOpen(
      row('p1') +
        'event:error\ndata:{"type":"about:blank","title":"t","status":400,"code":"wow.query.invalid","retry":"none"}\n\n',
    );
    answers(() => only.response);
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    await expect(readAll(stream)).rejects.toMatchObject({
      code: 'wow.query.invalid',
    });
    expect(only.cancelled()).toBe(true);
  });

  it.each<[string, string, string]>([
    ['string', '"sk-secret-row"', 'got string'],
    ['null', 'null', 'got null'],
    ['number', '42', 'got number'],
    ['boolean', 'true', 'got boolean'],
    ['array', '[{"secret":"sk-secret-row"}]', 'got array'],
  ])(
    'fails immediately with non-retryable 502 wow.query.failed when a row event carries a %s instead of an object',
    async (_label, payload, expectedKind) => {
      const only = heldOpen(
        row('p1') + `id:p2\nevent:row\ndata:${payload}\n\n` + end('complete'),
      );
      const { requests } = answers(() => only.response);
      const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
        query,
      );
      const read: unknown[] = [];
      const failure = await (async () => {
        for await (const item of stream) read.push(item);
      })().catch((e: unknown) => e);
      expect(ids(read)).toEqual(['p1']);
      expect(failure).toBeInstanceOf(WowProblemError);
      expect(failure).toMatchObject({
        status: 502,
        code: 'wow.query.failed',
        retry: 'none',
      });
      expect((failure as WowProblemError).problem.detail).toContain(
        expectedKind,
      );
      expect((failure as WowProblemError).message).not.toContain(
        'sk-secret-row',
      );
      expect(requests).toHaveLength(1);
      expect(only.cancelled()).toBe(true);
    },
  );

  it('fails immediately with non-retryable 502 wow.query.failed when a row event carries non-JSON data', async () => {
    const only = heldOpen(
      row('p1') +
        'id:p2\nevent:row\ndata:sk-secret-not-json\n\n' +
        end('complete'),
    );
    const { requests } = answers(() => only.response);
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    const read: unknown[] = [];
    const failure = await (async () => {
      for await (const item of stream) read.push(item);
    })().catch((e: unknown) => e);
    expect(ids(read)).toEqual(['p1']);
    expect(failure).toBeInstanceOf(WowProblemError);
    expect(failure).toMatchObject({
      status: 502,
      code: 'wow.query.failed',
      retry: 'none',
    });
    expect((failure as WowProblemError).message).not.toContain(
      'sk-secret-not-json',
    );
    expect(requests).toHaveLength(1);
    expect(only.cancelled()).toBe(true);
  });

  it('skips unnamed SSE events instead of reading them as query rows', async () => {
    answers(() =>
      sseResponse(
        'data:{"id":"ignored"}\n\n' +
          'data:not-json-at-all\n\n' +
          row('p1') +
          'id:p2\ndata:{"id":"p2"}\n\n' +
          row('p3') +
          end('complete'),
      ),
    );
    const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
      query,
    );
    expect(ids(await readAll(stream))).toEqual(['p1', 'p3']);
  });

  it('normalises event:error through problemFromRecord (strips wire resultUnreadable and drops unreadable result)', async () => {
    answers(() =>
      sseResponse(
        'event:error\ndata:' +
          JSON.stringify({
            type: 'urn:wow:error:shop.denied',
            title: 'Denied',
            status: 403,
            code: 'shop.denied',
            retry: 'none',
            resultUnreadable: true,
            extra: 'kept',
          }) +
          '\n\n',
      ),
    );
    const spoofed = await failureOf(
      await new SnapshotQueryClient(PRODUCT, client()).stream(query),
    );
    expect(spoofed).toBeInstanceOf(WowProblemError);
    expect(
      (spoofed as WowProblemError).problem.resultUnreadable,
    ).toBeUndefined();
    expect((spoofed as WowProblemError).problem.extensions).toEqual({
      extra: 'kept',
    });

    answers(() =>
      sseResponse(
        'event:error\ndata:' +
          JSON.stringify({
            type: 'urn:wow:error:shop.denied',
            title: 'Denied',
            status: 403,
            code: 'shop.denied',
            retry: 'none',
            result: { format: 2 },
          }) +
          '\n\n',
      ),
    );
    const unreadable = await failureOf(
      await new SnapshotQueryClient(PRODUCT, client()).stream(query),
    );
    expect(unreadable).toBeInstanceOf(WowProblemError);
    expect((unreadable as WowProblemError).problem.result).toBeUndefined();
    expect((unreadable as WowProblemError).problem.resultUnreadable).toBe(true);

    answers(() => sseResponse('event:error\ndata:{}\n\n'));
    const minimal = await failureOf(
      await new SnapshotQueryClient(PRODUCT, client()).stream(query),
    );
    expect(minimal).toBeInstanceOf(WowProblemError);
    expect((minimal as WowProblemError).status).toBe(500);
    expect((minimal as WowProblemError).problem.title).toBe('Query failed');
  });

  it.each(['end', 'error'] as const)(
    'fails immediately without retrying or leaking payload when an %s event is not valid JSON',
    async eventName => {
      const secret = 'sk-secret-payload-marker';
      let calls = 0;
      answers(() => {
        calls += 1;
        return sseResponse(`event:${eventName}\ndata:{broken "${secret}"\n\n`);
      });
      const stream = await new SnapshotQueryClient(PRODUCT, client()).stream(
        query,
        { resume: { maxAttempts: 5, backoffMs: 1 } },
      );
      const failure = await failureOf(stream);
      expect(failure).toBeInstanceOf(WowProblemError);
      const err = failure as WowProblemError;
      expect(err.status).toBe(502);
      expect(err.code).toBe('wow.query.failed');
      expect(err.retry).toBe('none');
      expect(err.problem.detail).toContain(eventName);
      expect(err.problem.detail).not.toContain(secret);
      expect(err.message).not.toContain(secret);
      expect(err.cause).toBeUndefined();
      expect(calls).toBe(1);
    },
  );

  it('matches the shared cross-language retry backoff table', () => {
    const table = JSON.parse(
      readFileSync(
        new URL(
          '../../../edge/client/src/test/resources/retry-backoff.json',
          import.meta.url,
        ),
        'utf8',
      ),
    ) as {
      readonly cases: readonly {
        readonly what: string;
        readonly failures: number;
        readonly maxAttempts: number;
        readonly backoffMs: number;
        readonly maxRetryAfterMs: number;
        readonly retryAfterMs: number | null;
        readonly delayMs: number | null;
      }[];
    };
    expect(table.cases.length).toBeGreaterThan(0);
    for (const row of table.cases) {
      expect(
        retryDelayMs(
          row.failures,
          row.maxAttempts,
          row.backoffMs,
          row.maxRetryAfterMs,
          row.retryAfterMs ?? undefined,
        ) ?? null,
        row.what,
      ).toBe(row.delayMs);
    }
  });
});

/** What reading `stream` to its end fails with. */
async function failureOf(stream: ReadableStream<unknown>): Promise<unknown> {
  const reader = stream.getReader();
  try {
    while (!(await reader.read()).done) {
      // Each row read; the failure is what ends the stream.
    }
  } catch (error) {
    return error;
  }
  return undefined;
}
