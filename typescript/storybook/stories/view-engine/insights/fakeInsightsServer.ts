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
  DatasetActionsClient,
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
import type { RecordData, ViewSource } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  INSIGHTS_NOW,
  allRetailDatasetSeeds,
  type RetailDatasetSeed,
} from './retailData.js';
import {
  buildReferenceActions,
  defaultEntityStates,
} from './retailEntityStates.js';

export { FORBIDDEN_JARGON, findDeveloperJargon } from './retailEntityStates.js';

/** Simulated boundary mode on a dataset endpoint (Scenario 4). */
export type DatasetBoundaryMode = 'normal' | 'forbidden' | 'unavailable';

/** Recorded business action executed through `DatasetActionsClient.send`. */
export interface ExecutedBusinessAction {
  readonly id: number;
  readonly entityLabel: string;
  readonly targetId: string;
  readonly commandLabel: string;
  readonly summary: string;
}

interface DatasetRuntimeSlot {
  seed: RetailDatasetSeed;
  descriptor: QueryModelDescriptor;
  rows: RecordData[];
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
    headers: { 'Content-Type': 'application/json', ...headers },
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
 * serves `/wow/dataset`, descriptor/query/aggregate, multi-aggregate actions,
 * relative `{actionsPath}/{field}/state` live preview, and boundary modes
 * (`403` forbidden, `409` unavailable, scoped access, version updates).
 */
export class FakeInsightsServer {
  readonly fetcher: Fetcher;
  readonly datasetClient: DatasetClient;
  readonly actionsClient: DatasetActionsClient;
  readonly baseUrl: string;

  private readonly slots = new Map<string, DatasetRuntimeSlot>();
  private readonly entityStates: Record<string, Record<string, unknown>>;
  private readonly listeners = new Set<() => void>();
  private executedActions: ExecutedBusinessAction[] = [];
  private actionSeq = 0;
  private directoryRevision = 1;

  constructor(options: FakeInsightsServerOptions = {}) {
    this.baseUrl = options.baseUrl ?? 'https://insights.qimu-retail.local';
    this.entityStates = defaultEntityStates();
    for (const seed of options.seeds ?? allRetailDatasetSeeds()) {
      const id = `${seed.context}.${seed.dataset}`;
      const access = options.initialAccess?.[id];
      const descriptor: QueryModelDescriptor = {
        ...seed.descriptor,
        version: `desc-${id}-1`,
        ...(access ? { access } : {}),
      };
      const rows = seed.rows.map(row => ({ ...row }));
      this.slots.set(id, {
        seed,
        descriptor,
        rows,
        source: memorySource(rows, { now: () => INSIGHTS_NOW }),
        revision: 1,
        boundary: options.initialBoundary?.[id] ?? 'normal',
      });
    }
    this.fetcher = new Fetcher({
      baseURL: this.baseUrl,
      fetch: (input, init) => this.handle(input, init),
    });
    this.datasetClient = new DatasetClient({ fetcher: this.fetcher });
    this.actionsClient = new DatasetActionsClient({ fetcher: this.fetcher });
  }

  subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  };

  getExecutedActions = (): readonly ExecutedBusinessAction[] =>
    this.executedActions;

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
    this.emit();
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
    this.emit();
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
    this.emit();
  }

  private emit(): void {
    for (const listener of this.listeners) listener();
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
        actionsPath: `${basePath}/actions`,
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

    const actionsRootMatch = /^\/wow\/dataset\/([^/]+)\/([^/]+)\/actions$/.exec(
      url.pathname,
    );
    if (actionsRootMatch && method === 'GET') {
      const id = `${decodeURIComponent(actionsRootMatch[1])}.${decodeURIComponent(actionsRootMatch[2])}`;
      if (!this.slots.has(id)) {
        return problemResponse(404, 'NotFound', '未找到宽表', '该宽表不存在');
      }
      return jsonResponse(buildReferenceActions(id), 200, {
        ETag: `"act-${id}-1"`,
      });
    }

    const stateMatch =
      /^\/wow\/dataset\/([^/]+)\/([^/]+)\/actions\/([^/]+)\/state$/.exec(
        url.pathname,
      );
    if (stateMatch && method === 'GET') {
      const fieldName = decodeURIComponent(stateMatch[3]);
      const targetId = url.searchParams.get('id') ?? '';
      return this.handleStatePreview(fieldName, targetId);
    }

    const sendMatch =
      /^\/wow\/dataset\/([^/]+)\/([^/]+)\/actions\/([^/]+)\/([^/]+)$/.exec(
        url.pathname,
      );
    if (sendMatch && method === 'POST') {
      const id = `${decodeURIComponent(sendMatch[1])}.${decodeURIComponent(sendMatch[2])}`;
      const fieldName = decodeURIComponent(sendMatch[3]);
      const command = decodeURIComponent(sendMatch[4]);
      return this.handleActionSend(id, fieldName, command, input, init);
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

  private handleStatePreview(fieldName: string, targetId: string): Response {
    const entityKey =
      fieldName === 'order_no'
        ? 'ordering.order'
        : fieldName === 'customer_id'
          ? 'crm.customer'
          : 'catalog.product';
    const snapshot = this.entityStates[`${entityKey}:${targetId}`] ?? {
      编号: targetId,
      状态: '正常生效中',
    };
    return jsonResponse(snapshot);
  }

  private async handleActionSend(
    datasetId: string,
    fieldName: string,
    command: string,
    input: RequestInfo | URL,
    init?: RequestInit,
  ): Promise<Response> {
    const text = await readBodyText(input, init);
    const payload = text
      ? (JSON.parse(text) as {
          target?: { id?: string };
          body?: Record<string, unknown>;
        })
      : {};
    const targetId = payload.target?.id ?? '';
    const slot = this.slots.get(datasetId);

    let entityLabel = '订单';
    let commandLabel = command;
    let summary = `已对 ${targetId} 完成操作`;

    if (fieldName === 'order_no' && command === 'ship') {
      commandLabel = '发货';
      summary = `已为订单 ${targetId} 安排出库发货`;
      const state = this.entityStates[`ordering.order:${targetId}`];
      if (state) state['当前状态'] = '已发货';
      if (slot) {
        const row = slot.rows.find(r => r.order_no === targetId);
        if (row) row.order_status = '已发货';
        slot.source = memorySource(slot.rows, { now: () => INSIGHTS_NOW });
      }
    } else if (fieldName === 'order_no' && command === 'cancel') {
      commandLabel = '取消订单';
      summary = `已取消订单 ${targetId} 并释放库存`;
      const state = this.entityStates[`ordering.order:${targetId}`];
      if (state) state['当前状态'] = '已取消';
      if (slot) {
        const row = slot.rows.find(r => r.order_no === targetId);
        if (row) row.order_status = '已取消';
        slot.source = memorySource(slot.rows, { now: () => INSIGHTS_NOW });
      }
    } else if (fieldName === 'customer_id') {
      entityLabel = '客户';
      commandLabel = '查看客户并加标签';
      const tag =
        typeof payload.body?.tag === 'string' && payload.body.tag.trim()
          ? payload.body.tag.trim()
          : '重点回访';
      summary = `已为客户 ${targetId} 添加标签「${tag}」`;
      const state = this.entityStates[`crm.customer:${targetId}`];
      if (state) {
        const existing = String(state['客户标签'] ?? '');
        if (!existing.includes(tag)) {
          state['客户标签'] = existing ? `${existing}、${tag}` : tag;
        }
      }
    } else if (fieldName === 'product_id') {
      entityLabel = '商品';
      commandLabel = '核查商品';
      summary = `已发起商品 ${targetId} 质检与详情页核查`;
    }

    this.actionSeq += 1;
    this.executedActions = [
      ...this.executedActions,
      { id: this.actionSeq, entityLabel, targetId, commandLabel, summary },
    ];
    this.emit();

    return jsonResponse({
      id: `cmd-${this.actionSeq}`,
      stage: 'PROCESSED',
      aggregateId: targetId,
      summary,
    });
  }
}
