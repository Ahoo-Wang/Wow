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
 * An id written into a path that a URL would resolve away, `.` or `..`, or
 * leave empty, is refused before anything is sent (#6889): `fetch` removes a
 * dot segment, `%2e` too, so the request would reach another route than the
 * one it names. Against a real HTTP server on 127.0.0.1, where the URL parser
 * is the runtime's own.
 */

import type { IncomingMessage, ServerResponse } from 'node:http';
import { describe, expect, it } from 'vitest';
import { listQuery } from '../src/dsl.js';
import {
  type AggregateType,
  CommandClient,
  DatasetClient,
  EventQueryClient,
  OwnStateClient,
  SnapshotQueryClient,
  StateClient,
  type RoutingManifest,
  type WowClientOptions,
} from '../src/index.js';
import { ServiceRoutes } from '../src/routes.js';
import { commandResultOf } from '../src/testing.js';
import { createWowClientTools } from '../src/tools.js';
import { BASE_URL, stubFetch, testFetcher } from './fixtures/fetchStub';
import { serve } from './fixtures/httpServer';
import { TEST_MANIFEST } from './fixtures/manifest';

const REF = { type: { context: 'c', name: 'a' }, tenantId: 't', id: '1' };

const answering = (_: IncomingMessage, response: ServerResponse) => {
  response.writeHead(200, { 'Content-Type': 'application/json' });
  response.end(JSON.stringify(commandResultOf(REF)));
};

const sent = (received: readonly { method: string; url: string }[]) =>
  received.map(({ method, url }) => `${method} ${url}`);

describe('an id a path cannot carry', () => {
  it('refuses a command to the aggregate "." or ".." before it is sent, never sending it to another route', async () => {
    const { fetcher, received } = await serve(answering);
    const commands = new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    );
    for (const id of ['.', '..']) {
      await expect(
        commands.wait({ command: 'c.a.X', aggregateId: id }),
      ).rejects.toThrow(TypeError);
    }
    // Without the refusal, `POST /c/a/x` (the route without an id) and `POST /c/x`.
    expect(sent(received)).toEqual([]);
  });

  it('refuses a state read of the aggregate ".", "..", or an empty id, before it is sent', async () => {
    const { fetcher, received } = await serve(answering);
    const states = new StateClient({ context: 'c', name: 'a' }, { fetcher });
    for (const id of ['.', '..', '']) {
      await expect(states.get(id)).rejects.toThrow(TypeError);
      await expect(states.trace(id)).rejects.toThrow(TypeError);
    }
    // Without the refusal, `GET /c/a/state`: the caller's own aggregate of a
    // type whose id is its owner's.
    expect(sent(received)).toEqual([]);
  });

  it("refuses a service route's path variable or a dataset name that a path cannot carry", async () => {
    const { fetcher, received } = await serve(answering);
    const manifest: RoutingManifest = {
      ...TEST_MANIFEST,
      contexts: [
        {
          name: 'c',
          routes: [
            {
              name: 'item',
              route: { method: 'GET', path: '/c/items/{id}' },
            },
          ],
        },
      ],
    };
    const routes = new ServiceRoutes({ fetcher }, { manifest });
    const datasets = new DatasetClient({ fetcher });
    for (const id of ['.', '..', '']) {
      await expect(routes.call('c', 'item', { path: { id } })).rejects.toThrow(
        TypeError,
      );
      expect(() => datasets.dataset('c', id)).toThrow(TypeError);
    }
    expect(sent(received)).toEqual([]);
  });
});

const notFound = (_: IncomingMessage, response: ServerResponse) => {
  response.writeHead(404, { 'Content-Type': 'application/problem+json' });
  response.end(JSON.stringify({ status: 404, title: 'Not Found' }));
};

/** Each request of a client by an aggregate type's routes, and its route after the type's path. */
const TYPE_ROUTES: readonly {
  readonly what: string;
  readonly route: string;
  readonly send: (type: AggregateType, client: WowClientOptions) => unknown;
}[] = [
  {
    what: 'a snapshot query',
    route: 'POST /snapshot/query',
    send: (type, client) =>
      new SnapshotQueryClient(type, client).list(listQuery()),
  },
  {
    what: 'an event stream query',
    route: 'POST /events/query',
    send: (type, client) =>
      new EventQueryClient(type, client).list(listQuery()),
  },
  {
    what: 'a state read',
    route: 'GET /1/state',
    send: (type, client) => new StateClient(type, client).get('1'),
  },
  {
    what: 'a trace',
    route: 'GET /1/state/trace',
    send: (type, client) => new StateClient(type, client).trace('1'),
  },
  {
    what: "the caller's own state",
    route: 'GET /state',
    send: (type, client) => new OwnStateClient(type, client).getOwn(),
  },
  {
    what: "the caller's own trace",
    route: 'GET /state/trace',
    send: (type, client) => new OwnStateClient(type, client).traceOwn(),
  },
];

/** A name and the one segment it is sent as; `other` is another origin's host. */
const carried = (other: string): readonly (readonly [string, string])[] => [
  [`/${other}`, `%2F${other.replace(':', '%3A')}`],
  ['a/b', 'a%2Fb'],
  ['x?y=1', 'x%3Fy%3D1'],
  ['x#y', 'x%23y'],
  ['%2e%2e', '%252e%252e'],
];

/** Settles `sending`, whether it throws at once or rejects. */
async function settle(sending: () => unknown): Promise<unknown> {
  try {
    await sending();
    return undefined;
  } catch (error) {
    return error;
  }
}

describe("an aggregate type's context and name are each one segment of the path", () => {
  for (const { what, route, send } of TYPE_ROUTES) {
    it(`sends ${what} to the type's own route, each name encoded, never to another route or origin`, async () => {
      const own = await serve(notFound);
      const other = await serve(notFound);
      const [method, rest] = route.split(' ');
      for (const [name, segment] of carried(other.host)) {
        for (const [type, path] of [
          [{ context: name, name: 'a' }, `/${segment}/a`],
          [{ context: 'c', name }, `/c/${segment}`],
        ] as const) {
          own.received.length = 0;
          await settle(() => send(type, { fetcher: own.fetcher }));
          expect(sent(own.received), JSON.stringify(type)).toEqual([
            `${method} ${path}${rest}`,
          ]);
        }
      }
      expect(sent(other.received)).toEqual([]);
    });

    it(`refuses ${what} of a type whose context or name is empty, ".", ".." or not well-formed text, before it is sent`, async () => {
      const { fetcher, received } = await serve(notFound);
      for (const name of ['', '.', '..', '\uD800']) {
        for (const type of [
          { context: name, name: 'a' },
          { context: 'c', name },
        ]) {
          const refused = await settle(() => send(type, { fetcher }));
          expect(refused, JSON.stringify(type)).toBeInstanceOf(TypeError);
          expect((refused as Error).message).toContain(
            'cannot be sent in a path',
          );
        }
      }
      expect(sent(received)).toEqual([]);
    });

    it(`joins a base path and ${what} with one "/", so no context is read as a host`, async () => {
      const { requests } = stubFetch(() => new Response(null, { status: 404 }));
      for (const [basePath, joined] of [
        ['/', ''],
        ['/api/', '/api'],
        ['/api//', '/api'],
        ['/api', '/api'],
      ] as const) {
        requests.length = 0;
        await settle(() =>
          send(
            { context: 'evil.example', name: 'a' },
            { fetcher: testFetcher(), basePath },
          ),
        );
        expect(
          requests.map(request => `${request.method} ${request.url}`),
          basePath,
        ).toEqual([
          `${route.split(' ')[0]} ${BASE_URL}${joined}/evil.example/a${route.split(' ')[1]}`,
        ]);
      }
    });
  }

  it('keeps every request of the read tools on the configured service, whatever context and name the model gives, when no Manifest is there to hold them', async () => {
    const own = await serve(notFound);
    const other = await serve(notFound);
    const [tool, aggregate, catalog] = [
      'wow_query',
      'wow_aggregate',
      'catalog_discover',
    ].map(name =>
      createWowClientTools({
        services: {
          default: { fetcher: own.fetcher, allowManifestFetch: false },
        },
        includeCatalogTool: true,
      }).find(candidate => candidate.name === name)!,
    );
    const signal = new AbortController().signal;
    const modes = [
      'single',
      'list',
      'paged',
      'count',
      'cursor',
      'events',
      'state',
      'own_state',
      'trace',
    ];
    for (const [name, segment] of carried(other.host)) {
      for (const [target, path] of [
        [{ kind: 'snapshot', context: name, name: 'a' }, `/${segment}/a/`],
        [{ kind: 'snapshot', context: 'c', name }, `/c/${segment}/`],
        [{ kind: 'events', context: name, name: 'a' }, `/${segment}/a/`],
        [{ kind: 'events', context: 'c', name }, `/c/${segment}/`],
      ] as const) {
        const calls = [
          ...modes.map(
            mode => () =>
              tool.execute({ target, mode, aggregateId: '1' }, { signal }),
          ),
          () =>
            aggregate.execute(
              { target, metrics: [{ type: 'count', alias: 'n' }] },
              { signal },
            ),
          () =>
            catalog.execute(
              { action: 'model_descriptor', model: target },
              { signal },
            ),
        ];
        for (const call of calls) {
          own.received.length = 0;
          await settle(call);
          const urls = own.received.map(request => request.url);
          expect(urls.length, JSON.stringify(target)).toBeGreaterThan(0);
          for (const url of urls) {
            expect(url.slice(0, path.length), JSON.stringify(target)).toBe(
              path,
            );
          }
        }
      }
    }
    expect(sent(other.received)).toEqual([]);
  });
});
