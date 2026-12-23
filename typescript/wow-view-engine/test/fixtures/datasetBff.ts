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
import { QueryModels } from '@ahoo-wang/wow-client/dsl';
import { vi } from 'vitest';
import { describedField, ordersDescriptor } from './descriptor.js';

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

/**
 * A federated dataset BFF over `upstreams`, each with the datasets it serves,
 * in configuration order. It answers as Wow's: the first upstream that lists a
 * name wins it, an entry's path names its upstream, `missing` names the
 * upstreams that are `down`, and none left is a 503. A dataset's one column and
 * its version say which upstream it was described by, and a path of no upstream
 * is a 404.
 */
export function datasetBff(upstreams: Record<string, string[]>) {
  const down = new Set<string>();
  const requests: string[] = [];
  const unavailable = () =>
    json({ code: 'wow.peer.unavailable', detail: 'down', status: 503 }, 503);
  const list = () => {
    const missing = Object.keys(upstreams).filter(name => down.has(name));
    if (missing.length === Object.keys(upstreams).length) return unavailable();
    const datasets = new Map<string, object>();
    for (const [upstream, names] of Object.entries(upstreams))
      for (const name of down.has(upstream) ? [] : names) {
        const [context, dataset] = name.split('.');
        if (!datasets.has(name))
          datasets.set(name, {
            name,
            context,
            dataset,
            title: `${dataset} of ${upstream}`,
            version: `sha256:${upstream}`,
            path: `/api/datasets/${upstream}/wow/dataset/${context}/${dataset}/query`,
          });
      }
    return json({
      datasets: [...datasets.values()],
      ...(missing.length > 0 ? { missing } : {}),
    });
  };
  const answer = (method: string, path: string): Response => {
    if (path === '/wow/dataset') return list();
    const upstream = /^\/api\/datasets\/([^/]+)\/wow\/dataset\//.exec(
      path,
    )?.[1];
    if (upstream === undefined || !(upstream in upstreams))
      return json({ title: 'Not Found', status: 404 }, 404);
    if (down.has(upstream)) return unavailable();
    if (method !== 'GET')
      return json({ total: 0, exact: true, list: [], rows: [] });
    const base = ordersDescriptor();
    return json({
      ...base,
      model: QueryModels.DATASET,
      version: `sha256:${upstream}`,
      record: { ...base.record, identity: 'id', rootOperators: [] },
      fields: [describedField('id'), describedField(`${upstream}_column`)],
      elements: [],
    });
  };
  const fetcher = {
    fetch: vi.fn((url: string, init?: RequestInit) => {
      const method = init?.method ?? 'GET';
      requests.push(`${method} ${url}`);
      return Promise.resolve(answer(method, url));
    }),
  } as unknown as Fetcher;
  return { fetcher, upstreams, down, requests };
}
