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
import { describe, expect, it } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { GROUPS_HIDDEN } from '../../src/core/groupsHidden.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  analysisConfig,
  ordersDefinition,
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

/** The tools over the orders of a source that hides small groups, or not. */
function toolsOver(
  hidesGroups: boolean,
  warehouse: Partial<FieldDefinition> = {},
) {
  const engine = new ViewEngine({
    environment: testEnvironment().environment,
    resources: [
      {
        definition: definition(warehouse),
        source: testSource(describing(hidesGroups)),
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
});
