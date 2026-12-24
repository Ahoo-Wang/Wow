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
import type {
  ToolCallContext,
  ToolJsonObject,
  ToolJsonValue,
} from '../../src/core/contract.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type FormFieldDescriptor,
  type FormPrefillPatch,
  type FormSnapshot,
  type FormToolHandle,
} from '../../src/view/index.js';
import {
  findSensitiveNestedPaths,
  isFormPathDeclaredSensitive,
  isSensitiveFieldName,
  isSensitivePrefillPathTarget,
  redactFormValue,
  splitPathSegments,
} from '../../src/view/redact.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function makeField(
  overrides: Partial<FormFieldDescriptor> & Pick<FormFieldDescriptor, 'path'>,
): FormFieldDescriptor {
  return {
    label: overrides.path,
    type: 'string',
    required: false,
    visible: true,
    readOnly: false,
    disabled: false,
    ...overrides,
  };
}

function buildDeepObject(depth: number, leaf: Record<string, unknown>) {
  let node: Record<string, unknown> = leaf;
  for (let i = 0; i < depth; i += 1) {
    node = { child: node };
  }
  return node;
}

describe('nested sensitive key detection, path splitting, and form redaction helpers', () => {
  it('splits dot, wildcard, and bracket paths cleanly while skipping empty segments', () => {
    expect(splitPathSegments('connection.apiKey')).toEqual([
      'connection',
      'apiKey',
    ]);
    expect(splitPathSegments('items.*.secret')).toEqual([
      'items',
      '*',
      'secret',
    ]);
    expect(splitPathSegments('items[*].secret')).toEqual([
      'items',
      '*',
      'secret',
    ]);
    expect(splitPathSegments('items[0].headers[1].authorization')).toEqual([
      'items',
      '0',
      'headers',
      '1',
      'authorization',
    ]);
    expect(splitPathSegments('..a..[ ].b[]..')).toEqual(['a', 'b']);
    expect(splitPathSegments('')).toEqual([]);
  });

  it('detects well-known sensitive key names without false-positiving on harmless words', () => {
    for (const sensitiveName of [
      'password',
      'passwd',
      'pwd',
      'passphrase',
      'passcode',
      'passwordHash',
      'db_password2',
      'secret',
      'secrets',
      'secretValue',
      'secretvalue',
      'clientSecret',
      'client_secret',
      'clientsecret',
      'accessSecret',
      'access_secret',
      'accesssecret',
      'apiKey',
      'api_key',
      'apikey',
      'x-api-key',
      'myAPIKey2',
      'token',
      'tokens',
      'accessToken',
      'access_token',
      'accesstoken',
      'refreshToken',
      'refresh_token',
      'refreshtoken',
      'oauth2Token',
      'privateKey',
      'private_key',
      'privatekey',
      'credential',
      'credentials',
      'authorization',
      'Authorization',
      'connection.apiKey',
      'headers.Authorization',
    ]) {
      expect(isSensitiveFieldName(sensitiveName), sensitiveName).toBe(true);
    }

    for (const safeName of [
      'tokenizer',
      'tokenized',
      'secretariat',
      'secretary',
      'orderId',
      'username',
      'host',
      'port',
      'primaryKey',
      'rowKey',
      'label',
    ]) {
      expect(isSensitiveFieldName(safeName), safeName).toBe(false);
    }
  });

  it('handles special JS value types, DAGs, circular references, depth limits, and prototype-pollution keys in redactFormValue', () => {
    const field = makeField({ path: 'payload', type: 'object' });
    const shared = { host: 'db.local', apiKey: 'sk-shared' };
    const circular: Record<string, unknown> = {
      name: 'loop',
      secret: 'loop-secret',
    };
    circular.self = circular;

    const polluted = JSON.parse(
      '{"__proto__":{"isAdmin":true,"apiKey":"proto-leak"},"constructor":{"secret":"ctor-leak"},"prototype":{"token":"p-leak"},"safe":"ok"}',
    ) as Record<string, unknown>;

    const validDate = new Date('2026-06-01T00:00:00.000Z');
    const invalidDate = new Date(Number.NaN);

    const res = redactFormValue(field, {
      a: shared,
      b: shared,
      circ: circular,
      polluted,
      deep: buildDeepObject(26, { secret: 'too-deep' }),
      numOk: 42,
      numNan: Number.NaN,
      numInf: Number.POSITIVE_INFINITY,
      big: 99n,
      bool: true,
      str: 'hello',
      nil: null,
      omitted: undefined,
      validDate,
      invalidDate,
      sym: Symbol('tag'),
      fn: () => 'ignored',
    });

    expect(res.redacted).toBe(true);
    expect(res.redactedPaths).toEqual([
      'payload.a.apiKey',
      'payload.b.apiKey',
      'payload.circ.secret',
    ]);
    const out = res.value as Record<string, unknown>;
    expect(out.a).toEqual({ host: 'db.local', apiKey: null });
    expect(out.b).toEqual({ host: 'db.local', apiKey: null });
    expect(out.circ).toEqual({
      name: 'loop',
      secret: null,
      self: '[circular]',
    });
    expect(out.polluted).toEqual({ safe: 'ok' });
    expect(
      Object.prototype.hasOwnProperty.call(out.polluted, '__proto__'),
    ).toBe(false);
    expect(({} as Record<string, unknown>).isAdmin).toBeUndefined();
    expect(out.numOk).toBe(42);
    expect(out.numNan).toBeNull();
    expect(out.numInf).toBeNull();
    expect(out.big).toBe('99');
    expect(out.bool).toBe(true);
    expect(out.str).toBe('hello');
    expect(out.nil).toBeNull();
    expect('omitted' in out).toBe(false);
    expect(out.validDate).toBe('2026-06-01T00:00:00.000Z');
    expect(out.invalidDate).toBeNull();
    expect(out.sym).toBe('Symbol(tag)');
    expect(out.fn).toBeNull();
    expect(JSON.stringify(out.deep)).toContain('[depth_limit]');
    expect(JSON.stringify(out.deep)).not.toContain('too-deep');

    // Empty formSensitivePaths & empty pattern entries
    expect(isFormPathDeclaredSensitive('connection', [])).toBe(false);
    expect(isFormPathDeclaredSensitive('connection', ['', '...'])).toBe(false);
    expect(
      isSensitivePrefillPathTarget(
        '',
        [makeField({ path: 'connection', type: 'object' })],
        'x',
      ),
    ).toBe(false);
    expect(
      isSensitivePrefillPathTarget(
        'connection.host',
        [makeField({ path: '', type: 'object' })],
        'x',
      ),
    ).toBe(false);
    expect(findSensitiveNestedPaths(field, 'primitive')).toEqual([]);
  });

  it.each<{ what: string; value: unknown; at: string[] }>([
    { what: 'plain text', value: 'hello', at: [] },
    {
      what: 'JSON text with a credential',
      value: '{"to":"acct-9","password":"x"}',
      at: ['payload'],
    },
    {
      what: 'JSON text with a yes-or-no only',
      value: '{"amount":1000000,"to":"acct-9","isConfidential":true}',
      at: [],
    },
    {
      what: 'an entry named beside its value',
      value: { headers: [{ name: 'Authorization', value: 'Bearer x' }] },
      at: ['payload.headers.0.value'],
    },
    {
      what: 'pairs',
      value: [
        ['city', 'Rome'],
        ['token', 'x'],
      ],
      at: ['payload.1'],
    },
    {
      what: 'text in a list',
      value: ['a', '{"token":"x"}'],
      at: ['payload.1'],
    },
  ])(
    'lets no tool write what the approval prompt would hide: $what',
    ({ value, at }) => {
      const payload = makeField({ path: 'payload', type: 'object' });
      expect(findSensitiveNestedPaths(payload, value)).toEqual(at);
      expect(redactFormValue(payload, value).redactedPaths).toEqual(at);
    },
  );
});

describe('form_inspect and form_prefill defense-in-depth nested sensitive protection', () => {
  function setupForm(options: {
    fields: readonly FormFieldDescriptor[];
    values: Record<string, unknown>;
    displayValues?: Record<string, string>;
    sensitivePaths?: readonly string[];
  }) {
    const stateValues: Record<string, unknown> = { ...options.values };
    const prefillSpy = vi.fn((patch: FormPrefillPatch) => {
      const applied = Object.entries(patch.values).map(([path, value]) => {
        stateValues[path] = value;
        return { path, value };
      });
      return {
        applied,
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: applied.map(item => item.path),
        fieldErrors: {},
        formErrors: [],
      };
    });

    const handle: FormToolHandle = {
      formId: 'f-nested',
      isOpen: () => true,
      snapshot: (): FormSnapshot => ({
        formId: 'f-nested',
        sessionId: 'sess-nested',
        title: 'Integration Config',
        mode: 'edit',
        risk: 'safe',
        readOnly: false,
        submitting: false,
        dirty: false,
        dirtyFields: [],
        valid: true,
        submitBlockedReason: null,
        fields: options.fields,
        ...(options.sensitivePaths
          ? { sensitivePaths: options.sensitivePaths }
          : {}),
        values: { ...stateValues },
        ...(options.displayValues
          ? { displayValues: options.displayValues }
          : {}),
        fieldErrors: {},
        formErrors: [],
      }),
      validate: () => Promise.resolve([]),
      prefill: prefillSpy,
    };

    const registry = createViewToolRegistry();
    registry.registerForm(handle);
    const tools = createViewEngineTools({ registry, profile: 'operator' });
    return {
      inspectForm: tools.find(t => t.name === 'form_inspect')!,
      prefillForm: tools.find(t => t.name === 'form_prefill')!,
      prefillSpy,
      stateValues,
    };
  }

  it('redacts nested object, array-of-object, wildcard, declared sensitivePaths, and built-in sensitive keys in form_inspect while preserving non-sensitive fields', async () => {
    const { inspectForm } = setupForm({
      sensitivePaths: [
        'connection.vaultCode',
        'headers.*.authorization',
        'headers[*].x-custom-sig',
        'rawBlob',
      ],
      fields: [
        makeField({ path: 'title', type: 'string' }),
        makeField({ path: 'topSecret', type: 'string', sensitive: true }),
        makeField({ path: 'rawBlob', type: 'string' }),
        makeField({
          path: 'connection',
          type: 'object',
          sensitivePaths: ['customCred', 'connection.pin'],
        }),
        makeField({
          path: 'items',
          type: 'array',
          sensitivePaths: ['*.rowPin', 'items.*.secret'],
        }),
        makeField({
          path: 'headers',
          type: 'array',
        }),
        makeField({
          path: 'codes',
          type: 'array',
          sensitivePaths: ['*'],
        }),
        makeField({
          path: 'safeConfig',
          type: 'object',
        }),
        makeField({
          path: 'safeItems',
          type: 'array',
        }),
      ],
      values: {
        title: 'Main Gateway',
        topSecret: 'top-secret-value',
        rawBlob: 'declared-at-form-level',
        connection: {
          host: 'db.internal',
          port: 5432,
          apiKey: 'sk-live-111',
          private_key: '-----BEGIN KEY-----',
          customCred: 'cred-val',
          pin: '9999',
          vaultCode: 'vault-777',
          tokenizer: 'cl100k_base',
          secretariat: 'ops-office',
          nested: {
            refreshToken: 'rt-abc',
            label: 'primary',
          },
        },
        items: [
          { name: 'row-1', secret: 's1', rowPin: '1111', password: 'pw1' },
          { name: 'row-2', secret: 's2', rowPin: '2222', label: 'ok' },
        ],
        headers: [
          {
            authorization: 'Bearer xyz',
            'x-custom-sig': 'sig-1',
            accept: 'application/json',
          },
        ],
        codes: ['backup-1', 'backup-2'],
        safeConfig: {
          region: 'us-east-1',
          tokenizer: 'gpt4',
          retries: 3,
        },
        safeItems: [{ name: 'a', count: 1 }],
      },
      displayValues: {
        title: 'Main Gateway',
        connection: 'db.internal (apiKey=sk-live-111)',
        safeConfig: 'us-east-1 / 3 retries',
      },
    });

    const result = (await inspectForm.execute(
      { formId: 'f-nested' },
      callCtx(),
    )) as ToolJsonObject;

    expect(result.ok).toBe(true);
    expect((result.form as ToolJsonObject).sensitivePaths).toEqual([
      'connection.vaultCode',
      'headers.*.authorization',
      'headers[*].x-custom-sig',
      'rawBlob',
    ]);

    const fields = result.fields as Record<string, unknown>[];
    const byPath = (p: string) => fields.find(f => f.path === p)!;

    // Top-level sensitive: true preserved
    expect(byPath('topSecret')).toMatchObject({
      sensitive: true,
      redacted: true,
      value: null,
      displayValue: null,
      hasValue: true,
    });
    expect(byPath('topSecret').redactedPaths).toBeUndefined();

    // Top-level matched by FormSnapshot.sensitivePaths
    expect(byPath('rawBlob')).toMatchObject({
      sensitive: true,
      redacted: true,
      value: null,
      displayValue: null,
      hasValue: true,
    });

    // Nested object redaction
    const conn = byPath('connection');
    expect(conn.sensitive).toBe(false);
    expect(conn.redacted).toBe(true);
    expect(conn.displayValue).toBeNull();
    expect(conn.hasValue).toBe(true);
    expect(conn.sensitivePaths).toEqual(['customCred', 'connection.pin']);
    expect(conn.value).toEqual({
      host: 'db.internal',
      port: 5432,
      apiKey: null,
      private_key: null,
      customCred: null,
      pin: null,
      vaultCode: null,
      tokenizer: 'cl100k_base',
      secretariat: 'ops-office',
      nested: {
        refreshToken: null,
        label: 'primary',
      },
    });
    expect(conn.redactedPaths).toEqual([
      'connection.apiKey',
      'connection.private_key',
      'connection.customCred',
      'connection.pin',
      'connection.vaultCode',
      'connection.nested.refreshToken',
    ]);

    // Array of objects with wildcard sensitivePaths + built-in password key
    const items = byPath('items');
    expect(items.sensitive).toBe(false);
    expect(items.redacted).toBe(true);
    expect(items.value).toEqual([
      { name: 'row-1', secret: null, rowPin: null, password: null },
      { name: 'row-2', secret: null, rowPin: null, label: 'ok' },
    ]);
    expect(items.redactedPaths).toEqual([
      'items.0.secret',
      'items.0.rowPin',
      'items.0.password',
      'items.1.secret',
      'items.1.rowPin',
    ]);

    // Form-level wildcard headers.*.authorization + bracket headers[*].x-custom-sig
    const headers = byPath('headers');
    expect(headers.redacted).toBe(true);
    expect(headers.value).toEqual([
      { authorization: null, 'x-custom-sig': null, accept: 'application/json' },
    ]);
    expect(headers.redactedPaths).toEqual([
      'headers.0.authorization',
      'headers.0.x-custom-sig',
    ]);

    // Wildcard array of primitive values
    const codes = byPath('codes');
    expect(codes.redacted).toBe(true);
    expect(codes.value).toEqual([null, null]);
    expect(codes.redactedPaths).toEqual(['codes.0', 'codes.1']);

    // Non-sensitive nested object and array remain completely unaffected
    expect(byPath('safeConfig')).toMatchObject({
      sensitive: false,
      redacted: false,
      displayValue: 'us-east-1 / 3 retries',
      value: { region: 'us-east-1', tokenizer: 'gpt4', retries: 3 },
    });
    expect(byPath('safeConfig').redactedPaths).toBeUndefined();
    expect(byPath('safeItems')).toMatchObject({
      sensitive: false,
      redacted: false,
      value: [{ name: 'a', count: 1 }],
    });

    // No raw secret strings anywhere in serialized output
    const serialized = JSON.stringify(result);
    for (const leaked of [
      'top-secret-value',
      'declared-at-form-level',
      'sk-live-111',
      'BEGIN KEY',
      'cred-val',
      '9999',
      'vault-777',
      'rt-abc',
      'pw1',
      'Bearer xyz',
      'sig-1',
      'backup-1',
    ]) {
      expect(serialized).not.toContain(leaked);
    }
  });

  it('rejects nested sensitive object/array payloads and dot/bracket paths in form_prefill while applying non-sensitive fields', async () => {
    const { prefillForm, prefillSpy, stateValues } = setupForm({
      sensitivePaths: [
        'headers.*.authorization',
        'connection.vaultCode',
        'formLevelSecret',
      ],
      fields: [
        makeField({ path: 'title', type: 'string' }),
        makeField({ path: 'topSecret', type: 'object', sensitive: true }),
        makeField({ path: 'formLevelSecret', type: 'string' }),
        makeField({
          path: 'connection',
          type: 'object',
          sensitivePaths: ['customCred', 'connection.pin'],
        }),
        makeField({
          path: 'items',
          type: 'array',
          sensitivePaths: ['*.rowPin'],
        }),
        makeField({
          path: 'codes',
          type: 'array',
          sensitivePaths: ['*'],
        }),
        makeField({ path: 'headers', type: 'array' }),
        makeField({ path: 'safeMeta', type: 'object' }),
      ],
      values: {
        title: 'Old',
        topSecret: { raw: 'keep' },
        formLevelSecret: 'keep-form-secret',
        connection: { host: 'old.local', apiKey: 'keep-key' },
        items: [{ name: 'old', rowPin: '0000' }],
        codes: ['keep-code'],
        headers: [{ authorization: 'Bearer keep' }],
        safeMeta: { env: 'staging' },
      },
    });

    // 1. Mixed patch: safe fields applied, all sensitive nested/dot/bracket patches rejected with 'sensitive'
    const mixed = (await prefillForm.execute(
      {
        formId: 'f-nested',
        values: {
          title: 'New Title',
          safeMeta: { env: 'prod', tokenizer: 'bpe', secretariat: 'hq' },
          formLevelSecret: 'overwrite',
          connection: { host: 'new.local', apiKey: 'injected-key' },
          items: [{ name: 'ok' }, { name: 'bad', rowPin: '4321' }],
          codes: ['injected-code'],
          headers: [{ Authorization: 'Bearer injected' }],
          'connection.customCred': 'dot-cred',
          'connection.pin': 'dot-pin',
          'connection.password': 'dot-pw',
          'connection.auth': { secret: 'nested-under-dot' },
          'items[0].rowPin': 'bracket-pin',
          'items.1.token': 'dot-token',
          'headers.0.authorization': 'dot-auth',
          'topSecret.nested': 'under-top-secret',
          'connection.host': 'undeclared-non-sensitive-dot',
          unknownField: 'nope',
        },
      },
      callCtx(),
    )) as ToolJsonObject;

    expect(mixed.ok).toBe(true);
    expect(mixed.submitted).toBe(false);
    expect(prefillSpy).toHaveBeenCalledTimes(1);
    expect(prefillSpy).toHaveBeenCalledWith(
      {
        values: {
          title: 'New Title',
          safeMeta: { env: 'prod', tokenizer: 'bpe', secretariat: 'hq' },
        },
      },
      expect.objectContaining({ overwriteDirty: false, validate: true }),
    );
    expect(stateValues.title).toBe('New Title');
    expect(stateValues.safeMeta).toEqual({
      env: 'prod',
      tokenizer: 'bpe',
      secretariat: 'hq',
    });
    // Sensitive fields were NEVER modified
    expect(stateValues.connection).toEqual({
      host: 'old.local',
      apiKey: 'keep-key',
    });
    expect(stateValues.items).toEqual([{ name: 'old', rowPin: '0000' }]);
    expect(stateValues.codes).toEqual(['keep-code']);
    expect(stateValues.headers).toEqual([{ authorization: 'Bearer keep' }]);

    const rejected = mixed.rejected as {
      path: string;
      reason: string;
      message: string;
    }[];
    const reasonByPath = new Map(
      rejected.map(item => [item.path, item.reason]),
    );

    for (const sensitivePath of [
      'formLevelSecret',
      'connection',
      'items',
      'codes',
      'headers',
      'connection.customCred',
      'connection.pin',
      'connection.password',
      'connection.auth',
      'items[0].rowPin',
      'items.1.token',
      'headers.0.authorization',
      'topSecret.nested',
    ]) {
      expect(reasonByPath.get(sensitivePath), sensitivePath).toBe('sensitive');
    }
    expect(reasonByPath.get('connection.host')).toBe('unknown_path');
    expect(reasonByPath.get('unknownField')).toBe('unknown_path');

    // 2. Non-sensitive nested updates to object/array fields that ALSO declare sensitivePaths still succeed
    const safeNested = (await prefillForm.execute(
      {
        formId: 'f-nested',
        values: {
          connection: { host: 'db2.local', port: 5433 },
          items: [{ name: 'row-updated', count: 2 }],
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(safeNested.ok).toBe(true);
    expect(safeNested.rejected).toEqual([]);
    expect(stateValues.connection).toEqual({ host: 'db2.local', port: 5433 });
    expect(stateValues.items).toEqual([{ name: 'row-updated', count: 2 }]);

    // 3. Declared nested field path matched by form-level sensitivePaths inside object payload
    const formPathNested = (await prefillForm.execute(
      {
        formId: 'f-nested',
        values: {
          connection: { host: 'db3.local', vaultCode: 'v-99' },
        },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(formPathNested.rejected).toEqual([
      expect.objectContaining({ path: 'connection', reason: 'sensitive' }),
    ]);

    // 4. Prototype-pollution smuggling, circular payloads, and depth-overflow fail-closed in form_prefill
    const protoPayload = JSON.parse(
      '{"__proto__":{"apiKey":"smuggled"}}',
    ) as ToolJsonValue;
    const protoRes = (await prefillForm.execute(
      {
        formId: 'f-nested',
        values: { connection: protoPayload },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(protoRes.rejected).toEqual([
      expect.objectContaining({ path: 'connection', reason: 'sensitive' }),
    ]);
    expect(({} as Record<string, unknown>).apiKey).toBeUndefined();

    const deepPayload = buildDeepObject(26, { safe: 'leaf' }) as ToolJsonValue;
    const deepRes = (await prefillForm.execute(
      {
        formId: 'f-nested',
        values: { connection: deepPayload },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(deepRes.rejected).toEqual([
      expect.objectContaining({ path: 'connection', reason: 'sensitive' }),
    ]);

    // Circular payload without sensitive keys terminates cleanly; with sensitive key rejects
    const safeCircular: Record<string, unknown> = { host: 'loop.local' };
    safeCircular.self = safeCircular;
    expect(
      findSensitiveNestedPaths(
        makeField({ path: 'connection', type: 'object' }),
        safeCircular,
      ),
    ).toEqual([]);

    const badCircular: Record<string, unknown> = {
      host: 'loop.local',
      password: 'p',
    };
    badCircular.self = badCircular;
    expect(
      findSensitiveNestedPaths(
        makeField({ path: 'connection', type: 'object' }),
        badCircular,
      ),
    ).toEqual(['connection.password']);
  });
});
