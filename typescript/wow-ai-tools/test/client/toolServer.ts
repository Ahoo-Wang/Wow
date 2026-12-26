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
 * A Wow service on a stubbed fetch for the client tools' tables, the tools
 * over it, and every read of a model the tools make.
 */

import type { ToolJsonObject, WowTool } from '../../src/core/contract.js';
import {
  createWowClientTools,
  type WowCommandPolicy,
  type WowRoutePolicy,
  type WowServiceEndpoint,
} from '../../src/client.js';
import {
  BASE_URL,
  jsonResponse,
  type SentRequest,
  stubFetch,
} from '../fixtures/fetchStub.js';
import { TEST_DATASETS, TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

export const signal = new AbortController().signal;

export const problem = (status: number, code?: string): Response =>
  new Response(
    JSON.stringify({ status, title: 'Refused', ...(code ? { code } : {}) }),
    { status, headers: { 'Content-Type': 'application/problem+json' } },
  );

/** A service answering as Wow does, and what was sent to it. */
export function serve(
  answers: {
    /** The status the Manifest read is refused with; listed when absent. */
    readonly manifest?: number;
    /** The status the dataset list read is refused with; listed when absent. */
    readonly datasets?: number;
    readonly rows?: string;
    readonly describe?: Response;
    readonly trace?: string;
  } = {},
) {
  const { requests } = stubFetch(request => {
    const path = request.url.replace(BASE_URL, '').split('?')[0]!;
    if (path === '/wow/manifest') {
      return answers.manifest === undefined
        ? jsonResponse(TEST_MANIFEST)
        : problem(answers.manifest);
    }
    if (path === '/wow/dataset') {
      return answers.datasets === undefined
        ? jsonResponse(TEST_DATASETS)
        : problem(answers.datasets);
    }
    if (path.endsWith('/state/trace')) {
      return new Response(
        answers.trace ??
          '{"ref":{"type":{"context":"crm","name":"customer"},"tenantId":"t","id":"1"},"commits":[],"next":null}',
        { headers: { 'Content-Type': 'application/json' } },
      );
    }
    if (path.endsWith('/state')) {
      return jsonResponse({ state: {}, version: 1 });
    }
    if (path.endsWith('/query') && request.method === 'GET') {
      return answers.describe?.clone() ?? jsonResponse(TEST_DESCRIPTOR);
    }
    if (path.endsWith('/query') && request.method === 'POST') {
      return new Response(
        answers.rows ??
          '{"list":[],"limited":false,"rows":[],"total":0,"exact":true,"count":0,"nextCursor":null}',
        {
          headers: {
            'Content-Type': 'application/json',
            'Wow-Freshness': 'current',
          },
        },
      );
    }
    return problem(404);
  });
  return {
    requests,
    sent: () =>
      requests.map(
        (request: SentRequest) =>
          `${request.method} ${request.url.replace(BASE_URL, '').split('?')[0]}`,
      ),
  };
}

export function toolsOf(
  services: Readonly<Record<string, WowServiceEndpoint>>,
  policies: {
    readonly command?: Partial<WowCommandPolicy>;
    readonly route?: Partial<WowRoutePolicy>;
  } = {},
) {
  const tools = createWowClientTools({
    services,
    includeCatalogTool: true,
    commandPolicy: {
      enabled: true,
      allowedCommands: [
        'crm.customer.CreateCustomer',
        'crm.customer.UpdateCustomer',
      ],
      ...policies.command,
    },
    routePolicy: {
      enabled: true,
      allowedRoutes: ['crm:summary', 'crm:syncWebhook', 'crm:probe'],
      allowWriteMethods: true,
      ...policies.route,
    },
  });
  const named = (name: string): WowTool =>
    tools.find(tool => tool.name === name)!;
  return {
    query: named('wow_query'),
    aggregate: named('wow_aggregate'),
    catalog: named('catalog_discover'),
    command: named('wow_command_execute'),
    route: named('wow_service_route'),
  };
}

export type Tools = ReturnType<typeof toolsOf>;
export type Target = { readonly kind: string; context: string; name: string };

const QUERY_MODES = ['single', 'list', 'paged', 'count', 'cursor'];
const AGGREGATE_MODES = [...QUERY_MODES, 'events', 'state', 'own_state'];

/** Every read of a model a tool makes, by what it is; `trace` with the state modes. */
const reads = (modes: readonly string[]) => [
  ...[...modes, ...(modes.includes('state') ? ['trace'] : [])].map(mode => ({
    what: `wow_query ${mode}`,
    read: (tools: Tools, target: Target, extra: ToolJsonObject = {}) =>
      tools.query.execute(
        {
          ...extra,
          target,
          mode,
          ...(['state', 'trace'].includes(mode) ? { aggregateId: '1' } : {}),
        },
        { signal },
      ),
  })),
  {
    what: 'wow_aggregate',
    read: (tools: Tools, target: Target, extra: ToolJsonObject = {}) =>
      tools.aggregate.execute(
        { ...extra, target, metrics: [{ type: 'count', alias: 'n' }] },
        { signal },
      ),
  },
  {
    what: 'catalog_discover model_descriptor',
    read: (tools: Tools, target: Target, extra: ToolJsonObject = {}) =>
      tools.catalog.execute(
        { ...extra, action: 'model_descriptor', model: target },
        { signal },
      ),
  },
];

export const AGGREGATE_READS = reads(AGGREGATE_MODES);
export const DATASET_READS = reads(QUERY_MODES);

export const result = (value: unknown) => value as ToolJsonObject;
