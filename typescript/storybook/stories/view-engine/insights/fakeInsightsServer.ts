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

import { Fetcher } from '@ahoo-wang/fetcher';
import {
  DatasetClient,
  FrameworkErrorCodes,
  type DatasetEntry,
} from '@ahoo-wang/wow-client';
import type {
  AggregationQuery,
  CursorQuery,
  DatasetAccessDescriptor,
  FilterExpression,
  PagedQuery,
  QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { ViewSource } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  INSIGHTS_NOW,
  allRetailDatasetSeeds,
  type RetailDatasetSeed,
} from './retailData.js';

/** Simulated boundary mode on a dataset endpoint (Scenario 4). */
export type DatasetBoundaryMode = 'normal' | 'forbidden' | 'unavailable';

interface DatasetRuntimeSlot {
  seed: RetailDatasetSeed;
  descriptor: QueryModelDescriptor;
  source: ViewSource;
  revision: number;
  boundary: DatasetBoundaryMode;
}

export interface FakeInsightsServerOptions {
  readonly baseUrl?: string;
  readonly seeds?: readonly RetailDatasetSeed[];
  readonly initialBoundary?: Readonly<Record<string, DatasetBoundaryMode>>;
  readonly initialAccess?: Readonly<Record<string, DatasetAccessDescriptor>>;
}

function jsonResponse(
  body: unknown,
  status = 200,
  headers: Record<string, string> = {},
): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      'Content-Type': 'application/json',
      ...(status === 200 ? { 'Wow-Freshness': 'current' } : {}),
      ...headers,
    },
  });
}

function problemResponse(
  status: number,
  code: string,
  title: string,
  detail: string,
): Response {
  return new Response(
    JSON.stringify({ type: 'about:blank', title, status, code, detail }),
    {
      status,
      headers: { 'Content-Type': 'application/problem+json' },
    },
  );
}

function stripEtag(header: string | null): string | null {
  if (!header) return null;
  return header.trim().replace(/^W\//, '').replace(/^"/, '').replace(/"$/, '');
}

function readHeader(
  init: RequestInit | undefined,
  name: string,
): string | null {
  const headers = init?.headers;
  if (!headers) return null;
  if (headers instanceof Headers) return headers.get(name);
  const lower = name.toLowerCase();
  if (Array.isArray(headers)) {
    const found = headers.find(([key]) => key.toLowerCase() === lower);
    return found ? found[1] : null;
  }
  for (const [key, value] of Object.entries(headers)) {
    if (key.toLowerCase() === lower) return value;
  }
  return null;
}

async function readBodyText(
  input: RequestInfo | URL,
  init: RequestInit | undefined,
): Promise<string> {
  if (typeof init?.body === 'string') return init.body;
  if (init?.body instanceof Uint8Array)
    return new TextDecoder().decode(init.body);
  if (input instanceof Request) return input.clone().text();
  return '';
}

/**
 * In-process retail insights backend over `Fetcher` + `memorySource`:
 * serves `/wow/dataset`, descriptor/query/aggregate, and boundary modes
 * (`403` forbidden, `409` unavailable, scoped access, version updates).
 */
export class FakeInsightsServer {
  readonly fetcher: Fetcher;
  readonly datasetClient: DatasetClient;
  readonly baseUrl: string;

  private readonly slots = new Map<string, DatasetRuntimeSlot>();
  private directoryRevision = 1;

  constructor(options: FakeInsightsServerOptions = {}) {
    this.baseUrl = options.baseUrl ?? 'https://insights.qimu-retail.local';
    for (const seed of options.seeds ?? allRetailDatasetSeeds()) {
      const id = `${seed.context}.${seed.dataset}`;
      const access = options.initialAccess?.[id];
      const descriptor: QueryModelDescriptor = {
        ...seed.descriptor,
        version: `desc-${id}-1`,
        ...(access ? { access } : {}),
      };
      this.slots.set(id, {
        seed,
        descriptor,
        source: memorySource(seed.rows, { now: () => INSIGHTS_NOW }),
        revision: 1,
        boundary: options.initialBoundary?.[id] ?? 'normal',
      });
    }
    this.fetcher = new Fetcher({
      baseURL: this.baseUrl,
      fetch: (input, init) => this.handle(input, init),
    });
    this.datasetClient = new DatasetClient({ fetcher: this.fetcher });
  }

  getSeed(id: string): RetailDatasetSeed | undefined {
    return this.slots.get(id)?.seed;
  }

  setBoundary(id: string, boundary: DatasetBoundaryMode): void {
    const slot = this.slots.get(id);
    if (!slot) return;
    slot.boundary = boundary;
    slot.revision += 1;
    slot.descriptor = {
      ...slot.descriptor,
      version: `desc-${id}-${slot.revision}`,
    };
  }

  setAccess(id: string, access: DatasetAccessDescriptor | undefined): void {
    const slot = this.slots.get(id);
    if (!slot) return;
    slot.revision += 1;
    const base: QueryModelDescriptor = {
      ...slot.seed.descriptor,
      version: `desc-${id}-${slot.revision}`,
    };
    if (access) base.access = access;
    else delete base.access;
    slot.descriptor = base;
  }

  publishVersionBump(id: string, version: string): void {
    const slot = this.slots.get(id);
    if (!slot) return;
    slot.seed = { ...slot.seed, version, updatedLabel: '刚刚更新' };
    slot.revision += 1;
    slot.descriptor = {
      ...slot.descriptor,
      version: `desc-${id}-${slot.revision}`,
    };
    this.directoryRevision += 1;
  }

  private directoryEntries(tag: string | null): DatasetEntry[] {
    const list: DatasetEntry[] = [];
    for (const [id, slot] of this.slots) {
      if (tag && !slot.seed.tags.includes(tag)) continue;
      const basePath = `/wow/dataset/${encodeURIComponent(slot.seed.context)}/${encodeURIComponent(slot.seed.dataset)}`;
      list.push({
        name: id,
        context: slot.seed.context,
        dataset: slot.seed.dataset,
        title: slot.seed.title,
        description: slot.seed.description,
        version: slot.seed.version,
        tags: [...slot.seed.tags],
        path: `${basePath}/query`,
      });
    }
    return list;
  }

  private async handle(
    input: RequestInfo | URL,
    init?: RequestInit,
  ): Promise<Response> {
    const rawUrl =
      typeof input === 'string'
        ? input
        : input instanceof URL
          ? input.toString()
          : input.url;
    const url = new URL(rawUrl, this.baseUrl);
    const method = (
      init?.method ?? (input instanceof Request ? input.method : 'GET')
    ).toUpperCase();

    if (url.pathname === '/view-store/capabilities' && method === 'GET') {
      return problemResponse(404, 'NotFound', 'Not Found', 'Not configured');
    }

    if (url.pathname === '/wow/dataset' && method === 'GET') {
      const tag = url.searchParams.get('tag');
      const etag = `dir-${this.directoryRevision}-${tag ? encodeURIComponent(tag) : 'all'}`;
      if (stripEtag(readHeader(init, 'If-None-Match')) === etag) {
        return new Response(null, {
          status: 304,
          headers: { ETag: `"${etag}"` },
        });
      }
      return jsonResponse({ datasets: this.directoryEntries(tag) }, 200, {
        ETag: `"${etag}"`,
      });
    }

    const queryMatch = /^\/wow\/dataset\/([^/]+)\/([^/]+)\/query$/.exec(
      url.pathname,
    );
    if (queryMatch) {
      const id = `${decodeURIComponent(queryMatch[1])}.${decodeURIComponent(queryMatch[2])}`;
      return this.handleQuery(id, method, input, init);
    }

    return problemResponse(404, 'NotFound', '未找到资源', url.pathname);
  }

  private async handleQuery(
    id: string,
    method: string,
    input: RequestInfo | URL,
    init?: RequestInit,
  ): Promise<Response> {
    const slot = this.slots.get(id);
    if (!slot) {
      return problemResponse(404, 'NotFound', '未找到宽表', '该宽表已下线');
    }
    if (slot.boundary === 'forbidden') {
      return problemResponse(
        403,
        FrameworkErrorCodes.AUTH_FORBIDDEN,
        '暂无查看权限',
        '当前账号尚未开通该宽表的查看权限，请联系业务管理员申请。',
      );
    }
    if (slot.boundary === 'unavailable') {
      return problemResponse(
        409,
        FrameworkErrorCodes.QUERY_DATASET_UNAVAILABLE,
        '宽表数据同步中',
        '最新口径正在同步更新，请稍后点击重试。',
      );
    }
    if (method === 'GET') {
      const version = slot.descriptor.version ?? `desc-${id}-${slot.revision}`;
      if (stripEtag(readHeader(init, 'If-None-Match')) === version) {
        return new Response(null, {
          status: 304,
          headers: { ETag: `"${version}"` },
        });
      }
      return jsonResponse(slot.descriptor, 200, {
        ETag: `"${version}"`,
      });
    }
    if (method === 'POST') {
      const text = await readBodyText(input, init);
      const body = text ? (JSON.parse(text) as Record<string, unknown>) : {};
      const kind = typeof body.kind === 'string' ? body.kind : '';
      const callOpts = init?.signal ? { signal: init.signal } : {};
      if (kind === 'aggregate' || 'groups' in body || 'metrics' in body) {
        return jsonResponse(
          await slot.source.aggregate(
            body as unknown as AggregationQuery,
            callOpts,
          ),
        );
      }
      if (kind === 'cursor' || 'cursor' in body) {
        return jsonResponse(
          await slot.source.cursor(body as unknown as CursorQuery, callOpts),
        );
      }
      if (kind === 'list') {
        const limit = typeof body.limit === 'number' ? body.limit : 100;
        const page = await slot.source.paged(
          {
            filter: body.filter as FilterExpression,
            sort: body.sort as PagedQuery['sort'],
            projection: body.projection as PagedQuery['projection'],
            pagination: { index: 1, size: limit },
          },
          callOpts,
        );
        return jsonResponse({
          list: page.list,
          limited: page.total !== null && page.total > page.list.length,
        });
      }
      if (kind === 'count') {
        const page = await slot.source.paged(
          {
            filter: body.filter as FilterExpression,
            pagination: { index: 1, size: 1 },
          },
          callOpts,
        );
        return jsonResponse({ total: page.total ?? page.list.length });
      }
      const paged = body as unknown as PagedQuery & {
        filter?: FilterExpression;
      };
      return jsonResponse(await slot.source.paged(paged, callOpts));
    }
    return problemResponse(405, 'MethodNotAllowed', '不支持的请求', method);
  }
}
