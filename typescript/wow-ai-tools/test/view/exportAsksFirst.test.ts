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
 * Data leaves the application as a file only after the user approved a
 * prompt showing what is exported: `view_export` asks and hands over exactly
 * the file it showed; `view_explore`'s `export_csv` only previews.
 */

import { describe, expect, it, vi } from 'vitest';
import { FilterOperator } from '@ahoo-wang/wow-client/dsl';
import type {
  ToolCallContext,
  ToolConfirmationPrompt,
  ToolJsonObject,
  WowTool,
} from '../../src/core/contract.js';
import { MemoryViewStore, ViewEngine } from '@ahoo-wang/wow-view-engine';
import type { RecordViewRuntime } from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
  type ExportCsvHandler,
} from '../../src/view/index.js';
import { exportFilename } from '../../src/view/exportFile.js';
import { ordersDefinition } from '../fixtures.js';

function ctx(callId?: string, turnId = 't1'): ToolCallContext {
  return {
    signal: new AbortController().signal,
    turnId,
    ...(callId ? { callId } : {}),
  };
}

const ROWS = [
  { id: 'o1', warehouse: 'CN', status: 'PAID', amount: 10 },
  { id: 'o2', warehouse: 'US', status: 'NEW', amount: 20 },
  { id: 'o3', warehouse: 'CN', status: 'PAID', amount: 30 },
];

async function setup(
  options: {
    onExportCsv?: ExportCsvHandler;
    profile?: 'readonly' | 'analyst' | 'operator' | 'full';
    title?: string;
    locale?: 'zh-CN' | 'en';
    unfiltered?: boolean;
  } = {},
) {
  const engine = new ViewEngine({
    resources: [{ definition: ordersDefinition(), source: memorySource(ROWS) }],
    store: new MemoryViewStore(),
  });
  const runtime = (await engine.open('system:orders:all')) as RecordViewRuntime;
  if (!options.unfiltered)
    runtime.edit({
      filter: {
        op: FilterOperator.AND,
        children: [
          { field: 'status', operator: FilterOperator.EQ, value: 'PAID' },
        ],
      },
    });
  runtime.apply();
  await vi.waitFor(() =>
    expect(runtime.getSnapshot().result?.data.kind).toBe('record'),
  );
  const registry = createViewToolRegistry();
  registry.registerSurface({
    kind: 'record',
    targetId: 'orders',
    surfaceRole: 'workbench',
    engine,
    runtime,
    ...(options.title !== undefined ? { title: options.title } : {}),
  });
  const onExportCsv = vi.fn<ExportCsvHandler>(
    options.onExportCsv ?? (() => true),
  );
  const tools = createViewEngineTools({
    registry,
    profile: options.profile ?? 'operator',
    onExportCsv,
    ...(options.locale ? { locale: options.locale } : {}),
  });
  const find = (name: string): WowTool | undefined =>
    tools.find(t => t.name === name);
  return { engine, runtime, onExportCsv, tools, find };
}

function line(prompt: ToolConfirmationPrompt, label: string): string {
  const found = prompt.lines.find(item => item.label?.startsWith(label));
  if (!found) throw new Error(`no line ${label}`);
  return found.value;
}

describe('view_explore’s export_csv never hands a file over', () => {
  it.each([
    [{}],
    [{ export: { scope: 'all' } }],
    [{ export: { scope: 'selected' } }],
  ])('previews %j without calling the host’s export handler', async extra => {
    const { find, onExportCsv } = await setup();
    const out = (await find('view_explore')!.execute(
      { targetId: 'orders', action: 'export_csv', ...extra },
      ctx('c1'),
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    expect(out.downloaded).toBe(false);
    expect(String(out.note)).toContain('view_export');
    expect(onExportCsv).not.toHaveBeenCalled();
  });
});

describe('view_export asks first and hands over what it showed', () => {
  it('is offered only when the host gives an export handler, and not to a read-only profile', async () => {
    const registry = createViewToolRegistry();
    const names = (opts: Parameters<typeof createViewEngineTools>[0]) =>
      createViewEngineTools(opts).map(t => t.name);
    expect(names({ registry })).not.toContain('view_export');
    expect(
      names({ registry, profile: 'readonly', onExportCsv: () => true }),
    ).not.toContain('view_export');
    expect(names({ registry, onExportCsv: () => true })).toContain(
      'view_export',
    );
    const { find } = await setup();
    const tool = find('view_export')!;
    expect(tool.confirm).toBe('user');
    expect(tool.safety).toBe('write');
    expect(tool.risk).toBe('destructive');
  });

  it('shows the view, its filters, the rows, every column and the file name', async () => {
    const { find } = await setup();
    const prompt = await find('view_export')!.confirmation!(
      { targetId: 'orders', filename: 'paid' },
      ctx('c1'),
    );
    expect(prompt.risk).toBe('destructive');
    expect(line(prompt, 'View')).toBe('Orders');
    expect(line(prompt, 'Filters')).toContain('Status');
    expect(line(prompt, 'Filters')).toContain('PAID');
    expect(line(prompt, 'Rows')).toBe('2');
    expect(line(prompt, 'Columns')).toContain('Order');
    expect(line(prompt, 'File')).toBe('paid.csv');
  });

  it('spells out hidden characters a view title would carry into the prompt', async () => {
    const { find } = await setup({ title: 'Orders\u202e\u200bfdp.exe' });
    const prompt = await find('view_export')!.confirmation!(
      { targetId: 'orders' },
      ctx('c1'),
    );
    expect(line(prompt, 'View')).toBe('Orders\\u202e\\u200bfdp.exe');
  });

  it.each([
    ['../../etc/pass\u202ewd.csv', 'orders', 'etcpasswd.csv'],
    ['  q1 orders  ', 'orders', 'q1 orders.csv'],
    ['C:\\temp\\a:b*?.CSV', 'orders', 'Ctempab.csv'],
    ['...', 'orders', 'orders.csv'],
    ['\u0000\u0007', 'orders', 'orders.csv'],
    [undefined, 'orders', 'orders.csv'],
    ['x'.repeat(200), 'orders', `${'x'.repeat(116)}.csv`],
  ])('names the file %j as %s → %s', (asked, definitionId, expected) => {
    expect(exportFilename(asked, definitionId)).toBe(expected);
  });

  it('hands over the rows it showed, even when the view changes before the approval runs', async () => {
    const { find, runtime, onExportCsv } = await setup();
    const tool = find('view_export')!;
    const prompt = await tool.confirmation!({ targetId: 'orders' }, ctx('c1'));
    expect(line(prompt, 'Rows')).toBe('2');
    vi.spyOn(runtime, 'exportRows').mockResolvedValue({
      rows: ROWS,
      capped: false,
    });
    const out = (await tool.execute(
      { targetId: 'orders' },
      ctx('c1'),
    )) as ToolJsonObject;
    expect(out.ok).toBe(true);
    expect(out.downloaded).toBe(true);
    expect(onExportCsv).toHaveBeenCalledTimes(1);
    expect(onExportCsv.mock.calls[0][0].rowCount).toBe(2);
  });

  it.each([
    ['never shown', async () => undefined],
    [
      'declined',
      async (tool: WowTool) => {
        await tool.confirmation!({ targetId: 'orders' }, ctx('c1'));
        await tool.discardConfirmation!({ targetId: 'orders' }, ctx('c1'));
      },
    ],
    [
      'shown for another call',
      async (tool: WowTool) => {
        await tool.confirmation!({ targetId: 'orders' }, ctx('c0'));
      },
    ],
  ])('hands nothing over for an export %s', async (_n, before) => {
    const { find, onExportCsv } = await setup();
    const tool = find('view_export')!;
    await before(tool);
    const out = (await tool.execute(
      { targetId: 'orders' },
      ctx('c1'),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(onExportCsv).not.toHaveBeenCalled();
  });

  it('without a call id runs only the arguments it showed, in the turn it showed them', async () => {
    const { find, onExportCsv } = await setup();
    const tool = find('view_export')!;
    await tool.confirmation!({ targetId: 'orders', filename: 'a' }, ctx());
    const other = (await tool.execute(
      { targetId: 'orders', filename: 'b' },
      ctx(),
    )) as ToolJsonObject;
    expect(other.code).toBe('stale_confirmation');
    const later = (await tool.execute(
      { targetId: 'orders', filename: 'a' },
      ctx(undefined, 't2'),
    )) as ToolJsonObject;
    expect(later.code).toBe('stale_confirmation');
    const same = (await tool.execute(
      { targetId: 'orders', filename: 'a' },
      ctx(),
    )) as ToolJsonObject;
    expect(same.downloaded).toBe(true);
    expect(onExportCsv.mock.calls[0][0].filename).toBe('a.csv');
  });

  it.each([[{ targetId: 'nowhere' }], [{ targetId: 'orders', scope: 'some' }]])(
    'refuses %j before asking',
    async args => {
      const { find } = await setup();
      const decision = await find('view_export')!.precheck!(args);
      expect(decision).toEqual(expect.objectContaining({ allowed: false }));
    },
  );
});

describe('the exported file holds only what the prompt lists', () => {
  it('hands over no field outside the shown columns', async () => {
    const { find, onExportCsv, runtime } = await setup();
    vi.spyOn(runtime, 'exportRows').mockResolvedValue({
      rows: ROWS.map(row => ({
        ...row,
        internalNote: 'not a column',
        nested: { deep: 'x' },
      })),
      capped: false,
    });
    const tool = find('view_export')!;
    const prompt = await tool.confirmation!({ targetId: 'orders' }, ctx('c1'));
    await tool.execute({ targetId: 'orders' }, ctx('c1'));
    const payload = onExportCsv.mock.calls[0][0];
    const shown = payload.columns.map(column => column.field);
    for (const row of payload.rows) {
      expect(Object.keys(row).every(key => shown.includes(key))).toBe(true);
    }
    expect(JSON.stringify(payload)).not.toContain('not a column');
    expect(line(prompt, 'Columns')).not.toContain('internalNote');
  });

  it.each([
    [' . ./x', 'x.csv'],
    ['CON', '_CON.csv'],
    ['lpt1.txt', '_lpt1.txt.csv'],
    [`${'a'.repeat(115)}\u{1F600}b`, `${'a'.repeat(115)}\u{1F600}.csv`],
    ['report. ', 'report.csv'],
  ])('names the file %j as %s', (asked, expected) => {
    expect(exportFilename(asked, 'orders')).toBe(expected);
  });
});

describe('view_export’s other prompts and answers', () => {
  it('asks in Chinese, and says there is no filter where there is none', async () => {
    const { find } = await setup({ locale: 'zh-CN', unfiltered: true });
    const prompt = await find('view_export')!.confirmation!(
      { targetId: 'orders', scope: 'selected' },
      ctx('c1'),
    );
    expect(prompt.title).toBe('导出数据');
    expect(prompt.allowLabel).toBe('导出');
    expect(line(prompt, '筛选')).toBe('无');
    expect(line(prompt, '行数')).toBe('0（已选中）');
  });

  it('names the conditions the application set apart from the filters', async () => {
    const { find, runtime } = await setup({ unfiltered: true });
    runtime.setScopeFilter({
      op: FilterOperator.AND,
      children: [
        { field: 'warehouse', operator: FilterOperator.EQ, value: 'CN' },
      ],
    });
    const prompt = await find('view_export')!.confirmation!(
      { targetId: 'orders', panelId: 'ignored' },
      ctx('c1'),
    );
    expect(line(prompt, 'Filters')).toBe('none');
    expect(line(prompt, 'Scope set by the application')).toContain('CN');
  });

  it('shows why there is nothing to export, and hands nothing over', async () => {
    const { find, onExportCsv } = await setup();
    const tool = find('view_export')!;
    const prompt = await tool.confirmation!({ targetId: 'nowhere' }, ctx('c1'));
    expect(prompt.tone).toBe('danger');
    expect(prompt.lines).toHaveLength(1);
    const out = (await tool.execute(
      { targetId: 'nowhere' },
      ctx('c1'),
    )) as ToolJsonObject;
    expect(out.code).toBe('stale_confirmation');
    expect(onExportCsv).not.toHaveBeenCalled();
  });

  it('lets a call with a view and a valid scope be asked', async () => {
    const { find } = await setup();
    expect(
      await find('view_export')!.precheck!({
        targetId: 'orders',
        scope: 'all',
      }),
    ).toEqual({ allowed: true });
  });

  it('hands nothing over once the call was aborted', async () => {
    const { find, onExportCsv } = await setup();
    const tool = find('view_export')!;
    await tool.confirmation!({ targetId: 'orders' }, ctx('c1'));
    const aborted = new AbortController();
    aborted.abort();
    const out = (await tool.execute(
      { targetId: 'orders' },
      { signal: aborted.signal, callId: 'c1' },
    )) as ToolJsonObject;
    expect(out.code).toBe('aborted');
    expect(onExportCsv).not.toHaveBeenCalled();
  });
});
