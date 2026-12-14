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

import {
  filter,
  type FilterExpression,
  type PagedQuery,
  type Pagination,
  type Projection,
} from '@ahoo-wang/wow-client/dsl';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { fixtureUsers } from './users';

interface QueryBody {
  kind?: string;
  filter?: FilterExpression;
  sort?: PagedQuery['sort'];
  projection?: Projection;
  pagination?: Pagination;
  limit?: number;
}

const usersSource = memorySource(
  fixtureUsers as unknown as readonly Record<string, unknown>[],
);

function jsonResponse(value: unknown, status = 200): Response {
  return new Response(JSON.stringify(value), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function eventStreamResponse(chunks: readonly string[]): Response {
  const encoder = new TextEncoder();
  return new Response(
    new ReadableStream<Uint8Array>({
      start(controller) {
        for (const chunk of chunks) controller.enqueue(encoder.encode(chunk));
        controller.close();
      },
    }),
    { headers: { 'Content-Type': 'text/event-stream' } },
  );
}

function toRequest(input: RequestInfo | URL, init?: RequestInit): Request {
  if (input instanceof Request) return new Request(input, init);
  const url = new URL(input.toString(), 'https://api.example.test');
  return new Request(url, init);
}

/** The query route of the `user` aggregate's snapshots. */
export const USERS_ROUTE = '/directory/user/snapshot/query';

/**
 * Serves the snapshot query route of a `user` aggregate at
 * `https://api.example.test`, honouring the filter, sort, projection, limit
 * and pagination each query names; other origins go to the real fetch.
 */
export function installFetchFixture(): () => void {
  const originalFetch = globalThis.fetch;

  globalThis.fetch = async (input, init) => {
    const request = toRequest(input, init);
    const url = new URL(request.url);
    if (url.origin !== 'https://api.example.test')
      return originalFetch(input, init);
    request.signal.throwIfAborted();
    if (url.pathname === USERS_ROUTE) {
      const body = (await request.json()) as QueryBody;
      const queryFilter = body.filter ?? filter.matchAll();
      switch (body.kind) {
        case 'single': {
          const { list } = await usersSource.paged({
            filter: queryFilter,
            sort: body.sort,
            projection: body.projection,
            pagination: { index: 1, size: 1 },
          });
          return list[0]
            ? jsonResponse(list[0])
            : new Response(null, { status: 204 });
        }
        case 'list': {
          const limit = body.limit ?? fixtureUsers.length;
          const { list, total } = await usersSource.paged({
            filter: queryFilter,
            sort: body.sort,
            projection: body.projection,
            pagination: { index: 1, size: Math.max(1, limit) },
          });
          const rows = limit <= 0 ? [] : list;
          if (request.headers.get('Accept')?.includes('text/event-stream')) {
            // One row per event, then the end, as a Wow service streams a list.
            return eventStreamResponse([
              ...rows.map(
                (user, id) =>
                  `id:${id}\nevent:row\ndata:${JSON.stringify(user)}\n\n`,
              ),
              `event:end\ndata:${JSON.stringify({ reason: 'complete' })}\n\n`,
            ]);
          }
          return jsonResponse({
            list: rows,
            limited: total !== null && total > rows.length,
          });
        }
        case 'paged': {
          const paged = await usersSource.paged({
            filter: queryFilter,
            sort: body.sort,
            projection: body.projection,
            pagination: body.pagination ?? { index: 1, size: 10 },
          });
          return jsonResponse(paged);
        }
        case 'count': {
          const { total } = await usersSource.paged({
            filter: queryFilter,
            pagination: { index: 1, size: 1 },
          });
          return jsonResponse({ count: total ?? 0, exact: true });
        }
      }
    }

    throw new Error(
      `Unexpected fixture request: ${request.method} ${url.href}`,
    );
  };

  return () => {
    globalThis.fetch = originalFetch;
  };
}
