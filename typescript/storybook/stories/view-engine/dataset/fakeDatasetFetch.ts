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
  WowHeaders,
  type DatasetEntry,
} from '@ahoo-wang/wow-client';
import type {
  AggregationQuery,
  CursorQuery,
  FilterExpression,
  PagedQuery,
  QueryModelDescriptor,
} from '@ahoo-wang/wow-client/dsl';
import type { ViewSource } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { DATASET_NOW, type DatasetSeed } from './sampleData.js';

/** One recorded HTTP call made through a `FakeDatasetServer`'s `Fetcher`. */
export interface WireRequestLog {
  readonly id: number;
  readonly catalog: string;
  readonly method: 'GET' | 'POST';
  readonly path: string;
  readonly kind?: string;
  readonly status: number;
  readonly detail?: string;
}

/** Initial state of one dataset mounted on a `FakeDatasetServer`. */
export interface MountedDataset {
  readonly seed: DatasetSeed;
  /** Whether the dataset is listed & served initially (defaults to `true`). */
  readonly enabled?: boolean;
}

export interface FakeDatasetServerOptions {
  /** Logical catalog label recorded on wire logs (e.g. `'commerce'`). */
  readonly name: string;
  /** Per-instance origin; never hits the network because `Fetcher` uses `fetch`. */
  readonly baseUrl: string;
  /** Datasets mounted on this service. */
  readonly datasets: readonly (DatasetSeed | MountedDataset)[];
  /** Clock for relative time comparisons; defaults to `DATASET_NOW`. */
  readonly now?: () => Date;
}

interface DatasetSlot {
  seed: DatasetSeed;
  descriptor: QueryModelDescriptor;
  source: ViewSource;
  enabled: boolean;
  revision: number;
}

function isMountedDataset(
  input: DatasetSeed | MountedDataset,
): input is MountedDataset {
  return 'seed' in input;
}

function datasetKey(context: string, dataset: string): string {
  return `${context}.${dataset}`;
}

function datasetQueryPath(context: string, dataset: string): string {
  return `/wow/dataset/${encodeURIComponent(context)}/${encodeURIComponent(dataset)}/query`;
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
    JSON.stringify({
      type: 'about:blank',
      title,
      status,
      code,
      detail,
    }),
    {
      status,
      headers: {
        'Content-Type': 'application/problem+json',
      },
    },
  );
}

function stripEtag(header: string | null): string | null {
  if (!header) return null;
  const trimmed = header.trim();
  return trimmed.replace(/^W\//, '').replace(/^"/, '').replace(/"$/, '');
}

function headerOf(init: RequestInit | undefined, name: string): string | null {
  const headers = init?.headers;
  if (!headers) return null;
  if (headers instanceof Headers) return headers.get(name);
  const target = name.toLowerCase();
  if (Array.isArray(headers)) {
    const pair = headers.find(([key]) => key.toLowerCase() === target);
    return pair ? pair[1] : null;
  }
  for (const [key, value] of Object.entries(headers)) {
    if (key.toLowerCase() === target) return value;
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

function createAbortError(signal: AbortSignal): Error {
  const reason = signal.reason;
  if (reason instanceof Error) return reason;
  return new DOMException('The operation was aborted.', 'AbortError');
}

/**
 * An in-process stand-in for a Wow 10 service's Dataset HTTP routes
 * (`GET /wow/dataset`, `GET /wow/dataset/{context}/{dataset}/query`,
 * `POST /wow/dataset/{context}/{dataset}/query`).
 *
 * Uses `@ahoo-wang/fetcher` 6's per-instance `fetch` option so `globalThis.fetch`
 * is never mutated and multiple catalogs/stories stay completely isolated.
 */
export class FakeDatasetServer {
  readonly name: string;
  readonly baseUrl: string;
  readonly fetcher: Fetcher;
  readonly client: DatasetClient;

  private readonly slots = new Map<string, DatasetSlot>();
  private readonly now: () => Date;
  private readonly listeners = new Set<() => void>();
  private requests: WireRequestLog[] = [];
  private nextRequestId = 1;
  private listFailure: string | null = null;

  constructor(options: FakeDatasetServerOptions) {
    this.name = options.name;
    this.baseUrl = options.baseUrl.replace(/\/$/, '');
    this.now = options.now ?? (() => DATASET_NOW);
    for (const entry of options.datasets) {
      const seed = isMountedDataset(entry) ? entry.seed : entry;
      const enabled = isMountedDataset(entry) ? (entry.enabled ?? true) : true;
      const key = datasetKey(seed.context, seed.dataset);
      this.slots.set(key, {
        seed,
        descriptor: structuredClone(seed.descriptor),
        // `TEMPORAL_DATE` columns store ISO strings, so omit `timeField` (epoch ms only).
        source: memorySource(seed.rows, { now: this.now, remember: true }),
        enabled,
        revision: 1,
      });
    }
    this.fetcher = new Fetcher({
      baseURL: this.baseUrl,
      fetch: (input, init) => this.handle(input, init),
    });
    this.client = new DatasetClient({ fetcher: this.fetcher });
  }

  /** Immutable snapshot of recorded HTTP wire calls (compatible with `useSyncExternalStore`). */
  getRequests = (): readonly WireRequestLog[] => this.requests;

  /** Subscribes to wire log & server state changes. */
  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  /** Clears the recorded wire request log. */
  clearRequests(): void {
    this.requests = [];
    this.emit();
  }

  /** Enables or disables a mounted dataset (`{context}.{dataset}`) for dynamic refresh demos. */
  setDatasetEnabled(id: string, enabled: boolean): void {
    const slot = this.slots.get(id);
    if (!slot || slot.enabled === enabled) return;
    slot.enabled = enabled;
    this.emit();
  }

  /** Whether dataset `id` is currently enabled and served. */
  isDatasetEnabled(id: string): boolean {
    return this.slots.get(id)?.enabled ?? false;
  }

  /** Bumps a dataset's descriptor version & ETag (e.g. after schema evolution). */
  bumpVersion(context: string, dataset: string): string {
    const key = datasetKey(context, dataset);
    const slot = this.slots.get(key);
    if (!slot) throw new Error(`Unknown dataset [${key}].`);
    slot.revision += 1;
    const base = slot.seed.descriptor.version.replace(/-v\d+$/, '');
    const version = `${base}-v${slot.revision}`;
    slot.descriptor = { ...slot.descriptor, version };
    this.emit();
    return version;
  }

  /** Simulates a catalog listing failure (`503`) when non-null, or restores normal service. */
  setListFailure(message: string | null): void {
    this.listFailure = message;
    this.emit();
  }

  private emit(): void {
    for (const listener of this.listeners) listener();
  }

  private record(entry: Omit<WireRequestLog, 'id' | 'catalog'>): void {
    this.requests = [
      ...this.requests,
      { id: this.nextRequestId++, catalog: this.name, ...entry },
    ];
    this.emit();
  }

  private async handle(
    input: RequestInfo | URL,
    init?: RequestInit,
  ): Promise<Response> {
    const signal =
      init?.signal ?? (input instanceof Request ? input.signal : undefined);
    if (signal?.aborted) throw createAbortError(signal);

    const rawUrl =
      typeof input === 'string'
        ? input
        : input instanceof URL
          ? input.href
          : input.url;
    const url = new URL(rawUrl, this.baseUrl);
    const method = (
      init?.method ?? (input instanceof Request ? input.method : 'GET')
    ).toUpperCase() as 'GET' | 'POST';
    const path = url.pathname;

    if (method === 'GET' && path === '/wow/dataset') {
      return this.handleList(path);
    }

    const match = /^\/wow\/dataset\/([^/]+)\/([^/]+)\/query$/.exec(path);
    if (match) {
      const context = decodeURIComponent(match[1]);
      const dataset = decodeURIComponent(match[2]);
      if (method === 'GET') {
        return this.handleDescribe(path, context, dataset, init);
      }
      if (method === 'POST') {
        return this.handleQuery(path, context, dataset, input, init, signal);
      }
    }

    this.record({ method, path, status: 404, detail: 'unmatched route' });
    return problemResponse(404, '', 'Not Found', `No route for ${path}`);
  }

  private handleList(path: string): Response {
    if (this.listFailure !== null) {
      this.record({
        method: 'GET',
        path,
        status: 503,
        detail: this.listFailure,
      });
      return problemResponse(
        503,
        FrameworkErrorCodes.QUERY_BUSY,
        'Dataset catalog unavailable',
        this.listFailure,
      );
    }
    const entries: DatasetEntry[] = [];
    for (const slot of this.slots.values()) {
      if (!slot.enabled) continue;
      entries.push({
        name: datasetKey(slot.seed.context, slot.seed.dataset),
        context: slot.seed.context,
        dataset: slot.seed.dataset,
        title: slot.seed.title,
        path: datasetQueryPath(slot.seed.context, slot.seed.dataset),
      });
    }
    this.record({
      method: 'GET',
      path,
      status: 200,
      detail: `${entries.length} datasets`,
    });
    return jsonResponse({ datasets: entries }, 200);
  }

  private handleDescribe(
    path: string,
    context: string,
    dataset: string,
    init: RequestInit | undefined,
  ): Response {
    const key = datasetKey(context, dataset);
    const slot = this.slots.get(key);
    if (!slot || !slot.enabled) {
      this.record({
        method: 'GET',
        path,
        status: 404,
        detail: FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND,
      });
      return problemResponse(
        404,
        FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND,
        'Dataset not found',
        `Dataset [${key}] is not served.`,
      );
    }
    const etag = `"${slot.descriptor.version}"`;
    const ifNoneMatch = stripEtag(headerOf(init, WowHeaders.IF_NONE_MATCH));
    if (ifNoneMatch !== null && ifNoneMatch === slot.descriptor.version) {
      this.record({
        method: 'GET',
        path,
        status: 304,
        detail: slot.descriptor.version,
      });
      return new Response(null, {
        status: 304,
        headers: { [WowHeaders.ETAG]: etag },
      });
    }
    this.record({
      method: 'GET',
      path,
      status: 200,
      detail: slot.descriptor.version,
    });
    return jsonResponse(slot.descriptor, 200, { [WowHeaders.ETAG]: etag });
  }

  private async handleQuery(
    path: string,
    context: string,
    dataset: string,
    input: RequestInfo | URL,
    init: RequestInit | undefined,
    signal: AbortSignal | undefined,
  ): Promise<Response> {
    const key = datasetKey(context, dataset);
    const slot = this.slots.get(key);
    if (!slot || !slot.enabled) {
      this.record({
        method: 'POST',
        path,
        status: 404,
        detail: FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND,
      });
      return problemResponse(
        404,
        FrameworkErrorCodes.QUERY_DATASET_NOT_FOUND,
        'Dataset not found',
        `Dataset [${key}] is not served.`,
      );
    }

    const raw = await readBodyText(input, init);
    const payload = JSON.parse(raw || '{}') as Record<string, unknown>;
    const kind = typeof payload.kind === 'string' ? payload.kind : '';
    const options = signal === undefined ? {} : { signal };

    switch (kind) {
      case 'paged': {
        const result = await slot.source.paged(
          payload as unknown as PagedQuery,
          options,
        );
        this.record({
          method: 'POST',
          path,
          kind,
          status: 200,
          detail: `${result.list.length}/${result.total ?? '?'} rows`,
        });
        return jsonResponse(result, 200);
      }
      case 'cursor': {
        const result = await slot.source.cursor(
          payload as unknown as CursorQuery,
          options,
        );
        this.record({
          method: 'POST',
          path,
          kind,
          status: 200,
          detail: `${result.list.length} rows`,
        });
        return jsonResponse(result, 200);
      }
      case 'aggregate': {
        const result = await slot.source.aggregate(
          payload as unknown as AggregationQuery,
          options,
        );
        this.record({
          method: 'POST',
          path,
          kind,
          status: 200,
          detail: `${result.rows.length} groups`,
        });
        return jsonResponse(result, 200);
      }
      case 'list': {
        const limit = typeof payload.limit === 'number' ? payload.limit : 100;
        const page = await slot.source.paged(
          {
            filter: payload.filter as FilterExpression,
            sort: payload.sort as PagedQuery['sort'],
            projection: payload.projection as PagedQuery['projection'],
            pagination: { index: 1, size: limit },
          },
          options,
        );
        this.record({
          method: 'POST',
          path,
          kind,
          status: 200,
          detail: `${page.list.length} rows`,
        });
        return jsonResponse(
          {
            list: page.list,
            limited: page.total !== null && page.total > page.list.length,
          },
          200,
        );
      }
      case 'count': {
        const page = await slot.source.paged(
          {
            filter: payload.filter as FilterExpression,
            pagination: { index: 1, size: 1 },
          },
          options,
        );
        const count = page.total ?? 0;
        this.record({
          method: 'POST',
          path,
          kind,
          status: 200,
          detail: `count=${count}`,
        });
        return jsonResponse({ count, exact: page.exact }, 200);
      }
      case 'single': {
        const page = await slot.source.paged(
          {
            filter: payload.filter as FilterExpression,
            sort: payload.sort as PagedQuery['sort'],
            projection: payload.projection as PagedQuery['projection'],
            pagination: { index: 1, size: 1 },
          },
          options,
        );
        if (page.list.length === 0) {
          this.record({
            method: 'POST',
            path,
            kind,
            status: 404,
            detail: FrameworkErrorCodes.QUERY_NOT_FOUND,
          });
          return problemResponse(
            404,
            FrameworkErrorCodes.QUERY_NOT_FOUND,
            'Query record not found',
            'No record matched the single query.',
          );
        }
        this.record({ method: 'POST', path, kind, status: 200 });
        return jsonResponse(page.list[0], 200);
      }
      default: {
        this.record({
          method: 'POST',
          path,
          kind,
          status: 400,
          detail: FrameworkErrorCodes.QUERY_MALFORMED,
        });
        return problemResponse(
          400,
          FrameworkErrorCodes.QUERY_MALFORMED,
          'Malformed query',
          `Unsupported query kind [${kind}].`,
        );
      }
    }
  }
}
