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
import type { ToolCallContext, WowTool } from '../../src/core/contract.js';
import {
  MemoryViewStore,
  ViewEngine,
  actions,
} from '@ahoo-wang/wow-view-engine';
import { memorySource } from '@ahoo-wang/wow-view-engine/testing';
import {
  createViewEngineTools,
  createViewToolRegistry,
} from '../../src/view/index.js';
import {
  buildManageViewConfirmationPrompt,
  hasChineseTextWords,
  localizeViewEngineTools,
  resolveViewEngineToolLocale,
  resolveViewEngineToolTitle,
  ZH_CN_VIEW_ENGINE_TOOL_TITLES,
} from '../../src/view/titles.js';
import type { FormSnapshot, FormToolHandle } from '../../src/view/types.js';
import { en } from '@ahoo-wang/wow-view-engine/ui';
import { zhCN } from '@ahoo-wang/wow-view-engine/ui';
import { ordersDefinition, recordConfig } from '../fixtures.js';

function callCtx(extra: Partial<ToolCallContext> = {}): ToolCallContext {
  return {
    signal: new AbortController().signal,
    ...extra,
  };
}

function createAllViewEngineTools(
  extra: Partial<Parameters<typeof createViewEngineTools>[0]> = {},
) {
  const registry = extra.registry ?? createViewToolRegistry();
  return createViewEngineTools({
    registry,
    profile: 'full',
    viewManagePolicy: {
      enabled: true,
      allowSavePersonal: true,
      allowSaveShared: true,
      allowPublishSystem: true,
      allowDelete: true,
    },
    submitPolicy: {
      enabled: true,
      allowedFormIds: ['f1'],
      allowDestructive: true,
    },
    actionPolicy: {
      enabled: true,
      allowedActions: ['approve', 'move_stage', 'cancel_order', 'global_sync'],
      allowDanger: true,
    },
    onExportCsv: () => true,
    ...extra,
  });
}

function titleMap(tools: readonly WowTool[]): Record<string, string> {
  return Object.fromEntries(tools.map(t => [t.name, t.title]));
}

describe('createViewEngineTools localization, textWords derivation & toolTitles overrides', () => {
  const EXPECTED_EN_TITLES = {
    catalog_discover: 'Discover Catalog & Schemas',
    field_lookup_values: 'Lookup Field Options & Values',
    view_inspect: 'Inspect Active View',
    view_query: 'Query & Configure Active View',
    view_explore: 'Explore & Drill Views',
    view_export: 'Export View Data',
    dashboard_control: 'Control Dashboard',
    form_inspect: 'Inspect Active Form',
    form_prefill: 'Prefill Active Form Draft',
    view_manage: 'Manage Saved Views & Dashboards',
    form_submit: 'Submit Active Form',
    view_run_action: 'Run Record Action',
  };

  it('preserves default English titles when locale and textWords are omitted or locale is en', () => {
    expect(titleMap(createAllViewEngineTools())).toEqual(EXPECTED_EN_TITLES);
    expect(titleMap(createAllViewEngineTools({ locale: 'en' }))).toEqual(
      EXPECTED_EN_TITLES,
    );
    expect(titleMap(createAllViewEngineTools({ textWords: en }))).toEqual(
      EXPECTED_EN_TITLES,
    );
  });

  it('returns consistent zh-CN titles for all 12 view-engine tools when locale is zh-CN', () => {
    const tools = createAllViewEngineTools({ locale: 'zh-CN' });
    expect(titleMap(tools)).toEqual(ZH_CN_VIEW_ENGINE_TOOL_TITLES);
    expect(titleMap(tools)).toEqual({
      catalog_discover: '发现目录与结构',
      field_lookup_values: '查询字段候选项',
      view_inspect: '查看当前视图',
      view_query: '查询并配置视图',
      view_explore: '探索视图',
      view_export: '导出视图数据',
      dashboard_control: '控制仪表盘',
      form_inspect: '查看当前表单',
      form_prefill: '预填表单草稿',
      view_manage: '管理视图与仪表盘',
      form_submit: '提交当前表单',
      view_run_action: '执行记录操作',
    });
  });

  it('derives zh-CN automatically from zhCN or custom Chinese textWords and respects explicit overrides', () => {
    // Direct zhCN wording map
    expect(titleMap(createAllViewEngineTools({ textWords: zhCN }))).toEqual(
      ZH_CN_VIEW_ENGINE_TOOL_TITLES,
    );

    // Custom partial Chinese textWords
    expect(
      titleMap(
        createAllViewEngineTools({
          textWords: { 'orders.title': '订单管理', missing: undefined },
        }),
      ),
    ).toEqual(ZH_CN_VIEW_ENGINE_TOOL_TITLES);

    // Host context textWords fallback when options.textWords is omitted
    const hostRegistry = createViewToolRegistry();
    hostRegistry.setHostContext({ textWords: zhCN });
    expect(
      titleMap(createAllViewEngineTools({ registry: hostRegistry })),
    ).toEqual(ZH_CN_VIEW_ENGINE_TOOL_TITLES);

    // Explicit English options.textWords overrides Chinese host context
    expect(
      titleMap(
        createAllViewEngineTools({
          registry: hostRegistry,
          textWords: { 'orders.title': 'Orders' },
        }),
      ),
    ).toEqual(EXPECTED_EN_TITLES);

    // Explicit locale: 'en' overrides Chinese textWords and Chinese host context
    expect(
      titleMap(
        createAllViewEngineTools({
          registry: hostRegistry,
          textWords: zhCN,
          locale: 'en',
        }),
      ),
    ).toEqual(EXPECTED_EN_TITLES);

    // Helper direct edge cases
    expect(hasChineseTextWords(undefined)).toBe(false);
    expect(hasChineseTextWords({ empty: undefined, en: 'Orders' })).toBe(false);
    expect(resolveViewEngineToolLocale(undefined, undefined, undefined)).toBe(
      'en',
    );
  });

  it('applies toolTitles overrides over built-in en/zh-CN titles and ignores blank/whitespace/undefined/inherited values', () => {
    const enCustom = createAllViewEngineTools({
      locale: 'en',
      toolTitles: {
        view_inspect: '  Inspect Order List  ',
        view_query: '   ',
        form_prefill: '',
        form_submit: undefined,
      },
    });
    expect(titleMap(enCustom)).toEqual({
      ...EXPECTED_EN_TITLES,
      view_inspect: 'Inspect Order List',
    });

    const zhCustom = createAllViewEngineTools({
      textWords: zhCN,
      toolTitles: {
        view_inspect: '  查看订单列表  ',
        view_query: '   ',
        form_prefill: '',
        form_submit: undefined,
      },
    });
    expect(titleMap(zhCustom)).toEqual({
      ...ZH_CN_VIEW_ENGINE_TOOL_TITLES,
      view_inspect: '查看订单列表',
    });

    expect(
      resolveViewEngineToolTitle('toString', 'Default Title', 'en', {}),
    ).toBe('Default Title');
    expect(
      resolveViewEngineToolTitle('custom_tool', 'Custom Tool', 'zh-CN'),
    ).toBe('Custom Tool');

    const syntheticTool: WowTool = {
      name: 'custom_tool',
      title: 'Custom Tool',
      description: 'desc',
      domain: 'view',
      safety: 'read',
      parameters: { type: 'object' },
      execute: () => ({ ok: true }),
    };
    expect(localizeViewEngineTools([syntheticTool], 'zh-CN')[0]).toBe(
      syntheticTool,
    );
  });

  it('localizes view_manage confirmation prompts in zh-CN', async () => {
    const store = new MemoryViewStore();
    const engine = new ViewEngine({
      resources: [
        {
          definition: ordersDefinition(),
          source: memorySource([
            { id: 'o1', warehouse: 'CN', status: 'NEW', amount: 100 },
          ]),
        },
      ],
      store,
    });
    const registry = createViewToolRegistry();
    registry.setHostContext({ engine });
    const runtime = await engine.open('system:orders:all');
    registry.registerSurface({
      kind: 'record',
      targetId: 'orders-s',
      surfaceRole: 'workbench',
      engine,
      runtime: runtime as Extract<typeof runtime, { kind: 'record' }>,
    });
    const tools = createAllViewEngineTools({ registry, locale: 'zh-CN' });
    const manageTool = tools.find(t => t.name === 'view_manage')!;

    const promptSaveAs = await manageTool.confirmation!(
      {
        action: 'save_as',
        title: '华东订单视图',
        audience: 'shared',
        dashboardId: 'board-1',
      },
      callCtx({ callId: 'm1' }),
    );
    expect(promptSaveAs.title).toBe('确认视图操作：另存为');
    expect(promptSaveAs.allowLabel).toBe('确认');
    expect(promptSaveAs.tone).toBe('danger');
    expect(promptSaveAs.lines).toEqual([
      { label: '操作', value: '另存为' },
      { label: '视图', value: 'All orders (system:orders:all)' },
      { label: '可见范围', value: '系统' },
      { label: '新标题', value: '华东订单视图' },
      { label: '新的可见范围', value: '共享' },
    ]);

    const clearDefault = await manageTool.confirmation!(
      { action: 'set_default', definitionId: 'orders' },
      callCtx({ callId: 'm2' }),
    );
    expect(clearDefault.lines).toEqual([
      { label: '操作', value: '设为默认' },
      { label: '视图定义', value: 'Orders (orders)' },
      { label: '默认视图', value: '无（清除默认视图）' },
    ]);

    // A call that cannot be carried out says why, in zh-CN.
    const emptyPrompt = await manageTool.confirmation!(
      {},
      callCtx({ callId: 'm3' }),
    );
    expect(emptyPrompt.title).toBe('视图操作无法执行');
    expect(emptyPrompt.lines).toEqual([
      { value: 'Unsupported view_manage action "".' },
    ]);

    // Unknown action & unknown audience fallback in zh-CN
    const fallbackPrompt = buildManageViewConfirmationPrompt('zh-CN', {
      action: 'custom_op',
      audience: 'custom_scope',
      danger: false,
    });
    expect(fallbackPrompt.title).toBe('确认视图操作：custom_op');
    expect(fallbackPrompt.lines).toEqual([
      { label: '操作', value: 'custom_op' },
      { label: '可见范围', value: 'custom_scope' },
    ]);
  });

  it('localizes form_submit confirmation prompts in zh-CN (missing form, default note, custom summary)', async () => {
    const registry = createViewToolRegistry();
    const tools = createAllViewEngineTools({ registry, locale: 'zh-CN' });
    const submitTool = tools.find(t => t.name === 'form_submit')!;

    // No open form
    const missingNoId = await submitTool.confirmation!(
      {},
      callCtx({ callId: 's0' }),
    );
    expect(missingNoId.title).toBe('提交表单');
    expect(missingNoId.lines[0]?.value).toBe('当前没有打开的表单。');
    expect(missingNoId.tone).toBe('danger');

    const missingWithId = await submitTool.confirmation!(
      { formId: 'f404' },
      callCtx({ callId: 's1' }),
    );
    expect(missingWithId.lines[0]?.value).toBe('表单「f404」已关闭。');

    const snap: FormSnapshot = {
      formId: 'f1',
      sessionId: 'sess-1',
      title: '创建订单',
      commandName: 'sales.order.CreateOrder',
      mode: 'create',
      aggregateId: 'ord-1',
      risk: 'destructive',
      readOnly: false,
      submitting: false,
      dirty: true,
      dirtyFields: ['amount'],
      valid: true,
      submitBlockedReason: null,
      fields: [
        {
          path: 'amount',
          label: '金额',
          type: 'number',
          required: true,
          visible: true,
          readOnly: false,
          disabled: false,
        },
      ],
      values: { amount: 500 },
      fieldErrors: {},
      formErrors: [],
    };
    const handle: FormToolHandle = {
      formId: 'f1',
      isOpen: () => true,
      snapshot: () => snap,
      validate: async () => [],
      prefill: () => ({
        applied: [],
        skipped: [],
        rejected: [],
        valid: true,
        dirtyFields: [],
        fieldErrors: {},
        formErrors: [],
      }),
      submit: async () => ({ ok: true }),
    };
    registry.registerForm(handle);

    const defaultPrompt = await submitTool.confirmation!(
      { formId: 'f1' },
      callCtx({ callId: 's2' }),
    );
    expect(defaultPrompt.title).toBe('提交表单：创建订单');
    expect(defaultPrompt.allowLabel).toBe('确认提交');
    expect(defaultPrompt.note).toBe(
      '确认提交「创建订单」（新建），发送以上每一个值。',
    );
    expect(defaultPrompt.tone).toBe('danger');
    expect(defaultPrompt.lines.map(l => l.label)).toEqual([
      '表单',
      '命令',
      '目标 ID',
      '金额',
    ]);

    const customNotePrompt = await submitTool.confirmation!(
      { formId: 'f1', summary: '客户确认下单' },
      callCtx({ callId: 's3' }),
    );
    expect(customNotePrompt.note).toBe(
      '确认提交「创建订单」（新建），发送以上每一个值。',
    );
    expect(customNotePrompt.lines[customNotePrompt.lines.length - 1]).toEqual({
      label: '模型的说明',
      value: '客户确认下单',
    });
  });

  it('localizes view_run_action confirmation prompts in zh-CN (unavailable, global, bulk >5 rows, moveToLane, hasForm)', async () => {
    const def = ordersDefinition({
      fields: ordersDefinition().fields.map(field =>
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
        rowKey: 'id',
        paging: 'paged',
        layouts: ['table', 'kanban'],
      },
      views: [
        {
          id: 'all',
          title: 'All',
          config: recordConfig({
            table: {
              columns: [
                { field: 'id' },
                { field: 'warehouse' },
                { field: 'status' },
                { field: 'amount' },
              ],
            },
          }),
        },
      ],
    });
    const rows = Array.from({ length: 7 }, (_, i) => ({
      id: `o${i + 1}`,
      warehouse: 'CN',
      status: 'NEW',
      amount: (i + 1) * 10,
    }));
    const engine = new ViewEngine({
      resources: [
        {
          definition: def,
          source: memorySource(rows),
        },
      ],
      store: new MemoryViewStore(),
    });
    const runtime = await engine.open('system:orders:all');
    if (runtime.kind !== 'record') throw new Error('expected record');

    const declaredActions = actions([
      {
        id: 'approve',
        label: '审批通过',
        run: async () => {},
      },
      {
        id: 'move_stage',
        label: '切换状态',
        moves: 'status',
        run: async () => {},
      },
    ]);

    const registry = createViewToolRegistry();
    registry.registerSurface({
      targetId: 'orders-main',
      surfaceRole: 'workbench',
      kind: 'record',
      engine,
      runtime,
      declaredActions,
      actionProvider: {
        listGlobalActions: () => [
          {
            id: 'global_sync',
            label: '同步数据',
            place: 'global',
            tone: 'default',
            available: true,
            disabledReason: null,
            asksFirst: true,
            hasForm: false,
          },
        ],
        listRowActions: () => [
          {
            id: 'cancel_order',
            label: '取消订单',
            place: 'row',
            tone: 'danger',
            available: true,
            disabledReason: null,
            asksFirst: true,
            hasForm: true,
          },
        ],
      },
    });

    const tools = createAllViewEngineTools({ registry, locale: 'zh-CN' });
    const actionTool = tools.find(t => t.name === 'view_run_action')!;

    // Disallowed / unavailable action
    const unavailable = await actionTool.confirmation!(
      { actionId: 'not_allowed_action' },
      callCtx({ callId: 'a0' }),
    );
    expect(unavailable.title).toBe('执行操作');
    expect(unavailable.tone).toBe('danger');
    expect(unavailable.risk).toBe('destructive');

    // Global action (0 rows)
    const globalPrompt = await actionTool.confirmation!(
      { actionId: 'global_sync', place: 'global' },
      callCtx({ callId: 'a1' }),
    );
    expect(globalPrompt.title).toBe('执行操作：同步数据');
    expect(globalPrompt.risk).toBe('confirm');
    expect(globalPrompt.note).toBe('在「orders」上执行「同步数据」。');
    expect(globalPrompt.allowLabel).toBe('同步数据');
    expect(globalPrompt.lines).toEqual([
      { label: '操作', value: '同步数据 (global_sync)' },
      { label: '视图', value: 'orders' },
      { label: '位置', value: '全局' },
    ]);

    // Bulk action with > 5 rows
    const bulkPrompt = await actionTool.confirmation!(
      {
        actionId: 'approve',
        place: 'bulk',
        rowKeys: ['o1', 'o2', 'o3', 'o4', 'o5', 'o6'],
      },
      callCtx({ callId: 'a2' }),
    );
    expect(bulkPrompt.title).toBe('执行操作：审批通过');
    expect(bulkPrompt.note).toBe('对 6 条记录执行「审批通过」。');
    expect(bulkPrompt.lines).toEqual([
      { label: '操作', value: '审批通过 (approve)' },
      { label: '视图', value: 'orders' },
      { label: '位置', value: '批量' },
      { label: '记录', value: '6 条（o1, o2, o3, o4, o5, o6）' },
    ]);

    // Kanban move action (<= 5 rows + Target Lane)
    const movePrompt = await actionTool.confirmation!(
      {
        actionId: 'move_stage',
        place: 'row',
        rowKeys: ['o1'],
        moveToLane: 'PAID',
      },
      callCtx({ callId: 'a3' }),
    );
    expect(movePrompt.lines).toEqual([
      { label: '操作', value: '切换状态 (move_stage)' },
      { label: '视图', value: 'orders' },
      { label: '位置', value: '行内' },
      { label: '记录', value: '1 条（o1）' },
      { label: '目标分栏', value: 'Paid (PAID)' },
    ]);

    // Action with form + danger tone
    const formActionPrompt = await actionTool.confirmation!(
      { actionId: 'cancel_order', place: 'row', rowKeys: ['o1'] },
      callCtx({ callId: 'a4' }),
    );
    expect(formActionPrompt.allowLabel).toBe('打开表单');
    expect(formActionPrompt.tone).toBe('danger');
    expect(formActionPrompt.risk).toBe('destructive');
    expect(formActionPrompt.lines).toContainEqual({
      label: '下一步',
      value: '打开操作表单供填写，不会自动提交。',
    });
  });

  it('declares static semantic risk on all standard view-engine tools', () => {
    const registry = createViewToolRegistry();
    const risks = Object.fromEntries(
      createAllViewEngineTools({ registry }).map(t => [t.name, t.risk]),
    );
    expect(risks).toEqual({
      catalog_discover: 'safe',
      field_lookup_values: 'safe',
      view_inspect: 'safe',
      view_query: 'safe',
      view_explore: 'safe',
      view_export: 'destructive',
      dashboard_control: 'safe',
      form_inspect: 'safe',
      form_prefill: 'safe',
      view_manage: 'confirm',
      form_submit: 'confirm',
      view_run_action: 'confirm',
    });
  });
});
