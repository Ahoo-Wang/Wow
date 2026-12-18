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
  AggregationGroupType,
  AggregationMetricType,
  type ToolJsonObject,
} from '@ahoo-wang/wow-client/dsl';
import {
  MemoryViewStore,
  ViewEngine,
  emptyDashboardConfig,
  text,
  type AnalysisViewConfig,
  type AnalysisViewRuntime,
  type DashboardDefinition,
  type DashboardRuntime,
  type DataViewDefinition,
  type RecordViewConfig,
  type RecordViewRuntime,
} from '../../src/index.js';
import { analysisConfig, ordersDefinition, recordConfig } from '../fixtures.js';
import { memorySource } from '../../src/testing/index.js';
import {
  composeWowTools,
  createViewEngineTools,
  createViewToolRegistry,
  type ExportCsvColumn,
  type ExportCsvHandler,
  type ExportCsvPayload,
} from '../../src/tools/index.js';
import { applyOutputBudget } from '../../src/tools/budget.js';
import { EXPORT_CSV_SHRINK_STEPS } from '../../src/tools/exploreExport.js';
import { REDACTED_VALUE } from '../../src/tools/redact.js';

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

  return { engine, recRt, anaRt, dashRt, panelId, registry, explore };
}

describe('view_explore(action: "export_csv") delivery callback & downloaded contract', () => {
  it('documents downloaded: true vs false clearly in view_explore schema and descriptions', async () => {
    const { engine, explore } = await setupExportHarness();
    expect(explore.description).toContain('downloaded: true');
    expect(explore.description).toContain('downloaded: false');
    const props = explore.parameters.properties as Record<
      string,
      { description?: string }
    >;
    expect(props.action.description).toContain('downloaded: true');
    expect(props.action.description).toContain('downloaded: false');
    expect(props.export.description).toContain('downloaded');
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
    expect(String(recRes.note)).toContain('onExportCsv');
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
    const { engine, recRt, explore } = await setupExportHarness({
      onExportCsv,
    });

    const recRes = (await explore.execute(
      {
        targetId: 'rec-orders',
        action: 'export_csv',
        export: { filename: '  q1-orders.csv  ', previewLines: 3 },
      },
      callCtx(),
    )) as ToolJsonObject;

    expect(recRes.ok).toBe(true);
    expect(recRes.downloaded).toBe(true);
    expect(recRes.filename).toBe('q1-orders.csv');
    expect(recRes.rowCount).toBe(8);
    expect(recRes.truncated).toBe(false);
    expect(recRes.note).toBeUndefined();
    expect(recRes.warnings).toBeUndefined();
    expect(recRes.preview).toHaveLength(4); // header + 3 preview lines

    // Selected-row scope delivery also passes only selected redacted rows
    recRt.select(['ord-2']);
    const selRes = (await explore.execute(
      {
        targetId: 'rec-orders',
        action: 'export_csv',
        export: { scope: 'selected', filename: 'selected.csv' },
      },
      callCtx(),
    )) as ToolJsonObject;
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
    expect(csvLines[1]).toContain('2026-01-01T12:00:00.000Z');

    // Zero sensitive leakage in payload.csv, payload.rows, payload.columns, or preview
    const serializedAll = JSON.stringify({
      columns: payload.columns,
      rows: payload.rows,
      csv: payload.csv,
      preview: recRes.preview,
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
    const { engine: anaEngine, explore: anaExplore } = await setupExportHarness(
      { onExportCsv: asyncTrueHandler },
    );
    const anaRes = (await anaExplore.execute(
      {
        targetId: 'ana-orders',
        action: 'export_csv',
        export: { previewLines: 0 },
      },
      callCtx(),
    )) as ToolJsonObject;
    expect(anaRes.ok).toBe(true);
    expect(anaRes.downloaded).toBe(true);
    expect(anaRes.note).toBeUndefined();
    expect(anaRes.preview).toHaveLength(1); // header only when previewLines: 0
    expect(asyncTrueHandler).toHaveBeenCalledTimes(1);
    const anaPayload = asyncTrueHandler.mock.calls[0][0];
    expect(anaPayload.rowCount).toBeGreaterThan(0);
    expect(anaPayload.csv).not.toContain('SECRET-NID-');
    expect(JSON.stringify(anaPayload.rows)).not.toContain('SECRET-NID-');
    expect(anaPayload.csv).toContain(REDACTED_VALUE);

    engine.dispose();
    anaEngine.dispose();
  });

  it('sets downloaded: false with declined preview-only warning when onExportCsv returns false', async () => {
    const onExportCsv = vi.fn<ExportCsvHandler>(async () => false);
    const { engine, recRt, explore } = await setupExportHarness({
      onExportCsv,
    });

    vi.spyOn(recRt, 'exportRows').mockResolvedValue({
      rows: makeRows(2),
      capped: true,
    });

    const res = (await explore.execute(
      { targetId: 'rec-orders', action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;

    expect(onExportCsv).toHaveBeenCalledTimes(1);
    expect(res.ok).toBe(true);
    expect(res.downloaded).toBe(false);
    expect(res.truncated).toBe(true);
    expect(String(res.note)).toContain('declined delivery');
    expect(String(res.note)).toContain('Do not tell the user');
    expect(res.warnings).toEqual([
      expect.stringContaining('declined delivery'),
      expect.stringContaining('capped'),
    ]);

    engine.dispose();
  });

  it('catches synchronous and async errors thrown by onExportCsv and returns structured toolError', async () => {
    const throwingError = vi.fn<ExportCsvHandler>(async () => {
      throw new Error('Blob download blocked by sandbox');
    });
    const { engine: eng1, explore: explore1 } = await setupExportHarness({
      onExportCsv: throwingError,
    });
    const errRes1 = (await explore1.execute(
      {
        targetId: 'rec-orders',
        action: 'export_csv',
        export: { filename: 'blocked.csv' },
      },
      callCtx(),
    )) as ToolJsonObject;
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
    const { engine: eng2, explore: explore2 } = await setupExportHarness({
      onExportCsv: throwingString,
    });
    const errRes2 = (await explore2.execute(
      { targetId: 'ana-orders', action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
    expect(errRes2.ok).toBe(false);
    expect(errRes2.code).toBe('failed');
    expect(errRes2.downloaded).toBe(false);
    expect(String(errRes2.message)).toContain('disk full');

    eng1.dispose();
    eng2.dispose();
  });

  it('forwards onExportCsv through composeWowTools without stripping it', async () => {
    const onExportCsv = vi.fn<ExportCsvHandler>(() => true);
    const { engine, explore } = await setupExportHarness({
      onExportCsv,
      useCompose: true,
    });

    const res = (await explore.execute(
      { targetId: 'rec-orders', action: 'export_csv' },
      callCtx(),
    )) as ToolJsonObject;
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
