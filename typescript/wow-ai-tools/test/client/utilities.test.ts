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
import {
  CommandFailedError,
  CommandRejectedError,
  WowProblemError,
} from '@ahoo-wang/wow-client';
import { fieldLookupOf } from '@ahoo-wang/wow-client/dsl';
import {
  jsonByteLength,
  toToolJsonValue,
  truncateListToBudget,
  truncateTextToBudget,
  utf8ByteLength,
} from '../../src/core/budget.js';
import {
  validateFilterExpression,
  validateProjection,
  validateSortList,
} from '../../src/client/descriptorValidation.js';
import { WOW_QUERY_PARAMETERS } from '../../src/client/querySchema.js';
import { validateToolArgs } from '../../src/client/schemaIssues.js';
import { isSensitiveKey } from '../../src/core/sensitiveKey.js';
import {
  confidentialPathsOf,
  findForbiddenOverrideKeys,
  REDACTED_VALUE,
  redactToolValue,
} from '../../src/client/redact.js';
import {
  formatClientError,
  ServiceRegistry,
} from '../../src/client/serviceRegistry.js';
import { resolveManifestSchema } from '../../src/client/manifestSchema.js';
import {
  ConfirmationSnapshotStore,
  snapshotKeyOf,
  stableFingerprint,
} from '../../src/core/snapshots.js';
import { stubFetch, testFetcher } from '../fixtures/fetchStub.js';
import { TEST_DESCRIPTOR, TEST_MANIFEST } from './fixtures.js';

afterEach(() => vi.unstubAllGlobals());

describe('tools/budget', () => {
  it('counts UTF-8 bytes accurately for ASCII and multibyte text', () => {
    expect(utf8ByteLength('hello')).toBe(5);
    expect(utf8ByteLength('你好')).toBe(6);
    expect(jsonByteLength({ a: '你好' })).toBeGreaterThan(10);
  });

  it('normalizes arbitrary values into strict ToolJsonValue', () => {
    const fn = () => 1;
    expect(
      toToolJsonValue({
        a: 1,
        b: undefined,
        c: null,
        d: Number.NaN,
        e: BigInt('9007199254740993'),
        f: new Date('2026-01-02T03:04:05.000Z'),
        g: [true, 'x', fn],
      }),
    ).toEqual({
      a: 1,
      c: null,
      d: null,
      e: '9007199254740993',
      f: '2026-01-02T03:04:05.000Z',
      g: [true, 'x', String(fn)],
    });
  });

  it('truncates lists cleanly to fit within soft UTF-8 byte budget', () => {
    const items = Array.from({ length: 20 }, (_, i) => ({
      id: `item-${i}`,
      body: 'x'.repeat(80),
    }));
    const full = truncateListToBudget(
      items,
      (sliced, truncated) => ({ ok: true, items: sliced, truncated }),
      50_000,
    );
    expect(full.truncated).toBe(false);
    expect((full.payload.items as unknown[]).length).toBe(20);

    const capped = truncateListToBudget(
      items,
      (sliced, truncated) => ({ ok: true, items: sliced, truncated }),
      400,
    );
    expect(capped.truncated).toBe(true);
    expect(jsonByteLength(capped.payload)).toBeLessThanOrEqual(400);
    expect((capped.payload.items as unknown[]).length).toBeGreaterThan(0);
    expect((capped.payload.items as unknown[]).length).toBeLessThan(20);
  });

  it('truncates text cleanly to UTF-8 byte budget', () => {
    expect(truncateTextToBudget('short', 50)).toBe('short');
    const cut = truncateTextToBudget('你好世界hello', 10);
    expect(cut.endsWith('...')).toBe(true);
    expect(utf8ByteLength(cut)).toBeLessThanOrEqual(10);
  });
});

describe('tools/redact', () => {
  it('detects sensitive keys and forbidden override keys', () => {
    expect(isSensitiveKey('password')).toBe(true);
    expect(isSensitiveKey('clientSecret')).toBe(true);
    expect(isSensitiveKey('accessToken')).toBe(true);
    expect(isSensitiveKey('apiKey')).toBe(true);
    expect(isSensitiveKey('confidentialNote')).toBe(true);
    expect(isSensitiveKey('customerName')).toBe(false);

    expect(
      findForbiddenOverrideKeys({
        target: {},
        space: 's1',
        headers: { Authorization: 'x' },
        targetTenant: 't2',
        targetScope: { tenantId: 't2' },
      }),
    ).toEqual(['headers', 'space', 'targetScope', 'targetTenant']);
  });

  it('redacts descriptor confidential paths, masked columns, and sensitive keys recursively', () => {
    const confidential = confidentialPathsOf(TEST_DESCRIPTOR);
    expect(confidential.has('state.ssn')).toBe(true);
    expect(confidential.has('ssn')).toBe(true);
    expect(confidential.has('state.taxId')).toBe(true);
    // Every name of a masked column, as of a confidential field.
    const { fields } = TEST_DESCRIPTOR;
    const aliased = confidentialPathsOf({
      ...TEST_DESCRIPTOR,
      fields: [
        ...fields,
        { ...fields[0], path: 'state.taxId', aliases: ['taxNo'] },
      ],
    });
    expect(aliased.has('taxNo')).toBe(true);

    const noAccess = confidentialPathsOf({
      ...TEST_DESCRIPTOR,
      access: undefined,
    });
    expect(noAccess.has('state.ssn')).toBe(true);
    expect(noAccess.has('state.taxId')).toBe(false);

    const redacted = redactToolValue(
      {
        state: {
          name: 'Alice',
          ssn: '123-45-6789',
          taxId: 'TAX-9',
          passwordHash: 'hash',
          nullableSecret: null,
          nested: [{ apiKey: 'k-1', ok: true }],
        },
      },
      confidential,
    );

    expect(redacted).toEqual({
      state: {
        name: 'Alice',
        ssn: REDACTED_VALUE,
        taxId: REDACTED_VALUE,
        passwordHash: REDACTED_VALUE,
        nullableSecret: null,
        nested: [{ apiKey: REDACTED_VALUE, ok: true }],
      },
    });
  });
});

describe('tools/snapshots', () => {
  it('produces order-independent canonical fingerprints', () => {
    expect(
      stableFingerprint({ b: 1, a: { y: 2, x: 3 }, c: [1, { k: 2, j: 1 }] }),
    ).toBe(
      stableFingerprint({ a: { x: 3, y: 2 }, b: 1, c: [1, { j: 1, k: 2 }] }),
    );
  });

  it('enforces bounded LRU <= 16, TTL expiration, default options, and AbortSignal cleanup', () => {
    const defaultStore = new ConfirmationSnapshotStore<string>();
    defaultStore.put('a', 'v1');
    expect(defaultStore.take('a')).toBe('v1');

    let clock = 1_000;
    const store = new ConfirmationSnapshotStore<number>({
      maxEntries: 32,
      ttlMs: 5_000,
      now: () => clock,
    });

    for (let i = 0; i < 20; i++) {
      store.put(`k-${i}`, i);
    }
    expect(store.size).toBe(16);
    expect(store.take('k-0')).toBeUndefined();
    expect(store.take('k-19')).toBe(19);
    expect(store.take('k-19')).toBeUndefined();

    // AbortSignal removes snapshot automatically
    const abort = new AbortController();
    store.put('aborted-live', 42, abort.signal);
    abort.abort();
    expect(store.take('aborted-live')).toBeUndefined();

    // Already-aborted signal is not stored
    const preAborted = new AbortController();
    preAborted.abort();
    store.put('pre-aborted', 7, preAborted.signal);
    expect(store.take('pre-aborted')).toBeUndefined();

    // TTL expiration
    store.put('expiring', 99);
    clock += 6_000;
    expect(store.take('expiring')).toBeUndefined();
    expect(store.size).toBe(0);

    // Non-existent delete is a no-op
    store.delete('never-existed');
  });

  it('builds composite ${turnId}#${callId} keys so cross-turn callId reuse never collides and relies on LRU/TTL without signal abort', () => {
    expect(snapshotKeyOf({ turnId: 'turn-1', callId: 'call-1' })).toBe(
      'turn-1#call-1',
    );
    expect(snapshotKeyOf({ turnId: 'turn-2', callId: 'call-1' })).toBe(
      'turn-2#call-1',
    );
    expect(snapshotKeyOf({ callId: 'call-1' })).toBe('#call-1');
    expect(snapshotKeyOf({ turnId: 'turn-1' }, 'fallback-fp')).toBe(
      'turn-1#fallback-fp',
    );
    expect(snapshotKeyOf({})).toBe('#');

    let clock = 10_000;
    const store = new ConfirmationSnapshotStore<string>({
      maxEntries: 2,
      ttlMs: 1_000,
      now: () => clock,
    });

    // Same callId across different turns with non-aborting signals: a chat host
    // may stop forwarding the turn's abort once confirmation() has returned.
    const neverAbortsA = new AbortController().signal;
    const neverAbortsB = new AbortController().signal;
    const keyTurn1 = snapshotKeyOf({ turnId: 'turn-1', callId: 'call-1' });
    const keyTurn2 = snapshotKeyOf({ turnId: 'turn-2', callId: 'call-1' });
    store.put(keyTurn1, 'payload-turn-1', neverAbortsA);
    store.put(keyTurn2, 'payload-turn-2', neverAbortsB);
    expect(store.size).toBe(2);

    // LRU evicts oldest when a 3rd entry arrives even though neither signal aborted
    const keyTurn3 = snapshotKeyOf({ turnId: 'turn-3', callId: 'call-1' });
    store.put(keyTurn3, 'payload-turn-3');
    expect(store.take(keyTurn1)).toBeUndefined();
    expect(store.take(keyTurn2)).toBe('payload-turn-2');

    // TTL reclaims unconsumed entry even when its signal never aborts
    clock += 1_001;
    expect(store.take(keyTurn3)).toBeUndefined();
    expect(store.size).toBe(0);
  });
});

describe('tools/descriptorValidation', () => {
  const lookup = fieldLookupOf(TEST_DESCRIPTOR);

  it('validates filter expressions thoroughly (node limit, shape, logical, element-match, search)', () => {
    expect(
      validateFilterExpression('not-an-object', TEST_DESCRIPTOR, lookup),
    ).toHaveLength(1);
    expect(
      validateFilterExpression({ op: '' }, TEST_DESCRIPTOR, lookup),
    ).toHaveLength(1);
    expect(
      validateFilterExpression(
        { op: 'and', operands: [] },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toHaveLength(1);
    expect(
      validateFilterExpression(
        {
          op: 'and',
          operands: [
            { op: 'eq', field: 'state.status', value: 'active' },
            {
              op: 'element-match',
              field: 'state.items',
              predicate: { op: 'eq', field: 'sku', value: 'A1' },
            },
            { op: 'search', query: 'alice', fields: ['state.name'] },
            { op: 'match-all' },
            { op: 'eq', field: 'state.dynamicExtra', value: 'ok' },
          ],
        },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toEqual([]);
    // Model-wide search without explicit fields is refused when the descriptor
    // carries protected or masked fields.
    expect(
      validateFilterExpression(
        { op: 'search', query: 'global' },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toHaveLength(1);
    // Exact element-scope lookup never falls back to a root field (L11).
    expect(lookup.resolve('state.name', 'state.items')).toBeUndefined();
    expect(lookup.resolve('state.name')?.path).toBe('state.name');
    expect(
      validateSortList(
        [{ field: 'state.dynamicExtra', direction: 'asc' }],
        TEST_DESCRIPTOR,
        lookup,
      ).ok,
    ).toBe(true);

    // element-match missing field
    expect(
      validateFilterExpression(
        { op: 'element-match', field: '' },
        TEST_DESCRIPTOR,
        lookup,
      ),
    ).toHaveLength(1);

    // maxFilterNodes exceeded
    const deep = {
      op: 'and',
      operands: Array.from({ length: 12 }, (_, i) => ({
        op: 'eq',
        field: 'state.status',
        value: `s-${i}`,
      })),
    };
    expect(
      validateFilterExpression(deep, TEST_DESCRIPTOR, lookup).some(m =>
        m.includes('maxFilterNodes'),
      ),
    ).toBe(true);
  });

  it('validates sort lists, projections, and model targets', () => {
    const base = {
      target: { kind: 'snapshot', context: 'crm', name: 'customer' },
      mode: 'list',
    };
    expect(
      validateToolArgs({ ...base, sort: 'bad' }, WOW_QUERY_PARAMETERS),
    ).toBeDefined();
    expect(
      validateSortList(
        [
          { field: 'aggregateId', direction: 'asc' },
          { field: 'state.name', direction: 'asc' },
          { field: 'state.status', direction: 'desc' },
          { field: 'state.createdAt', direction: 'asc' },
        ],
        TEST_DESCRIPTOR,
        lookup,
      ).ok,
    ).toBe(false);
    expect(
      validateToolArgs(
        {
          ...base,
          sort: ['bad-entry', { field: 'state.name', direction: 'UP' }],
        },
        WOW_QUERY_PARAMETERS,
      ),
    ).toBeDefined();
    expect(
      validateSortList(
        [{ field: '', direction: 'asc' }],
        TEST_DESCRIPTOR,
        lookup,
      ).ok,
    ).toBe(false);
    expect(
      validateSortList(
        [{ field: 'state.ssn', direction: 'asc' }],
        TEST_DESCRIPTOR,
        lookup,
      ).ok,
    ).toBe(false);

    expect(
      validateToolArgs({ ...base, projection: 'bad' }, WOW_QUERY_PARAMETERS),
    ).toBeDefined();
    expect(
      validateToolArgs(
        { ...base, projection: { include: [123] } },
        WOW_QUERY_PARAMETERS,
      ),
    ).toBeDefined();
    expect(
      validateToolArgs(
        { ...base, projection: { exclude: [123] } },
        WOW_QUERY_PARAMETERS,
      ),
    ).toBeDefined();
    expect(validateProjection({ exclude: ['state.ssn'] }, lookup)).toEqual({
      ok: true,
      projection: { exclude: ['state.ssn'] },
    });
    expect(validateProjection({ include: ['state.ssn'] }, lookup)).toEqual({
      ok: false,
      issues: [
        '"projection.include" has no remaining non-confidential fields after stripping confidential fields.',
      ],
    });

    expect(
      validateToolArgs({ ...base, target: null }, WOW_QUERY_PARAMETERS),
    ).toBeDefined();
    expect(
      validateToolArgs(
        { ...base, target: { kind: 'bad', context: 'c', name: 'n' } },
        WOW_QUERY_PARAMETERS,
      ),
    ).toBeDefined();
  });
});

describe('tools/serviceRegistry helpers', () => {
  it('resolves single, default, explicit, unknown, empty, and ambiguous services and rejects unexpected 304 descriptor', async () => {
    const empty = new ServiceRegistry({});
    expect(empty.resolve()).toMatchObject({
      ok: false,
      error: { code: 'not_found' },
    });

    const single = new ServiceRegistry({ crm: { fetcher: testFetcher() } });
    expect(single.resolve()).toMatchObject({ ok: true, name: 'crm' });
    expect(single.resolve('unknown')).toMatchObject({
      ok: false,
      error: { code: 'not_found' },
    });

    const multiNoDefault = new ServiceRegistry({
      crm: { fetcher: testFetcher() },
      billing: { fetcher: testFetcher() },
    });
    expect(multiNoDefault.resolve()).toMatchObject({
      ok: false,
      error: { code: 'ambiguous' },
    });

    const multiDefault = new ServiceRegistry(
      {
        crm: {
          fetcher: testFetcher(),
          spaceHeader: 'CoSec-Space-Id',
          defaultWaitMs: 5000,
        },
        billing: { fetcher: testFetcher() },
      },
      'crm',
    );
    const resolved = multiDefault.resolve();
    expect(resolved.ok).toBe(true);
    if (resolved.ok) {
      expect(multiDefault.clientOptionsOf(resolved.endpoint)).toMatchObject({
        spaceHeader: 'CoSec-Space-Id',
        defaultWaitMs: 5000,
      });
    }

    // Unexpected 304 when nothing is cached throws cleanly
    stubFetch(() => new Response(null, { status: 304 }));
    const customerModel = await single.findModel(
      'crm',
      'snapshot',
      'crm',
      'customer',
    );
    await expect(single.describe('crm', customerModel)).rejects.toThrow('304');

    // allowManifestFetch: false skips network calls cleanly
    const { requests: noFetchRequests } = stubFetch(
      () => new Response(null, { status: 500 }),
    );
    const noManifestRegistry = new ServiceRegistry({
      crm: { fetcher: testFetcher(), allowManifestFetch: false },
    });
    expect(noManifestRegistry.hasManifest('crm')).toBe(false);
    expect(noManifestRegistry.canFetchManifest('crm')).toBe(false);
    expect(
      await noManifestRegistry.getManifestOrUndefined('crm'),
    ).toBeUndefined();
    await expect(noManifestRegistry.getManifest('crm')).rejects.toThrow(
      'Runtime manifest fetch is disabled',
    );
    expect(noFetchRequests).toHaveLength(0);
  });

  it('writes out the definitions a schema refers to, and leaves a reference it cannot', () => {
    const resolve = (schema: unknown) =>
      resolveManifestSchema(schema, TEST_MANIFEST.$defs, 'output');
    const resolved = resolve({ $ref: '#/$defs/CreateCustomer' }) as Record<
      string,
      unknown
    >;
    expect(resolved.type).toBe('object');
    const props = resolved.properties as Record<
      string,
      Record<string, unknown>
    >;
    expect(props.meta.type).toBe('object');
    const metaProps = props.meta.properties as Record<string, unknown>;
    expect(metaProps.parent).toEqual({ $ref: '#/$defs/CustomerMeta' });
    expect(metaProps.missing).toEqual({ $ref: '#/$defs/DoesNotExist' });

    expect(resolve(true)).toBe(true);
    expect(resolve('#/$defs/CreateCustomer')).toBe('#/$defs/CreateCustomer');
    expect(
      resolve({
        $ref: '#/$defs/SummaryResponse',
        description: 'extra',
        skip: undefined,
      }),
    ).toEqual({
      description: 'extra',
      allOf: [TEST_MANIFEST.$defs.SummaryResponse],
    });
    expect(resolve({ $ref: 'external://schema' })).toEqual({
      $ref: 'external://schema',
    });
  });

  it('formats all rc.20 error classes and abort signals cleanly', () => {
    const aborted = new AbortController();
    aborted.abort();
    expect(formatClientError(new Error('ignored'), aborted.signal).code).toBe(
      'aborted',
    );

    const rejectedWithViolations = new CommandRejectedError({
      format: 1,
      commandId: 'c1',
      requestId: 'r1',
      correlationId: 'c1',
      ref: {
        type: { context: 'crm', name: 'customer' },
        tenantId: 't1',
        id: 'id1',
      },
      hop: { stage: 'committed' },
      function: {
        kind: 'command',
        context: 'crm',
        processor: 'customer',
        name: 'Update',
      },
      status: 'rejected',
      duplicate: false,
      error: {
        code: 'crm.invalid',
        message: 'Name invalid',
        violations: [
          { path: 'name', code: 'NotBlank', message: 'name must not be blank' },
        ],
      },
      results: {},
      derived: [],
      signalTime: 1,
    });
    expect(formatClientError(rejectedWithViolations)).toMatchObject({
      ok: false,
      code: 'rejected',
      message: 'name must not be blank',
      requestId: 'r1',
    });

    const rejectedPlain = new CommandRejectedError({
      ...rejectedWithViolations.result,
      error: { code: 'crm.invalid', message: 'Plain rejection' },
    });
    expect(formatClientError(rejectedPlain).message).toBe('Plain rejection');

    const failedWithError = new CommandFailedError({
      format: 1,
      commandId: 'c2',
      requestId: 'r2',
      correlationId: 'c2',
      ref: {
        type: { context: 'crm', name: 'customer' },
        tenantId: 't1',
        id: 'id1',
      },
      hop: { stage: 'committed' },
      function: {
        kind: 'command',
        context: 'crm',
        processor: 'customer',
        name: 'Update',
      },
      status: 'failed',
      duplicate: false,
      error: { code: 'wow.command.failed', message: 'Store down' },
      results: {},
      derived: [],
      signalTime: 1,
    });
    expect(formatClientError(failedWithError)).toMatchObject({
      ok: false,
      code: 'failed',
      message: 'Store down',
      requestId: 'r2',
    });

    const failedNoError = new CommandFailedError({
      ...failedWithError.result,
      error: null,
    });
    expect(formatClientError(failedNoError).code).toBe('failed');

    for (const [status, expectedCode] of [
      [404, 'not_found'],
      [403, 'forbidden'],
      [409, 'conflict'],
      [400, 'validation_failed'],
      [500, 'failed'],
    ] as const) {
      const problemErr = new WowProblemError(
        {
          type: 'urn:wow:error:test.err',
          title: 'Err',
          status,
          code: 'test.err',
          detail: status === 500 ? undefined : `status ${status}`,
          retry: 'same-request',
        },
        { retryAfterMs: 1000 },
      );
      expect(formatClientError(problemErr)).toMatchObject({
        ok: false,
        code: expectedCode,
        retry: 'same-request',
        retryAfterMs: 1000,
      });
    }

    expect(
      formatClientError({
        problem: { type: 'about:blank', title: 'Not Found', status: 404 },
      }),
    ).toMatchObject({ ok: false, code: 'not_found', message: 'Not Found' });
    expect(
      formatClientError({
        problem: {
          type: 'about:blank',
          title: 'Bad',
          status: 502,
          detail: 'gateway',
        },
      }),
    ).toMatchObject({ ok: false, code: 'failed', message: 'gateway' });

    expect(formatClientError(new Error('boom'))).toMatchObject({
      ok: false,
      code: 'failed',
      message: 'boom',
    });
    expect(formatClientError('raw-error')).toMatchObject({
      ok: false,
      code: 'failed',
      message: 'raw-error',
    });
    // Non-problem HTTP status errors (e.g. CoSec gateway 403)
    expect(
      formatClientError(Object.assign(new Error('Forbidden'), { status: 403 })),
    ).toMatchObject({
      ok: false,
      code: 'forbidden',
      details: { status: 403 },
    });
  });
});
