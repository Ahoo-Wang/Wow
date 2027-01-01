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

import type { Fetcher } from '@ahoo-wang/fetcher';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  type ReadFreshness,
  requestIdOf,
  WowHeaders,
  WowProblemError,
  WowRequestError,
} from '../src/index.js';
import {
  previewRouteRequest,
  type ServiceRouteCall,
  type ServiceRouteOptions,
  ServiceRoutes,
} from '../src/routes.js';
import {
  BASE_URL,
  hangUntilAborted,
  jsonResponse,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub';
import { serve, unsupportedMediaType } from './fixtures/httpServer';

const MANIFEST = {
  format: 1,
  contexts: [
    {
      name: 'shop',
      routes: [
        {
          name: 'summary',
          route: { method: 'GET', path: '/shop/summaries/{day}' },
        },
        { name: 'addNote', route: { method: 'POST', path: '/shop/notes' } },
        { name: 'close', route: { method: 'POST', path: '/shop/close' } },
        {
          name: 'dropNotes',
          route: { method: 'DELETE', path: '/shop/notes' },
        },
      ],
    },
  ],
};

const client = () => ({ fetcher: testFetcher() });

afterEach(() => vi.unstubAllGlobals());

describe('ServiceRoutes', () => {
  it('calls a route by its name, its path variables and query filled in', async () => {
    const { requests } = stubFetch(() => jsonResponse({ total: 3 }));
    const routes = new ServiceRoutes(client(), { manifest: MANIFEST });
    const answer = await routes.call<{ total: number }>(
      'shop',
      'summary',
      {
        path: { day: 'mon day' },
        query: { limit: 3, open: true, skip: undefined },
      },
      { scope: { ownerId: 'bob' }, requestId: 'r-1' },
    );
    expect(answer).toEqual({ total: 3 });
    expect(requests[0].method).toBe('GET');
    expect(requests[0].url).toBe(
      'http://localhost:8080/shop/summaries/mon%20day?limit=3&open=true',
    );
    expect(requests[0].headers.get(WowHeaders.REQUEST_ID)).toBe('r-1');
    expect(requests[0].headers.get(WowHeaders.SCOPE)).toBe('owner="bob"');
  });

  it('sends a body, and answers nothing for 204', async () => {
    const { requests } = stubFetch(() => new Response(null, { status: 204 }));
    const routes = new ServiceRoutes(client(), { manifest: MANIFEST });
    expect(
      await routes.call('shop', 'addNote', { body: { text: 'hi' } }),
    ).toBeUndefined();
    expect(requests[0].method).toBe('POST');
    expect(requests[0].body).toEqual({ text: 'hi' });
  });

  it('sends a POST without a body as JSON, which a service refuses untyped, and a DELETE without a body untyped', async () => {
    const types: Array<[string, string | undefined]> = [];
    const { fetcher } = await serve((request, response) => {
      types.push([request.method ?? '', request.headers['content-type']]);
      const refusal = unsupportedMediaType(request);
      if (refusal === undefined) {
        response.writeHead(204).end();
        return;
      }
      response
        .writeHead(415, { 'Content-Type': 'application/problem+json' })
        .end(
          JSON.stringify({
            type: 'about:blank',
            title: 'Unsupported Media Type',
            status: 415,
            detail: `A POST to a service route is ${refusal}`,
          }),
        );
    });
    const routes = new ServiceRoutes({ fetcher }, { manifest: MANIFEST });
    await expect(routes.call('shop', 'close')).resolves.toBeUndefined();
    await expect(routes.call('shop', 'dropNotes')).resolves.toBeUndefined();
    expect(types).toEqual([
      ['POST', 'application/json'],
      ['DELETE', undefined],
    ]);
  });

  it('rejects a refusal with its problem', async () => {
    stubFetch(
      () =>
        new Response(
          JSON.stringify({
            type: 'urn:wow:error:shop.summary.closed',
            title: 'Closed',
            status: 409,
            code: 'shop.summary.closed',
          }),
          {
            status: 409,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        ),
    );
    const routes = new ServiceRoutes(client(), { manifest: MANIFEST });
    const refused = await routes
      .call('shop', 'summary', { path: { day: 'mon' } })
      .catch(error => error);
    expect(refused).toBeInstanceOf(WowProblemError);
    expect((refused as WowProblemError).code).toBe('shop.summary.closed');
  });

  describe('a refusal whose body is lost, or says nothing', () => {
    const SUMMARY = { path: { day: 'mon' } };
    /** The routes that write, by method. */
    const WRITES = [
      ['POST', 'addNote'],
      ['DELETE', 'dropNotes'],
    ] as const;

    const failureOf = (
      fetcher: Fetcher,
      name: string,
      options: ServiceRouteOptions,
      call: ServiceRouteCall = {},
    ) =>
      new ServiceRoutes({ fetcher }, { manifest: MANIFEST })
        .call('shop', name, call, options)
        .then(
          () => 'resolved',
          (error: unknown) => error,
        );

    /** Answers a 422 with `body`. */
    const refuseWith = (body: BodyInit) =>
      stubFetch(
        () =>
          new Response(body, {
            status: 422,
            statusText: 'Unprocessable Entity',
          }),
      );

    /** A server whose connection drops in the middle of a 422's body. */
    const dropping = () =>
      serve((_, response) => {
        response.writeHead(422, {
          'Content-Type': 'application/problem+json',
          'Content-Length': '200',
        });
        response.write(
          '{"type":"urn:wow:error:shop.note.refused","status":422,',
          () => response.socket?.destroy(),
        );
      });

    /** That `failure` is the problem of its status alone, of `requestId`. */
    function expectStatusOnly(failure: unknown, requestId: string) {
      expect(failure).toBeInstanceOf(WowProblemError);
      expect((failure as WowProblemError).problem).toEqual({
        type: 'about:blank',
        title: 'Unprocessable Entity',
        status: 422,
      });
      expect(requestIdOf(failure)).toBe(requestId);
    }

    it.each(WRITES)(
      'rejects a %s whose connection is lost in the body of its 422 with the loss, not with a refusal',
      async (method, name) => {
        const { fetcher, received } = await dropping();
        const failure = await failureOf(fetcher, name, { requestId: 'lost' });
        expect(received.map(request => request.method)).toEqual([method]);
        expect(failure).toBeInstanceOf(Error);
        expect(failure).not.toBeInstanceOf(WowProblemError);
        expect(failure).not.toBeInstanceOf(WowRequestError);
        expect(requestIdOf(failure)).toBe('lost');
      },
    );

    it('redacts the loss, takes none for a refusal to send, and tells a GET by its status all the same', async () => {
      const cut = Object.assign(new WowRequestError('The body was cut off.'), {
        exchange: { request: { headers: { Authorization: 'Bearer secret' } } },
      });
      const cutOff = () =>
        new ReadableStream({ start: controller => controller.error(cut) });
      refuseWith(cutOff());
      const failure = await failureOf(testFetcher(), 'addNote', {
        requestId: 'cut',
      });
      expect(failure).toBeInstanceOf(Error);
      expect(failure).not.toBe(cut);
      expect(failure).not.toBeInstanceOf(WowProblemError);
      expect(failure).not.toBeInstanceOf(WowRequestError);
      expect(failure).toMatchObject({ message: 'The body was cut off.' });
      expect('exchange' in (failure as object)).toBe(false);
      expect('exchange' in (failure as { cause: object }).cause).toBe(false);
      expect(requestIdOf(failure)).toBe('cut');

      refuseWith(cutOff());
      const read = await failureOf(
        testFetcher(),
        'summary',
        { requestId: 'cut-read' },
        SUMMARY,
      );
      expectStatusOnly(read, 'cut-read');
    });

    it("rejects a POST aborted in the body of its 422 with an abort of the call's own", async () => {
      // A body that never ends.
      refuseWith(new ReadableStream());
      const fetcher = testFetcher();
      const headed = new Promise<void>(resolve =>
        fetcher.interceptors.response.use({
          name: 'head-watcher',
          order: 0,
          intercept: () => resolve(),
        }),
      );
      const abort = new AbortController();
      const pending = failureOf(fetcher, 'addNote', {
        requestId: 'left',
        signal: abort.signal,
      });
      await headed;
      const left = new Error('The caller left.');
      abort.abort(left);
      const failure = await pending;
      expect(failure).not.toBe(left);
      expect(failure).toMatchObject({ name: 'AbortError', cause: left });
      expect(requestIdOf(failure)).toBe('left');
    });

    it('still rejects a GET whose connection is lost in the body of its 422 with the problem of its status', async () => {
      const { fetcher } = await dropping();
      const failure = await failureOf(
        fetcher,
        'summary',
        { requestId: 'read' },
        SUMMARY,
      );
      expectStatusOnly(failure, 'read');
    });

    it.each([
      ['is no JSON', '<html>Bad Gateway</html>'],
      ['is empty', ''],
    ])(
      'rejects a POST with the problem of its status when the whole body %s',
      async (_, body) => {
        refuseWith(body);
        const failure = await failureOf(testFetcher(), 'addNote', {
          requestId: 'whole',
        });
        expectStatusOnly(failure, 'whole');
      },
    );

    it('rejects a POST whose 422 an interceptor read before with the problem of its status', async () => {
      refuseWith('{"status":422,"code":"shop.closed"}');
      const fetcher = testFetcher();
      const read: Array<[string, boolean]> = [];
      fetcher.interceptors.response.use({
        name: 'body-reader',
        order: 0,
        async intercept({ requiredResponse: response }) {
          const text = await response.text();
          read.push([text, response.bodyUsed]);
        },
      });
      const failure = await failureOf(fetcher, 'addNote', {
        requestId: 'read-before',
      });
      expect(read).toEqual([[expect.stringContaining('shop.closed'), true]]);
      expectStatusOnly(failure, 'read-before');
    });
  });

  describe('onFreshness', () => {
    const SUMMARY = { path: { day: 'mon' } };
    const NOTE = { body: { text: 'hi' } };

    const routesOf = (fetcher: Fetcher = testFetcher()) =>
      new ServiceRoutes({ fetcher }, { manifest: MANIFEST });

    /** The headers of an answer of `freshness`, or of none when it is undefined. */
    function headersOf(freshness: string | undefined, type?: string) {
      const headers: Record<string, string> = {};
      if (type !== undefined) headers['Content-Type'] = type;
      if (freshness !== undefined) headers[WowHeaders.FRESHNESS] = freshness;
      return headers;
    }

    /** What `call` fails with; it is expected to. */
    const failureOf = (call: Promise<unknown>) =>
      call.then(
        () => 'resolved',
        (error: unknown) => error,
      );

    /** A body whose text is given once `release` is called, and not before. */
    function heldBody(text: string) {
      let release!: () => void;
      const body = new ReadableStream<Uint8Array>({
        start(controller) {
          controller.enqueue(new TextEncoder().encode(text.slice(0, 1)));
          release = () => {
            controller.enqueue(new TextEncoder().encode(text.slice(1)));
            controller.close();
          };
        },
      });
      return { body, release: () => release() };
    }

    /** Each `Wow-Freshness` of an answer, with what it is told as. */
    const TOLD: Array<[string | undefined, ReadFreshness]> = [
      ['current', 'current'],
      ['unknown', 'unknown'],
      ['rebuilding', 'rebuilding'],
      ['behind', 'behind'],
      [undefined, 'unknown'],
      ['future-value', 'unknown'],
    ];

    it.each(TOLD)(
      'tells the Wow-Freshness %s of a 200 and of a 204 once, as %s, before the call resolves',
      async (header, told) => {
        const events: string[] = [];
        const onFreshness = (freshness: ReadFreshness) => {
          events.push(freshness);
        };
        stubFetch(
          () =>
            new Response('{"total":3}', {
              status: 200,
              headers: headersOf(header, 'application/json'),
            }),
        );
        const answer = await routesOf()
          .call('shop', 'summary', SUMMARY, { onFreshness })
          .finally(() => events.push('resolved'));
        expect(answer).toEqual({ total: 3 });
        expect(events).toEqual([told, 'resolved']);

        events.length = 0;
        stubFetch(
          () => new Response(null, { status: 204, headers: headersOf(header) }),
        );
        const none = await routesOf()
          .call('shop', 'addNote', NOTE, { onFreshness })
          .finally(() => events.push('resolved'));
        expect(none).toBeUndefined();
        expect(events).toEqual([told, 'resolved']);
      },
    );

    it('tells nothing until the whole body is read', async () => {
      const { body, release } = heldBody('{"total":3}');
      stubFetch(
        () =>
          new Response(body, {
            status: 200,
            headers: headersOf('behind', 'application/json'),
          }),
      );
      const fetcher = testFetcher();
      const headed = new Promise<void>(resolve =>
        fetcher.interceptors.response.use({
          name: 'head-watcher',
          order: 0,
          intercept: () => resolve(),
        }),
      );
      const onFreshness = vi.fn();
      const pending = routesOf(fetcher).call('shop', 'summary', SUMMARY, {
        onFreshness,
      });
      await headed;
      // The head is there, and a turn of the event loop for what follows it.
      await new Promise(resolve => setTimeout(resolve, 0));
      expect(onFreshness).not.toHaveBeenCalled();
      release();
      await expect(pending).resolves.toEqual({ total: 3 });
      expect(onFreshness.mock.calls).toEqual([['behind']]);
    });

    it.each([409, 422])('tells nothing of a %i refusal', async status => {
      const onFreshness = vi.fn();
      stubFetch(
        () =>
          new Response(
            JSON.stringify({
              type: 'urn:wow:error:shop.closed',
              title: 'Closed',
              status,
              code: 'shop.closed',
            }),
            {
              status,
              headers: headersOf('current', 'application/problem+json'),
            },
          ),
      );
      const calls = [
        routesOf().call('shop', 'summary', SUMMARY, { onFreshness }),
        routesOf().call('shop', 'addNote', NOTE, { onFreshness }),
      ];
      for (const failure of await Promise.all(calls.map(failureOf))) {
        expect(failure).toBeInstanceOf(WowProblemError);
        expect((failure as WowProblemError).code).toBe('shop.closed');
      }
      expect(onFreshness).not.toHaveBeenCalled();
    });

    const cutOff = () =>
      new ReadableStream({
        start: controller => controller.error(new Error('The body was cut.')),
      });

    it.each([
      ['a 200 whose body is no JSON', 200, () => 'not json'],
      ['a 200 whose body is lost', 200, cutOff],
      ['a 422 whose body is lost', 422, cutOff],
    ] as Array<[string, number, () => BodyInit]>)(
      'tells nothing of %s',
      async (_, status, body) => {
        const onFreshness = vi.fn();
        stubFetch(
          () =>
            new Response(body(), {
              status,
              headers: headersOf('current', 'application/json'),
            }),
        );
        const failure = await failureOf(
          routesOf().call('shop', 'addNote', NOTE, {
            requestId: 'lost',
            onFreshness,
          }),
        );
        expect(failure).toBeInstanceOf(Error);
        expect(requestIdOf(failure)).toBe('lost');
        expect(onFreshness).not.toHaveBeenCalled();
      },
    );

    it('tells nothing of a call aborted before its answer', async () => {
      const onFreshness = vi.fn();
      const { requests } = stubFetch(hangUntilAborted);
      const abort = new AbortController();
      const pending = failureOf(
        routesOf().call('shop', 'summary', SUMMARY, {
          signal: abort.signal,
          onFreshness,
        }),
      );
      await vi.waitFor(() => expect(requests).toHaveLength(1));
      abort.abort(new Error('The caller left.'));
      expect(await pending).toMatchObject({ name: 'AbortError' });
      expect(onFreshness).not.toHaveBeenCalled();
    });

    it('tells nothing of a call aborted in the body of its 200', async () => {
      const onFreshness = vi.fn();
      const abort = new AbortController();
      const { fetcher } = await serve((_, response) => {
        response.writeHead(200, {
          ...headersOf('current', 'application/json'),
          'Content-Length': '200',
        });
        // The rest of the body never comes.
        response.write('{"total":');
      });
      const headed = new Promise<void>(resolve =>
        fetcher.interceptors.response.use({
          name: 'head-watcher',
          order: 0,
          intercept: () => resolve(),
        }),
      );
      const pending = failureOf(
        routesOf(fetcher).call('shop', 'summary', SUMMARY, {
          signal: abort.signal,
          onFreshness,
        }),
      );
      await headed;
      abort.abort(new Error('The caller left.'));
      expect(await pending).toMatchObject({ name: 'AbortError' });
      expect(onFreshness).not.toHaveBeenCalled();
    });

    it('tells nothing of a call aborted in the body of its 200, though the rest of it comes after', async () => {
      // A stream that does not end with the signal, as a fetcher may leave it.
      const { body, release } = heldBody('{"total":3}');
      stubFetch(
        () =>
          new Response(body, {
            status: 200,
            headers: headersOf('current', 'application/json'),
          }),
      );
      const fetcher = testFetcher();
      const headed = new Promise<void>(resolve =>
        fetcher.interceptors.response.use({
          name: 'head-watcher',
          order: 0,
          intercept: () => resolve(),
        }),
      );
      const onFreshness = vi.fn();
      const abort = new AbortController();
      const pending = failureOf(
        routesOf(fetcher).call('shop', 'summary', SUMMARY, {
          requestId: 'left',
          signal: abort.signal,
          onFreshness,
        }),
      );
      await headed;
      // The head is there, and a turn of the event loop later the body is read.
      await new Promise(resolve => setTimeout(resolve, 0));
      const left = new Error('The caller left.');
      abort.abort(left);
      release();
      const failure = await pending;
      expect(failure).not.toBe(left);
      expect(failure).toMatchObject({ name: 'AbortError' });
      expect((failure as { cause?: unknown }).cause).toBe(left);
      expect(requestIdOf(failure)).toBe('left');
      expect(onFreshness).not.toHaveBeenCalled();
    });

    it.each([
      [
        'a buffered 200',
        () =>
          new Response('{"total":3}', {
            status: 200,
            headers: headersOf('behind', 'application/json'),
          }),
      ],
      [
        'a 200 whose remaining body completes in a microtask after abort',
        () => {
          const encoder = new TextEncoder();
          let pulled = false;
          return new Response(
            new ReadableStream<Uint8Array>({
              start(controller) {
                controller.enqueue(encoder.encode('{'));
              },
              pull(controller) {
                if (pulled) return;
                pulled = true;
                queueMicrotask(() => {
                  controller.enqueue(encoder.encode('"total":3}'));
                  controller.close();
                });
              },
            }),
            {
              status: 200,
              headers: headersOf('behind', 'application/json'),
            },
          );
        },
      ],
      [
        'an open 200 whose body cancel rejects',
        () =>
          new Response(
            new ReadableStream<Uint8Array>({
              start(controller) {
                controller.enqueue(new TextEncoder().encode('{'));
              },
              cancel() {
                return Promise.reject(new Error('cancel failed'));
              },
            }),
            {
              status: 200,
              headers: headersOf('behind', 'application/json'),
            },
          ),
      ],
      [
        'a 204',
        () =>
          new Response(null, {
            status: 204,
            headers: headersOf('behind'),
          }),
      ],
    ] as Array<[string, () => Response]>)(
      'rejects with AbortError and tells nothing when aborted on headers of %s',
      async (_, respond) => {
        stubFetch(() => respond());
        const abort = new AbortController();
        const left = new Error('The caller left.');
        const fetcher = testFetcher();
        fetcher.interceptors.response.use({
          name: 'leaving',
          order: 0,
          intercept: () => abort.abort(left),
        });
        const onFreshness = vi.fn();
        const failure = await failureOf(
          routesOf(fetcher).call('shop', 'summary', SUMMARY, {
            requestId: 'aborted-on-head',
            signal: abort.signal,
            onFreshness,
          }),
        );
        expect(failure).not.toBe(left);
        expect(failure).toMatchObject({ name: 'AbortError', cause: left });
        expect(requestIdOf(failure)).toBe('aborted-on-head');
        expect(onFreshness).not.toHaveBeenCalled();
      },
    );

    it('reads the exact numbers of a 200 whose call has a signal, and tells its freshness', async () => {
      const WIDE = '9007199254740993';
      stubFetch(
        () =>
          new Response(`{"total":${WIDE},"other":${WIDE},"count":3}`, {
            status: 200,
            headers: headersOf('behind', 'application/json'),
          }),
      );
      const routes = new ServiceRoutes(client(), {
        manifest: MANIFEST,
        textNumbers: { 'shop.summary': { response: { total: true } } },
      });
      const { signal } = new AbortController();
      const onFreshness = vi.fn();
      await expect(
        routes.call('shop', 'summary', SUMMARY, { signal, onFreshness }),
      ).resolves.toEqual({ total: WIDE, other: 9007199254740992, count: 3 });
      await expect(
        routes.call('shop', 'summary', SUMMARY, {
          signal,
          onFreshness,
          wideNumbersAsText: true,
        }),
      ).resolves.toEqual({ total: WIDE, other: WIDE, count: 3 });
      expect(onFreshness.mock.calls).toEqual([['behind'], ['behind']]);
    });

    it.each([
      [200, () => jsonResponse({ total: 3 })],
      [204, () => new Response(null, { status: 204 })],
    ] as Array<[number, () => Response]>)(
      'takes a WowRequestError it throws of a %i for no refusal to send: the route was called',
      async (_, respond) => {
        const { requests } = stubFetch(respond);
        const observedBy = (requestId: string, onFreshness: () => void) =>
          failureOf(
            routesOf().call('shop', 'addNote', NOTE, {
              requestId,
              onFreshness,
            }),
          );

        // The observer previews a route and leaves out its path variable.
        const { route } = MANIFEST.contexts[0].routes[0];
        const unfilled = await observedBy('sent-1', () => {
          previewRouteRequest(client(), 'shop', 'summary', route);
        });
        expect((unfilled as Error).message).toContain(
          'needs its path variable day',
        );
        expect(requestIdOf(unfilled)).toBe('sent-1');

        const headers = { Authorization: 'Bearer secret' };
        const refusal = Object.assign(new WowRequestError('Signed out.'), {
          headers,
          exchange: { request: { headers } },
        });
        const carrying = await observedBy('sent-2', () => {
          throw refusal;
        });
        expect((carrying as Error).message).toBe('Signed out.');
        expect(requestIdOf(carrying)).toBe('sent-2');

        for (const failure of [unfilled, carrying]) {
          expect(failure).toBeInstanceOf(Error);
          expect(failure).not.toBeInstanceOf(WowRequestError);
          const { cause } = failure as { cause?: unknown };
          expect(cause).toBeInstanceOf(WowRequestError);
          for (const told of [failure, cause]) {
            expect(told).not.toHaveProperty('headers');
            expect(told).not.toHaveProperty('exchange');
          }
        }
        expect(requests).toHaveLength(2);
      },
    );
  });

  it('refuses a route the Manifest does not list, or a missing path variable, before sending', async () => {
    const { requests } = stubFetch();
    const routes = new ServiceRoutes(client(), { manifest: MANIFEST });
    await expect(routes.call('shop', 'gone')).rejects.toThrow(
      'The Manifest lists no service route gone of shop.',
    );
    await expect(routes.call('shop', 'summary')).rejects.toThrow(
      'needs its path variable day',
    );
    expect(requests).toEqual([]);
  });

  it("reads the service's Manifest once without one, again after a failure", async () => {
    let manifestReads = 0;
    const { requests } = stubFetch(request => {
      if (request.url.endsWith('/wow/manifest')) {
        manifestReads += 1;
        return manifestReads === 1
          ? jsonResponse({ status: 503 }, 503)
          : jsonResponse(MANIFEST);
      }
      return jsonResponse({ total: 1 });
    });
    const routes = new ServiceRoutes(client());
    await expect(
      routes.call('shop', 'summary', { path: { day: 'mon' } }),
    ).rejects.toBeDefined();
    expect(
      await routes.call('shop', 'summary', { path: { day: 'mon' } }),
    ).toEqual({ total: 1 });
    expect(
      await routes.call('shop', 'summary', { path: { day: 'tue' } }),
    ).toEqual({ total: 1 });
    expect(manifestReads).toBe(2);
    expect(
      requests.filter(request => request.url.endsWith('/wow/manifest')),
    ).toHaveLength(2);
  });

  it("ends a call waiting for the service's Manifest once its signal aborts, while the others wait on and call", async () => {
    let answer!: (response: Response) => void;
    const { requests } = stubFetch(request =>
      request.url.endsWith('/wow/manifest')
        ? new Promise<Response>(resolve => (answer = resolve))
        : jsonResponse({ total: 3 }),
    );
    const routes = new ServiceRoutes(client());
    const cancellation = new AbortController();
    const abandoned = routes.call(
      'shop',
      'summary',
      { path: { day: '1' } },
      { requestId: 'cancelled', signal: cancellation.signal },
    );
    const continuing = routes.call('shop', 'summary', { path: { day: '2' } });
    await vi.waitFor(() => expect(requests).toHaveLength(1));
    const reason = new DOMException('Left the page', 'AbortError');
    cancellation.abort(reason);
    const failure = await abandoned.catch((error: unknown) => error);
    expect(failure).not.toBe(reason);
    expect(failure).not.toBeInstanceOf(WowProblemError);
    expect(failure).toMatchObject({ name: 'AbortError' });
    expect((failure as { cause?: unknown }).cause).toBe(reason);
    expect(requestIdOf(failure)).toBe('cancelled');
    answer(jsonResponse(MANIFEST));
    await expect(continuing).resolves.toEqual({ total: 3 });
    expect(requests.map(request => request.url)).toEqual([
      `${BASE_URL}/wow/manifest`,
      `${BASE_URL}/shop/summaries/2`,
    ]);
  });

  it('generates a UUIDv7 request id when omitted, remembers it on failures, and retries same-request with it', async () => {
    const UUID =
      /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
    let attempt = 0;
    const { requests } = stubFetch(() => {
      attempt += 1;
      if (attempt === 1) {
        return new Response(
          JSON.stringify({
            type: 'urn:wow:error:wow.storage.unavailable',
            title: 'Storage unavailable',
            status: 503,
            code: 'wow.storage.unavailable',
            retry: 'same-request',
          }),
          {
            status: 503,
            headers: { 'Content-Type': 'application/problem+json' },
          },
        );
      }
      return new Response(null, { status: 204 });
    });
    const routes = new ServiceRoutes(client(), { manifest: MANIFEST });
    const first = await routes
      .call('shop', 'addNote', { body: { text: 'retry me' } })
      .catch((error: unknown) => error);
    expect(first).toBeInstanceOf(WowProblemError);
    const problem = first as WowProblemError;
    expect(problem.retry).toBe('same-request');
    const id = problem.requestId;
    expect(id).toMatch(UUID);
    expect(requestIdOf(problem)).toBe(id);
    expect(requests[0].headers.get(WowHeaders.REQUEST_ID)).toBe(id);

    // Retrying with the id read from the error sends the exact same Wow-Request-Id.
    await expect(
      routes.call(
        'shop',
        'addNote',
        { body: { text: 'retry me' } },
        { requestId: id },
      ),
    ).resolves.toBeUndefined();
    expect(requests[1].headers.get(WowHeaders.REQUEST_ID)).toBe(id);
  });

  it.each([
    [
      'bare 503 proxy error',
      () => new Response('upstream down', { status: 503 }),
      'same-request',
    ],
    [
      'network failure',
      () => Promise.reject(new TypeError('Failed to fetch')),
      undefined,
    ],
    [
      'malformed 200 JSON body',
      () =>
        new Response('not json', {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        }),
      undefined,
    ],
  ])(
    'remembers the generated request id on %s',
    async (_label, respond, expectedRetry) => {
      const UUID =
        /^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
      const { requests } = stubFetch(() => respond());
      const routes = new ServiceRoutes(client(), { manifest: MANIFEST });
      const failed = await routes
        .call('shop', 'summary', { path: { day: 'mon' } })
        .catch((error: unknown) => error);
      const sentId = requests[0].headers.get(WowHeaders.REQUEST_ID);
      expect(sentId).toMatch(UUID);
      expect(requestIdOf(failed)).toBe(sentId);
      if (expectedRetry !== undefined) {
        expect(failed).toBeInstanceOf(WowProblemError);
        expect((failed as WowProblemError).requestId).toBe(sentId);
        expect((failed as WowProblemError).retry).toBe(expectedRetry);
      }
    },
  );

  it('refuses Wow-Request-Id in headers, and remembers requestId on pre-send and shared Manifest errors', async () => {
    let answer!: (response: Response) => void;
    const { requests } = stubFetch(
      () => new Promise<Response>(resolve => (answer = resolve)),
    );
    const known = new ServiceRoutes(client(), { manifest: MANIFEST });
    const badHeader = await known
      .call(
        'shop',
        'summary',
        { path: { day: 'mon' } },
        { requestId: 'r-hdr', headers: { 'wow-request-id': 'other' } },
      )
      .catch((error: unknown) => error);
    expect(badHeader).toBeInstanceOf(TypeError);
    expect(String(badHeader)).toContain('requestId');
    expect(requestIdOf(badHeader)).toBe('r-hdr');
    const missingRoute = await known
      .call('shop', 'gone', {}, { requestId: 'r-missing' })
      .catch((error: unknown) => error);
    expect(requestIdOf(missingRoute)).toBe('r-missing');
    expect(requests).toHaveLength(0);

    // Concurrent calls waiting on one failed Manifest fetch each get their own error carrying their own requestId.
    const dynamic = new ServiceRoutes(client());
    const pending = [
      dynamic.call(
        'shop',
        'summary',
        { path: { day: 'mon' } },
        { requestId: 'r-a' },
      ),
      dynamic.call(
        'shop',
        'summary',
        { path: { day: 'tue' } },
        { requestId: 'r-b' },
      ),
    ].map(call => call.catch((error: unknown) => error));
    await vi.waitFor(() => expect(requests).toHaveLength(1));
    answer(jsonResponse({ status: 503 }, 503));
    const [errA, errB] = (await Promise.all(pending)) as WowProblemError[];
    expect(errA).not.toBe(errB);
    expect([requestIdOf(errA), requestIdOf(errB)]).toEqual(['r-a', 'r-b']);
    expect([errA.requestId, errB.requestId]).toEqual(['r-a', 'r-b']);
  });

  it('previews service route targets with path variables, query params, and basePath', () => {
    const summaryRoute = MANIFEST.contexts[0].routes[0];
    expect(
      previewRouteRequest(
        { fetcher: testFetcher(), basePath: '/api' },
        'shop',
        'summary',
        summaryRoute.route,
        {
          path: { day: 'mon day' },
          query: { limit: 3, open: true, skip: undefined },
        },
      ),
    ).toEqual({
      target: '/api/shop/summaries/mon%20day?limit=3&open=true',
    });

    const closeRoute = MANIFEST.contexts[0].routes[2];
    expect(
      previewRouteRequest(client(), 'shop', 'close', closeRoute.route),
    ).toEqual({
      target: '/shop/close',
    });
    expect(() =>
      previewRouteRequest(client(), 'shop', 'summary', summaryRoute.route, {
        path: { day: '..' },
      }),
    ).toThrow(TypeError);
  });

  it('fills underscore, hyphen, regex-constrained, nested-quantifier, and catch-all route templates', () => {
    expect(
      previewRouteRequest(
        client(),
        'shop',
        'byOrder',
        {
          method: 'GET',
          path: '/shop/orders/{order_id}/items/{item-id}',
        },
        { path: { order_id: 'ord 1', 'item-id': 'it/2' } },
      ),
    ).toEqual({ target: '/shop/orders/ord%201/items/it%2F2' });

    expect(
      previewRouteRequest(
        client(),
        'shop',
        'constrained',
        {
          method: 'GET',
          path: '/shop/entries/by-{kind:[a-z]+}/{year:[0-9]{4}}',
        },
        { path: { kind: 'sale', year: 2026 } },
      ),
    ).toEqual({ target: '/shop/entries/by-sale/2026' });

    expect(
      previewRouteRequest(
        client(),
        'shop',
        'files',
        { method: 'GET', path: '/shop/files/{*rest}' },
        { path: { rest: 'docs/my file.txt' } },
      ),
    ).toEqual({ target: '/shop/files/docs/my%20file.txt' });

    expect(
      previewRouteRequest(
        client(),
        'shop',
        'files',
        { method: 'GET', path: '/shop/files/{*rest}' },
        { path: { rest: '/docs/a/b' } },
      ),
    ).toEqual({ target: '/shop/files/docs/a/b' });

    // A literal brace inside a caller value is percent-encoded and never rejected as an unfilled template.
    expect(
      previewRouteRequest(
        client(),
        'shop',
        'summary',
        { method: 'GET', path: '/shop/summaries/{day}' },
        { path: { day: 'a{b}c' } },
      ),
    ).toEqual({ target: '/shop/summaries/a%7Bb%7Dc' });
  });

  it('refuses catch-all path traversal and any leftover template braces with WowRequestError', () => {
    expect(() =>
      previewRouteRequest(
        client(),
        'shop',
        'files',
        { method: 'GET', path: '/shop/files/{*rest}' },
        { path: { rest: 'docs/../secret' } },
      ),
    ).toThrow(TypeError);

    expect(() =>
      previewRouteRequest(
        client(),
        'shop',
        'summary',
        { method: 'GET', path: '/shop/summaries/{day}' },
        { path: { day: null as unknown as string } },
      ),
    ).toThrow(/needs its path variable day/);

    for (const badPath of [
      '/shop/entries/{unclosed',
      '/shop/entries/a}b',
      '/shop/entries/{}',
      '/shop/entries/{*}',
      '/shop/entries/{:[a-z]+}',
      '/shop/entries/{*rest:[a-z]+}',
      '/shop/entries/{*rest}x',
      '/shop/entries/prefix-{*rest}',
      '/shop/entries/{*rest}/more',
      '/shop/entries/{a}b}c',
    ]) {
      expect(
        () =>
          previewRouteRequest(
            client(),
            'shop',
            'broken',
            { method: 'GET', path: badPath },
            { path: { a: '1', rest: 'x' } },
          ),
        badPath,
      ).toThrow(/unfilled path template/);
    }
  });
});
