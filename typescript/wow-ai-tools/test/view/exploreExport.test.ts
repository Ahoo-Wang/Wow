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
  AggregationDateUnit,
  AggregationExpressionOperator,
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
  DerivedExpressionType,
  FilterOperator,
} from '@ahoo-wang/wow-client/dsl';
import type { ToolJsonObject } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  defaultRuntimeEnvironment,
  emptyDashboardConfig,
  text,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type DashboardDefinition,
  type DashboardRuntime,
  type DataViewDefinition,
  type RecordViewConfig,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  composeWowTools,
  createViewEngineTools,
  createViewToolRegistry,
  type ExportCsvColumn,
  type ExportCsvHandler,
  type ExportCsvPayload,
} from '../../src/view/index.js';
import { applyOutputBudget } from '../../src/core/budget.js';
import { EXPORT_CSV_SHRINK_STEPS } from '../../src/view/exploreExport.js';
import { REDACTED_VALUE } from '../../src/view/redact.js';

function callCtx() {
  return { signal: new AbortController().signal };
}

function makeExportDefinition(
  overrides: Partial<DataViewDefinition> = {},
): DataViewDefinition {
  const recCfg: RecordViewConfig = recordConfig({
    card: { title: 'id', fields: ['status'] },
    table: {
      columns: [
        { field: 'id' },
        { field: 'note' },
        { field: 'createdAt' },
        { field: 'nationalId' },
        { field: 'maskedCode' },
        { field: 'apiToken' },
        { field: 'customer.name' },
        { field: 'customer.phone' },
        { field: 'meta' },
      ],
    },
  });
  const anaCfg: AnalysisViewConfig = analysisConfig({
    groups: [
      {
        alias: 'g_secret',
        field: 'nationalId',
        type: AggregationGroupType.TERMS,
      },
    ],
    metrics: [{ alias: 'm_count', type: AggregationMetricType.COUNT }],
    chart: {
      type: 'bar',
      cartesian: {
        x: 'g_secret',
        series: [{ metric: 'm_count' }],
      },
    },
  });
  return ordersDefinition({
    fields: [
      { name: 'id', label: 'Order ID', kind: 'string', sortable: true },
      { name: 'status', label: 'Status', kind: 'string' },
      { name: 'note', label: 'Note', kind: 'string' },
      { name: 'createdAt', label: 'Created At', kind: 'datetime' },
      {
        name: 'nationalId',
        label: 'National ID',
        kind: 'string',
        sensitivity: { level: 'confidential', comparable: false },
      },
      {
        name: 'maskedCode',
        label: 'Masked Code',
        kind: 'string',
        sensitivity: { level: 'internal', comparable: false, mask: '****' },
      },
      { name: 'apiToken', label: 'API Token', kind: 'string' },
      { name: 'customer.name', label: 'Customer Name', kind: 'string' },
      {
        name: 'customer.phone',
        label: 'Customer Phone',
        kind: 'string',
        sensitivity: { level: 'pii', comparable: false },
      },
      { name: 'meta', label: 'Meta', kind: 'string' },
    ],
    views: [
      { id: 'all', title: 'All Orders', config: recCfg },
      { id: 'by-status', title: 'By Status', config: anaCfg },
    ],
    analysis: {
      count: true,
      fields: [
        {
          field: 'status',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        {
          field: 'nationalId',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
      ],
    },
    ...overrides,
  });
}

function makeRows(count: number): Record<string, unknown>[] {
  return Array.from({ length: count }, (_, idx) => ({
    id: `ord-${idx + 1}`,
    status: idx % 2 === 0 ? 'PAID' : 'NEW',
    note:
      idx === 0
        ? '=HYPERLINK("https://evil.example","click")'
        : text('note.standard'),
    createdAt: new Date(Date.UTC(2026, 0, idx + 1, 12, 0, 0)),
    nationalId: `SECRET-NID-${idx + 1}`,
    maskedCode: `MASKED-CODE-${idx + 1}`,
    apiToken: `tok-secret-${idx + 1}`,
    customer: {
      name: `Customer ${idx + 1}`,
      phone: `138000000${String(idx + 1).padStart(2, '0')}`,
    },
    meta: {
      region: 'CN',
      secretPin: `PIN-${idx + 1}`,
    },
  }));
}

async function setupExportHarness(options?: {
  readonly rows?: Record<string, unknown>[];
  readonly onExportCsv?: ExportCsvHandler;
  readonly maxOutputBytes?: number;
  readonly useCompose?: boolean;
}) {
  const def = makeExportDefinition();
  const dashDef: DashboardDefinition = {
    id: 'orders-board',
    title: 'Orders Board',
    kind: 'dashboard',
    views: [{ id: 'main', title: 'Main', config: emptyDashboardConfig() }],
  };
  const engine = new ViewEngine({
    resources: [
      { definition: def, source: memorySource(options?.rows ?? makeRows(8)) },
      { definition: dashDef },
    ],
    store: new MemoryViewStore(),
    environment: defaultRuntimeEnvironment({ timeZone: 'UTC' }),
  });
  expect(engine.definitionIssues('orders')).toEqual([]);
  const recRt = (await engine.open('system:orders:all')) as RecordViewRuntime;
  const anaRt = (await engine.open(
    'system:orders:by-status',
  )) as AnalysisViewRuntime;
  const dashRt = (await engine.open(
    'system:orders-board:main',
  )) as DashboardRuntime;
  dashRt.setBuilding(true);
  const panelId = dashRt.addPanel({
    kind: 'view',
    instanceId: 'system:orders:all',
    title: 'Orders Panel',
  })!;
  dashRt.setBuilding(false);

  await recRt.apply();
  await anaRt.apply();
  await vi.waitFor(() => {
    expect(dashRt.panelRuntime(panelId)?.kind).toBe('record');
  });
  await (dashRt.panelRuntime(panelId) as RecordViewRuntime).apply();

  const registry = createViewToolRegistry();
  const textWords = { 'note.standard': 'Standard order' };
  registry.registerSurface({
    kind: 'record',
    targetId: 'rec-orders',
    surfaceRole: 'workbench',
    engine,
    runtime: recRt,
    textWords,
  });
  registry.registerSurface({
    kind: 'analysis',
    targetId: 'ana-orders',
    surfaceRole: 'embed',
    engine,
    runtime: anaRt,
    textWords,
  });
  registry.registerSurface({
    kind: 'dashboard',
    targetId: 'dash-orders',
    surfaceRole: 'embed',
    engine,
    runtime: dashRt,
    textWords,
  });

  const viewEngineOptions = {
    registry,
    profile: 'analyst' as const,
    textWords,
    ...(options?.onExportCsv !== undefined
      ? { onExportCsv: options.onExportCsv }
      : {}),
    ...(options?.maxOutputBytes !== undefined
      ? { maxOutputBytes: options.maxOutputBytes }
      : {}),
  };

  const tools = options?.useCompose
    ? composeWowTools({ viewEngine: viewEngineOptions })
    : createViewEngineTools(viewEngineOptions);
  const explore = tools.find(t => t.name === 'view_explore')!;
  const exportTool = tools.find(t => t.name === 'view_export');
  // The export the user approves: its prompt shown, then run.
  const exportRun = async (args: ToolJsonObject) => {
    if (!exportTool) throw new Error('view_export is not registered');
    const ctx = { ...callCtx(), callId: `c${++calls}` };
    const prompt = await exportTool.confirmation!(args, ctx);
    const out = (await exportTool.execute(args, ctx)) as ToolJsonObject;
    return { prompt, out };
  };

  return {
    engine,
    recRt,
    anaRt,
    dashRt,
    panelId,
    registry,
    explore,
    exportTool,
    exportRun,
  };
}

let calls = 0;

describe('view_explore(action: "export_csv") delivery callback & downloaded contract', () => {
  it('says in view_explore’s schema and description that export_csv only previews', async () => {
    const { engine, explore } = await setupExportHarness();
    expect(explore.description).toContain('preview');
    expect(explore.description).toContain('view_export');
    const props = explore.parameters.properties as Record<
      string,
      { description?: string }
    >;
    expect(props.action.description).toContain('preview');
    expect(props.export.description).toContain('never');
    engine.dispose();
  });

  it('returns downloaded: false with preview-only note and warning when no onExportCsv handler is configured', async () => {
    const { engine, explore, panelId } = await setupExportHarness();

    const recRes = (await explore.execute(
      {
        targetId: 'rec-orders',
        action: 'export_csv',
        export: { filename: '   ' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(recRes.ok).toBe(true);
    expect(recRes.downloaded).toBe(false);
    expect(recRes.filename).toBe('orders.csv');
    expect(recRes.rowCount).toBe(8);
    expect(recRes.preview).toHaveLength(6); // header + 5 preview lines
    expect(String(recRes.note)).toContain('Preview only');
    expect(String(recRes.note)).not.toContain('view_export');
    expect(String(recRes.note)).toContain('Do not tell the user');
    expect(recRes.warnings).toEqual([recRes.note]);

    const anaRes = (await explore.execute(
      { targetId: 'ana-orders', action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(anaRes.ok).toBe(true);
    expect(anaRes.downloaded).toBe(false);
    expect(String(anaRes.note)).toContain('Preview only');
    expect(anaRes.warnings).toEqual([anaRes.note]);

    const dashRes = (await explore.execute(
      { targetId: 'dash-orders', panelId, action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(dashRes.ok).toBe(true);
    expect(dashRes.downloaded).toBe(false);
    expect(String(dashRes.note)).toContain('Preview only');

    engine.dispose();
  });

  it('delivers complete redacted RFC-4180 CSV to onExportCsv and sets downloaded: true on void or true return', async () => {
    const received: ExportCsvPayload[] = [];
    const onExportCsv: ExportCsvHandler = payload => {
      received.push(payload);
    };
    const { engine, recRt, exportRun } = await setupExportHarness({
      onExportCsv,
    });

    const { out: recRes } = await exportRun({
      targetId: 'rec-orders',
      filename: '  q1-orders.csv  ',
    });

    expect(recRes.ok).toBe(true);
    expect(recRes.downloaded).toBe(true);
    expect(recRes.filename).toBe('q1-orders.csv');
    expect(recRes.rowCount).toBe(8);
    expect(recRes.truncated).toBe(false);

    // Selected-row scope delivery also passes only selected redacted rows
    recRt.select(['ord-2']);
    const { out: selRes } = await exportRun({
      targetId: 'rec-orders',
      scope: 'selected',
      filename: 'selected.csv',
    });
    expect(selRes.ok).toBe(true);
    expect(selRes.downloaded).toBe(true);
    expect(selRes.rowCount).toBe(1);
    expect(received[1].rowCount).toBe(1);
    expect(received[1].rows[0].id).toBe('ord-2');
    expect(received[1].rows[0].nationalId).toBe(REDACTED_VALUE);

    expect(received).toHaveLength(2);
    const payload = received[0];
    expect(payload.filename).toBe('q1-orders.csv');
    expect(payload.rowCount).toBe(8);
    expect(payload.truncated).toBe(false);
    expect(payload.rows).toHaveLength(8);
    expect(payload.columns).toEqual<readonly ExportCsvColumn[]>([
      { field: 'id', label: 'Order ID' },
      { field: 'note', label: 'Note' },
      { field: 'createdAt', label: 'Created At' },
      { field: 'nationalId', label: 'National ID' },
      { field: 'maskedCode', label: 'Masked Code' },
      { field: 'apiToken', label: 'API Token' },
      { field: 'customer.name', label: 'Customer Name' },
      { field: 'customer.phone', label: 'Customer Phone' },
      { field: 'meta', label: 'Meta' },
    ]);

    // Full RFC-4180 CSV with UTF-8 BOM, CRLF endings, formula neutralization, and all 8 rows
    expect(payload.csv.startsWith('\uFEFF')).toBe(true);
    expect(payload.csv.endsWith('\r\n')).toBe(true);
    const csvLines = payload.csv
      .replace(/^\uFEFF/, '')
      .split('\r\n')
      .filter(Boolean);
    expect(csvLines).toHaveLength(9); // header + all 8 rows
    expect(csvLines[0]).toBe(
      'Order ID,Note,Created At,National ID,Masked Code,API Token,Customer Name,Customer Phone,Meta',
    );
    expect(csvLines[1]).toContain("'=HYPERLINK");
    expect(csvLines[2]).toContain('Standard order');
    // A time as the view's own file writes it, not as it is stored.
    expect(csvLines[1]).toContain('"Jan 1, 2026, 12:00:00');

    // Zero sensitive leakage in payload.csv, payload.rows, payload.columns, or preview
    const serializedAll = JSON.stringify({
      columns: payload.columns,
      rows: payload.rows,
      csv: payload.csv,
    });
    expect(serializedAll).not.toContain('SECRET-NID-');
    expect(serializedAll).not.toContain('MASKED-CODE-');
    expect(serializedAll).not.toContain('tok-secret-');
    expect(serializedAll).not.toContain('138000000');
    expect(serializedAll).not.toContain('PIN-1');
    expect(payload.rows[0].nationalId).toBe(REDACTED_VALUE);
    expect(payload.rows[0].maskedCode).toBe(REDACTED_VALUE);
    expect(payload.rows[0].apiToken).toBe(REDACTED_VALUE);
    expect((payload.rows[0].customer as Record<string, unknown>).phone).toBe(
      REDACTED_VALUE,
    );
    expect((payload.rows[0].meta as Record<string, unknown>).secretPin).toBe(
      REDACTED_VALUE,
    );
    expect((payload.rows[0].meta as Record<string, unknown>).region).toBe('CN');
    expect(payload.rows[0].createdAt).toBe('2026-01-01T12:00:00.000Z');
    expect(payload.rows[1].note).toBe('Standard order');

    // Analysis view delivery with async true return & redaction
    const asyncTrueHandler = vi.fn<ExportCsvHandler>(async () => true);
    const { engine: anaEngine, exportRun: anaExport } =
      await setupExportHarness({ onExportCsv: asyncTrueHandler });
    const { out: anaRes } = await anaExport({ targetId: 'ana-orders' });
    expect(anaRes.ok).toBe(true);
    expect(anaRes.downloaded).toBe(true);
    expect(asyncTrueHandler).toHaveBeenCalledTimes(1);
    const anaPayload = asyncTrueHandler.mock.calls[0][0];
    expect(anaPayload.rowCount).toBeGreaterThan(0);
    expect(anaPayload.csv).not.toContain('SECRET-NID-');
    expect(JSON.stringify(anaPayload.rows)).not.toContain('SECRET-NID-');
    expect(anaPayload.csv).toContain(REDACTED_VALUE);

    engine.dispose();
    anaEngine.dispose();
  });

  it('says no file was delivered when onExportCsv returns false, and shows a capped export as capped', async () => {
    const onExportCsv = vi.fn<ExportCsvHandler>(async () => false);
    const { engine, recRt, exportRun } = await setupExportHarness({
      onExportCsv,
    });

    vi.spyOn(recRt, 'exportRows').mockResolvedValue({
      rows: makeRows(2),
      capped: true,
    });

    const { prompt, out: res } = await exportRun({ targetId: 'rec-orders' });
    expect(prompt.lines).toContainEqual(
      expect.objectContaining({
        label: 'Rows',
        value: expect.stringContaining('capped'),
      }),
    );
    expect(onExportCsv).toHaveBeenCalledTimes(1);
    expect(onExportCsv.mock.calls[0][0].truncated).toBe(true);
    expect(res.ok).toBe(false);
    expect(res.code).toBe('refused');
    expect(res.downloaded).toBe(false);
    expect(String(res.hint)).toContain('do not claim a file was downloaded');

    engine.dispose();
  });

  it('catches synchronous and async errors thrown by onExportCsv and returns structured toolError', async () => {
    const throwingError = vi.fn<ExportCsvHandler>(async () => {
      throw new Error('Blob download blocked by sandbox');
    });
    const { engine: eng1, exportRun: export1 } = await setupExportHarness({
      onExportCsv: throwingError,
    });
    const { out: errRes1 } = await export1({
      targetId: 'rec-orders',
      filename: 'blocked.csv',
    });
    expect(errRes1.ok).toBe(false);
    expect(errRes1.code).toBe('failed');
    expect(errRes1.downloaded).toBe(false);
    expect(errRes1.filename).toBe('blocked.csv');
    expect(String(errRes1.message)).toContain('Blob download blocked');
    expect(String(errRes1.message)).toContain('No file was downloaded');
    expect(String(errRes1.hint)).toContain('no file was downloaded');

    const throwingString = vi.fn<ExportCsvHandler>(() => {
      throw 'disk full';
    });
    const { engine: eng2, exportRun: export2 } = await setupExportHarness({
      onExportCsv: throwingString,
    });
    const { out: errRes2 } = await export2({ targetId: 'ana-orders' });
    expect(errRes2.ok).toBe(false);
    expect(errRes2.code).toBe('failed');
    expect(errRes2.downloaded).toBe(false);
    expect(String(errRes2.message)).toContain('disk full');

    eng1.dispose();
    eng2.dispose();
  });

  it('forwards onExportCsv through composeWowTools to view_export, and never to view_explore', async () => {
    const onExportCsv = vi.fn<ExportCsvHandler>(() => true);
    const { engine, explore, exportRun } = await setupExportHarness({
      onExportCsv,
      useCompose: true,
    });

    const preview = (await explore.execute(
      { targetId: 'rec-orders', action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(preview.downloaded).toBe(false);
    expect(String(preview.note)).toContain('view_export');
    expect(onExportCsv).not.toHaveBeenCalled();

    const { out: res } = await exportRun({ targetId: 'rec-orders' });
    expect(res.ok).toBe(true);
    expect(res.downloaded).toBe(true);
    expect(onExportCsv).toHaveBeenCalledTimes(1);

    engine.dispose();
  });

  it('preserves downloaded, filename, rowCount, note, and preview-only warning under tight maxOutputBytes', async () => {
    const wideRows = Array.from({ length: 12 }, (_, idx) => ({
      id: `ord-${idx + 1}`,
      status: 'PAID',
      note: `LONG-CONTENT-${idx + 1}-${'X'.repeat(400)}`,
      createdAt: new Date(Date.UTC(2026, 0, 1)),
      nationalId: `NID-${idx + 1}`,
      maskedCode: `MC-${idx + 1}`,
      apiToken: `TOK-${idx + 1}`,
      customer: { name: `Customer ${idx + 1}`, phone: '13800138000' },
    }));

    // Step 1 shrink (~1400 B budget): preview trimmed to 3 lines x 200 chars
    const { engine: engMid, explore: exploreMid } = await setupExportHarness({
      rows: wideRows,
      maxOutputBytes: 1400,
    });
    const midRes = (await exploreMid.execute(
      {
        targetId: 'rec-orders',
        action: 'export_csv',
        export: { previewLines: 10, filename: 'wide.csv' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(midRes.ok).toBe(true);
    expect(midRes.outputTruncated).toBe(true);
    expect(midRes.downloaded).toBe(false);
    expect(midRes.filename).toBe('wide.csv');
    expect(midRes.rowCount).toBe(12);
    expect(String(midRes.note)).toContain('Preview only');
    expect(midRes.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('Preview only')]),
    );
    expect((midRes.preview as string[]).length).toBeLessThanOrEqual(3);

    // Extreme tight budget (512 B) + multiple warnings: preview dropped to [], critical fields & preview-only warning survive
    const {
      engine: engTight,
      recRt: tightRt,
      explore: exploreTight,
    } = await setupExportHarness({
      rows: wideRows,
      maxOutputBytes: 512,
    });
    vi.spyOn(tightRt, 'exportRows').mockResolvedValue({
      rows: wideRows,
      capped: true,
    });
    const tightRes = (await exploreTight.execute(
      {
        targetId: 'rec-orders',
        action: 'export_csv',
        export: { previewLines: 10, filename: 'tight.csv' },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(tightRes.ok).toBe(true);
    expect(tightRes.outputTruncated).toBe(true);
    expect(tightRes.downloaded).toBe(false);
    expect(tightRes.filename).toBe('tight.csv');
    expect(tightRes.rowCount).toBe(12);
    expect(String(tightRes.note)).toContain('Preview only');
    expect(tightRes.warnings).toEqual(
      expect.arrayContaining([expect.stringContaining('Preview only')]),
    );
    expect(tightRes.preview).toEqual([]);

    // Shrink steps return null cleanly when payload has no preview array
    const noPreviewPayload: ToolJsonObject = {
      ok: false,
      code: 'failed',
      message: 'x'.repeat(600),
      downloaded: false,
    };
    const budgetedError = applyOutputBudget(
      noPreviewPayload,
      512,
      EXPORT_CSV_SHRINK_STEPS,
    );
    expect(budgetedError.downloaded).toBe(false);
    expect(budgetedError.code).toBe('failed');

    engMid.dispose();
    engTight.dispose();
  });
});

/**
 * The file a tool hands over reads as the view's own export does (#10473):
 * `test/viewFile.test.ts` of the view engine holds the two equal cell by
 * cell; here is what the tool gives it.
 */
describe('what a cell of the assistant’s file says', () => {
  const people = [
    { value: 'c-1', label: 'Ada' },
    { value: 'c-2', label: 'Lin' },
  ];
  const rows = [
    {
      id: 'o-1',
      paidAt: Date.UTC(2026, 8, 17, 16),
      buyer: 'c-1',
      share: 0.125,
      amount: 1204.5,
      currency: 'CNY',
    },
    {
      id: 'o-2',
      paidAt: Date.UTC(2026, 8, 18, 16),
      buyer: 'c-2',
      share: 1,
      amount: 900,
      currency: 'JPY',
    },
  ];
  type Withheld = 'buyer' | 'amount' | 'currency';

  async function fileOf(
    kind: 'record' | 'analysis',
    locale: 'en' | 'zh-CN',
    withheld: readonly Withheld[] = [],
    held: readonly Record<string, unknown>[] = rows,
    extraGroups: readonly Record<string, unknown>[] = [],
  ) {
    const kept = (name: Withheld) =>
      withheld.includes(name)
        ? { sensitivity: { level: 'pii' as const, comparable: true } }
        : {};
    const columns = ['id', 'paidAt', 'buyer', 'share', 'amount'];
    const sum = (alias: string, field: string) => ({
      alias,
      type: AggregationMetricType.NUMERIC,
      function: AggregationFunction.SUM,
      expression: { type: AggregationExpressionType.FIELD, field },
    });
    const resolve = vi.fn((ids: (string | number)[]) =>
      Promise.resolve(people.filter(({ value }) => ids.includes(value))),
    );
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition({
            fields: [
              { name: 'id', label: 'Order', kind: 'string', sortable: true },
              { name: 'paidAt', label: 'Paid', kind: 'datetime' },
              {
                name: 'buyer',
                label: 'Buyer',
                kind: 'reference',
                remote: 'people',
                ...kept('buyer'),
              },
              {
                name: 'share',
                label: 'Share',
                kind: 'number',
                numberFormat: { style: 'percent', maximumFractionDigits: 1 },
              },
              {
                name: 'amount',
                label: 'Amount',
                kind: 'number',
                numeric: { type: 'money', scale: 2, currencyField: 'currency' },
                ...kept('amount'),
              },
              {
                name: 'currency',
                label: 'Currency',
                kind: 'string',
                ...kept('currency'),
              },
            ],
            analysis: {
              count: true,
              expressions: true,
              fields: [
                {
                  field: 'paidAt',
                  groups: [AggregationGroupType.DATE_HISTOGRAM],
                  dateUnits: [AggregationDateUnit.DAY],
                  functions: [],
                },
                {
                  field: 'buyer',
                  groups: [AggregationGroupType.TERMS],
                  functions: [],
                },
                {
                  field: 'currency',
                  groups: [AggregationGroupType.TERMS],
                  functions: [],
                  any: true,
                  distinctCount: true,
                },
                ...['share', 'amount'].map(field => ({
                  field,
                  groups: field === 'share' ? [AggregationGroupType.TERMS] : [],
                  functions: [AggregationFunction.SUM],
                })),
              ],
            },
            views: [
              {
                id: 'record',
                title: 'Orders',
                config: recordConfig({
                  card: { title: 'id', fields: [] },
                  table: { columns: columns.map(field => ({ field })) },
                }),
              },
              {
                id: 'analysis',
                title: 'By day',
                config: analysisConfig({
                  groups: [
                    {
                      alias: 'day',
                      field: 'paidAt',
                      type: AggregationGroupType.DATE_HISTOGRAM,
                      unit: AggregationDateUnit.DAY,
                    },
                    {
                      alias: 'who',
                      field: 'buyer',
                      type: AggregationGroupType.TERMS,
                    },
                    ...(extraGroups as []),
                  ],
                  metrics: [
                    sum('part', 'share'),
                    sum('total', 'amount'),
                    {
                      alias: 'late',
                      type: AggregationMetricType.COUNT,
                      filter: {
                        op: 'and',
                        children: [
                          {
                            field: 'buyer',
                            operator: FilterOperator.IN,
                            value: { items: [{ id: 'c-1', label: 'Ada' }] },
                          },
                        ],
                      },
                    },
                    { alias: 'orders', type: AggregationMetricType.COUNT },
                    {
                      alias: 'each',
                      type: AggregationMetricType.DERIVED,
                      format: { style: 'currency' },
                      expression: {
                        type: DerivedExpressionType.BINARY,
                        operator: AggregationExpressionOperator.DIVIDE,
                        left: {
                          type: DerivedExpressionType.METRIC_REF,
                          metric: 'total',
                        },
                        right: {
                          type: DerivedExpressionType.METRIC_REF,
                          metric: 'orders',
                        },
                      },
                    },
                  ],
                  chart: {
                    type: 'bar',
                    cartesian: { x: 'day', series: [{ metric: 'total' }] },
                  },
                }),
              },
            ],
          }),
          source: memorySource(held),
        },
      ],
      store: new MemoryViewStore(),
      environment: defaultRuntimeEnvironment({ timeZone: 'Asia/Shanghai' }),
      optionSource: () => ({
        search: () => Promise.resolve({ items: people, nextCursor: null }),
        resolve,
      }),
    });
    expect(engine.definitionIssues('orders')).toEqual([]);
    const runtime = (await engine.open(`system:orders:${kind}`)) as
      RecordViewRuntime | AnalysisViewRuntime;
    await vi.waitFor(() =>
      expect(runtime.getSnapshot().query.status).toBe('success'),
    );
    if (!withheld.includes('buyer'))
      await vi.waitFor(() =>
        expect(runtime.labels.text('people', 'c-1')).toBe('Ada'),
      );
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind,
      targetId: 'file',
      surfaceRole: 'workbench',
      engine,
      runtime,
    } as Parameters<typeof registry.registerSurface>[0]);
    const onExportCsv = vi.fn<ExportCsvHandler>();
    const tools = createViewEngineTools({
      registry,
      profile: 'analyst',
      locale,
      onExportCsv,
    });
    const tool = tools.find(each => each.name === 'view_export')!;
    const ctx = { ...callCtx(), callId: `f${++calls}` };
    const prompt = await tool.confirmation!({ targetId: 'file' }, ctx);
    await tool.execute({ targetId: 'file' }, ctx);
    const preview = (await tools
      .find(each => each.name === 'view_explore')!
      .execute({ targetId: 'file', action: 'export_csv' }, callCtx())) as {
      preview: string[];
    };
    engine.dispose();
    const lines = onExportCsv.mock.calls[0]![0].csv.replace('\uFEFF', '')
      .split('\r\n')
      .filter(Boolean);
    // The preview shows the file that would be handed over.
    expect(preview.preview).toEqual(lines);
    return { lines, prompt: JSON.stringify(prompt), resolve };
  }

  it('reads records as the view’s own export does', async () => {
    const { lines, prompt } = await fileOf('record', 'en');
    expect(lines).toEqual([
      'Order,Paid,Buyer,Share,Amount,Amount (currency)',
      expect.stringMatching(
        /^o-1,"Sep 18, 2026, 12:00:00.AM",Ada,12\.5%,1204\.5,CNY$/,
      ),
      expect.stringMatching(
        /^o-2,"Sep 19, 2026, 12:00:00.AM",Lin,100%,900,JPY$/,
      ),
    ]);
    // What the user approves names every column the file has.
    expect(prompt).toContain('Amount, Amount (currency)');
  });

  it('heads and reads groups as the view’s own export does, in the language of the tools', async () => {
    const { lines } = await fileOf('analysis', 'zh-CN');
    expect(lines[0]).toBe(
      'Paid（按日）,Buyer,Share的总和,Amount的总和,Amount的总和（币种）,记录数 · Ada,记录数,Amount的总和 ÷ 记录数',
    );
    expect([...lines.slice(1)].sort()).toEqual([
      '2026年9月18日,Ada,12.5%,1204.5,CNY,1,1,"¥1,204.50"',
      '2026年9月19日,Lin,100%,900,JPY,0,1,JP¥900.00',
    ]);
  });

  it.each(['record', 'analysis'] as const)(
    'gives a withheld reference no name and a withheld amount no currency (%s)',
    async kind => {
      const { lines, resolve } = await fileOf(
        kind,
        'en',
        ['buyer', 'amount'],
        [
          ...rows,
          // Missing, and its currency is there to read all the same.
          { ...rows[1], id: 'o-3', amount: null },
        ],
      );
      expect(lines[0]).not.toMatch(/Ada/);
      for (const line of lines.slice(1)) {
        expect(line).toMatch(/,\[REDACTED\],[\d.]+%,(\[REDACTED\])?,(,|$)/);
        expect(line).not.toMatch(/Ada|Lin|CNY|JPY|¥|1,?204|900/);
      }
      expect(resolve.mock.calls.flat(2)).not.toContain(REDACTED_VALUE);
    },
  );

  // A result in one currency has it written into the format of its amounts,
  // the one computed from them too.
  it.each(['record', 'analysis'] as const)(
    'leaves a withheld currency out wherever an amount is written (%s)',
    async kind => {
      const { lines } = await fileOf(
        kind,
        'en',
        ['currency'],
        rows.map(row => ({ ...row, currency: 'CNY' })),
      );
      expect(lines.join('\n')).not.toMatch(/CNY|¥|\$/);
      expect(lines.join('\n')).toMatch(/,1204\.5,/);
      if (kind === 'analysis')
        expect(lines.join('\n')).toMatch(/,"1,204\.5"$/m);
    },
  );

  it('keeps numberFormat on formatted numeric group columns when nothing is withheld', async () => {
    const { lines } = await fileOf('analysis', 'en', [], rows, [
      {
        alias: 'shareGroup',
        field: 'share',
        type: AggregationGroupType.TERMS,
      },
    ]);
    const header = lines[0]!.split(',');
    expect(header.indexOf('Share')).toBe(2);
    // Column 0 is quoted ("Sep 18, 2026"), column 1 is Buyer, column 2 is Share group.
    const groupValues = lines
      .slice(1)
      .map(line => line.match(/^"[^"]+",[^,]+,([^,]+),/)?.[1])
      .sort();
    expect(groupValues).toEqual(['100%', '12.5%']);
  });

  it('warns in export_csv preview when records changed while pages were read (#10699)', async () => {
    const { engine, recRt, explore } = await setupExportHarness();
    vi.spyOn(recRt, 'exportRows').mockResolvedValue({
      rows: [{ id: 'ord-1', note: 'first' }],
      total: 2,
      capped: false,
      changed: true,
    });
    const res = (await explore.execute(
      { targetId: 'rec-orders', action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(res.ok).toBe(true);
    expect(res.changed).toBe(true);
    expect(res.warnings).toEqual(
      expect.arrayContaining([
        'The records changed while the file was written, so some may be missing; export again for a whole one.',
      ]),
    );
    engine.dispose();
  });
});
