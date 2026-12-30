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

import { afterEach, describe, expect, it, vi } from 'vitest';
import { Fetcher } from '@ahoo-wang/fetcher';
import type { Manifest } from '@ahoo-wang/wow-client';
import type {
  ToolCallContext,
  ToolJsonObject,
  WowCatalogProvider,
  WowTool,
} from '../../src/core/contract.js';
import {
  composeWowTools,
  createViewToolRegistry,
  type WowToolObservation,
  type WowToolObserver,
} from '../../src/view/index.js';

function callCtx(signal?: AbortSignal): ToolCallContext {
  return { signal: signal ?? new AbortController().signal };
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
  it('says a host’s own tool asks the user first where it writes or carries a risk', () => {
    const tool = (name: string, over: Partial<WowTool>): WowTool => ({
      ...makeCustomTool(name, name),
      ...over,
    });
    const tools = composeWowTools({
      extraTools: [
        tool('write', { safety: 'write', confirm: undefined }),
        tool('risky', {
          safety: 'read',
          confirm: undefined,
          risk: 'destructive',
        }),
        tool('read', { safety: 'read', confirm: undefined }),
        tool('declared', { safety: 'write', confirm: 'user' }),
      ],
    });
    expect(
      Object.fromEntries(tools.map(each => [each.name, each.confirm])),
    ).toEqual({
      write: 'user',
      risky: 'user',
      read: undefined,
      declared: 'user',
    });
  });

  it('keeps the methods of a host’s tool written as a class', async () => {
    class Ping {
      readonly name = 'ping';
      readonly title = 'Ping';
      readonly description = 'Pings';
      readonly parameters = { type: 'object', properties: {} } as const;
      readonly safety = 'write';
      private readonly answer = 'pong';
      precheck() {
        return this.answer === 'pong';
      }
      confirmation() {
        return Promise.resolve({ title: this.answer, summary: '' });
      }
      discardConfirmation() {
        void this.answer;
      }
      execute() {
        return Promise.resolve({ ok: true, answer: this.answer });
      }
    }
    const [tool] = composeWowTools({
      extraTools: [new Ping() as unknown as WowTool],
    });
    const ctx = { signal: new AbortController().signal };
    expect(tool.confirm).toBe('user');
    expect(tool.precheck!({}, ctx)).toBe(true);
    expect(await tool.confirmation!({}, ctx)).toMatchObject({ title: 'pong' });
    expect(() => tool.discardConfirmation!({}, ctx)).not.toThrow();
    expect(await tool.execute({}, ctx)).toEqual({ ok: true, answer: 'pong' });
  });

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

describe('composeWowTools unified locale (4a)', () => {
  it('propagates top-level locale to both viewEngine and wowClient and localizes wow_aggregate resolveLabels description', () => {
    const registry = createViewToolRegistry();
    const tools = composeWowTools({
      locale: 'zh-CN',
      viewEngine: { registry, profile: 'readonly' },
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

    const inspect = tools.find(t => t.name === 'view_inspect')!;
    const query = tools.find(t => t.name === 'wow_query')!;
    const aggregate = tools.find(t => t.name === 'wow_aggregate')!;
    expect(inspect.title).toBe('查看当前视图');
    expect(query.title).toBe('查询业务数据');
    expect(aggregate.title).toBe('执行聚合分析');
    const aggProps = aggregate.parameters.properties as Record<
      string,
      { readonly description?: string }
    >;
    expect(aggProps.resolveLabels?.description).toContain('resolvedLabels');
    expect(aggProps.resolveLabels?.description).toContain('可选');
  });

  it('respects explicit viewEngine.locale and wowClient.locale overrides over top-level locale', () => {
    const registry = createViewToolRegistry();
    const toolsA = composeWowTools({
      locale: 'zh-CN',
      viewEngine: { registry, profile: 'readonly', locale: 'en' },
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
    expect(toolsA.find(t => t.name === 'view_inspect')!.title).toBe(
      'Inspect Active View',
    );
    expect(toolsA.find(t => t.name === 'wow_query')!.title).toBe(
      '查询业务数据',
    );

    const toolsB = composeWowTools({
      locale: 'zh-CN',
      viewEngine: { registry, profile: 'readonly' },
      wowClient: {
        locale: 'en',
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
    expect(toolsB.find(t => t.name === 'view_inspect')!.title).toBe(
      '查看当前视图',
    );
    const aggB = toolsB.find(t => t.name === 'wow_aggregate')!;
    expect(aggB.title).toBe('Run Wow Aggregation');
    const aggBProps = aggB.parameters.properties as Record<
      string,
      { readonly description?: string }
    >;
    expect(aggBProps.resolveLabels?.description).toContain('Optional:');
  });

  it('speaks the language of the view engine tools in the client tools too, when no locale is given for them', () => {
    const registry = createViewToolRegistry();
    const tools = composeWowTools({
      viewEngine: {
        registry,
        profile: 'readonly',
        textWords: { greeting: '你好' },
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
    expect(tools.find(t => t.name === 'view_inspect')!.title).toBe(
      '查看当前视图',
    );
    expect(tools.find(t => t.name === 'wow_query')!.title).toBe('查询业务数据');
    const { resolveLabels } = tools.find(t => t.name === 'wow_aggregate')!
      .parameters.properties as Record<string, { description?: string }>;
    expect(resolveLabels?.description).toContain('可选');
  });

  it.each(['fr', 'toString'])(
    'speaks English in wow_aggregate, its resolveLabels too, where a host of plain JavaScript asks for "%s"',
    asked => {
      const tools = composeWowTools({
        locale: asked as 'en',
        viewEngine: { registry: createViewToolRegistry(), profile: 'readonly' },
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
      const aggregate = tools.find(t => t.name === 'wow_aggregate')!;
      expect(aggregate.title).toBe('Run Wow Aggregation');
      const { resolveLabels } = aggregate.parameters.properties as Record<
        string,
        { description?: unknown }
      >;
      expect(resolveLabels?.description).toEqual(
        expect.stringMatching(/^Optional: when true/),
      );
    },
  );
});

describe('composeWowTools unified observer (4b)', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('observes success, soft failure, risk levels, thrown errors, clock skew clamping, and swallows sync/async observer failures', async () => {
    const events: WowToolObservation[] = [];
    const observer: WowToolObserver = event => {
      events.push(event);
    };

    const softFailTool: WowTool = {
      name: 'custom_soft_fail',
      title: 'Soft Fail',
      description: 'Returns a soft failure envelope',
      domain: 'view',
      safety: 'write',
      parameters: { type: 'object', properties: {} },
      execute: () => ({
        ok: false,
        error: { code: 'bad_payload', message: 'Invalid' },
      }),
    };
    const throwingWithCode: WowTool = {
      name: 'custom_throw_code',
      title: 'Throw Code',
      description: 'Throws error with code',
      domain: 'wow',
      safety: 'write',
      risk: 'destructive',
      parameters: { type: 'object', properties: {} },
      execute: () => {
        throw Object.assign(new Error('boom'), { code: ' rate_limited ' });
      },
    };
    const throwingBlankCode: WowTool = {
      name: 'custom_throw_blank',
      title: 'Throw Blank',
      description: 'Throws error with blank code',
      domain: 'view',
      safety: 'read',
      parameters: { type: 'object', properties: {} },
      execute: () => {
        throw Object.assign(new Error('blank'), { code: '   ' });
      },
    };
    const throwingPlain: WowTool = {
      name: 'custom_throw_plain',
      title: 'Throw Plain',
      description: 'Throws plain error',
      domain: 'view',
      safety: 'read',
      parameters: { type: 'object', properties: {} },
      execute: () => {
        throw new Error('unexpected');
      },
    };

    const nowSpy = vi.spyOn(Date, 'now');
    nowSpy
      .mockReturnValueOnce(1000)
      .mockReturnValueOnce(1025)
      .mockReturnValueOnce(2000)
      .mockReturnValueOnce(1990)
      .mockReturnValue(3000);

    const tools = composeWowTools({
      extraTools: [
        makeCustomTool('custom_ok', 'ok'),
        softFailTool,
        throwingWithCode,
        throwingBlankCode,
        throwingPlain,
      ],
      observer,
    });

    const okOut = await tools
      .find(t => t.name === 'custom_ok')!
      .execute({}, callCtx());
    expect(okOut).toEqual({ ok: true, source: 'ok' });

    await tools
      .find(t => t.name === 'custom_soft_fail')!
      .execute({}, callCtx());

    await expect(
      tools.find(t => t.name === 'custom_throw_code')!.execute({}, callCtx()),
    ).rejects.toThrow('boom');

    await expect(
      tools.find(t => t.name === 'custom_throw_blank')!.execute({}, callCtx()),
    ).rejects.toThrow('blank');

    const abortCtrl = new AbortController();
    abortCtrl.abort();
    await expect(
      tools
        .find(t => t.name === 'custom_throw_plain')!
        .execute({}, callCtx(abortCtrl.signal)),
    ).rejects.toThrow('unexpected');

    expect(events).toEqual([
      {
        toolName: 'custom_ok',
        risk: 'safe',
        approval: null,
        durationMs: 25,
        ok: true,
      },
      {
        toolName: 'custom_soft_fail',
        risk: 'confirm',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'bad_payload',
      },
      {
        toolName: 'custom_throw_code',
        risk: 'destructive',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'rate_limited',
      },
      {
        toolName: 'custom_throw_blank',
        risk: 'safe',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'execution_failed',
      },
      {
        toolName: 'custom_throw_plain',
        risk: 'safe',
        approval: null,
        durationMs: 0,
        ok: false,
        errorCode: 'aborted',
      },
    ]);

    const syncFaultyTools = composeWowTools({
      extraTools: [makeCustomTool('safe_sync', 'sync')],
      observer: () => {
        throw new Error('observer crash');
      },
    });
    expect(await syncFaultyTools[0].execute({}, callCtx())).toEqual({
      ok: true,
      source: 'sync',
    });

    const asyncFaultyTools = composeWowTools({
      extraTools: [makeCustomTool('safe_async', 'async')],
      observer: (() =>
        Promise.reject(
          new Error('async observer crash'),
        )) as unknown as WowToolObserver,
    });
    expect(await asyncFaultyTools[0].execute({}, callCtx())).toEqual({
      ok: true,
      source: 'async',
    });
  });

  it('preserves prototype precheck, confirmation, and discardConfirmation on class tools with confirm: "user" when observer is configured', async () => {
    const observations: WowToolObservation[] = [];
    class ConfirmedClassTool {
      readonly name = 'confirmed_class_tool';
      readonly title = 'Confirmed Class Tool';
      readonly description = 'Write tool written as a class with confirm: user';
      readonly domain = 'view' as const;
      readonly safety = 'write' as const;
      readonly confirm = 'user' as const;
      readonly parameters = { type: 'object', properties: {} } as const;
      private readonly marker = 'bound-ok';
      discarded = false;

      precheck() {
        return this.marker === 'bound-ok';
      }
      confirmation() {
        return Promise.resolve({ title: this.marker, summary: 'confirm' });
      }
      discardConfirmation() {
        this.discarded = this.marker === 'bound-ok';
      }
      execute() {
        return Promise.resolve({ ok: true, marker: this.marker });
      }
    }

    const instance = new ConfirmedClassTool();
    const [wrapped] = composeWowTools({
      extraTools: [instance as unknown as WowTool],
      observer: event => observations.push(event),
    });

    const ctx = callCtx();
    expect(wrapped.confirm).toBe('user');
    expect(wrapped.precheck).toBeTypeOf('function');
    expect(wrapped.confirmation).toBeTypeOf('function');
    expect(wrapped.discardConfirmation).toBeTypeOf('function');
    expect(wrapped.precheck!({}, ctx)).toBe(true);
    expect(await wrapped.confirmation!({}, ctx)).toMatchObject({
      title: 'bound-ok',
    });
    wrapped.discardConfirmation!({}, ctx);
    expect(instance.discarded).toBe(true);
    expect(await wrapped.execute({}, ctx)).toEqual({
      ok: true,
      marker: 'bound-ok',
    });
    expect(observations).toHaveLength(1);
    expect(observations[0]).toMatchObject({
      toolName: 'confirmed_class_tool',
      ok: true,
    });
  });

  it('preserves getter-declared confirm and safety accessors on class tools under observer approval flow', async () => {
    const { runWowToolWithApproval } =
      await import('../../src/core/approval.js');
    const executed = vi.fn(() => ({ ok: true }));
    class AccessorClassTool {
      readonly name = 'accessor_class_tool';
      readonly title = 'Accessor Class Tool';
      readonly description =
        'Declares confirm and safety via prototype getters';
      readonly parameters = { type: 'object', properties: {} } as const;

      get domain(): 'view' {
        return 'view';
      }
      get safety(): 'read' {
        return 'read';
      }
      get confirm(): 'user' {
        return 'user';
      }
      precheck() {
        return true;
      }
      confirmation() {
        return Promise.resolve({ title: 'Confirm', summary: 'Proceed?' });
      }
      execute() {
        return executed();
      }
    }

    const [wrapped] = composeWowTools({
      extraTools: [new AccessorClassTool() as unknown as WowTool],
      observer: () => {},
    });

    expect(wrapped.confirm).toBe('user');
    expect(wrapped.safety).toBe('read');
    expect(wrapped.domain).toBe('view');
    const requestApproval = vi.fn(async () => 'declined' as const);
    const res = await runWowToolWithApproval(wrapped, {}, callCtx(), {
      mode: 'review',
      requestApproval,
    });
    expect(requestApproval).toHaveBeenCalledTimes(1);
    expect(executed).not.toHaveBeenCalled();
    expect(res).toMatchObject({ status: 'refused', approval: 'declined' });
  });
});
