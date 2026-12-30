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
 * A source may leave the groups of few records out of its answers. Whatever
 * tool hands such an answer to the assistant says so, or it would tell of a
 * missing group as one without records (#10806). A board's panels are in
 * `partialPanels.test.ts`.
 */

import {
  MemoryViewStore,
  ViewEngine,
  type DataViewDefinition,
  type FieldDefinition,
} from '@ahoo-wang/wow-view-engine';
import { definitionInForce } from '@ahoo-wang/wow-view-engine/spi';
import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { GROUPS_HIDDEN } from '../../src/core/groupsHidden.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  analysisConfig,
  dashboardConfig,
  ordersDefinition,
  overviewDefinition,
  recordConfig,
  testEnvironment,
  testSource,
} from '../fixtures.js';
import { describing } from './hidingFixture.js';

/** A warehouse that is an id, whose name is asked for elsewhere. */
const REFERENCE = { kind: 'reference', remote: 'warehouses' } as const;

/** The orders, seen by warehouse. */
function definition(warehouse: Partial<FieldDefinition>): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: base.fields.map(field =>
      field.name === 'warehouse' ? { ...field, ...warehouse } : field,
    ),
    views: [
      { id: 'by-warehouse', title: 'By warehouse', config: analysisConfig() },
    ],
  };
}

/** A board of that view, with a filter wired to its warehouse. */
const BOARD = dashboardConfig({
  fields: [{ name: 'where', label: 'Where', kind: 'string' }],
  panels: [
    {
      id: 'p1',
      kind: 'view',
      instanceId: 'system:orders:by-warehouse',
      bindings: [{ dashboardField: 'where', panelField: 'warehouse' }],
      layout: { x: 0, y: 0, w: 8, h: 4 },
    },
  ],
});

/** The tools over the orders of a source that hides small groups, or not. */
function toolsOver(
  hidesGroups: boolean,
  warehouse: Partial<FieldDefinition> = {},
) {
  const clock = testEnvironment();
  const source = testSource(describing(hidesGroups));
  const engine = new ViewEngine({
    environment: clock.environment,
    resources: [
      { definition: definition(warehouse), source },
      {
        definition: overviewDefinition({
          views: [{ id: 'main', title: 'Main', config: BOARD }],
        }),
      },
    ],
    store: new MemoryViewStore(),
    optionSource: () => ({
      search: () => Promise.resolve({ items: [], nextCursor: null }),
      resolve: () => Promise.reject(new Error('names are down')),
    }),
  });
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  const tools = createViewEngineTools({ registry, profile: 'full' });
  return {
    async call(name: string, args: ToolJsonObject = {}) {
      return (await tools
        .find(tool => tool.name === name)!
        .execute(args, {
          signal: new AbortController().signal,
        })) as ToolJsonObject;
    },
    /** Opens the view and waits for its answer. */
    async open() {
      const runtime = await engine.open('system:orders:by-warehouse');
      if (runtime.kind !== 'analysis') throw new Error('expected an analysis');
      registry.registerSurface({
        kind: 'analysis',
        targetId: 'it',
        surfaceRole: 'workbench',
        engine,
        runtime,
      });
      runtime.apply();
      await expect
        .poll(() => runtime.getSnapshot().query.status)
        .toBe('success');
      return runtime;
    },
    /** Opens the board and waits for the answer of its panel. */
    async openBoard() {
      const runtime = await engine.open('system:overview:main');
      if (runtime.kind !== 'dashboard') throw new Error('expected a board');
      registry.registerSurface({
        kind: 'dashboard',
        targetId: 'board',
        surfaceRole: 'workbench',
        engine,
        runtime,
      });
      await expect
        .poll(() => runtime.panelRuntime('p1')?.getSnapshot().query.status)
        .toBe('success');
      return runtime;
    },
    /** Makes a view of records that is saved nowhere. */
    create() {
      const runtime = engine.create('orders', {
        title: 'New',
        audience: 'personal',
        config: recordConfig(),
      });
      registry.registerSurface({
        kind: 'record',
        targetId: 'new',
        surfaceRole: 'workbench',
        engine,
        runtime,
      });
      return runtime;
    },
    /** The page comes back once the source says otherwise, and reads it. */
    async redescribed(hides: boolean, records = true) {
      Object.assign(source, describing(hides, 2, records));
      clock.advance(5 * 60 * 1000);
      clock.setVisible(false);
      clock.setVisible(true);
      await expect
        .poll(() => {
          const now = definitionInForce(engine, 'orders');
          return now?.kind === 'data' && now.analysis?.hidesGroups === true;
        })
        .toBe(hides);
    },
  };
}

const warned = (out: ToolJsonObject) =>
  ((out.warnings ?? []) as readonly string[]).includes(GROUPS_HIDDEN);

describe.each([
  ['a source that hides small groups', true],
  ['a source that gives every group', false],
])('%s', (_name, hides) => {
  it('is told as such by view_inspect', async () => {
    const { call, open } = toolsOver(hides);
    await open();
    const out = await call('view_inspect');
    expect(out).toMatchObject({
      capability: { hidesGroups: hides },
      result: { rowCount: 1, hidesGroups: hides },
    });
    expect(warned(out)).toBe(hides);
  });

  it('is told as such where the rows are not asked for', async () => {
    const { call, open } = toolsOver(hides);
    await open();
    const out = await call('view_inspect', { include: ['insights'] });
    expect(out).not.toHaveProperty('result');
    expect(warned(out)).toBe(hides);
  });

  it('is told as such by the preview of an export', async () => {
    const { call, open } = toolsOver(hides);
    await open();
    const out = await call('view_explore', { action: 'export_csv' });
    expect(out).toMatchObject({ ok: true, rowCount: 1 });
    expect(warned(out)).toBe(hides);
  });

  it('is told as such in the catalog', async () => {
    const { call } = toolsOver(hides);
    expect(
      await call('catalog_discover', {
        action: 'view_schema',
        definitionId: 'orders',
      }),
    ).toMatchObject({ analysis: { hidesGroups: hides } });
  });

  it('is told as such by an answer computed beside the page', async () => {
    const { call } = toolsOver(hides, REFERENCE);
    const asked = (resolveLabels: boolean) =>
      call('view_explore', {
        action: 'open_ad_hoc',
        targetDefinitionId: 'orders',
        resolveLabels,
        adHoc: {
          kind: 'analysis',
          config: analysisConfig() as unknown as ToolJsonObject,
          showInWorkbench: false,
        },
      });
    const out = await asked(false);
    expect(out).toMatchObject({ ok: true, rowCount: 1 });
    expect(out.hidesGroups).toBe(hides ? true : undefined);
    // The source says nothing of how fresh its groups are.
    const issues = 'Analysis result reported 1 issue(s) (see resultIssues).';
    expect(out.warnings).toEqual([...(hides ? [GROUPS_HIDDEN] : []), issues]);
    // Beside what else there is to say of the answer.
    expect((await asked(true)).warnings).toEqual([
      ...(hides ? [GROUPS_HIDDEN] : []),
      issues,
      expect.stringContaining('names are down'),
    ]);
  });

  it('is told as such by field_lookup_values value candidates', async () => {
    const { call, open } = toolsOver(hides);
    await open();
    const out = await call('field_lookup_values', {
      field: 'warehouse',
      mode: 'value_candidates',
    });
    expect(out).toMatchObject({
      ok: true,
      mode: 'value_candidates',
      complete: !hides,
    });
    expect(out.hidesGroups).toBe(hides ? true : undefined);
    expect(warned(out)).toBe(hides);
  });

  it('is told as such by field_lookup_values of a board filter', async () => {
    const { call, openBoard } = toolsOver(hides);
    await openBoard();
    const out = await call('field_lookup_values', {
      source: 'dashboard_filter',
      field: 'where',
      mode: 'value_candidates',
    });
    expect(out).toMatchObject({
      ok: true,
      source: 'dashboard_filter',
      mode: 'value_candidates',
      complete: !hides,
    });
    expect(out.hidesGroups).toBe(hides ? true : undefined);
    expect(warned(out)).toBe(hides);
  });

  it('is told as such where a source of values the host wrote calls its list whole', async () => {
    const { call, open, openBoard } = toolsOver(hides);
    for (const [runtime, asked] of [
      [await open(), { targetId: 'it', field: 'warehouse' }],
      [
        await openBoard(),
        { targetId: 'board', source: 'dashboard_filter', field: 'where' },
      ],
    ] as const) {
      runtime.valueCandidates = field => ({
        field,
        search: () =>
          Promise.resolve({
            values: [
              { value: 'CN', count: 9 },
              { value: 'EU', count: 7 },
            ],
            complete: true,
          }),
      });
      const lookup = (limit: number) =>
        call('field_lookup_values', {
          ...asked,
          mode: 'value_candidates',
          limit,
        });
      const whole = await lookup(20);
      expect(whole).toMatchObject({ ok: true, complete: !hides });
      expect(whole.hidesGroups).toBe(hides ? true : undefined);
      expect(whole.warnings).toEqual(hides ? [GROUPS_HIDDEN] : undefined);
      // A list cut at the limit is narrowed all the same.
      const cut = await lookup(1);
      expect(cut).toMatchObject({ ok: true, complete: false });
      expect(cut.warnings).toEqual([
        ...(hides ? [GROUPS_HIDDEN] : []),
        expect.stringContaining('narrower query'),
      ]);
    }
  });
});

it('is told by field_lookup_values of a board filter whose source says so once the board is open', async () => {
  const { call, openBoard, redescribed } = toolsOver(false);
  const runtime = await openBoard();
  const lookup = () =>
    call('field_lookup_values', {
      source: 'dashboard_filter',
      field: 'where',
      mode: 'value_candidates',
    });
  const before = await lookup();
  expect(before).toMatchObject({ ok: true, complete: true });
  expect(before).not.toHaveProperty('hidesGroups');

  await redescribed(true);

  const after = await lookup();
  expect(after).toMatchObject({ ok: true, complete: false, hidesGroups: true });
  expect(after.warnings).toEqual([GROUPS_HIDDEN]);
  // Also where the board's own list would not say so.
  runtime.valueCandidates = field => ({
    field,
    search: () =>
      Promise.resolve({ values: [{ value: 'CN', count: 9 }], complete: true }),
  });
  const whole = await lookup();
  expect(whole).toMatchObject({ ok: true, complete: false, hidesGroups: true });
  expect(whole.warnings).toEqual([GROUPS_HIDDEN]);
});

it('is told by field_lookup_values of an open view whose source hides small groups and its records since', async () => {
  const { call, create, redescribed } = toolsOver(false);
  const runtime = create();
  const declared = runtime.definition;
  const lookup = () =>
    call('field_lookup_values', {
      targetId: 'new',
      field: 'warehouse',
      mode: 'value_candidates',
    });
  const before = await lookup();
  expect(before).toMatchObject({ ok: true, complete: true });
  expect(before).not.toHaveProperty('hidesGroups');

  // The orders declare a record view, so the definition is refused whole.
  await redescribed(true, false);
  expect(runtime.getSnapshot().issues.map(({ code }) => code)).toContain(
    'view.definition.invalid',
  );

  // The view itself says so, in its definition and in its answers, …
  expect(runtime.definition.analysis?.hidesGroups).toBe(true);
  await expect(
    runtime.valueCandidates('warehouse')!.search(''),
  ).resolves.toMatchObject({ complete: false, hidesGroups: true });
  const after = await lookup();
  expect(after).toMatchObject({ ok: true, complete: false, hidesGroups: true });
  expect(after.warnings).toEqual([GROUPS_HIDDEN]);

  // … and the definition in force does where neither would.
  Object.defineProperty(runtime, 'definition', { value: declared });
  runtime.valueCandidates = field => ({
    field,
    search: () =>
      Promise.resolve({ values: [{ value: 'CN', count: 9 }], complete: true }),
  });
  const stale = await lookup();
  expect(stale).toMatchObject({ ok: true, complete: false, hidesGroups: true });
  expect(stale.warnings).toEqual([GROUPS_HIDDEN]);
});

it('is told by field_lookup_values where only the answer says that groups are hidden', async () => {
  const { call, open } = toolsOver(false);
  const runtime = await open();
  runtime.valueCandidates = field => ({
    field,
    search: () =>
      Promise.resolve({
        values: [{ value: 'CN', count: 9 }],
        complete: false,
        hidesGroups: true,
      }),
  });
  const out = await call('field_lookup_values', {
    field: 'warehouse',
    mode: 'value_candidates',
  });
  expect(out).toMatchObject({ ok: true, complete: false, hidesGroups: true });
  expect(out.warnings).toEqual([GROUPS_HIDDEN]);
});
