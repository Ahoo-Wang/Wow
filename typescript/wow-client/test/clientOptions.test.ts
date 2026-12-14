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

import { Fetcher, fetcher as defaultFetcher } from '@ahoo-wang/fetcher';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { listQuery } from '../src/dsl.js';
import {
  CommandClient,
  DatasetClient,
  EventQueryClient,
  fetchManifest,
  getWowClientOptions,
  OwnStateClient,
  QueryModelClient,
  setDefaultWowClientOptions,
  setWowClientOptions,
  SnapshotQueryClient,
  StateClient,
  type WowClientDefaults,
  type WowClientOptions,
  WowHeaders,
  WowProblemError,
} from '../src/index.js';
import { ServiceRoutes } from '../src/routes.js';
import {
  jsonResponse,
  type SentRequest,
  stubFetch,
  testFetcher,
} from './fixtures/fetchStub';
import { result } from './fixtures/clients';
import { TEST_MANIFEST } from './fixtures/manifest';

const PRODUCT = { context: 'eshop-catalog', name: 'product' };

const ROUTE_MANIFEST = {
  format: 1,
  contexts: [
    {
      name: 'c',
      routes: [
        {
          name: 'ping',
          route: { method: 'GET', path: '/c/ping' },
        },
      ],
    },
  ],
} as const;

afterEach(() => {
  setDefaultWowClientOptions(undefined);
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('default and fetcher-scoped WowClientOptions', () => {
  it('stores, inspects, replaces, freezes, and clears defaults on the default fetcher', () => {
    expect(getWowClientOptions()).toBeUndefined();
    expect(getWowClientOptions(defaultFetcher)).toBeUndefined();

    const input: {
      spaceHeader?: string;
      basePath?: string;
      defaultWaitMs?: number;
    } = {
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/gateway',
      defaultWaitMs: 90_000,
    };
    setDefaultWowClientOptions(input);
    // Mutating the caller's object does not mutate stored defaults.
    input.spaceHeader = 'Mutated-Space';
    input.basePath = '/mutated';

    const stored = getWowClientOptions();
    expect(stored).toEqual({
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/gateway',
      defaultWaitMs: 90_000,
    });
    expect(getWowClientOptions(defaultFetcher)).toBe(stored);
    expect(Object.isFrozen(stored)).toBe(true);

    // Calling again replaces previous defaults instead of merging stale fields.
    setDefaultWowClientOptions({ spaceHeader: 'X-Space' });
    expect(getWowClientOptions()).toEqual({ spaceHeader: 'X-Space' });

    // An empty object is accepted and clears individual fields.
    setDefaultWowClientOptions({});
    expect(getWowClientOptions()).toEqual({});

    // Clearing with undefined or no arguments removes the entry.
    setDefaultWowClientOptions(undefined);
    expect(getWowClientOptions()).toBeUndefined();

    setDefaultWowClientOptions({ basePath: '/api' });
    setDefaultWowClientOptions();
    expect(getWowClientOptions()).toBeUndefined();
  });

  it('isolates defaults per Fetcher instance without global cross-talk', async () => {
    const fetcherA = testFetcher();
    const fetcherB = testFetcher();
    const fetcherPlain = testFetcher();

    setDefaultWowClientOptions({
      spaceHeader: 'Default-Space',
      basePath: '/default',
    });
    setWowClientOptions(fetcherA, {
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/gateway-a',
    });
    setWowClientOptions(fetcherB, {
      spaceHeader: 'X-Tenant-Space',
      basePath: '/gateway-b',
    });

    const { requests } = stubFetch(() =>
      jsonResponse({ list: [], limited: false }),
    );

    await new SnapshotQueryClient(PRODUCT).list(listQuery(), {
      space: 's-def',
    });
    await new SnapshotQueryClient(PRODUCT, { fetcher: fetcherA }).list(
      listQuery(),
      { space: 's-a' },
    );
    await new SnapshotQueryClient(PRODUCT, { fetcher: fetcherB }).list(
      listQuery(),
      { space: 's-b' },
    );
    await new SnapshotQueryClient(PRODUCT, { fetcher: fetcherPlain }).list(
      listQuery(),
      { space: 's-plain' },
    );

    expect(requests.map(r => r.url)).toEqual([
      '/default/eshop-catalog/product/snapshot/query',
      'http://localhost:8080/gateway-a/eshop-catalog/product/snapshot/query',
      'http://localhost:8080/gateway-b/eshop-catalog/product/snapshot/query',
      'http://localhost:8080/eshop-catalog/product/snapshot/query',
    ]);
    expect(requests[0].headers.get('Default-Space')).toBe('s-def');
    expect(requests[0].headers.get('Wow-Space')).toBeNull();
    expect(requests[1].headers.get('CoSec-Space-Id')).toBe('s-a');
    expect(requests[1].headers.get('Wow-Space')).toBeNull();
    expect(requests[2].headers.get('X-Tenant-Space')).toBe('s-b');
    expect(requests[2].headers.get('Wow-Space')).toBeNull();
    expect(requests[3].headers.get('Wow-Space')).toBe('s-plain');
    expect(requests[3].headers.get('Default-Space')).toBeNull();

    // Clearing one fetcher leaves the other intact.
    setWowClientOptions(fetcherA, undefined);
    expect(getWowClientOptions(fetcherA)).toBeUndefined();
    expect(getWowClientOptions(fetcherB)).toEqual({
      spaceHeader: 'X-Tenant-Space',
      basePath: '/gateway-b',
    });
  });

  it('validates spaceHeader eagerly and keeps previous defaults on error', () => {
    const fetcher = testFetcher();
    setWowClientOptions(fetcher, {
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/v1',
    });

    for (const invalid of ['', ' ', 'X Space', 'Wow-Scope', 'Wow-Request-Id']) {
      expect(
        () => setWowClientOptions(fetcher, { spaceHeader: invalid }),
        invalid,
      ).toThrow(TypeError);
      expect(
        () => setDefaultWowClientOptions({ spaceHeader: invalid }),
        invalid,
      ).toThrow(TypeError);
    }

    // Previously stored defaults stay untouched after rejected updates.
    expect(getWowClientOptions(fetcher)).toEqual({
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/v1',
    });
    expect(getWowClientOptions()).toBeUndefined();

    // Explicit Wow-Space is valid.
    setWowClientOptions(fetcher, { spaceHeader: WowHeaders.SPACE });
    expect(getWowClientOptions(fetcher)).toEqual({ spaceHeader: 'Wow-Space' });
  });

  it('gives explicit per-client options field-by-field precedence over defaults', async () => {
    const fetcher = testFetcher();
    setWowClientOptions(fetcher, {
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/gateway',
      defaultWaitMs: 90_000,
    });

    const { requests } = stubFetch(() => jsonResponse(result()));

    // Override spaceHeader only; basePath is still inherited.
    const ownSpaceClient = new CommandClient(
      { fetcher, spaceHeader: WowHeaders.SPACE },
      { manifest: TEST_MANIFEST },
    );
    await ownSpaceClient.wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's1',
    });
    expect(requests[0].url).toBe('http://localhost:8080/gateway/c/a/1/x');
    expect(requests[0].headers.get('Wow-Space')).toBe('s1');
    expect(requests[0].headers.get('CoSec-Space-Id')).toBeNull();

    // Override basePath to empty string ''; spaceHeader is still inherited.
    const rootPathClient = new CommandClient(
      { fetcher, basePath: '' },
      { manifest: TEST_MANIFEST },
    );
    await rootPathClient.wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's2',
    });
    expect(requests[1].url).toBe('http://localhost:8080/c/a/1/x');
    expect(requests[1].headers.get('CoSec-Space-Id')).toBe('s2');
    expect(requests[1].headers.get('Wow-Space')).toBeNull();

    // Override basePath to another prefix; spaceHeader is still inherited.
    const customPathClient = new CommandClient(
      { fetcher, basePath: '/custom' },
      { manifest: TEST_MANIFEST },
    );
    await customPathClient.wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's3',
    });
    expect(requests[2].url).toBe('http://localhost:8080/custom/c/a/1/x');
    expect(requests[2].headers.get('CoSec-Space-Id')).toBe('s3');
  });

  it('refuses both Wow-Space and the default spaceHeader in RequestOptions.headers', async () => {
    setDefaultWowClientOptions({ spaceHeader: 'CoSec-Space-Id' });
    const { requests } = stubFetch(() => jsonResponse(result()));
    const commands = new CommandClient(undefined, { manifest: TEST_MANIFEST });

    for (const duplicate of ['CoSec-Space-Id', 'cosec-space-id', 'Wow-Space']) {
      const failure = await commands
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          headers: { [duplicate]: 's1' },
        })
        .catch((error: unknown) => error);
      expect(failure, duplicate).toBeInstanceOf(TypeError);
      expect(String(failure), duplicate).toContain('space');
    }
    expect(requests).toHaveLength(0);
  });

  it('applies defaults configured after module-level client instantiation', async () => {
    // Mirrors a generated client instantiated at module evaluation time before bootstrap.
    class GeneratedSnapshotQueryClient extends SnapshotQueryClient<{
      status: string;
    }> {
      constructor(options?: WowClientOptions) {
        super(PRODUCT, options);
      }
    }

    const queries = new GeneratedSnapshotQueryClient();
    setDefaultWowClientOptions({
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/api',
    });

    const { requests } = stubFetch(() =>
      jsonResponse({ list: [], limited: false }),
    );
    await queries.list(listQuery(), { space: 's-late' });

    expect(requests).toHaveLength(1);
    expect(requests[0].url).toBe('/api/eshop-catalog/product/snapshot/query');
    expect(requests[0].headers.get('CoSec-Space-Id')).toBe('s-late');
    expect(requests[0].headers.get('Wow-Space')).toBeNull();
  });

  it('applies defaults across every client class, fetchManifest, and ServiceRoutes', async () => {
    const defaults: WowClientDefaults = {
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/gw',
    };
    setDefaultWowClientOptions(defaults);

    const { requests } = stubFetch((req: SentRequest) => {
      if (req.url.endsWith('/wow/manifest')) {
        return jsonResponse(TEST_MANIFEST);
      }
      if (req.url.endsWith('/c/a/1/x')) {
        return jsonResponse(result());
      }
      if (req.url.endsWith('/wow/dataset')) {
        return jsonResponse({ datasets: [] });
      }
      if (req.method === 'GET' && req.url.endsWith('/query')) {
        // A dataset's descriptor, which its client reads first (#8975).
        return jsonResponse({ model: 'dataset', fields: [] });
      }
      if (req.url.endsWith('/state/trace')) {
        return jsonResponse({ commits: [] });
      }
      if (req.url.endsWith('/state')) {
        return jsonResponse({ aggregateId: 'p1', version: 1, state: {} });
      }
      if (req.url.endsWith('/c/ping')) {
        return jsonResponse({ ok: true });
      }
      return jsonResponse({ list: [], limited: false });
    });

    // CommandClient (also fetches Manifest through default basePath)
    await new CommandClient().wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's-cmd',
    });
    // SnapshotQueryClient
    await new SnapshotQueryClient(PRODUCT).list(listQuery(), {
      space: 's-snap',
    });
    // EventQueryClient
    await new EventQueryClient(PRODUCT).list(listQuery(), { space: 's-evt' });
    // QueryModelClient
    await new QueryModelClient('/custom/query').list(listQuery(), {
      space: 's-qm',
    });
    // DatasetClient + child QueryModelClient
    const datasets = new DatasetClient();
    await datasets.list({ space: 's-ds-list' });
    await datasets.dataset('sales', 'daily').list(listQuery(), {
      space: 's-ds-query',
    });
    // StateClient + OwnStateClient
    await new StateClient(PRODUCT).get('p1', { space: 's-state' });
    await new OwnStateClient(PRODUCT).getOwn({ space: 's-own' });
    // fetchManifest
    await fetchManifest(undefined, { space: 's-manifest' });
    // ServiceRoutes
    await new ServiceRoutes(undefined, { manifest: ROUTE_MANIFEST }).call(
      'c',
      'ping',
      {},
      { space: 's-route' },
    );

    expect(requests.map(r => r.url)).toEqual([
      '/gw/wow/manifest',
      '/gw/c/a/1/x',
      '/gw/eshop-catalog/product/snapshot/query',
      '/gw/eshop-catalog/product/events/query',
      '/gw/custom/query',
      '/gw/wow/dataset',
      '/gw/wow/dataset/sales/daily/query',
      '/gw/wow/dataset/sales/daily/query',
      '/gw/eshop-catalog/product/p1/state',
      '/gw/eshop-catalog/product/state',
      '/gw/wow/manifest',
      '/gw/c/ping',
    ]);
    // Manifest fetch inside CommandClient carries no space; every explicit call carries CoSec-Space-Id.
    expect(requests.slice(1).map(r => r.headers.get('CoSec-Space-Id'))).toEqual(
      [
        's-cmd',
        's-snap',
        's-evt',
        's-qm',
        's-ds-list',
        's-ds-query',
        's-ds-query',
        's-state',
        's-own',
        's-manifest',
        's-route',
      ],
    );
    for (const req of requests) {
      expect(req.headers.get('Wow-Space')).toBeNull();
    }
  });

  it('uses defaultWaitMs from fetcher defaults and lets per-client defaultWaitMs override it', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const answersAfter = (ms: number) => (request: SentRequest) =>
      new Promise<Response>((resolve, reject) => {
        const timer = setTimeout(() => resolve(jsonResponse(result())), ms);
        request.signal?.addEventListener('abort', () => {
          clearTimeout(timer);
          reject(request.signal?.reason);
        });
      });

    const fetcher = testFetcher();
    setWowClientOptions(fetcher, { defaultWaitMs: 120_000 });

    // Inherited defaultWaitMs (120_000 + 5_000 grace) lets a 70 s answer resolve.
    stubFetch(answersAfter(70_000));
    const inherited = new CommandClient(
      { fetcher },
      { manifest: TEST_MANIFEST },
    );
    const pending = inherited.wait({ command: 'c.a.X', aggregateId: '1' });
    await vi.advanceTimersByTimeAsync(70_000);
    await expect(pending).resolves.toMatchObject({ status: 'succeeded' });

    // Per-client defaultWaitMs (10_000 + 5_000 grace) overrides the fetcher default and cuts at 15 s.
    stubFetch(answersAfter(70_000));
    const overridden = new CommandClient(
      { fetcher, defaultWaitMs: 10_000 },
      { manifest: TEST_MANIFEST },
    );
    const rejected = overridden
      .wait({ command: 'c.a.X', aggregateId: '1' })
      .catch((error: unknown) => error);
    await vi.advanceTimersByTimeAsync(15_000);
    const error = await rejected;
    expect(error).toBeInstanceOf(WowProblemError);
    expect((error as WowProblemError).code).toBe('wow.command.unknown');
  });

  it('inherits defaults across single- and multi-level Object.create derived fetchers', async () => {
    const base = testFetcher();
    const child = Object.create(base) as Fetcher;
    const grandChild = Object.create(child) as Fetcher;

    // Unconfigured chain returns undefined at every level.
    expect(getWowClientOptions(base)).toBeUndefined();
    expect(getWowClientOptions(child)).toBeUndefined();
    expect(getWowClientOptions(grandChild)).toBeUndefined();

    // Client instantiated before base is configured still picks up options later.
    const lateQueryClient = new SnapshotQueryClient(PRODUCT, {
      fetcher: grandChild,
    });

    setWowClientOptions(base, {
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/gateway',
      defaultWaitMs: 90_000,
    });

    const baseStored = getWowClientOptions(base);
    expect(getWowClientOptions(child)).toBe(baseStored);
    expect(getWowClientOptions(grandChild)).toBe(baseStored);
    expect(Object.isFrozen(getWowClientOptions(grandChild))).toBe(true);

    const { requests } = stubFetch((req: SentRequest) => {
      if (req.url.endsWith('/c/a/1/x')) {
        return jsonResponse(result());
      }
      if (req.url.endsWith('/wow/manifest')) {
        return jsonResponse(TEST_MANIFEST);
      }
      if (req.url.endsWith('/c/ping')) {
        return jsonResponse({ ok: true });
      }
      return jsonResponse({ list: [], limited: false });
    });

    await lateQueryClient.list(listQuery(), { space: 's-grand' });
    await new CommandClient(
      { fetcher: child },
      { manifest: TEST_MANIFEST },
    ).wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's-child',
    });
    await fetchManifest({ fetcher: child }, { space: 's-manifest' });
    await new ServiceRoutes(
      { fetcher: grandChild },
      { manifest: ROUTE_MANIFEST },
    ).call('c', 'ping', {}, { space: 's-route' });

    expect(requests.map(r => r.url)).toEqual([
      'http://localhost:8080/gateway/eshop-catalog/product/snapshot/query',
      'http://localhost:8080/gateway/c/a/1/x',
      'http://localhost:8080/gateway/wow/manifest',
      'http://localhost:8080/gateway/c/ping',
    ]);
    expect(requests.map(r => r.headers.get('CoSec-Space-Id'))).toEqual([
      's-grand',
      's-child',
      's-manifest',
      's-route',
    ]);
    for (const req of requests) {
      expect(req.headers.get('Wow-Space')).toBeNull();
    }

    // Dynamic update on base propagates immediately to existing derived fetchers.
    setWowClientOptions(base, {
      spaceHeader: 'X-Updated-Space',
      basePath: '/v2',
    });
    expect(getWowClientOptions(grandChild)).toEqual({
      spaceHeader: 'X-Updated-Space',
      basePath: '/v2',
    });
    await lateQueryClient.list(listQuery(), { space: 's-v2' });
    expect(requests[4].url).toBe(
      'http://localhost:8080/v2/eshop-catalog/product/snapshot/query',
    );
    expect(requests[4].headers.get('X-Updated-Space')).toBe('s-v2');
    expect(requests[4].headers.get('CoSec-Space-Id')).toBeNull();

    // Clearing base clears inherited defaults for descendants.
    setWowClientOptions(base, undefined);
    expect(getWowClientOptions(child)).toBeUndefined();
    expect(getWowClientOptions(grandChild)).toBeUndefined();
    await lateQueryClient.list(listQuery(), { space: 's-cleared' });
    expect(requests[5].url).toBe(
      'http://localhost:8080/eshop-catalog/product/snapshot/query',
    );
    expect(requests[5].headers.get('Wow-Space')).toBe('s-cleared');
    expect(requests[5].headers.get('X-Updated-Space')).toBeNull();
  });

  it('supports wrapper fetchers overriding fetch (silentFetcher pattern) and per-client overrides', async () => {
    const base = testFetcher();
    setWowClientOptions(base, {
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/gw',
    });

    const seenAttributes: unknown[] = [];
    const silent = Object.create(base) as Fetcher;
    silent.fetch = (url, init, options) => {
      const merged = {
        ...options,
        attributes: {
          ...(options?.attributes instanceof Map
            ? Object.fromEntries(options.attributes)
            : options?.attributes),
          silent: true,
        },
      };
      seenAttributes.push(merged.attributes);
      return base.fetch(url, init, merged);
    };

    const { requests } = stubFetch(() => jsonResponse(result()));
    const client = new CommandClient(
      { fetcher: silent },
      { manifest: TEST_MANIFEST },
    );
    await client.wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's-silent',
      attributes: { trace: 't1' },
    });

    expect(requests).toHaveLength(1);
    expect(requests[0].url).toBe('http://localhost:8080/gw/c/a/1/x');
    expect(requests[0].headers.get('CoSec-Space-Id')).toBe('s-silent');
    expect(requests[0].headers.get('Wow-Space')).toBeNull();
    expect(seenAttributes).toEqual([{ trace: 't1', silent: true }]);

    // Per-client options override inherited defaults field-by-field.
    const customPath = new CommandClient(
      { fetcher: silent, basePath: '/portal' },
      { manifest: TEST_MANIFEST },
    );
    await customPath.wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's-portal',
    });
    expect(requests[1].url).toBe('http://localhost:8080/portal/c/a/1/x');
    expect(requests[1].headers.get('CoSec-Space-Id')).toBe('s-portal');

    // RequestOptions.headers still rejects both inherited spaceHeader and Wow-Space.
    for (const duplicate of ['CoSec-Space-Id', 'cosec-space-id', 'Wow-Space']) {
      const failure = await client
        .wait({
          command: 'c.a.X',
          aggregateId: '1',
          headers: { [duplicate]: 's1' },
        })
        .catch((error: unknown) => error);
      expect(failure, duplicate).toBeInstanceOf(TypeError);
      expect(String(failure), duplicate).toContain('space');
    }
    expect(requests).toHaveLength(2);
  });

  it('inherits defaultWaitMs across derived fetchers in CommandClient bounds', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const answersAfter = (ms: number) => (request: SentRequest) =>
      new Promise<Response>((resolve, reject) => {
        const timer = setTimeout(() => resolve(jsonResponse(result())), ms);
        request.signal?.addEventListener('abort', () => {
          clearTimeout(timer);
          reject(request.signal?.reason);
        });
      });

    const base = testFetcher();
    const derived = Object.create(base) as Fetcher;
    setWowClientOptions(base, { defaultWaitMs: 120_000 });

    stubFetch(answersAfter(70_000));
    const commands = new CommandClient(
      { fetcher: derived },
      { manifest: TEST_MANIFEST },
    );
    const pending = commands.wait({ command: 'c.a.X', aggregateId: '1' });
    await vi.advanceTimersByTimeAsync(70_000);
    await expect(pending).resolves.toMatchObject({ status: 'succeeded' });

    // Shadowing derived with {} opts out of inherited defaultWaitMs (back to 60 s + 5 s grace).
    setWowClientOptions(derived, {});
    stubFetch(answersAfter(70_000));
    const rejected = commands
      .wait({ command: 'c.a.X', aggregateId: '1' })
      .catch((error: unknown) => error);
    await vi.advanceTimersByTimeAsync(65_000);
    const error = await rejected;
    expect(error).toBeInstanceOf(WowProblemError);
    expect((error as WowProblemError).code).toBe('wow.command.unknown');
  });

  it('shadows ancestor defaults wholesale on child override and restores inheritance on undefined', async () => {
    const base = testFetcher();
    const child = Object.create(base) as Fetcher;
    const grandChild = Object.create(child) as Fetcher;

    setWowClientOptions(base, {
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/gateway',
      defaultWaitMs: 90_000,
    });

    // Setting options on child shadows base wholesale for child and grandChild, leaving base untouched.
    setWowClientOptions(child, { basePath: '/portal' });
    expect(getWowClientOptions(base)).toEqual({
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/gateway',
      defaultWaitMs: 90_000,
    });
    expect(getWowClientOptions(child)).toEqual({ basePath: '/portal' });
    expect(getWowClientOptions(grandChild)).toEqual({ basePath: '/portal' });

    // Setting {} on grandChild opts out of all inherited defaults without affecting child or base.
    setWowClientOptions(grandChild, {});
    expect(getWowClientOptions(grandChild)).toEqual({});
    expect(getWowClientOptions(child)).toEqual({ basePath: '/portal' });

    const { requests } = stubFetch(() => jsonResponse(result()));
    const childClient = new CommandClient(
      { fetcher: child },
      { manifest: TEST_MANIFEST },
    );
    const grandClient = new CommandClient(
      { fetcher: grandChild },
      { manifest: TEST_MANIFEST },
    );

    await childClient.wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's-child',
    });
    await grandClient.wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's-grand',
      // CoSec-Space-Id is no longer the client's spaceHeader after opting out with {}.
      headers: { 'CoSec-Space-Id': 'explicit-pass-through' },
    });

    expect(requests[0].url).toBe('http://localhost:8080/portal/c/a/1/x');
    expect(requests[0].headers.get('Wow-Space')).toBe('s-child');
    expect(requests[0].headers.get('CoSec-Space-Id')).toBeNull();
    expect(requests[1].url).toBe('http://localhost:8080/c/a/1/x');
    expect(requests[1].headers.get('Wow-Space')).toBe('s-grand');
    expect(requests[1].headers.get('CoSec-Space-Id')).toBe(
      'explicit-pass-through',
    );

    // Invalid update on grandChild rejects without altering its own entry or ancestors.
    expect(() =>
      setWowClientOptions(grandChild, { spaceHeader: 'Bad Header' }),
    ).toThrow(TypeError);
    expect(getWowClientOptions(grandChild)).toEqual({});

    // Clearing grandChild with undefined restores inheritance from child.
    setWowClientOptions(grandChild, undefined);
    expect(getWowClientOptions(grandChild)).toEqual({ basePath: '/portal' });

    // Clearing child with no arguments restores inheritance from base for both child and grandChild.
    setWowClientOptions(child);
    expect(getWowClientOptions(child)).toBe(getWowClientOptions(base));
    expect(getWowClientOptions(grandChild)).toBe(getWowClientOptions(base));

    await grandClient.wait({
      command: 'c.a.X',
      aggregateId: '1',
      space: 's-restored',
    });
    expect(requests[2].url).toBe('http://localhost:8080/gateway/c/a/1/x');
    expect(requests[2].headers.get('CoSec-Space-Id')).toBe('s-restored');
    expect(requests[2].headers.get('Wow-Space')).toBeNull();
  });

  it('inherits defaultFetcher options on Object.create(defaultFetcher) without leaking to sibling instances', () => {
    setDefaultWowClientOptions({
      spaceHeader: 'CoSec-Space-Id',
      basePath: '/default',
    });

    const derivedFromDefault = Object.create(defaultFetcher) as Fetcher;
    const standalone = testFetcher();
    class CustomFetcher extends Fetcher {}
    const customBase = new CustomFetcher({ baseURL: 'http://localhost:8080' });
    const customDerived = Object.create(customBase) as Fetcher;
    const customSibling = new CustomFetcher({
      baseURL: 'http://localhost:8080',
    });

    expect(getWowClientOptions(derivedFromDefault)).toBe(getWowClientOptions());
    expect(getWowClientOptions(standalone)).toBeUndefined();
    expect(getWowClientOptions(customBase)).toBeUndefined();
    expect(getWowClientOptions(customDerived)).toBeUndefined();

    setWowClientOptions(customBase, { spaceHeader: 'Custom-Space' });
    expect(getWowClientOptions(customDerived)).toEqual({
      spaceHeader: 'Custom-Space',
    });
    expect(getWowClientOptions(customSibling)).toBeUndefined();
  });

  it('stops prototype traversal before Fetcher.prototype, Object.prototype, and null', () => {
    // Null-prototype stub terminates cleanly at null.
    const nullProtoBase = Object.create(null) as Fetcher;
    const nullProtoChild = Object.create(nullProtoBase) as Fetcher;
    expect(getWowClientOptions(nullProtoBase)).toBeUndefined();
    expect(getWowClientOptions(nullProtoChild)).toBeUndefined();
    setWowClientOptions(nullProtoBase, { spaceHeader: 'Null-Proto-Space' });
    expect(getWowClientOptions(nullProtoChild)).toEqual({
      spaceHeader: 'Null-Proto-Space',
    });

    // Plain-object stub terminates cleanly at Object.prototype.
    const plainBase = {} as Fetcher;
    const plainChild = Object.create(plainBase) as Fetcher;
    expect(getWowClientOptions(plainBase)).toBeUndefined();
    expect(getWowClientOptions(plainChild)).toBeUndefined();
    setWowClientOptions(plainBase, { basePath: '/plain' });
    expect(getWowClientOptions(plainChild)).toEqual({ basePath: '/plain' });

    // Entries forced onto Fetcher.prototype or Object.prototype are never inherited or returned.
    const fetcherProto = Fetcher.prototype as unknown as Fetcher;
    const objectProto = Object.prototype as unknown as Fetcher;
    try {
      setWowClientOptions(fetcherProto, { spaceHeader: 'Polluted-Fetcher' });
      setWowClientOptions(objectProto, { spaceHeader: 'Polluted-Object' });

      expect(getWowClientOptions(fetcherProto)).toBeUndefined();
      expect(getWowClientOptions(objectProto)).toBeUndefined();
      expect(getWowClientOptions(testFetcher())).toBeUndefined();
      expect(getWowClientOptions({} as Fetcher)).toBeUndefined();
    } finally {
      setWowClientOptions(fetcherProto, undefined);
      setWowClientOptions(objectProto, undefined);
    }
  });
});
