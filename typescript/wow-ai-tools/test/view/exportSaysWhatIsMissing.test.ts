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
  MemoryViewStore,
  ViewEngine,
  type AnalysisViewRuntime,
  type RecordViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import { describe, expect, it, vi } from 'vitest';
import type { ToolJsonObject } from '../../src/core/contract.js';
import { GROUPS_HIDDEN } from '../../src/core/groupsHidden.js';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type ExportCsvPayload,
} from '../../src/view/index.js';
import {
  analysisConfig,
  ordersDefinition,
  testEnvironment,
  testSource,
} from '../fixtures.js';
import { describing } from './hidingFixture.js';

async function setupAnalysisExport(opts: {
  readonly hidesGroups?: boolean;
  /** The view's limit, and the most groups its definition allows. */
  readonly limit?: number;
  readonly locale?: 'en' | 'zh-CN';
}) {
  const rows = [
    { warehouse: 'CN', orders: 100 },
    { warehouse: 'US', orders: 200 },
  ];
  const baseDef = ordersDefinition();
  const def = {
    ...baseDef,
    // At the most there may be, whether there are more cannot be asked.
    analysis: {
      ...baseDef.analysis!,
      ...(opts.limit !== undefined ? { limits: { maxLimit: opts.limit } } : {}),
    },
    views: [
      {
        id: 'by-warehouse',
        title: 'By warehouse',
        config: analysisConfig({
          ...(opts.limit !== undefined ? { limit: opts.limit } : {}),
        }),
      },
    ],
  };
  const source = testSource({
    ...describing(opts.hidesGroups === true),
    aggregate: () =>
      Promise.resolve({
        rows,
      }),
  });
  const engine = new ViewEngine({
    environment: testEnvironment().environment,
    resources: [{ definition: def, source }],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open(
    'system:orders:by-warehouse',
  )) as AnalysisViewRuntime;
  const registry = createViewToolRegistry();
  registry.setHostContext({ engine });
  registry.registerSurface({
    kind: 'analysis',
    targetId: 'an',
    surfaceRole: 'workbench',
    engine,
    runtime,
  });
  runtime.apply();
  await expect.poll(() => runtime.getSnapshot().query.status).toBe('success');

  const delivered: ExportCsvPayload[] = [];
  const onExportCsv = vi.fn((payload: ExportCsvPayload) => {
    delivered.push(payload);
    return true;
  });
  const tools = createViewEngineTools({
    registry,
    profile: 'full',
    locale: opts.locale ?? 'en',
    onExportCsv,
  });
  const exportTool = tools.find(t => t.name === 'view_export')!;
  const exploreTool = tools.find(t => t.name === 'view_explore')!;
  return { exportTool, exploreTool, delivered };
}

describe('G1-H03 view_export honesty for hidesGroups and atLimit', () => {
  it('preserves hidesGroups and GROUPS_HIDDEN in prompt (en & zh-CN), ExportCsvPayload, and deliverExport result', async () => {
    for (const locale of ['en', 'zh-CN'] as const) {
      const { exportTool, delivered } = await setupAnalysisExport({
        hidesGroups: true,
        locale,
      });
      const call = {
        callId: `hg-${locale}`,
        signal: new AbortController().signal,
      };
      const prompt = await exportTool.confirmation!({}, call);
      const promptText = prompt.lines
        .map(l => `${l.label ?? ''}:${l.value}`)
        .join('\n');
      expect(promptText).toMatch(
        locale === 'zh-CN'
          ? /隐去|记录过少|未包含/
          : /leaves out|too few records|Not in the file/i,
      );

      const out = (await exportTool.execute(
        {},
        { ...call, confirmedAt: Date.now() },
      )) as ToolJsonObject;
      expect(out.ok).toBe(true);
      expect(out.hidesGroups).toBe(true);
      expect(out.warnings).toContain(GROUPS_HIDDEN);
      expect(delivered).toHaveLength(1);
      expect(delivered[0].hidesGroups).toBe(true);
    }
  });

  it('preserves atLimit in prompt, ExportCsvPayload, deliverExport result, and export_csv preview', async () => {
    const { exportTool, exploreTool, delivered } = await setupAnalysisExport({
      limit: 2,
      locale: 'en',
    });
    const call = { callId: 'lim-1', signal: new AbortController().signal };
    const prompt = await exportTool.confirmation!({}, call);
    const rowsLine = prompt.lines.find(l => l.label === 'Rows');
    expect(rowsLine?.value).toMatch(/limit.*2|2.*limit/i);

    const out = (await exportTool.execute(
      {},
      { ...call, confirmedAt: Date.now() },
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    expect(out.atLimit).toBe(2);
    expect(Array.isArray(out.warnings)).toBe(true);
    expect((out.warnings as readonly string[]).length).toBeGreaterThan(0);
    expect(delivered[0].atLimit).toBe(2);

    const preview = (await exploreTool.execute(
      { action: 'export_csv' },
      { signal: new AbortController().signal },
    )) as ToolJsonObject;
    expect(preview.ok).toBe(true);
    expect(preview.atLimit).toBe(2);
    expect(String(preview.warnings)).toContain('there may be more');
  });

  it('says in Chinese too that there may be more groups', async () => {
    const { exportTool } = await setupAnalysisExport({
      limit: 2,
      locale: 'zh-CN',
    });
    const prompt = await exportTool.confirmation!(
      {},
      { callId: 'lim-zh', signal: new AbortController().signal },
    );
    expect(prompt.lines.find(line => line.label === '行数')?.value).toBe(
      '2（已达到 2 个分组的上限，可能还有更多）',
    );
  });

  it('says nothing is missing of a file that holds every group', async () => {
    const { exportTool, delivered } = await setupAnalysisExport({});
    const call = { callId: 'all', signal: new AbortController().signal };
    const prompt = await exportTool.confirmation!({}, call);
    expect(prompt.lines.find(line => line.label === 'Rows')?.value).toBe('2');
    expect(prompt.lines.map(line => line.label)).not.toContain(
      'Not in the file',
    );
    const out = (await exportTool.execute(
      {},
      { ...call, confirmedAt: Date.now() },
    )) as ToolJsonObject;
    expect(out).toMatchObject({ ok: true, rowCount: 2, truncated: false });
    for (const mark of ['atLimit', 'hidesGroups', 'changed', 'warnings'])
      expect(out).not.toHaveProperty(mark);
    expect(delivered[0]).not.toHaveProperty('atLimit');
    expect(delivered[0]).not.toHaveProperty('hidesGroups');
  });
});

describe('the answer of a record export that is not whole', () => {
  it.each<[string, { capped: boolean; changed?: true }, RegExp, RegExp]>([
    ['capped', { capped: true }, /^1 \(capped at \d+/, /capped at \d+ rows/],
    [
      'read while its records changed',
      { capped: false, changed: true },
      /records changed while reading/,
      /records changed while the file was written/,
    ],
  ])('%s', async (_what, read, shown, warned) => {
    const row = { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 1 };
    const engine = new ViewEngine({
      resources: [
        { definition: ordersDefinition(), source: memorySource([row]) },
      ],
      store: new MemoryViewStore(),
    });
    const runtime = (await engine.open(
      'system:orders:all',
    )) as RecordViewRuntime;
    runtime.apply();
    await expect.poll(() => runtime.getSnapshot().query.status).toBe('success');
    vi.spyOn(runtime, 'exportRows').mockResolvedValue({ rows: [row], ...read });
    const registry = createViewToolRegistry();
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders',
      surfaceRole: 'workbench',
      engine,
      runtime,
    });
    const tool = createViewEngineTools({
      registry,
      profile: 'full',
      onExportCsv: () => true,
    }).find(({ name }) => name === 'view_export')!;

    const call = { callId: 'rec', signal: new AbortController().signal };
    const prompt = await tool.confirmation!({}, call);
    expect(prompt.lines.find(line => line.label === 'Rows')?.value).toMatch(
      shown,
    );
    const out = (await tool.execute(
      {},
      { ...call, confirmedAt: Date.now() },
    )) as ToolJsonObject;
    expect(out).toMatchObject({ ok: true, truncated: read.capped });
    expect(out.warnings).toEqual([expect.stringMatching(warned)]);
  });
});
