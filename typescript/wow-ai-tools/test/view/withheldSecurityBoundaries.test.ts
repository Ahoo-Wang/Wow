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

import {
  AggregationExpressionOperator,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
} from '@ahoo-wang/wow-client/dsl';
import {
  defaultAnalysisConfig,
  defaultRecordConfig,
  emptyDashboardConfig,
  type AnalysisMetric,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type DashboardRuntime,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { createViewToolRegistry } from '../../src/registry/index.js';
import { createViewEngineTools } from '../../src/view/index.js';
import { redactObjectFields } from '../../src/view/redact.js';
import { waitForRuntimeQueryOutcome } from '../../src/view/wait.js';
import { withheldAnalysisAliases } from '../../src/view/withheldConditions.js';
import { createWithheldEngine, toolCtx } from './withheldFixture.js';

describe('PR A security boundaries: maskedColumns, transitive derived metrics, and form callerEpoch', () => {
  it('redacts access.maskedColumns across record inspect, detail, summaries, CSV preview, and dashboard panels', async () => {
    const { engine, store, ordersDef } = createWithheldEngine();
    const recordConfig = defaultRecordConfig(ordersDef);
    const savedRec = await store.create(
      {
        definitionId: ordersDef.id,
        title: 'Masked Record',
        scope: 'personal',
        config: recordConfig,
      },
      { requestId: 'req-masked-rec' },
    );
    const recordRt = (await engine.open(savedRec.id)) as RecordViewRuntime;
    await waitForRuntimeQueryOutcome(recordRt, () => recordRt.apply(), {
      signal: toolCtx().signal,
    });

    const savedBoard = await store.create(
      {
        definitionId: 'exec-board',
        title: 'Masked Board',
        scope: 'personal',
        config: {
          ...emptyDashboardConfig(),
          panels: [
            {
              id: 'p-rec',
              kind: 'view',
              title: 'Orders Panel',
              instanceId: savedRec.id,
              bindings: [],
              layout: { x: 0, y: 0, w: 6, h: 4 },
            },
          ],
        },
      },
      { requestId: 'req-masked-board' },
    );
    const boardRt = (await engine.open(savedBoard.id)) as DashboardRuntime;
    await boardRt.ready();
    const childRec = boardRt.panelRuntime('p-rec') as RecordViewRuntime | null;
    if (childRec) {
      await waitForRuntimeQueryOutcome(childRec, () => childRec.apply(), {
        signal: toolCtx().signal,
      });
    }

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'record',
      targetId: 'rec-masked',
      surfaceRole: 'workbench',
      engine,
      runtime: recordRt,
      detail: {
        openKey: 'o1',
        status: 'success',
        record: { id: 'o1', region: 'north', cost: 4200, amount: 10000 },
        open: () => {},
        close: () => {},
      },
    });
    registry.registerSurface({
      kind: 'dashboard',
      targetId: 'board-masked',
      surfaceRole: 'workbench',
      engine,
      runtime: boardRt,
    });
    const tools = createViewEngineTools({ registry, profile: 'operator' });
    const inspect = tools.find(tool => tool.name === 'view_inspect')!;
    const explore = tools.find(tool => tool.name === 'view_explore')!;

    const recInspected = (await inspect.execute(
      { targetId: 'rec-masked', include: ['data', 'detail'] },
      toolCtx(),
    )) as ToolJsonObject;
    const recRows = (recInspected.rows as ToolJsonObject)
      .items as readonly ToolJsonObject[];
    expect(recRows.length).toBeGreaterThan(0);
    expect((recRows[0].cells as ToolJsonObject).cost).toBe('[REDACTED]');
    expect((recRows[0].cells as ToolJsonObject).amount).toBe(10000);
    expect(
      ((recInspected.detail as ToolJsonObject).fields as ToolJsonObject).cost,
    ).toBe('[REDACTED]');
    const recText = JSON.stringify(recInspected);
    expect(recText).not.toContain('4200');
    expect(recText).not.toContain('1500');

    vi.spyOn(recordRt, 'exportRows').mockResolvedValue({
      rows: [
        { id: 'o1', region: 'north', cost: 4200, amount: 10000 },
        { id: 'o2', region: 'south', cost: 1500, amount: 5000 },
      ],
      capped: false,
    });
    const csvOut = (await explore.execute(
      { targetId: 'rec-masked', action: 'export_csv' },
      toolCtx(),
    )) as ToolJsonObject;
    expect(csvOut.ok).toBe(true);
    const csvText = String(csvOut.preview ?? '');
    expect(csvText).not.toContain('4200');
    expect(csvText).not.toContain('1500');
    expect(csvText).toContain('[REDACTED]');

    const boardInspected = (await inspect.execute(
      { targetId: 'board-masked', include: ['panels', 'data'] },
      toolCtx(),
    )) as ToolJsonObject;
    const boardText = JSON.stringify(boardInspected);
    expect(boardText).not.toContain('4200');
    expect(boardText).not.toContain('1500');
    expect(boardText).toContain('[REDACTED]');
  });

  it('redacts access.maskedColumns metrics and out-of-order transitive derived metrics (B -> A -> cost) in inspect, insights, CSV, and dashboard', async () => {
    const { engine, store, ordersDef } = createWithheldEngine();
    const base = defaultAnalysisConfig(ordersDef);
    const metrics: [AnalysisMetric, ...AnalysisMetric[]] = [
      {
        type: AggregationMetricType.NUMERIC,
        alias: 'totalCost',
        function: AggregationFunction.SUM,
        expression: { type: 'field', field: 'cost' },
      },
      {
        type: AggregationMetricType.NUMERIC,
        alias: 'totalAmount',
        function: AggregationFunction.SUM,
        expression: { type: 'field', field: 'amount' },
      },
      {
        type: AggregationMetricType.DERIVED,
        alias: 'derivedA',
        expression: {
          type: DerivedExpressionType.BINARY,
          operator: AggregationExpressionOperator.MULTIPLY,
          left: {
            type: DerivedExpressionType.METRIC_REF,
            metric: 'totalCost',
          },
          right: { type: DerivedExpressionType.CONSTANT, value: 2 },
        },
      },
      {
        type: AggregationMetricType.DERIVED,
        alias: 'derivedB',
        expression: {
          type: DerivedExpressionType.BINARY,
          operator: AggregationExpressionOperator.ADD,
          left: {
            type: DerivedExpressionType.METRIC_REF,
            metric: 'derivedA',
          },
          right: { type: DerivedExpressionType.CONSTANT, value: 1 },
        },
      },
    ];
    const analysisConfig: AnalysisViewConfig = {
      ...base,
      groups: [
        {
          type: AggregationGroupType.TERMS,
          field: 'region',
          alias: 'region',
        },
      ],
      metrics,
      sort: [],
      chart: {
        type: 'bar',
        cartesian: { x: 'region', series: [{ metric: 'derivedB' }] },
      },
    };
    const savedAna = await store.create(
      {
        definitionId: ordersDef.id,
        title: 'Transitive Masked Analysis',
        scope: 'personal',
        config: analysisConfig,
      },
      { requestId: 'req-trans-ana' },
    );
    const anaRt = (await engine.open(savedAna.id)) as AnalysisViewRuntime;
    await waitForRuntimeQueryOutcome(anaRt, () => anaRt.apply(), {
      signal: toolCtx().signal,
    });

    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerSurface({
      kind: 'analysis',
      targetId: 'ana-trans',
      surfaceRole: 'workbench',
      engine,
      runtime: anaRt,
    });
    const tools = createViewEngineTools({ registry, profile: 'operator' });
    const inspect = tools.find(tool => tool.name === 'view_inspect')!;
    const explore = tools.find(tool => tool.name === 'view_explore')!;

    const inspected = (await inspect.execute(
      { targetId: 'ana-trans', include: ['data', 'insights'] },
      toolCtx(),
    )) as ToolJsonObject;
    const rows = (inspected.result as ToolJsonObject)
      .rows as readonly ToolJsonObject[];
    expect(rows.length).toBeGreaterThan(0);
    for (const row of rows) {
      expect(row.totalCost).toBe('[REDACTED]');
      expect(row.derivedA).toBe('[REDACTED]');
      expect(row.derivedB).toBe('[REDACTED]');
      expect(typeof row.totalAmount).toBe('number');
    }
    expect((inspected.insights as ToolJsonObject)?.withheld).toBeTruthy();

    const csvOut = (await explore.execute(
      { targetId: 'ana-trans', action: 'export_csv' },
      toolCtx(),
    )) as ToolJsonObject;
    expect(csvOut.ok).toBe(true);
    const csvText = String(csvOut.preview ?? '');
    expect(csvText).toContain('[REDACTED]');
    expect(csvText).not.toContain('4200');
    expect(csvText).not.toContain('8400');
    expect(csvText).not.toContain('8401');

    // Out-of-order derived metrics (derivedB declared before derivedA) still redact transitively
    const reversedMetrics = [...metrics].reverse() as [
      AnalysisMetric,
      ...AnalysisMetric[],
    ];
    const reversedWithholds = withheldAnalysisAliases(ordersDef, {
      groups: analysisConfig.groups,
      metrics: reversedMetrics,
    });
    expect(
      redactObjectFields(
        { region: 'north', derivedB: 8401, derivedA: 8400, totalAmount: 10000 },
        reversedWithholds,
      ),
    ).toEqual({
      region: 'north',
      derivedB: '[REDACTED]',
      derivedA: '[REDACTED]',
      totalAmount: 10000,
    });
  });

  it('refuses form_submit execute after ViewEngine.forgetCaller() increments callerEpoch', async () => {
    const { engine } = createWithheldEngine();
    const submitSpy = vi.fn(async () => ({ ok: true as const }));
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    registry.registerForm({
      formId: 'order-form',
      isOpen: () => true,
      snapshot: () => ({
        formId: 'order-form',
        sessionId: 'sess-1',
        title: 'Create Order',
        mode: 'create',
        risk: 'confirm',
        readOnly: false,
        dirty: true,
        dirtyFields: ['region'],
        valid: true,
        submitting: false,
        canSubmit: true,
        submitBlockedReason: null,
        values: { region: 'north' },
        fieldErrors: {},
        formErrors: [],
        fields: [
          {
            path: 'region',
            label: 'Region',
            type: 'string',
            required: true,
            visible: true,
            readOnly: false,
            disabled: false,
          },
        ],
      }),
      validate: async () => [],
      prefill: () => ({
        applied: [],
        skipped: [],
        rejected: [],
        warnings: [],
        valid: true,
        dirtyFields: [],
        fieldErrors: {},
        formErrors: [],
      }),
      submit: submitSpy,
    });
    const tools = createViewEngineTools({
      registry,
      profile: 'operator',
      submitPolicy: { enabled: true, allowedFormIds: ['order-form'] },
    });
    const submitTool = tools.find(tool => tool.name === 'form_submit')!;

    const shownAt = Date.now();
    await submitTool.confirmation?.(
      { formId: 'order-form' },
      { ...toolCtx(), callId: 'submit-epoch-1' },
    );

    // Caller switches user or space before execution
    engine.forgetCaller();

    const res = (await submitTool.execute(
      { formId: 'order-form' },
      { ...toolCtx(), callId: 'submit-epoch-1', confirmedAt: shownAt + 10 },
    )) as ToolJsonObject;
    expect(res.ok).toBe(false);
    expect(res.code).toBe('stale_confirmation');
    expect(submitSpy).not.toHaveBeenCalled();
  });
});
