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
 * What goes back to the model is masked the same on every path: a
 * sensitive value inside an array or a nested object is masked as one at
 * the top is, and an own `__proto__` key travels as an ordinary key.
 */

import { describe, expect, it } from 'vitest';
import { AggregationFunction } from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  type FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import type {
  AnalysisViewRuntime,
  RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { laneIsSensitive } from '../../src/view/inspectRecord.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';
import { stableFingerprint } from '../../src/core/fingerprint.js';
import { collectDefinitionFields } from '../../src/view/definitionFields.js';
import { isWithheldIn } from '../../src/view/lookupModes.js';
import {
  isSensitiveFieldName,
  REDACTED_VALUE,
  redactObjectFields,
} from '../../src/view/redact.js';
import { withheldPaths } from '../../src/view/withheldConditions.js';
import { resolveJsonText, toToolJson } from '../../src/view/text.js';

const WITHHOLDS_COST = (path: string) =>
  path === 'items.cost' || isSensitiveFieldName(path);

const ROW = {
  id: 'o1',
  items: [
    { sku: 'a', cost: 12, apiToken: 'tok-1' },
    { sku: 'b', cost: 7, nested: [{ password: 'pw-2' }] },
  ],
  meta: { region: 'CN', secret: { pin: '1234' } },
  tags: ['x', 'y'],
};

const LEAKS = ['tok-1', 'pw-2', '1234', 12, 7];

function leaks(value: unknown): unknown[] {
  const text = JSON.stringify(value);
  return LEAKS.filter(leak =>
    typeof leak === 'string' ? text.includes(leak) : text.includes(`:${leak}`),
  );
}

describe('a record’s sensitive values are masked inside arrays and nested objects', () => {
  it('redactObjectFields masks them at any depth', () => {
    const out = redactObjectFields(ROW, WITHHOLDS_COST) as {
      items: { sku: string; cost: unknown; apiToken?: unknown }[];
      meta: { region: string; secret: unknown };
      tags: string[];
    };
    expect(leaks(out)).toEqual([]);
    expect(out.items[0]).toEqual({
      sku: 'a',
      cost: REDACTED_VALUE,
      apiToken: REDACTED_VALUE,
    });
    expect(out.items[1].sku).toBe('b');
    expect(out.meta).toEqual({ region: 'CN', secret: REDACTED_VALUE });
    expect(out.tags).toEqual(['x', 'y']);
  });

  it('keeps an own __proto__ key as an ordinary key and sets no prototype', () => {
    const row = JSON.parse(
      '{"__proto__": {"password": "pw"}, "id": "o1"}',
    ) as Record<string, unknown>;
    const out = redactObjectFields(row, WITHHOLDS_COST);
    expect(Object.keys(out)).toEqual(['__proto__', 'id']);
    expect(Object.getPrototypeOf(out)).toBe(Object.prototype);
    expect(JSON.stringify(out)).toBe(
      `{"__proto__":{"password":"${REDACTED_VALUE}"},"id":"o1"}`,
    );
  });
});

describe('an own __proto__ key travels as an ordinary key', () => {
  const value = JSON.parse('{"__proto__": {"a": 1}, "b": 2}') as Record<
    string,
    unknown
  >;

  it.each([
    ['toToolJson', () => toToolJson(value)],
    ['resolveJsonText', () => resolveJsonText(value as ToolJsonObject, k => k)],
  ])('%s keeps it', (_n, copy) => {
    const out = copy() as Record<string, unknown>;
    expect(Object.keys(out)).toEqual(['__proto__', 'b']);
    expect(Object.getPrototypeOf(out)).toBe(Object.prototype);
    expect(JSON.stringify(out)).toBe('{"__proto__":{"a":1},"b":2}');
  });

  it('stableFingerprint tells apart two values that differ only under __proto__', () => {
    const other = JSON.parse('{"__proto__": {"a": 2}, "b": 2}') as unknown;
    expect(stableFingerprint(value)).not.toBe(stableFingerprint(other));
    expect(stableFingerprint(value)).toBe('{"__proto__":{"a":1},"b":2}');
  });
});

describe('chart insights never show a sensitive field', () => {
  const definition = (sensitive: boolean) => {
    const base = ordersDefinition();
    return {
      ...base,
      fields: base.fields.map(field =>
        field.name === 'warehouse' && sensitive
          ? {
              ...field,
              sensitivity: { level: 'confidential', comparable: false },
            }
          : field,
      ),
    };
  };

  async function inspect(sensitive: boolean) {
    const engine = new ViewEngine({
      resources: [
        {
          definition: {
            ...definition(sensitive),
            views: [
              {
                id: 'byWh',
                title: 'By warehouse',
                config: analysisConfig({ layout: 'chart' }),
              },
            ],
          },
          source: memorySource([
            { id: 'o1', warehouse: 'SECRET-SITE', status: 'NEW', amount: 1 },
            { id: 'o2', warehouse: 'SECRET-SITE', status: 'NEW', amount: 2 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:byWh',
    )) as AnalysisViewRuntime;
    await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), {
      signal: new AbortController().signal,
    });
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const tools = createViewEngineTools({ registry, profile: 'full' });
    const viewInspect = tools.find(t => t.name === 'view_inspect')!;
    const explore = tools.find(t => t.name === 'view_explore')!;
    const ctx = { signal: new AbortController().signal };
    const inspected = (await viewInspect.execute(
      { targetId: 'ana', include: ['insights', 'data'] },
      ctx,
    )) as ToolJsonObject;
    const adHoc = (await explore.execute(
      {
        targetId: 'ana',
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        adHoc: {
          kind: 'analysis',
          config: analysisConfig({
            layout: 'chart',
          }) as unknown as ToolJsonObject,
          showInWorkbench: false,
        },
      },
      ctx,
    )) as ToolJsonObject;
    return { inspected, adHoc };
  }

  it('withholds the insights of a chart grouped by a sensitive field', async () => {
    const { inspected, adHoc } = await inspect(true);
    expect(JSON.stringify(inspected)).not.toContain('SECRET-SITE');
    expect(JSON.stringify(adHoc)).not.toContain('SECRET-SITE');
    expect(JSON.stringify(adHoc.insights)).toContain('withheld');
  });

  it('still shows the insights of a chart over no sensitive field', async () => {
    const { adHoc } = await inspect(false);
    expect(JSON.stringify(adHoc.insights)).not.toContain('withheld');
  });
});

describe('a record view’s element fields and summaries are masked', () => {
  it('reads an element field by its path under its array', () => {
    const elementFields: FieldDefinition[] = [
      {
        name: 'items',
        label: 'Items',
        kind: 'string',
        elements: [
          {
            name: 'cost',
            label: 'Cost',
            kind: 'number',
            sensitivity: { level: 'confidential', comparable: false },
          },
          { name: 'sku', label: 'SKU', kind: 'string' },
        ],
      } as FieldDefinition,
    ];
    const fields = collectDefinitionFields(elementFields);
    expect([...fields.keys()]).toEqual(['items', 'items.cost', 'items.sku']);
    const withholds = withheldPaths({
      ...ordersDefinition(),
      fields: elementFields,
    });
    const out = redactObjectFields(
      { items: [{ sku: 'a', cost: 424242 }] },
      withholds,
    );
    expect(out).toEqual({ items: [{ sku: 'a', cost: REDACTED_VALUE }] });
  });

  it('withholds a duplicate path whether the sensitive declaration comes first or last', () => {
    const confidential: FieldDefinition = {
      name: 'cost',
      label: 'Cost',
      kind: 'number',
      sensitivity: { level: 'confidential', comparable: false },
    };
    const plain: FieldDefinition = {
      name: 'cost',
      label: 'Cost',
      kind: 'number',
    };
    const firstSensitive = {
      ...ordersDefinition(),
      fields: [confidential, plain],
    };
    const lastSensitive = {
      ...ordersDefinition(),
      fields: [plain, confidential],
    };
    expect(isWithheldIn(firstSensitive, plain)).toBe(true);
    expect(withheldPaths(firstSensitive)('cost')).toBe(true);
    expect(isWithheldIn(lastSensitive, plain)).toBe(true);
    expect(withheldPaths(lastSensitive)('cost')).toBe(true);
  });

  it('masks the summary of a sensitive field in view_inspect', async () => {
    const base = ordersDefinition();
    const engine = new ViewEngine({
      resources: [
        {
          definition: {
            ...base,
            fields: base.fields.map(field =>
              field.name === 'amount'
                ? {
                    ...field,
                    sensitivity: { level: 'confidential', comparable: false },
                  }
                : field,
            ),
            views: [
              {
                id: 'all',
                title: 'All',
                config: recordConfig({
                  summaries: [
                    { field: 'amount', function: AggregationFunction.SUM },
                  ],
                }),
              },
            ],
          },
          source: memorySource([
            { id: 'o1', status: 'NEW', amount: 777001 },
            { id: 'o2', status: 'NEW', amount: 1 },
          ]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), {
      signal: new AbortController().signal,
    });
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const inspect = createViewEngineTools({ registry }).find(
      t => t.name === 'view_inspect',
    )!;
    const out = (await inspect.execute(
      { targetId: 'rec' },
      { signal: new AbortController().signal },
    )) as ToolJsonObject;
    const text = JSON.stringify(out);
    expect(text).toContain('"field":"amount"');
    expect(text).not.toContain('777002');
    expect(text).not.toContain('777001');
  });
});

describe('the record redactor’s bounds', () => {
  it('masks inside an array of arrays and keeps an absent value as null', () => {
    const out = redactObjectFields(
      { grid: [[{ password: 'pw-9', ok: 1 }]], gone: undefined },
      isSensitiveFieldName,
    );
    expect(out).toEqual({
      grid: [[{ password: REDACTED_VALUE, ok: 1 }]],
      gone: null,
    });
  });

  it('stops at its depth bound, still masking a secret found before it', () => {
    let deep: Record<string, unknown> = { leaf: 'x' };
    for (let i = 0; i < 40; i += 1) deep = { next: deep };
    const out = JSON.stringify(
      redactObjectFields({ secret: 'pw-0', deep }, isSensitiveFieldName),
    );
    expect(out).toContain('[depth_limit]');
    expect(out).not.toContain('pw-0');
  });
});

describe('a kanban over a sensitive lane field shows no lane', () => {
  const withholdsStatus = (path: string) => path === 'status';

  it.each([
    ['status', true],
    ['warehouse', false],
    [undefined, false],
  ])('lane field %s is sensitive: %s', (laneField, sensitive) => {
    expect(laneIsSensitive(laneField, withholdsStatus)).toBe(sensitive);
  });
});

describe('the tools lay out no kanban by a field sensitive by its name', () => {
  async function surface(
    layout: 'table' | 'kanban',
    rows: readonly Record<string, unknown>[] = [
      { id: 'o1', secretTier: 'NEW', amount: 1 },
      { id: 'o2', secretTier: 'PAID', amount: 2 },
    ],
  ) {
    const base = ordersDefinition();
    const engine = new ViewEngine({
      resources: [
        {
          definition: {
            ...base,
            record: {
              rowKey: 'id',
              paging: 'paged',
              layouts: ['table', 'kanban'],
            },
            // Sensitive by its name only: admitted as a lane field, so
            // the tools' own wall is what holds.
            fields: [
              ...base.fields,
              {
                name: 'secretTier',
                label: 'Tier',
                kind: 'enum' as const,
                options: [
                  { value: 'NEW', label: 'NEW' },
                  { value: 'PAID', label: 'PAID' },
                ],
              },
            ],
            views: [
              {
                id: 'all',
                title: 'All',
                config: recordConfig({
                  layout,
                  kanban: { lane: 'secretTier' },
                }),
              },
            ],
          },
          source: memorySource([...rows]),
        },
      ],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(runtime, () => runtime.apply(), {
      signal: new AbortController().signal,
    });
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const tools = createViewEngineTools({
      registry,
      profile: 'full',
      actionPolicy: { enabled: true, allowedActions: ['note'] },
      onExportCsv: () => true,
    });
    const run = async (name: string, args: ToolJsonObject) =>
      (await tools
        .find(t => t.name === name)!
        .execute(args, {
          signal: new AbortController().signal,
        })) as ToolJsonObject;
    const precheck = async (name: string, args: ToolJsonObject) =>
      tools.find(t => t.name === name)!.precheck!(args);
    return { run, precheck };
  }

  it.each([
    [{ kanban: { laneField: 'secretTier' } }],
    [{ kanban: { loadMoreLaneId: '"NEW"' } }],
  ])('view_query refuses %j', async record => {
    const { run } = await surface('kanban');
    const out = await run('view_query', { targetId: 'rec', record });
    expect(out.code).toBe('forbidden');
  });

  it('view_inspect shows no row of a sensitive kanban, and leaves a table of the same field alone', async () => {
    const data = [
      { id: 'a', secretTier: 'PAID', amount: 1 },
      { id: 'b', secretTier: 'NEW', amount: 2 },
    ];
    const kanban = await surface('kanban', data);
    const shown = await kanban.run('view_inspect', {
      targetId: 'rec',
      include: ['data'],
    });
    expect(JSON.stringify(shown)).not.toMatch(/"key":"[ab]"/);
    const table = await surface('table', data);
    const listed = await table.run('view_inspect', {
      targetId: 'rec',
      include: ['data'],
    });
    expect(JSON.stringify(listed)).toMatch(/"key":"a"/);
    expect(JSON.stringify(listed)).toMatch(/"key":"b"/);
  });

  it('view_query refuses to make a table a kanban whose default lane is sensitive', async () => {
    const { run } = await surface('table');
    const out = await run('view_query', {
      targetId: 'rec',
      record: { layout: 'kanban' },
    });
    expect(out.code).toBe('forbidden');
  });

  it('takes no selection, detail or action on a sensitive kanban', async () => {
    const { run, precheck } = await surface('kanban');
    const selected = await run('view_query', {
      targetId: 'rec',
      record: { selection: { mode: 'replace', keys: ['o1', 'o2'] } },
    });
    expect(selected.code).toBe('forbidden');
    const decision = await precheck('view_run_action', {
      targetId: 'rec',
      actionId: 'note',
      place: 'row',
      rowKeys: ['o1'],
    });
    expect(decision).toEqual(expect.objectContaining({ allowed: false }));
    expect(JSON.stringify(decision)).toContain('sensitive lane');
    const inspected = await run('view_inspect', { targetId: 'rec' });
    expect(JSON.stringify(inspected)).toContain('"selection":{"count":0');
  });

  it('opens no headless ad-hoc kanban over a sensitive lane field', async () => {
    const { run } = await surface('table');
    const out = await run('view_explore', {
      targetId: 'rec',
      action: 'open_ad_hoc',
      targetDefinitionId: 'orders',
      adHoc: {
        kind: 'record',
        config: { kind: 'record', layout: 'kanban', pageSize: 1 },
        showInWorkbench: false,
      },
    });
    expect(out.code).toBe('forbidden');
  });

  it('view_export asks to export no row of a sensitive kanban', async () => {
    const { precheck } = await surface('kanban');
    const decision = await precheck('view_export', { targetId: 'rec' });
    expect(decision).toEqual(expect.objectContaining({ allowed: false }));
  });

  it('view_explore exports no row of a sensitive kanban', async () => {
    const { run } = await surface('kanban');
    const out = await run('view_explore', {
      targetId: 'rec',
      action: 'export_csv',
      export: { scope: 'selected' },
    });
    expect(out.code).toBe('forbidden');
  });

  it('view_inspect shows no lane of a sensitive lane field', async () => {
    const { run } = await surface('kanban');
    const out = await run('view_inspect', { targetId: 'rec' });
    const found = JSON.stringify(out).match(/"kanban":(\{[^}]*\})/);
    expect(found?.[1]).toContain('lanes and rows are not shown');
    expect(found?.[1]).toContain('"lanes":[]');
    // A kanban's paging tells whether a lane has more: none shown.
    expect(JSON.stringify(out)).toContain('"paging":null');
  });
});

describe('the redactor’s depth bound and a field’s whole-path pattern', () => {
  it('keeps a leaf at the bound and stops at a deeper object', () => {
    let leafDeep: Record<string, unknown> = { leaf: 'kept' };
    for (let i = 0; i < 23; i += 1) leafDeep = { n: leafDeep };
    expect(
      JSON.stringify(redactObjectFields(leafDeep, isSensitiveFieldName)),
    ).toContain('"leaf":"kept"');
  });
});
