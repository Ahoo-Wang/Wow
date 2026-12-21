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

import { describe, expect, it } from 'vitest';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolJsonObject,
} from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewRuntime,
  type DataViewDefinition,
  type FilterTree,
  type RecordViewRuntime,
  type ViewSource,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import { buildNextFilterWithWarnings } from '../../src/view/normalizeConfig.js';
import {
  buildAdHocValidationError,
  topValidationHint,
  validationIssueHint,
} from '../../src/view/normalizeDateValue.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(): ToolCallContext {
  return { signal: new AbortController().signal };
}

function makeOrdersDefWithInitialFilter(): DataViewDefinition {
  const base = ordersDefinition();
  return {
    ...base,
    fields: base.fields.map(field =>
      field.name === 'status'
        ? {
            ...field,
            kind: 'enum' as const,
            options: [
              { value: 'NEW', label: 'New' },
              { value: 'PAID', label: 'Paid' },
              { value: 'SHIPPED', label: 'Shipped' },
            ],
          }
        : field,
    ),
    views: [
      {
        id: 'active',
        title: 'Active orders',
        config: recordConfig({
          filter: {
            op: FilterOperator.AND,
            children: [
              {
                field: 'status',
                operator: FilterOperator.IN,
                value: ['NEW'],
              },
              {
                field: 'warehouse',
                operator: FilterOperator.EQ,
                value: 'CN',
              },
            ],
          },
        }),
      },
      {
        id: 'active-analysis',
        title: 'Active orders by warehouse',
        config: analysisConfig({
          filter: {
            op: FilterOperator.AND,
            children: [
              {
                field: 'status',
                operator: FilterOperator.IN,
                value: ['NEW'],
              },
            ],
          },
        }),
      },
    ],
  };
}

const SAMPLE_ROWS = [
  { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
  { id: 'o2', warehouse: 'CN', status: 'PAID', amount: 250 },
  { id: 'o3', warehouse: 'US', status: 'NEW', amount: 400 },
  { id: 'o4', warehouse: 'US', status: 'PAID', amount: 500 },
  { id: 'o5', warehouse: 'CN', status: 'SHIPPED', amount: 50 },
];

describe('view_query filter merge deduplication and duplicate-in-group hints', () => {
  describe('buildNextFilterWithWarnings', () => {
    it('replaces a single existing same-field leaf in place without mutating input and emits a warning', () => {
      const existingLeaf = Object.freeze({
        field: 'status',
        operator: FilterOperator.IN,
        value: ['NEW'],
      });
      const otherLeaf = Object.freeze({
        field: 'warehouse',
        operator: FilterOperator.EQ,
        value: 'CN',
      });
      const current: FilterTree = Object.freeze({
        op: FilterOperator.AND,
        children: Object.freeze([existingLeaf, otherLeaf]),
      }) as FilterTree;

      const result = buildNextFilterWithWarnings(current, false, {
        mode: 'merge',
        conditions: [
          {
            field: 'status',
            operator: FilterOperator.IN,
            value: ['PAID'],
          },
        ],
      });

      expect(result.filter).toEqual({
        op: FilterOperator.AND,
        children: [
          { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      });
      expect(result.warnings).toEqual([
        'Replaced existing filter condition on field "status" in the current filter group with the new condition.',
      ]);
      // Input tree remained untouched
      expect(current.children[0]).toBe(existingLeaf);
      expect(current.children[1]).toBe(otherLeaf);
    });

    it('replaces multiple distinct existing fields cleanly with a single deduped warning', () => {
      const current: FilterTree = {
        op: FilterOperator.AND,
        children: [
          { field: 'status', operator: FilterOperator.IN, value: ['NEW'] },
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
          { field: 'amount', operator: FilterOperator.GT, value: 10 },
        ],
      };

      const result = buildNextFilterWithWarnings(current, false, {
        mode: 'merge',
        conditions: [
          { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'US' },
          {
            field: 'id',
            operator: FilterOperator.EQ,
            value: 'o4',
          },
        ],
      });

      expect(result.filter).toEqual({
        op: FilterOperator.AND,
        children: [
          { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'US' },
          { field: 'amount', operator: FilterOperator.GT, value: 10 },
          { field: 'id', operator: FilterOperator.EQ, value: 'o4' },
        ],
      });
      expect(result.warnings).toEqual([
        'Replaced existing filter conditions on fields "status", "warehouse" in the current filter group with the new conditions.',
      ]);
    });

    it('handles bound pairs under AND: keeps complementary bounds, replaces conflicting bound(s)', () => {
      // 1. Existing lower bound + incoming upper bound under AND -> kept as valid pair
      const lowerOnly: FilterTree = {
        op: FilterOperator.AND,
        children: [
          { field: 'amount', operator: FilterOperator.GTE, value: 100 },
        ],
      };
      const paired = buildNextFilterWithWarnings(lowerOnly, false, {
        mode: 'merge',
        conditions: [
          { field: 'amount', operator: FilterOperator.LT, value: 500 },
        ],
      });
      expect(paired.filter.children).toHaveLength(2);
      expect(paired.warnings).toEqual([]);

      // 2. Existing pair [GTE 100, LT 500] + incoming GTE 200 -> replaces only GTE 100
      const updatedLower = buildNextFilterWithWarnings(paired.filter, false, {
        mode: 'merge',
        conditions: [
          { field: 'amount', operator: FilterOperator.GTE, value: 200 },
        ],
      });
      expect(updatedLower.filter.children).toEqual([
        { field: 'amount', operator: FilterOperator.GTE, value: 200 },
        { field: 'amount', operator: FilterOperator.LT, value: 500 },
      ]);
      expect(updatedLower.warnings).toEqual([
        'Replaced existing filter condition on field "amount" in the current filter group with the new condition.',
      ]);

      // 3. Existing pair [GTE 200, LT 500] + incoming BETWEEN [0, 1000] -> replaces both bounds with one leaf
      const collapsed = buildNextFilterWithWarnings(
        updatedLower.filter,
        false,
        {
          mode: 'merge',
          conditions: [
            {
              field: 'amount',
              operator: FilterOperator.BETWEEN,
              value: [0, 1000],
            },
          ],
        },
      );
      expect(collapsed.filter.children).toEqual([
        {
          field: 'amount',
          operator: FilterOperator.BETWEEN,
          value: [0, 1000],
        },
      ]);
      expect(collapsed.warnings).toEqual([
        'Replaced existing filter condition on field "amount" in the current filter group with the new condition.',
      ]);
    });

    it('replaces same-field bounds inside an OR group where bound pairs are invalid', () => {
      const orBase: FilterTree = {
        op: FilterOperator.OR,
        children: [
          { field: 'amount', operator: FilterOperator.GTE, value: 100 },
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      };
      const merged = buildNextFilterWithWarnings(orBase, false, {
        mode: 'merge',
        op: FilterOperator.OR,
        conditions: [
          { field: 'amount', operator: FilterOperator.LT, value: 50 },
        ],
      });
      expect(merged.filter).toEqual({
        op: FilterOperator.OR,
        children: [
          { field: 'amount', operator: FilterOperator.LT, value: 50 },
          { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
        ],
      });
      expect(merged.warnings).toEqual([
        'Replaced existing filter condition on field "amount" in the current filter group with the new condition.',
      ]);
    });

    it('preserves EXPRESSION leaves and nested groups without false replacement warnings', () => {
      const exprLeaf = {
        field: 'createdAt',
        operator: FilterOperator.EXPRESSION,
        value: {
          from: 'paidAt',
          comparison: FilterOperator.GT,
          value: 48,
          unit: 'hour',
        },
      };
      const nestedOr = {
        op: FilterOperator.OR,
        children: [
          { field: 'status', operator: FilterOperator.IN, value: ['NEW'] },
        ],
      };
      const base: FilterTree = {
        op: FilterOperator.AND,
        children: [exprLeaf, nestedOr],
      };

      const res = buildNextFilterWithWarnings(base, false, {
        mode: 'merge',
        conditions: [
          {
            field: 'createdAt',
            operator: FilterOperator.BETWEEN,
            value: { type: 'preset', preset: 'thisMonth' },
          },
          {
            field: 'status',
            operator: FilterOperator.IN,
            value: ['PAID'],
          },
          {
            op: FilterOperator.OR,
            children: [
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
            ],
          },
        ],
      });
      expect(res.filter.children).toHaveLength(5);
      expect(res.warnings).toEqual([]);

      // Also when incoming leaf is EXPRESSION alongside existing normal leaf
      const res2 = buildNextFilterWithWarnings(
        {
          op: FilterOperator.AND,
          children: [
            {
              field: 'createdAt',
              operator: FilterOperator.BETWEEN,
              value: { type: 'preset', preset: 'thisMonth' },
            },
          ],
        },
        false,
        {
          mode: 'merge',
          conditions: [exprLeaf],
        },
      );
      expect(res2.filter.children).toHaveLength(2);
      expect(res2.warnings).toEqual([]);
    });
  });

  describe('view_query record and analysis surfaces', () => {
    it('auto-replaces existing same-field filter on record view merge and emits warnings', async () => {
      const def = makeOrdersDefWithInitialFilter();
      const engine = new ViewEngine({
        resources: [{ definition: def, source: memorySource(SAMPLE_ROWS) }],
        store: new MemoryViewStore(),
      });
      const rt = (await engine.open(
        'system:orders:active',
      )) as RecordViewRuntime;
      const registry = createViewToolRegistry();
      registry.registerSurface({
        kind: 'record',
        targetId: 'rec-dedup',
        surfaceRole: 'workbench',
        engine,
        runtime: rt,
      });
      const query = createViewEngineTools({ registry }).find(
        t => t.name === 'view_query',
      )!;

      // Initial active view has status=NEW & warehouse=CN -> 1 row (o1)
      const initial = (await query.execute(
        { targetId: 'rec-dedup', refresh: true },
        callCtx(),
      )) as ToolJsonObject;
      expect(initial.ok).toBe(true);
      expect(initial.rowCount).toBe(1);
      expect(initial.warnings).toBeUndefined();

      // Merging new status=PAID replaces existing status=NEW in place (keeps warehouse=CN) -> 1 row (o2)
      const replacedSingle = (await query.execute(
        {
          targetId: 'rec-dedup',
          filter: {
            mode: 'merge',
            conditions: [
              {
                field: 'status',
                operator: FilterOperator.IN,
                value: ['PAID'],
              },
            ],
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(replacedSingle.ok).toBe(true);
      expect(replacedSingle.filterConditionCount).toBe(2);
      expect(replacedSingle.rowCount).toBe(1);
      expect(replacedSingle.warnings).toEqual([
        'Replaced existing filter condition on field "status" in the current filter group with the new condition.',
      ]);

      // Merging a non-conflicting field appends with no warnings
      const addedOther = (await query.execute(
        {
          targetId: 'rec-dedup',
          filter: {
            mode: 'merge',
            conditions: [
              {
                field: 'amount',
                operator: FilterOperator.GTE,
                value: 200,
              },
            ],
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(addedOther.ok).toBe(true);
      expect(addedOther.filterConditionCount).toBe(3);
      expect(addedOther.rowCount).toBe(1);
      expect(addedOther.warnings).toBeUndefined();

      // Merging multiple existing fields (status + warehouse) replaces both and emits combined warning
      const replacedMulti = (await query.execute(
        {
          targetId: 'rec-dedup',
          filter: {
            mode: 'merge',
            conditions: [
              {
                field: 'status',
                operator: FilterOperator.IN,
                value: ['PAID'],
              },
              {
                field: 'warehouse',
                operator: FilterOperator.EQ,
                value: 'US',
              },
            ],
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(replacedMulti.ok).toBe(true);
      expect(replacedMulti.filterConditionCount).toBe(3);
      expect(replacedMulti.rowCount).toBe(1);
      expect(replacedMulti.warnings).toEqual([
        'Replaced existing filter conditions on fields "status", "warehouse" in the current filter group with the new conditions.',
      ]);

      engine.dispose();
    });

    it('preserves filter replacement warnings alongside query execution error warnings', async () => {
      const def = makeOrdersDefWithInitialFilter();
      const baseSource = memorySource(SAMPLE_ROWS);
      const failingSource: ViewSource = {
        ...baseSource,
        paged: () => Promise.reject(new Error('backend down')),
      };
      const engine = new ViewEngine({
        resources: [{ definition: def, source: failingSource }],
        store: new MemoryViewStore(),
      });
      const rt = (await engine.open(
        'system:orders:active',
      )) as RecordViewRuntime;
      const registry = createViewToolRegistry();
      registry.registerSurface({
        kind: 'record',
        targetId: 'rec-err-warn',
        surfaceRole: 'workbench',
        engine,
        runtime: rt,
      });
      const query = createViewEngineTools({ registry }).find(
        t => t.name === 'view_query',
      )!;

      const res = (await query.execute(
        {
          targetId: 'rec-err-warn',
          filter: {
            mode: 'merge',
            conditions: [
              {
                field: 'status',
                operator: FilterOperator.IN,
                value: ['PAID'],
              },
            ],
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(res.ok).toBe(true);
      expect(res.queryStatus).toBe('error');
      const warnings = res.warnings as string[];
      expect(warnings).toHaveLength(2);
      expect(warnings[0]).toContain(
        'Replaced existing filter condition on field "status"',
      );
      expect(warnings[1]).toContain(
        'Query execution ended with status "error"',
      );

      engine.dispose();
    });

    it('auto-replaces existing same-field filter on analysis view merge and emits warnings', async () => {
      const def = makeOrdersDefWithInitialFilter();
      const engine = new ViewEngine({
        resources: [{ definition: def, source: memorySource(SAMPLE_ROWS) }],
        store: new MemoryViewStore(),
      });
      const rt = (await engine.open(
        'system:orders:active-analysis',
      )) as AnalysisViewRuntime;
      const registry = createViewToolRegistry();
      registry.registerSurface({
        kind: 'analysis',
        targetId: 'ana-dedup',
        surfaceRole: 'workbench',
        engine,
        runtime: rt,
      });
      const query = createViewEngineTools({ registry }).find(
        t => t.name === 'view_query',
      )!;

      const res = (await query.execute(
        {
          targetId: 'ana-dedup',
          filter: {
            mode: 'merge',
            conditions: [
              {
                field: 'status',
                operator: FilterOperator.IN,
                value: ['PAID'],
              },
            ],
          },
        },
        callCtx(),
      )) as ToolJsonObject;

      expect(res.ok).toBe(true);
      expect(res.filterConditionCount).toBe(1);
      expect(res.rowCount).toBe(2); // CN & US have PAID rows
      expect(res.warnings).toEqual([
        'Replaced existing filter condition on field "status" in the current filter group with the new condition.',
      ]);

      engine.dispose();
    });

    it('enhances duplicate-in-group validation hints with conflicting field names on record, analysis, and ad-hoc views', async () => {
      const def = makeOrdersDefWithInitialFilter();
      const engine = new ViewEngine({
        resources: [{ definition: def, source: memorySource(SAMPLE_ROWS) }],
        store: new MemoryViewStore(),
      });
      const recRt = (await engine.open(
        'system:orders:active',
      )) as RecordViewRuntime;
      const anaRt = (await engine.open(
        'system:orders:active-analysis',
      )) as AnalysisViewRuntime;
      const registry = createViewToolRegistry();
      registry.registerSurface({
        kind: 'record',
        targetId: 'rec-dup-hint',
        surfaceRole: 'workbench',
        engine,
        runtime: recRt,
      });
      registry.registerSurface({
        kind: 'analysis',
        targetId: 'ana-dup-hint',
        surfaceRole: 'workbench',
        engine,
        runtime: anaRt,
      });
      const query = createViewEngineTools({ registry }).find(
        t => t.name === 'view_query',
      )!;

      // Single duplicate field in caller's own replace payload on record view
      const singleDup = (await query.execute(
        {
          targetId: 'rec-dup-hint',
          filter: {
            mode: 'replace',
            conditions: [
              { field: 'status', operator: FilterOperator.IN, value: ['NEW'] },
              { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
            ],
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(singleDup.ok).toBe(false);
      expect(singleDup.code).toBe('validation_failed');
      expect(String(singleDup.hint)).toContain('"status"');
      expect(String(singleDup.hint)).toContain('"in"');
      expect(String(singleDup.hint)).toContain('"between"');
      const singleIssues = singleDup.issues as {
        code: string;
        hint?: string;
      }[];
      expect(singleIssues[0].code).toBe('filter.field.duplicate-in-group');
      expect(singleIssues[0].hint).toContain('"status"');

      // Multiple duplicate fields in caller's own payload on analysis view
      const multiDup = (await query.execute(
        {
          targetId: 'ana-dup-hint',
          filter: {
            mode: 'replace',
            conditions: [
              { field: 'status', operator: FilterOperator.IN, value: ['NEW'] },
              { field: 'status', operator: FilterOperator.IN, value: ['PAID'] },
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
              { field: 'warehouse', operator: FilterOperator.EQ, value: 'US' },
            ],
          },
        },
        callCtx(),
      )) as ToolJsonObject;
      expect(multiDup.ok).toBe(false);
      expect(multiDup.code).toBe('validation_failed');
      expect(String(multiDup.hint)).toContain('"status"');
      expect(String(multiDup.hint)).toContain('"warehouse"');
      expect(String(multiDup.hint)).toContain('"in"');

      // Direct helper coverage for validationIssueHint, topValidationHint, and buildAdHocValidationError
      expect(validationIssueHint('filter.field.duplicate-in-group')).toContain(
        '"in"',
      );
      expect(
        validationIssueHint('filter.field.duplicate-in-group', {
          field: 'state.status',
        }),
      ).toContain('"state.status"');
      expect(
        topValidationHint(
          [
            {
              severity: 'error',
              code: 'unknown.custom',
              path: [],
            },
          ],
          [{}],
          'fallback-hint',
        ),
      ).toBe('fallback-hint');

      const adHocErr = buildAdHocValidationError(def, [
        {
          severity: 'error',
          code: 'filter.field.duplicate-in-group',
          path: ['filter', 'children', 1],
          params: { field: 'status' },
        },
      ]);
      expect(String(adHocErr.hint)).toContain('"status"');

      engine.dispose();
    });
  });
});
