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
import { createWowAggregateTool } from '../../src/client/aggregate.js';
import {
  buildWowCatalogProvider,
  createCatalogDiscoverTool as createClientCatalogTool,
} from '../../src/client/catalog.js';
import { createWowCommandTool } from '../../src/client/command.js';
import { createWowQueryTool } from '../../src/client/query.js';
import { createWowServiceRouteTool } from '../../src/client/route.js';
import { ServiceRegistry } from '../../src/client/serviceRegistry.js';
import type { ToolTitleOptions } from '../../src/core/approval.js';
import type { WowTool } from '../../src/core/contract.js';
import { createCatalogDiscoverTool } from '../../src/view/catalog.js';
import { createDashboardControlTool } from '../../src/view/controlDashboard.js';
import { createViewExploreTool } from '../../src/view/exploreView.js';
import { createViewExportTool } from '../../src/view/exportView.js';
import {
  composeWowTools,
  type ComposeWowToolsOptions,
  createViewToolRegistry,
  type CreateViewEngineToolsOptions,
} from '../../src/view/index.js';
import { createFormInspectTool } from '../../src/view/inspectForm.js';
import { createViewInspectTool } from '../../src/view/inspectView.js';
import { createFieldLookupValuesTool } from '../../src/view/lookupValues.js';
import { createViewManageTool } from '../../src/view/manageView.js';
import { createFormPrefillTool } from '../../src/view/prefillForm.js';
import { createViewQueryTool } from '../../src/view/queryView.js';
import { createViewRunActionTool } from '../../src/view/runAction.js';
import { createFormSubmitTool } from '../../src/view/submitForm.js';
import { testFetcher } from '../fixtures/fetchStub.js';
import { TEST_MANIFEST } from '../client/fixtures.js';

const services = { crm: { fetcher: testFetcher(), manifest: TEST_MANIFEST } };
const service = new ServiceRegistry(services);
const registry = createViewToolRegistry();

/** Every factory of a tool, called by itself, with its English and its Chinese title. */
const FACTORIES: readonly (readonly [
  string,
  (titles: ToolTitleOptions) => WowTool,
  string,
  string,
])[] = [
  [
    'catalog_discover',
    titles =>
      createClientCatalogTool(
        buildWowCatalogProvider(service, { services }),
        titles,
      ),
    'Discover Wow Catalog',
    '发现服务目录',
  ],
  [
    'wow_query',
    titles => createWowQueryTool(service, titles),
    'Query Wow Data',
    '查询业务数据',
  ],
  [
    'wow_aggregate',
    titles => createWowAggregateTool(service, titles),
    'Run Wow Aggregation',
    '执行聚合分析',
  ],
  [
    'wow_command_execute',
    titles =>
      createWowCommandTool(
        service,
        { enabled: true, allowedCommands: [] },
        titles,
      ),
    'Execute Wow Command',
    '执行业务命令',
  ],
  [
    'wow_service_route',
    titles =>
      createWowServiceRouteTool(
        service,
        { enabled: true, allowedRoutes: [] },
        titles,
      ),
    'Call Wow Service Route',
    '调用服务路由',
  ],
  [
    'catalog_discover',
    titles => createCatalogDiscoverTool({ registry, ...titles }),
    'Discover Catalog & Schemas',
    '发现目录与结构',
  ],
  [
    'field_lookup_values',
    titles => createFieldLookupValuesTool({ registry, ...titles }),
    'Lookup Field Options & Values',
    '查询字段候选项',
  ],
  [
    'view_inspect',
    titles => createViewInspectTool({ registry, ...titles }),
    'Inspect Active View',
    '查看当前视图',
  ],
  [
    'view_query',
    titles => createViewQueryTool({ registry, ...titles }),
    'Query & Configure Active View',
    '查询并配置视图',
  ],
  [
    'view_explore',
    titles => createViewExploreTool({ registry, ...titles }),
    'Explore & Drill Views',
    '探索视图',
  ],
  [
    'view_export',
    titles =>
      createViewExportTool({ registry, onExportCsv: () => true, ...titles }),
    'Export View Data',
    '导出视图数据',
  ],
  [
    'dashboard_control',
    titles =>
      createDashboardControlTool({
        registry,
        allowDraftEdit: false,
        ...titles,
      }),
    'Control Dashboard',
    '控制仪表盘',
  ],
  [
    'form_inspect',
    titles => createFormInspectTool({ registry, ...titles }),
    'Inspect Active Form',
    '查看当前表单',
  ],
  [
    'form_prefill',
    titles => createFormPrefillTool({ registry, ...titles }),
    'Prefill Active Form Draft',
    '预填表单草稿',
  ],
  [
    'view_manage',
    titles =>
      createViewManageTool({ registry, policy: { enabled: true }, ...titles }),
    'Manage Saved Views & Dashboards',
    '管理视图与仪表盘',
  ],
  [
    'form_submit',
    titles =>
      createFormSubmitTool({ registry, policy: { enabled: true }, ...titles }),
    'Submit Active Form',
    '提交当前表单',
  ],
  [
    'view_run_action',
    titles =>
      createViewRunActionTool({
        registry,
        policy: { enabled: true, allowedActions: [] },
        ...titles,
      }),
    'Run Record Action',
    '执行记录操作',
  ],
];

describe('the title of a tool made by its own factory', () => {
  it('is known of all 17 of them', () => {
    expect(FACTORIES).toHaveLength(17);
  });

  it.each(FACTORIES)(
    '%s: the title of the host, else of the language, else the English one',
    (name, create, english, chinese) => {
      const tool = create({});
      expect([tool.name, tool.title]).toEqual([name, english]);
      expect(create({ locale: 'en' }).title).toBe(english);
      expect(create({ locale: 'zh-CN' }).title).toBe(chinese);
      const own = { [name]: '  Ours  ', other_tool: 'Theirs' };
      expect(create({ toolTitles: own }).title).toBe('Ours');
      expect(create({ locale: 'zh-CN', toolTitles: own }).title).toBe('Ours');
      expect(
        create({ locale: 'zh-CN', toolTitles: { [name]: '  ' } }).title,
      ).toBe(chinese);
    },
  );
});

describe('the language of the client tools beside the view engine ones', () => {
  const titlesOf = (
    viewEngine: Partial<CreateViewEngineToolsOptions>,
    more: {
      readonly locale?: ComposeWowToolsOptions['locale'];
      readonly wowClient?: Partial<ComposeWowToolsOptions['wowClient']>;
    } = {},
  ) => {
    const tools = composeWowTools({
      ...(more.locale === undefined ? {} : { locale: more.locale }),
      viewEngine: {
        registry: createViewToolRegistry(),
        profile: 'readonly',
        ...viewEngine,
      },
      wowClient: { services, ...more.wowClient },
    });
    const aggregate = tools.find(tool => tool.name === 'wow_aggregate')!;
    const { resolveLabels } = aggregate.parameters.properties as Record<
      string,
      { readonly description?: string }
    >;
    return {
      view: tools.find(tool => tool.name === 'view_inspect')!.title,
      query: tools.find(tool => tool.name === 'wow_query')!.title,
      aggregate: aggregate.title,
      labels: resolveLabels.description?.startsWith('可选') ? 'zh-CN' : 'en',
    };
  };
  const CHINESE = {
    view: '查看当前视图',
    query: '查询业务数据',
    aggregate: '执行聚合分析',
    labels: 'zh-CN',
  };
  const ENGLISH = {
    view: 'Inspect Active View',
    query: 'Query Wow Data',
    aggregate: 'Run Wow Aggregation',
    labels: 'en',
  };

  it('is that of the view engine tools, by their locale, their words or those of the host', () => {
    expect(titlesOf({ locale: 'zh-CN' })).toEqual(CHINESE);
    expect(titlesOf({ textWords: { greeting: '你好' } })).toEqual(CHINESE);
    const hosted = createViewToolRegistry();
    hosted.setHostContext({ textWords: { greeting: '你好' } });
    expect(titlesOf({ registry: hosted })).toEqual(CHINESE);
    expect(titlesOf({ registry: hosted, locale: 'en' })).toEqual(ENGLISH);
    expect(titlesOf({})).toEqual(ENGLISH);
  });

  it('is the one asked for them, or for all, where one is', () => {
    const chinese = { textWords: { greeting: '你好' } };
    expect(titlesOf(chinese, { wowClient: { locale: 'en' } })).toEqual({
      ...ENGLISH,
      view: CHINESE.view,
    });
    expect(titlesOf(chinese, { locale: 'en' })).toEqual(ENGLISH);
    expect(titlesOf({}, { locale: 'zh-CN' })).toEqual(CHINESE);
  });

  it('is English for the client tools alone, unless one is asked for', () => {
    const title = (locale?: 'zh-CN') =>
      composeWowTools({ wowClient: { services }, locale }).find(
        tool => tool.name === 'wow_query',
      )!.title;
    expect(title()).toBe(ENGLISH.query);
    expect(title('zh-CN')).toBe(CHINESE.query);
  });
});
