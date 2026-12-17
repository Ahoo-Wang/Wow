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

import { describe, expect, it, vi } from 'vitest';
import { Fetcher } from '@ahoo-wang/fetcher';
import type { Manifest } from '@ahoo-wang/wow-client';
import type {
  ToolCallContext,
  ToolJsonObject,
  WowCatalogProvider,
  WowTool,
} from '@ahoo-wang/wow-client/dsl';
import {
  composeWowTools,
  createViewToolRegistry,
} from '../../src/tools/index.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function makeCustomTool(name: string, tag: string): WowTool {
  return {
    name,
    title: `Custom ${name}`,
    description: `Custom tool ${name} (${tag})`,
    domain: 'view',
    safety: 'read',
    parameters: { type: 'object', properties: {} },
    execute: () => ({ ok: true, source: tag }),
  };
}

const SAMPLE_MANIFEST: Manifest = {
  format: 1,
  service: { name: 'shop-service', version: '10.0.0' },
  contexts: [
    {
      name: 'shop',
      aggregates: [
        {
          name: 'order',
          description: 'Customer order aggregate',
          state: { schema: '#/$defs/OrderState' },
          snapshot: { enabled: true },
          commands: [],
          events: [],
          queries: [],
        },
      ],
      errors: [],
      published: [],
      subscriptions: [],
    },
  ],
  errors: [],
  $defs: {
    OrderState: {
      type: 'object',
      properties: {
        status: { type: 'string' },
      },
    },
  },
};

describe('composeWowTools', () => {
  it('shares a WowCatalogProvider automatically, disables duplicate catalog_discover, and deduplicates by viewEngine > wowClient > extraTools', async () => {
    const registry = createViewToolRegistry();
    const collidingViewTool = makeCustomTool('view_inspect', 'extra-view');
    const collidingClientTool = makeCustomTool('wow_query', 'extra-client');
    const customFirst = makeCustomTool('host_ping', 'first');
    const customDuplicate = makeCustomTool('host_ping', 'second');

    const tools = composeWowTools({
      viewEngine: {
        registry,
        profile: 'readonly',
      },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: SAMPLE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
        includeCatalogTool: true,
      },
      extraTools: [
        collidingViewTool,
        collidingClientTool,
        customFirst,
        customDuplicate,
      ],
    });

    const names = tools.map(tool => tool.name);
    // Zero duplicates across the composed list.
    expect(new Set(names).size).toBe(names.length);
    // catalog_discover appears once and comes from viewEngine with the shared provider.
    expect(names.filter(name => name === 'catalog_discover')).toHaveLength(1);
    expect(names).toContain('view_inspect');
    expect(names).toContain('wow_query');
    expect(names).toContain('wow_aggregate');
    expect(names).toContain('host_ping');

    // viewEngine > extraTools and wowClient > extraTools
    expect(tools.find(tool => tool.name === 'view_inspect')).not.toBe(
      collidingViewTool,
    );
    expect(tools.find(tool => tool.name === 'wow_query')).not.toBe(
      collidingClientTool,
    );
    // First occurrence wins within extraTools.
    expect(tools.find(tool => tool.name === 'host_ping')).toBe(customFirst);

    // Deterministic tier ordering: viewEngine tools precede wowClient tools precede extraTools.
    expect(names.indexOf('view_inspect')).toBeLessThan(
      names.indexOf('wow_query'),
    );
    expect(names.indexOf('wow_aggregate')).toBeLessThan(
      names.indexOf('host_ping'),
    );

    // Verify catalog_discover received the auto-wired shared WowCatalogProvider.
    const catalogTool = tools.find(tool => tool.name === 'catalog_discover');
    expect(catalogTool).toBeDefined();
    const catalogOut = (await catalogTool!.execute(
      { action: 'list', scope: 'aggregates' },
      callCtx(),
    )) as ToolJsonObject;
    expect(catalogOut.ok).toBe(true);
    const protocol = catalogOut.protocol as ToolJsonObject;
    expect(protocol.ok).toBe(true);
    expect(protocol.aggregates).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          service: 'shop',
          context: 'shop',
          name: 'order',
        }),
      ]),
    );
  });

  it('preserves an explicit viewEngine.catalogProvider instead of overwriting it', async () => {
    const registry = createViewToolRegistry();
    const listCatalog = vi.fn(() =>
      Promise.resolve({
        ok: true,
        scope: 'aggregates',
        aggregates: [{ service: 'custom', context: 'custom', name: 'lead' }],
      }),
    );
    const customProvider: WowCatalogProvider = {
      listCatalog,
      describeModel: vi.fn(() => Promise.resolve({ ok: true })),
      describeCommand: vi.fn(() => Promise.resolve({ ok: true })),
      listRoutes: vi.fn(() => Promise.resolve({ ok: true })),
    };

    const tools = composeWowTools({
      viewEngine: {
        registry,
        profile: 'readonly',
        catalogProvider: customProvider,
      },
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: SAMPLE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        defaultService: 'shop',
      },
    });

    const catalogTool = tools.find(tool => tool.name === 'catalog_discover');
    expect(catalogTool).toBeDefined();
    const out = (await catalogTool!.execute(
      { action: 'list', scope: 'aggregates' },
      callCtx(),
    )) as ToolJsonObject;

    expect(listCatalog).toHaveBeenCalledTimes(1);
    expect(out.protocol).toMatchObject({
      ok: true,
      aggregates: [{ service: 'custom', context: 'custom', name: 'lead' }],
    });
  });

  it('supports viewEngine-only, wowClient-only, extraTools-only, and empty compositions', () => {
    const registry = createViewToolRegistry();
    const viewOnly = composeWowTools({
      viewEngine: { registry, profile: 'readonly' },
    });
    expect(viewOnly.map(tool => tool.name)).toContain('view_inspect');
    expect(viewOnly.map(tool => tool.name)).not.toContain('wow_query');

    const clientOnly = composeWowTools({
      wowClient: {
        services: {
          shop: {
            fetcher: new Fetcher({ baseURL: 'http://localhost' }),
            manifest: SAMPLE_MANIFEST,
            allowManifestFetch: false,
          },
        },
        includeCatalogTool: true,
      },
    });
    expect(clientOnly.map(tool => tool.name)).toEqual([
      'catalog_discover',
      'wow_query',
      'wow_aggregate',
    ]);

    const extraOnly = composeWowTools({
      extraTools: [makeCustomTool('a', '1'), makeCustomTool('b', '2')],
    });
    expect(extraOnly.map(tool => tool.name)).toEqual(['a', 'b']);

    expect(composeWowTools({})).toEqual([]);
  });
});
