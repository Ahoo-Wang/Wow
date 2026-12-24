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
import {
  MemoryViewStore,
  ViewEngine,
  actions,
  type DataViewDefinition,
  type RecordViewConfig,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { buildActionPlan } from '../../src/view/actionPlan.js';
import { createViewToolRegistry } from '../../src/view/index.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import type {
  RecordDetailBridge,
  WorkbenchActionDescriptor,
  WorkbenchActionProvider,
} from '../../src/view/types.js';
import { ordersDefinition, recordConfig } from '../fixtures.js';

const NOW = new Date('2026-06-01T00:00:00Z');

async function createRecordFixture(options?: {
  rows?: ReadonlyArray<Record<string, unknown>>;
  config?: RecordViewConfig;
  kanban?: boolean;
}) {
  const rows = options?.rows ?? [
    { id: 'r1', warehouse: 'CN', status: 'NEW', amount: 100 },
    { id: 'r2', warehouse: 'US', status: 'PAID', amount: 200 },
    { id: 303, warehouse: 'EU', status: 'NEW', amount: 300 },
  ];
  const baseDef = ordersDefinition();
  const def: DataViewDefinition = options?.kanban
    ? {
        ...baseDef,
        fields: baseDef.fields.map(field =>
          field.name === 'status'
            ? {
                ...field,
                kind: 'enum' as const,
                options: [
                  { value: 'NEW', label: 'New' },
                  { value: 'PAID', label: 'Paid' },
                ],
              }
            : field,
        ),
        record: {
          ...baseDef.record!,
          layouts: ['table', 'card', 'kanban'],
        },
        views: [
          {
            id: 'all',
            title: 'All Orders',
            config: options.config ?? recordConfig(),
          },
        ],
      }
    : options?.config
      ? {
          ...baseDef,
          views: [
            {
              id: 'all',
              title: 'All Orders',
              config: options.config,
            },
          ],
        }
      : baseDef;

  const engine = new ViewEngine({
    resources: [{ definition: def, source: memorySource(rows) }],
    store: new MemoryViewStore(),
  });
  const rt = await engine.open('system:orders:all');
  if (rt.kind !== 'record') throw new Error('expected record runtime');
  await waitForRuntimeQueryOutcome(rt, () => rt.apply(), {
    signal: new AbortController().signal,
  });
  return { engine, rt };
}

describe('buildActionPlan coverage', () => {
  it('enforces policy.enabled and surface resolution errors', async () => {
    const registry = createViewToolRegistry();

    // 1. Policy disabled -> forbidden
    const disabled = buildActionPlan(
      {
        registry,
        policy: { enabled: false, allowedActions: ['approve'] },
      },
      { actionId: 'approve' },
      NOW,
    );
    expect(disabled).toMatchObject({
      ok: false,
      code: 'forbidden',
      message: 'Record action execution is disabled by actionPolicy.',
      hint: expect.any(String),
    });

    // 2. Surface missing -> not_found with error message from resolveSurfaceOrError
    const noSurface = buildActionPlan(
      {
        registry,
        policy: { enabled: true, allowedActions: ['approve'] },
      },
      { actionId: 'approve', targetId: 'missing-surface' },
      NOW,
    );
    expect(noSurface.ok).toBe(false);
    if (!noSurface.ok) {
      expect(noSurface.code).toBe('not_found');
      expect(noSurface.message.length).toBeGreaterThan(0);
    }
  });

  it('infers place from explicitKeys, selection, detail.openKey, and global, and parses invalid place and numeric rowKeys', async () => {
    const { engine, rt } = await createRecordFixture();
    const registry = createViewToolRegistry();

    const makeDesc = (
      overrides: Partial<WorkbenchActionDescriptor>,
    ): WorkbenchActionDescriptor => ({
      id: 'act',
      label: 'Action',
      place: 'row',
      tone: 'default',
      available: true,
      disabledReason: null,
      asksFirst: false,
      hasForm: false,
      ...overrides,
    });

    let openKey: string | number | null = 'detail-only-99';
    let detailRecord: Record<string, unknown> | null = {
      id: 'detail-only-99',
      warehouse: 'JP',
      status: 'NEW',
      amount: 999,
    };

    const detail: RecordDetailBridge = {
      get openKey() {
        return openKey;
      },
      status: 'success',
      get record() {
        return detailRecord;
      },
      open: () => {},
      close: () => {},
    };

    const actionProvider: WorkbenchActionProvider = {
      listGlobalActions: () => [
        makeDesc({ id: 'syncAll', label: 'Sync All', place: 'global' }),
      ],
      listBulkActions: () => [
        makeDesc({ id: 'batchShip', label: 'Batch Ship', place: 'bulk' }),
        makeDesc({
          id: 'bulkDisabledNoReason',
          label: 'Disabled Bulk',
          place: 'bulk',
          available: false,
          disabledReason: null,
        }),
      ],
      listRowActions: () => [
        makeDesc({ id: 'inspectOne', label: 'Inspect One', place: 'row' }),
      ],
    };

    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-infer',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      detail,
      actionProvider,
    });

    const deps = {
      registry,
      policy: {
        enabled: true,
        allowedActions: [
          'syncAll',
          'batchShip',
          'bulkDisabledNoReason',
          'inspectOne',
          'unknownGlobal',
        ],
      },
    };

    // 1. Invalid place string returns invalid_arguments with clear hint; omitted place infers 'bulk' from 2 keys
    const invalidPlaceRes = buildActionPlan(
      deps,
      {
        actionId: 'batchShip',
        place: 'invalid_place',
        rowKeys: ['r1', 303],
      },
      NOW,
    );
    expect(invalidPlaceRes).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      hint: expect.stringContaining('"bulk"'),
    });

    const bulkFromExplicit = buildActionPlan(
      deps,
      {
        actionId: 'batchShip',
        // batchShip declares no movesField: it takes no moveToLane.
        rowKeys: ['r1', 303],
      },
      NOW,
    );
    expect(bulkFromExplicit.ok).toBe(true);
    if (bulkFromExplicit.ok) {
      expect(bulkFromExplicit.plan.place).toBe('bulk');
      expect(bulkFromExplicit.plan.resolvedRowKeys).toEqual(['r1', 303]);
      // Detail record not in table rows was merged into rowByKey
      expect(bulkFromExplicit.plan.rowByKey.has('detail-only-99')).toBe(true);
    }

    // 2. Single explicit numeric key -> inferred 'row'
    const rowFromExplicit = buildActionPlan(
      deps,
      { actionId: 'inspectOne', rowKeys: [303] },
      NOW,
    );
    expect(rowFromExplicit.ok).toBe(true);
    if (rowFromExplicit.ok) {
      expect(rowFromExplicit.plan.place).toBe('row');
      expect(rowFromExplicit.plan.resolvedRowKeys).toEqual([303]);
    }

    // 3. Provider descriptor disabled with disabledReason: null -> default message
    const bulkDisabled = buildActionPlan(
      deps,
      { actionId: 'bulkDisabledNoReason', rowKeys: ['r1', 'r2'] },
      NOW,
    );
    expect(bulkDisabled).toMatchObject({
      ok: false,
      code: 'disabled',
      message: 'Action "bulkDisabledNoReason" is currently unavailable.',
      hint: expect.any(String),
    });

    // 4. A rowKey that is NOT loaded -> refused before any action is looked up
    const rowNotLoaded = buildActionPlan(
      deps,
      { actionId: 'inspectOne', place: 'row', rowKeys: ['missing-key'] },
      NOW,
    );
    expect(rowNotLoaded).toMatchObject({
      ok: false,
      code: 'not_found',
      message: 'Row(s) "missing-key" are not currently loaded on screen.',
      hint: expect.any(String),
    });

    // 5. No explicitKeys, selection non-empty -> inferred 'bulk'
    rt.select(['r1']);
    const bulkFromSelection = buildActionPlan(
      deps,
      { actionId: 'batchShip' },
      NOW,
    );
    expect(bulkFromSelection.ok).toBe(true);
    if (bulkFromSelection.ok) {
      expect(bulkFromSelection.plan.place).toBe('bulk');
      expect(bulkFromSelection.plan.resolvedRowKeys).toEqual(['r1']);
    }
    rt.select([]);

    // 6. No explicitKeys, no selection, detail.openKey present -> inferred 'detail'
    //    Also test when detail.openKey is ALREADY in rows (does not overwrite existing entry)
    const detailFromOpenKey = buildActionPlan(
      deps,
      { actionId: 'inspectOne' },
      NOW,
    );
    expect(detailFromOpenKey.ok).toBe(true);
    if (detailFromOpenKey.ok) {
      expect(detailFromOpenKey.plan.place).toBe('detail');
      expect(detailFromOpenKey.plan.resolvedRowKeys).toEqual([
        'detail-only-99',
      ]);
    }

    openKey = 'r1';
    detailRecord = { id: 'r1', warehouse: 'CN', status: 'NEW', amount: 100 };
    const detailExistingRow = buildActionPlan(
      deps,
      { actionId: 'inspectOne' },
      NOW,
    );
    expect(detailExistingRow.ok).toBe(true);
    if (detailExistingRow.ok) {
      expect(detailExistingRow.plan.resolvedRowKeys).toEqual(['r1']);
    }

    // 7. No explicitKeys, no selection, no detail.openKey -> inferred 'global'
    openKey = null;
    detailRecord = null;
    const globalInferred = buildActionPlan(deps, { actionId: 'syncAll' }, NOW);
    expect(globalInferred.ok).toBe(true);
    if (globalInferred.ok) {
      expect(globalInferred.plan.place).toBe('global');
      expect(globalInferred.plan.resolvedRowKeys).toEqual([]);
    }

    // 8. Global action not found in provider -> declaredPlace is null -> not_found at place "global"
    const globalNotFound = buildActionPlan(
      deps,
      { actionId: 'unknownGlobal' },
      NOW,
    );
    expect(globalNotFound).toMatchObject({
      ok: false,
      code: 'not_found',
      message: 'Action "unknownGlobal" was not found at place "global".',
      hint: expect.any(String),
    });

    // 9. Explicit place='detail' when detail.openKey is null and no rowKeys -> invalid_arguments
    const detailWithoutKey = buildActionPlan(
      deps,
      { actionId: 'inspectOne', place: 'detail' },
      NOW,
    );
    expect(detailWithoutKey).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      message:
        'Action "inspectOne" at place "detail" requires at least one target rowKey.',
      hint: expect.any(String),
    });

    // 10. Record runtime with no loaded result yet (result: null) still plans global actions with empty rowByKey
    const snap = rt.getSnapshot();
    const emptyResultSpy = vi
      .spyOn(rt, 'getSnapshot')
      .mockReturnValue({ ...snap, result: null });
    const globalBeforeLoad = buildActionPlan(
      deps,
      { actionId: 'syncAll' },
      NOW,
    );
    emptyResultSpy.mockRestore();
    expect(globalBeforeLoad.ok).toBe(true);
    if (globalBeforeLoad.ok) {
      expect(globalBeforeLoad.plan.place).toBe('global');
      expect(globalBeforeLoad.plan.rowByKey.size).toBe(0);
    }
  });

  it('collects rows from kanban lanes including deduplicating keys already in rows', async () => {
    const kanbanCfg: RecordViewConfig = {
      ...recordConfig(),
      layout: 'kanban',
      kanban: {
        lane: 'status',
      },
    };
    const { engine, rt } = await createRecordFixture({
      config: kanbanCfg,
      kanban: true,
    });

    // Verify kanban lanes are present; also inject a duplicate row in rows so both `!map.has` and `map.has` branches run
    const snap = rt.getSnapshot();
    expect(snap.result?.data?.kind).toBe('record');
    if (snap.result?.data?.kind === 'record') {
      const lanes = snap.result.data.view.lanes ?? [];
      expect(lanes.length).toBeGreaterThan(0);
      const firstLaneRow = lanes.flatMap(lane => lane.rows)[0];
      expect(firstLaneRow).toBeDefined();
      vi.spyOn(rt, 'getSnapshot').mockReturnValue({
        ...snap,
        result: {
          ...snap.result,
          data: {
            ...snap.result.data,
            view: {
              ...snap.result.data.view,
              rows: firstLaneRow ? [firstLaneRow] : [],
            },
          },
        },
      });
    }

    const declaredActions = actions([
      {
        id: 'moveOrder',
        label: 'Move Order',
        moves: 'status',
        run: () => Promise.resolve(),
      },
    ]);

    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'kanban-rec',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions,
    });

    const outcome = buildActionPlan(
      {
        registry,
        policy: { enabled: true, allowedActions: ['moveOrder'] },
      },
      {
        actionId: 'moveOrder',
        place: 'row',
        rowKeys: ['r2'],
        moveToLane: 'NEW',
      },
      NOW,
    );
    expect(outcome.ok).toBe(true);
    if (outcome.ok) {
      expect(outcome.plan.rowByKey.has('r1')).toBe(true);
      expect(outcome.plan.rowByKey.has('r2')).toBe(true);
      expect(outcome.plan.moveToLane).toBe('NEW');
    }
  });

  it('refuses malformed rowKeys instead of falling back to selection', async () => {
    const { engine, rt } = await createRecordFixture();
    const runSpy = vi.fn(() => Promise.resolve());
    const declaredActions = actions([
      {
        id: 'approve',
        label: 'Approve',
        run: runSpy,
      },
    ]);
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-strict',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions,
    });
    const deps = {
      registry,
      policy: { enabled: true, allowedActions: ['approve'] },
    };

    // Three rows are selected on screen throughout every check below.
    rt.select(['r1', 'r2', 303]);

    // 1. rowKeys given as a string instead of a list -> refused, never falls back to selection.
    const textKeys = buildActionPlan(
      deps,
      { actionId: 'approve', rowKeys: 'r1' },
      NOW,
    );
    expect(textKeys).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      message: expect.stringContaining('"r1"'),
    });

    // 2. rowKeys containing an object entry -> refused, naming the bad entry.
    const objectEntry = buildActionPlan(
      deps,
      { actionId: 'approve', rowKeys: ['r1', { id: 'r2' }] },
      NOW,
    );
    expect(objectEntry).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      message: expect.stringContaining('{"id":"r2"}'),
    });

    // 3. rowKeys containing null or non-finite number -> refused, naming the entry.
    const nullEntry = buildActionPlan(
      deps,
      { actionId: 'approve', rowKeys: ['r1', 303, null] },
      NOW,
    );
    expect(nullEntry).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      message: expect.stringContaining('null'),
    });

    const nanEntry = buildActionPlan(
      deps,
      { actionId: 'approve', rowKeys: [Number.NaN] },
      NOW,
    );
    expect(nanEntry).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      message: expect.stringContaining('NaN'),
    });

    // 4. Top-level rowKeys: null still means "not given" and uses the selection.
    const topLevelNull = buildActionPlan(
      deps,
      { actionId: 'approve', rowKeys: null },
      NOW,
    );
    expect(topLevelNull.ok).toBe(true);
    if (topLevelNull.ok) {
      expect(topLevelNull.plan.place).toBe('bulk');
      expect(topLevelNull.plan.resolvedRowKeys).toEqual(['r1', 'r2', 303]);
    }

    expect(runSpy).not.toHaveBeenCalled();
  });

  it('refuses more than one rowKey for place "row" or "detail" with a hint to use "bulk"', async () => {
    const { engine, rt } = await createRecordFixture();
    const declaredActions = actions([
      {
        id: 'approve',
        label: 'Approve',
        run: () => Promise.resolve(),
      },
    ]);
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-single-place',
      surfaceRole: 'workbench',
      engine,
      runtime: rt,
      declaredActions,
    });
    const deps = {
      registry,
      policy: { enabled: true, allowedActions: ['approve'] },
    };

    rt.select(['r1', 'r2', 303]);

    // 1. More than one key with place: "row" -> refused with hint to use "bulk".
    const multiRow = buildActionPlan(
      deps,
      { actionId: 'approve', place: 'row', rowKeys: ['r1', 'r2'] },
      NOW,
    );
    expect(multiRow).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      hint: expect.stringContaining('"bulk"'),
    });

    // 2. More than one key with place: "detail" -> refused with hint to use "bulk".
    const multiDetail = buildActionPlan(
      deps,
      { actionId: 'approve', place: 'detail', rowKeys: ['r1', 'r2'] },
      NOW,
    );
    expect(multiDetail).toMatchObject({
      ok: false,
      code: 'invalid_arguments',
      hint: expect.stringContaining('"bulk"'),
    });
  });
});
