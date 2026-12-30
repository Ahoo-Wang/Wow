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
import type { CommandFormOpener, WowTool } from '../../src/core/contract.js';
import { createWowClientTools } from '../../src/client.js';
import { toolTitleOf, type ToolLocale } from '../../src/core/approval.js';
import { testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from './fixtures.js';

function createAllClientTools(
  extra: Partial<Parameters<typeof createWowClientTools>[0]> = {},
  preferFormOpener?: CommandFormOpener,
) {
  return createWowClientTools({
    services: { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } },
    profile: 'full',
    includeCatalogTool: true,
    commandPolicy: {
      enabled: true,
      allowedCommands: [
        'crm.customer.CreateCustomer',
        'crm.customer.UpdateCustomer',
        'crm.customer.PurgeCustomer',
      ],
      allowDestructive: true,
      ...(preferFormOpener ? { preferFormOpener } : {}),
    },
    routePolicy: {
      enabled: true,
      allowedRoutes: ['crm:summary', 'crm:syncWebhook', 'crm:clearCache'],
      allowWriteMethods: true,
    },
    ...extra,
  });
}

function titleMap(tools: readonly WowTool[]): Record<string, string> {
  return Object.fromEntries(tools.map(t => [t.name, t.title]));
}

describe('createWowClientTools localization & toolTitles overrides', () => {
  const EXPECTED_EN_TITLES = {
    catalog_discover: 'Discover Wow Catalog',
    wow_query: 'Query Wow Data',
    wow_aggregate: 'Run Wow Aggregation',
    wow_command_execute: 'Execute Wow Command',
    wow_service_route: 'Call Wow Service Route',
  };
  const EXPECTED_ZH_TITLES = {
    catalog_discover: '发现服务目录',
    wow_query: '查询业务数据',
    wow_aggregate: '执行聚合分析',
    wow_command_execute: '执行业务命令',
    wow_service_route: '调用服务路由',
  };

  it('keeps default English titles unchanged when locale and toolTitles are omitted or locale is en', () => {
    expect(titleMap(createAllClientTools())).toEqual(EXPECTED_EN_TITLES);
    expect(titleMap(createAllClientTools({ locale: 'en' }))).toEqual(
      EXPECTED_EN_TITLES,
    );
  });

  it('returns consistent zh-CN titles for all wow-client tools when locale is zh-CN', () => {
    const tools = createAllClientTools({ locale: 'zh-CN' });
    expect(titleMap(tools)).toEqual(EXPECTED_ZH_TITLES);
  });

  it('applies toolTitles overrides over both en and zh-CN and ignores blank/whitespace/undefined/inherited values', () => {
    const enOverridden = createAllClientTools({
      locale: 'en',
      toolTitles: {
        wow_query: '  Custom CRM Query  ',
        wow_aggregate: '   ',
        wow_command_execute: '',
        wow_service_route: undefined,
      },
    });
    expect(titleMap(enOverridden)).toEqual({
      ...EXPECTED_EN_TITLES,
      wow_query: 'Custom CRM Query',
    });

    const zhOverridden = createAllClientTools({
      locale: 'zh-CN',
      toolTitles: {
        wow_query: '  查询客户订单  ',
        wow_aggregate: '   ',
        wow_command_execute: '',
        wow_service_route: undefined,
      },
    });
    expect(titleMap(zhOverridden)).toEqual({
      ...EXPECTED_ZH_TITLES,
      wow_query: '查询客户订单',
    });

    // What every object inherits is no title of the host's.
    expect(
      toolTitleOf(
        { toString: { en: 'Default Title', 'zh-CN': '默认标题' } },
        'toString',
        { locale: 'zh-CN', toolTitles: {} },
      ),
    ).toBe('默认标题');
  });

  it.each(['en-US', 'zh', '', 'toString', '__proto__', null])(
    'falls back to the English titles for the locale %j, which a host of plain JavaScript may pass',
    untyped => {
      const locale = untyped as unknown as ToolLocale;
      expect(titleMap(createAllClientTools({ locale }))).toEqual(
        EXPECTED_EN_TITLES,
      );
      const titles = { wow_query: { en: 'Query', 'zh-CN': '查询' } };
      expect(toolTitleOf(titles, 'wow_query', { locale })).toBe('Query');
      expect(
        toolTitleOf(titles, 'wow_query', {
          locale,
          toolTitles: { wow_query: 'Ours' },
        }),
      ).toBe('Ours');
    },
  );

  it('localizes wow_command_execute confirmation prompts in zh-CN (unavailable, open-form, and direct execute)', async () => {
    const opener: CommandFormOpener = {
      canOpen: cmd => cmd === 'crm.customer.CreateCustomer',
      open: async () => ({ ok: true, formId: 'f1', title: '创建客户' }),
    };
    const tools = createAllClientTools({ locale: 'zh-CN' }, opener);
    const cmdTool = tools.find(t => t.name === 'wow_command_execute')!;
    const ctx = { callId: 'c1', signal: new AbortController().signal };

    // Unavailable / invalid command
    const invalidPrompt = await cmdTool.confirmation!({ command: '' }, ctx);
    expect(invalidPrompt.title).toBe('无法执行该命令');
    expect(invalidPrompt.lines[0]?.label).toBe('原因');
    expect(invalidPrompt.tone).toBe('danger');
    expect(invalidPrompt.risk).toBe('destructive');

    // Open-form mode
    const formPrompt = await cmdTool.confirmation!(
      {
        command: 'crm.customer.CreateCustomer',
        body: { name: 'Alice', tier: 'pro' },
        summary: '创建新客户',
        preferForm: true,
      },
      ctx,
    );
    expect(formPrompt.title).toBe('打开命令表单：crm.customer.CreateCustomer');
    expect(formPrompt.allowLabel).toBe('打开表单');
    expect(formPrompt.note).toBe(
      '仅打开并预填命令表单供您核对，不会直接提交执行。',
    );
    expect(formPrompt.lines.map(l => l.label)).toEqual([
      '服务',
      '命令',
      '聚合',
      '参数内容',
      '摘要（由助手撰写）',
    ]);
    expect(formPrompt.tone).toBe('default');
    expect(formPrompt.risk).toBe('confirm');

    // Direct execute with aggregateId + expectedVersion + destructive tone
    const execPrompt = await cmdTool.confirmation!(
      {
        command: 'crm.customer.UpdateCustomer',
        aggregateId: 'cust-1',
        expectedVersion: 3,
        body: { name: 'Bob' },
        preferForm: false,
      },
      { callId: 'c2', signal: new AbortController().signal },
    );
    expect(execPrompt.title).toBe('执行命令：crm.customer.UpdateCustomer');
    expect(execPrompt.allowLabel).toBe('确认执行');
    expect(execPrompt.lines.map(l => l.label)).toEqual([
      '服务',
      '命令',
      '聚合',
      '聚合 ID',
      '期望版本',
      '接口地址',
      '参数内容',
      '等待策略',
    ]);
    expect(execPrompt.tone).toBe('default');
    expect(execPrompt.risk).toBe('confirm');

    const dangerPrompt = await cmdTool.confirmation!(
      {
        command: 'crm.customer.PurgeCustomer',
        aggregateId: 'cust-1',
        body: {},
        preferForm: false,
      },
      { callId: 'c3', signal: new AbortController().signal },
    );
    expect(dangerPrompt.tone).toBe('danger');
    expect(dangerPrompt.risk).toBe('destructive');
  });

  it('localizes wow_service_route confirmation prompts in zh-CN (unavailable, GET, POST, and DELETE)', async () => {
    const tools = createAllClientTools({ locale: 'zh-CN' });
    const routeTool = tools.find(t => t.name === 'wow_service_route')!;
    const ctx = { callId: 'r1', signal: new AbortController().signal };

    // Unavailable route
    const invalidPrompt = await routeTool.confirmation!(
      { context: 'crm', route: 'unknown' },
      ctx,
    );
    expect(invalidPrompt.title).toBe('无法调用该服务路由');
    expect(invalidPrompt.lines[0]?.label).toBe('原因');
    expect(invalidPrompt.tone).toBe('danger');
    expect(invalidPrompt.risk).toBe('destructive');

    // GET route without body or summary
    const getPrompt = await routeTool.confirmation!(
      { context: 'crm', route: 'summary', pathParams: { day: '2026-12-16' } },
      ctx,
    );
    expect(getPrompt.title).toBe('调用服务路由：crm:summary');
    expect(getPrompt.allowLabel).toBe('确认调用');
    expect(getPrompt.lines.map(l => l.label)).toEqual([
      '服务',
      '路由',
      '接口地址',
    ]);
    expect(getPrompt.tone).toBe('default');
    expect(getPrompt.risk).toBe('confirm');

    // POST route with body & summary
    const postPrompt = await routeTool.confirmation!(
      {
        context: 'crm',
        route: 'syncWebhook',
        summary: '触发同步回调',
        body: { target: 'crm' },
      },
      { callId: 'r2', signal: new AbortController().signal },
    );
    expect(postPrompt.title).toBe('调用服务路由：crm:syncWebhook');
    expect(postPrompt.lines.map(l => l.label)).toEqual([
      '服务',
      '路由',
      '接口地址',
      '请求体',
      '摘要（由助手撰写）',
    ]);
    expect(postPrompt.tone).toBe('default');
    expect(postPrompt.risk).toBe('confirm');

    // DELETE route uses danger tone
    const deletePrompt = await routeTool.confirmation!(
      { context: 'crm', route: 'clearCache' },
      { callId: 'r3', signal: new AbortController().signal },
    );
    expect(deletePrompt.title).toBe('调用服务路由：crm:clearCache');
    expect(deletePrompt.tone).toBe('danger');
    expect(deletePrompt.risk).toBe('destructive');
  });

  it('declares static semantic risk on all standard wow-client tools', () => {
    const risks = Object.fromEntries(
      createAllClientTools().map(t => [t.name, t.risk]),
    );
    expect(risks).toEqual({
      catalog_discover: 'safe',
      wow_query: 'safe',
      wow_aggregate: 'safe',
      wow_command_execute: 'confirm',
      wow_service_route: 'confirm',
    });
  });
});
