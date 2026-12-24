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
  AggregationExpressionType,
  AggregationFunction,
  AggregationGroupType,
  AggregationMetricType,
} from '@ahoo-wang/wow-client/dsl';
import {
  cleanup,
  fireEvent,
  render,
  screen,
  waitFor,
  within,
} from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  type DatasetResource,
  type DataViewDefinition,
  issue,
  MemoryViewStore,
  ViewEngine,
} from '../src/index.js';
import type { DatasetsState } from '../src/react/index.js';
import {
  DatasetPlaza,
  DatasetWorkbench,
  en,
  ViewHost,
} from '../src/ui/workbench.js';
import {
  ordersDefinition,
  recordConfig,
  resourcesOf,
  testSource,
} from './fixtures.js';

afterEach(() => {
  cleanup();
  window.localStorage.clear();
});

function resourceOf(
  id: string,
  title: string,
  description: string,
  tags: readonly string[],
): DatasetResource {
  const [context, dataset] = id.split('.');
  return {
    id,
    entry: {
      context,
      dataset,
      title,
      description,
      tags,
      version: 'sha256:1',
    },
    catalog: 0,
  };
}

const ENGAGEMENT = resourceOf(
  'crm.customer_activity_engagement',
  '客户跟进活跃宽表',
  '汇总客户跟进频次、活跃周期与负责人归属，快速定位高意向与沉睡客户。',
  ['客户运营'],
);
const SALES = resourceOf(
  'retail.sales_panorama',
  '销售与商品全景',
  '把订单、客户和商品信息合并在一张表里，查看各渠道成交额与客单价。',
  ['经营销售'],
);
const REFUNDS = resourceOf(
  'after_sales.refund_attribution',
  '售后退款归因',
  '汇总退货退款单、原订单渠道和商品信息，定位高退款商品与原因。',
  ['售后履约'],
);
const LEDGER = resourceOf(
  'finance.receivable_ledger',
  '应收账款台账',
  '跟踪客户账期、核销进度与逾期账龄分布。',
  ['财务核算'],
);

function buildEngine(): ViewEngine {
  const withRichMeta = (
    resource: DatasetResource,
    extras: Partial<DataViewDefinition> = {},
  ): DataViewDefinition => ({
    ...ordersDefinition(),
    id: resource.id,
    title: resource.entry.title ?? resource.id,
    fields: [
      {
        name: 'order_id',
        label: '订单号',
        kind: 'string',
        sortable: true,
        description: '业务唯一订单编号',
      },
      {
        name: 'amount',
        label: '成交金额',
        kind: 'number',
        description: '实付金额（不含已取消订单）',
      },
      {
        name: 'phone',
        label: '联系电话',
        kind: 'string',
      },
    ],
    record: { rowKey: 'order_id', paging: 'paged', layouts: ['table', 'card'] },
    analysis: {
      count: true,
      fields: [
        {
          field: 'order_id',
          groups: [AggregationGroupType.TERMS],
          functions: [],
        },
        { field: 'amount', groups: [], functions: [AggregationFunction.SUM] },
      ],
    },
    views: [
      {
        id: 'all',
        title: '全部记录',
        config: recordConfig({
          table: { columns: [{ field: 'order_id' }, { field: 'amount' }] },
          card: { title: 'order_id', fields: ['amount'] },
        }),
      },
    ],
    fieldGroups: [
      { id: 'order', label: '订单', fields: ['order_id', 'amount'] },
      { id: 'customer', label: '客户', fields: ['phone'] },
    ],
    metrics: [
      {
        name: 'gmv',
        title: '成交额',
        metric: {
          type: AggregationMetricType.NUMERIC,
          function: AggregationFunction.SUM,
          expression: {
            type: AggregationExpressionType.FIELD,
            field: 'amount',
          },
          alias: 'gmv',
        },
      },
      {
        name: 'order_count',
        title: '订单数',
        metric: {
          type: AggregationMetricType.COUNT,
          alias: 'order_count',
        },
      },
    ],
    ...extras,
  });

  return new ViewEngine({
    resources: resourcesOf(
      [
        withRichMeta(ENGAGEMENT, {
          access: { scoped: true, maskedColumns: ['phone'] },
        }),
        withRichMeta(SALES),
        withRichMeta(REFUNDS),
        withRichMeta(LEDGER),
      ],
      () =>
        testSource({
          paged: vi.fn(() =>
            Promise.resolve({
              total: 2,
              exact: true,
              list: [
                { order_id: 'o-1', amount: 10, phone: '13800000001' },
                { order_id: 'o-2', amount: 20, phone: '13800000002' },
              ],
            }),
          ),
        }),
    ),
    store: new MemoryViewStore(),
  });
}

function makeDatasetsState(
  datasets: readonly DatasetResource[],
  overrides: Partial<DatasetsState> = {},
): DatasetsState {
  return {
    datasets,
    duplicates: [],
    missing: [],
    status: 'success',
    error: null,
    refresh: vi.fn(),
    ...overrides,
  };
}

describe('locale="zh-CN" automatic Chinese catalogue resolution (#9600)', () => {
  it('renders 100% Chinese UI under <ViewHost locale="zh-CN"> without requiring messages={zhCN}', async () => {
    const user = userEvent.setup();
    const engine = buildEngine();
    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState([ENGAGEMENT, SALES, REFUNDS, LEDGER])}
        />
      </ViewHost>,
    );

    // Data Plaza opens in Chinese with zero developer IDs and zero English leaks.
    expect(
      await screen.findByRole('heading', { name: '数据广场' }),
    ).toBeTruthy();
    const surface = document.querySelector('[data-slot="view-surface"]');
    expect(surface?.getAttribute('lang')).toBe('zh-CN');
    expect(document.body.textContent).not.toContain('Data Plaza');
    expect(document.body.textContent).not.toContain(
      'crm.customer_activity_engagement',
    );
    expect(document.body.textContent).not.toContain('retail.sales_panorama');

    // Enter engagement dataset and verify workbench + applied bar + save button are 100% Chinese.
    const engagementCard = document.querySelector(
      `[data-dataset-id="${ENGAGEMENT.id}"]`,
    ) as HTMLElement;
    await user.click(
      within(engagementCard).getByRole('button', { name: /进入分析/ }),
    );

    await waitFor(() => {
      expect(
        document.querySelector('[data-slot="dataset-workbench-bar"]'),
      ).not.toBeNull();
    });
    expect(screen.getByRole('button', { name: /数据广场/ })).toBeTruthy();
    expect(screen.getByRole('button', { name: /查看口径说明/ })).toBeTruthy();

    await waitFor(() => {
      const text = document.body.textContent ?? '';
      expect(text).not.toContain('Showing');
      expect(text).not.toContain('All records');
      expect(text).not.toContain('Save as');
      expect(text).not.toContain('Dataset');
      expect(text).not.toContain('crm.customer_activity_engagement');
    });
  });

  it('merges partial message overrides over zhCN when locale="zh-CN", and respects explicit messages={en}', async () => {
    const engine = buildEngine();
    const { rerender } = render(
      <ViewHost
        engine={engine}
        locale="zh-CN"
        messages={{ 'label.dataset.plaza.title': '业务数据中心' }}
      >
        <DatasetPlaza
          datasets={makeDatasetsState([ENGAGEMENT, SALES])}
          onSelect={() => {}}
        />
      </ViewHost>,
    );

    expect(
      await screen.findByRole('heading', { name: '业务数据中心' }),
    ).toBeTruthy();
    // Non-overridden strings stay Chinese, not English.
    expect(screen.getAllByRole('button', { name: /进入分析/ })).toHaveLength(2);

    rerender(
      <ViewHost engine={engine} locale="zh-CN" messages={en}>
        <DatasetPlaza
          datasets={makeDatasetsState([ENGAGEMENT, SALES])}
          onSelect={() => {}}
        />
      </ViewHost>,
    );
    expect(
      await screen.findByRole('heading', { name: 'Data Plaza' }),
    ).toBeTruthy();
    expect(screen.getAllByRole('button', { name: /Explore/ })).toHaveLength(2);
  });
});

describe('DatasetPlaza discovery, filtering, favorites, and field guide (#9600)', () => {
  it('filters by topic, keyword, and persisted favorites, resets filters, and opens field guide', async () => {
    const user = userEvent.setup();
    const onSelect = vi.fn();
    const engine = buildEngine();

    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetPlaza
          datasets={makeDatasetsState([ENGAGEMENT, SALES, REFUNDS, LEDGER])}
          onSelect={onSelect}
          favoritesStorageKey="test.plaza.favs"
          renderCardAction={dataset => (
            <button type="button" data-extra-for={dataset.id}>
              嵌入
            </button>
          )}
        />
      </ViewHost>,
    );

    expect(
      document.querySelectorAll('[data-slot="dataset-plaza-card"]'),
    ).toHaveLength(4);
    // Access badges and KPI metric chips render cleanly.
    const engagementCard = document.querySelector(
      `[data-dataset-id="${ENGAGEMENT.id}"]`,
    ) as HTMLElement;
    expect(engagementCard.textContent).toContain('权限范围内');
    expect(engagementCard.textContent).toContain('部分字段已脱敏');
    expect(engagementCard.textContent).toContain('成交额');
    expect(engagementCard.textContent).toContain('嵌入');

    // Star engagement dataset -> persisted to localStorage.
    await user.click(
      within(engagementCard).getByRole('button', {
        name: '收藏 客户跟进活跃宽表',
      }),
    );
    expect(
      JSON.parse(window.localStorage.getItem('test.plaza.favs') ?? '[]'),
    ).toEqual([ENGAGEMENT.id]);

    // Filter favorites only.
    await user.click(screen.getByRole('button', { name: /仅看收藏/ }));
    expect(
      document.querySelectorAll('[data-slot="dataset-plaza-card"]'),
    ).toHaveLength(1);
    await user.click(screen.getByRole('button', { name: /仅看收藏/ }));

    // Filter by topic pill.
    await user.click(screen.getByRole('button', { name: '售后履约 (1)' }));
    expect(
      document.querySelectorAll('[data-slot="dataset-plaza-card"]'),
    ).toHaveLength(1);
    expect(
      document.querySelector(`[data-dataset-id="${REFUNDS.id}"]`),
    ).not.toBeNull();
    await user.click(screen.getByRole('button', { name: '全部' }));

    // Search by keyword -> no match -> reset filters.
    const search = screen.getByLabelText('搜索想看的数据、说明或指标…');
    await user.type(search, '不存在的宽表');
    expect(
      document.querySelector('[data-slot="dataset-plaza-no-match"]'),
    ).not.toBeNull();
    await user.click(screen.getByRole('button', { name: '重置筛选' }));
    expect(
      document.querySelectorAll('[data-slot="dataset-plaza-card"]'),
    ).toHaveLength(4);

    // Open field guide dialog and click "打开这张表开始分析".
    const refreshedCard = document.querySelector(
      `[data-dataset-id="${ENGAGEMENT.id}"]`,
    ) as HTMLElement;
    await user.click(
      within(refreshedCard).getByRole('button', { name: /查看口径说明/ }),
    );
    const dialog = await screen.findByRole('dialog');
    expect(dialog.textContent).toContain('口径说明 · 客户跟进活跃宽表');
    expect(dialog.textContent).toContain('订单号');
    expect(dialog.textContent).toContain('业务唯一订单编号');
    await user.click(
      within(dialog).getByRole('button', { name: /打开这张表开始分析/ }),
    );
    expect(onSelect).toHaveBeenCalledWith(ENGAGEMENT.id);
  });

  it('renders loading skeletons, error alert, and empty states cleanly', () => {
    const engine = buildEngine();
    const { rerender } = render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetPlaza
          datasets={makeDatasetsState([], { status: 'loading' })}
          onSelect={() => {}}
        />
      </ViewHost>,
    );
    expect(
      document.querySelector('[data-slot="dataset-plaza-loading"]'),
    ).not.toBeNull();

    const err = issue('dataset.read.failed', [], { reason: 'timeout' });
    rerender(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetPlaza
          datasets={makeDatasetsState([], { status: 'error', error: err })}
          onSelect={() => {}}
        />
      </ViewHost>,
    );
    expect(screen.getByRole('alert').textContent).toContain('timeout');

    rerender(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetPlaza datasets={makeDatasetsState([])} onSelect={() => {}} />
      </ViewHost>,
    );
    expect(
      document.querySelector('[data-slot="dataset-empty"]'),
    ).not.toBeNull();
  });

  it('names missing datasets, catalogs, and wordings beside served datasets and with none left (#10476)', () => {
    const engine = buildEngine();
    const missing: DatasetsState['missing'] = [
      {
        kind: 'dataset',
        catalog: 0,
        id: 'shop.broken',
        entry: {
          context: 'shop',
          dataset: 'broken',
          title: 'Broken Orders',
        },
        reason: new Error('500'),
      },
      { kind: 'catalog', catalog: 1, reason: new Error('down') },
      { kind: 'wordings', catalog: 0, reason: new Error('down') },
    ];

    const { rerender } = render(
      <ViewHost engine={engine} locale="en">
        <DatasetPlaza
          datasets={makeDatasetsState([ENGAGEMENT], { missing })}
          onSelect={() => {}}
        />
      </ViewHost>,
    );
    const beside = screen.getByRole('alert').textContent ?? '';
    expect(beside).toContain('Broken Orders');
    expect(beside).toContain('1 dataset catalog could not be listed');
    expect(beside).toContain('wordings could not be read');

    rerender(
      <ViewHost engine={engine} locale="en">
        <DatasetPlaza
          datasets={makeDatasetsState([], { missing })}
          onSelect={() => {}}
        />
      </ViewHost>,
    );
    expect(screen.getByText('No dataset yet')).toBeTruthy();
    const empty = screen.getByRole('alert').textContent ?? '';
    expect(empty).toContain('Broken Orders');
    expect(empty).toContain('1 dataset catalog could not be listed');
    expect(empty).toContain('wordings could not be read');
  });
});

describe('DatasetWorkbench searchable DatasetSwitcher and back-to-plaza flow (#9600)', () => {
  it('opens searchable popover with topic groups, zero developer IDs, dedicated checkmark slot, and navigates back to Plaza', async () => {
    const user = userEvent.setup();
    const onBackToPlaza = vi.fn();
    const engine = buildEngine();
    const all = [ENGAGEMENT, SALES, REFUNDS, LEDGER];

    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState(all)}
          defaultView="dataset"
          onBackToPlaza={onBackToPlaza}
        />
      </ViewHost>,
    );

    const trigger = await screen.findByRole('button', { name: /^数据集 / });
    expect(trigger.textContent).toContain('客户跟进活跃宽表');
    expect(trigger.textContent).not.toContain(
      'crm.customer_activity_engagement',
    );

    // Open searchable switcher popover (> 3 datasets renders search input).
    await user.click(trigger);
    const popover = await screen.findByRole('listbox', { name: '切换数据表' });
    expect(popover.textContent).not.toContain(
      'crm.customer_activity_engagement',
    );
    expect(popover.textContent).toContain('客户跟进活跃宽表');
    expect(popover.textContent).toContain('2 项指标');

    // Verify active option separates title slot from shrink-0 checkmark slot.
    const activeOption = popover.querySelector(
      `[data-dataset-option="${ENGAGEMENT.id}"]`,
    ) as HTMLElement;
    expect(activeOption.getAttribute('aria-selected')).toBe('true');
    const titleSlot = activeOption.querySelector(
      '[data-slot="dataset-option-title"]',
    );
    const checkSlot = activeOption.querySelector(
      '[data-slot="dataset-option-check"]',
    );
    expect(titleSlot?.textContent).toBe('客户跟进活跃宽表');
    expect(checkSlot?.querySelector('svg')).not.toBeNull();

    // Filter inside switcher popover.
    const switcherSearch = screen.getByLabelText('搜索想看的数据、说明或指标…');
    await user.type(switcherSearch, '退款');
    expect(screen.getAllByRole('option')).toHaveLength(1);
    await user.click(screen.getByRole('option', { name: /售后退款归因/ }));

    expect(
      (await screen.findByRole('button', { name: /^数据集 / })).textContent,
    ).toContain('售后退款归因');

    // Open field guide directly from explorer top bar.
    await user.click(screen.getByRole('button', { name: /查看口径说明/ }));
    expect((await screen.findByRole('dialog')).textContent).toContain(
      '口径说明 · 售后退款归因',
    );
    await user.keyboard('{Escape}');

    // Switch via keyboard (ArrowDown, ArrowUp, Home, End, Enter) and clear search inside switcher popover.
    await user.click(await screen.findByRole('button', { name: /^数据集 / }));
    const nextSearch =
      await screen.findByLabelText('搜索想看的数据、说明或指标…');
    await user.type(nextSearch, '无匹配词');
    expect(screen.getByText('没有找到匹配的数据表')).toBeTruthy();
    await user.click(screen.getByRole('button', { name: '清空' }));
    await user.click(nextSearch);
    await user.keyboard('{ArrowDown}{ArrowDown}{ArrowUp}{Home}{End}{Enter}');
    expect(
      (await screen.findByRole('button', { name: /^数据集 / })).textContent,
    ).toContain('应收账款台账');

    // Open and dismiss via Escape, plus hover highlight.
    await user.click(await screen.findByRole('button', { name: /^数据集 / }));
    const salesOpt = await screen.findByRole('option', {
      name: /销售与商品全景/,
    });
    await user.hover(salesOpt);
    expect(salesOpt.getAttribute('data-highlighted')).toBe('true');
    await user.keyboard('{Escape}');

    // Navigate back to Data Plaza.
    await user.click(screen.getByRole('button', { name: /数据广场/ }));
    expect(onBackToPlaza).toHaveBeenCalledTimes(1);
    expect(
      await screen.findByRole('heading', { name: '数据广场' }),
    ).toBeTruthy();
  });

  it('supports controlled favorites, stored favorites hydration, controlled back-to-plaza, and joinMasks count', async () => {
    const user = userEvent.setup();
    const onToggleFavorite = vi.fn();
    const onBackToPlaza = vi.fn();
    const engine = buildEngine();
    const joinMasked: DataViewDefinition = {
      ...ordersDefinition(),
      id: 'ops.join_masked',
      title: '关联脱敏表',
      fields: [{ name: 'phone', label: '手机号', kind: 'string' }],
      access: {
        scoped: false,
        joinMasks: [{ source: 'crm.customer', columns: ['phone'] }],
      },
    };
    engine.register({ definition: joinMasked, source: testSource() });
    const joinResource: DatasetResource = {
      id: 'ops.join_masked',
      entry: { context: 'ops', dataset: 'join_masked' },
      catalog: 0,
    };

    // Hydrates pre-existing localStorage favorites & allows unstarring + search clear.
    window.localStorage.setItem(
      'test.hydrated.favs',
      JSON.stringify([SALES.id]),
    );
    const { unmount } = render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetPlaza
          datasets={makeDatasetsState([SALES, joinResource])}
          onSelect={() => {}}
          favoritesStorageKey="test.hydrated.favs"
        />
      </ViewHost>,
    );
    const salesCard = document.querySelector(
      `[data-dataset-id="${SALES.id}"]`,
    ) as HTMLElement;
    await user.click(
      within(salesCard).getByRole('button', {
        name: '取消收藏 销售与商品全景',
      }),
    );
    expect(
      JSON.parse(window.localStorage.getItem('test.hydrated.favs') ?? '[]'),
    ).toEqual([]);
    const searchInput = screen.getByLabelText('搜索想看的数据、说明或指标…');
    await user.type(searchInput, '销售');
    await user.click(screen.getByRole('button', { name: '清空' }));
    expect((searchInput as HTMLInputElement).value).toBe('');
    const joinCard = document.querySelector(
      '[data-dataset-id="ops.join_masked"]',
    ) as HTMLElement;
    expect(joinCard.textContent).toContain('部分字段已脱敏');
    await user.click(
      within(joinCard).getByRole('button', { name: /查看口径说明/ }),
    );
    expect((await screen.findByRole('dialog')).textContent).toContain(
      '口径说明 · 关联脱敏表',
    );
    await user.keyboard('{Escape}');
    unmount();

    // Controlled favorites + controlled DatasetWorkbench back-to-plaza.
    const { rerender } = render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetPlaza
          datasets={makeDatasetsState([SALES, REFUNDS])}
          favorites={[SALES.id]}
          onToggleFavorite={onToggleFavorite}
          onSelect={() => {}}
        />
      </ViewHost>,
    );
    await user.click(
      screen.getByRole('button', { name: '取消收藏 销售与商品全景' }),
    );
    expect(onToggleFavorite).toHaveBeenCalledWith(SALES.id);

    rerender(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState([SALES, REFUNDS])}
          datasetId={SALES.id}
          onBackToPlaza={onBackToPlaza}
        />
      </ViewHost>,
    );
    await user.click(await screen.findByRole('button', { name: /数据广场/ }));
    expect(onBackToPlaza).toHaveBeenCalledTimes(1);
    expect(
      await screen.findByRole('heading', { name: '数据广场' }),
    ).toBeTruthy();
  });
});

describe('Data Plaza tagLabels, hiddenTags, Field Guide system-field filtering, and auto-height layout (#9628)', () => {
  it('hides internal/system fields from DatasetFieldGuide by default and reveals them via disclosure toggle', async () => {
    const user = userEvent.setup();
    const engine = new ViewEngine({
      resources: resourcesOf(
        [
          {
            ...ordersDefinition(),
            id: 'crm.sales_pipeline_funnel',
            title: '销售商机漏斗宽表',
            fields: [
              {
                name: 'opportunity_id',
                label: '商机编号',
                kind: 'string',
                description: '唯一商机标识',
              },
              {
                name: 'owner_id',
                label: '负责人',
                kind: 'string',
              },
              {
                name: 'tenant_id',
                label: 'tenant_id',
                kind: 'string',
              },
              {
                name: 'space_id',
                label: 'space_id',
                kind: 'string',
              },
              {
                name: '__access_scope',
                label: '__access_scope',
                kind: 'string',
              },
            ],
          },
        ],
        () =>
          testSource({
            paged: vi.fn(() =>
              Promise.resolve({
                total: 2,
                exact: true,
                list: [
                  { order_id: 'o-1', amount: 10, phone: '13800000001' },
                  { order_id: 'o-2', amount: 20, phone: '13800000002' },
                ],
              }),
            ),
          }),
      ),
      store: new MemoryViewStore(),
    });
    const pipeline = resourceOf(
      'crm.sales_pipeline_funnel',
      '销售商机漏斗宽表',
      '跟踪商机阶段推进与赢单转化。',
      ['crm', 'insights'],
    );

    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetPlaza
          datasets={makeDatasetsState([pipeline])}
          onSelect={() => {}}
        />
      </ViewHost>,
    );

    await user.click(screen.getByRole('button', { name: /查看口径说明/ }));
    const dialog = await screen.findByRole('dialog');

    // Business fields (including custom-labelled owner_id) are shown; raw system fields are hidden by default.
    expect(dialog.textContent).toContain('商机编号');
    expect(dialog.textContent).toContain('负责人');
    expect(dialog.textContent).not.toContain('tenant_id');
    expect(dialog.textContent).not.toContain('space_id');
    expect(dialog.textContent).not.toContain('__access_scope');

    // Expanding system fields disclosure reveals them cleanly; collapsing hides them again.
    const showBtn = within(dialog).getByRole('button', {
      name: /显示系统字段.*3/,
    });
    await user.click(showBtn);
    expect(dialog.textContent).toContain('tenant_id');
    expect(dialog.textContent).toContain('space_id');
    expect(dialog.textContent).toContain('__access_scope');

    const hideBtn = within(dialog).getByRole('button', {
      name: /收起系统字段/,
    });
    await user.click(hideBtn);
    expect(dialog.textContent).not.toContain('space_id');
  });

  it('localizes topic pills and card badges via tagLabels, hides hiddenTags, and searches by localized tag labels', async () => {
    const user = userEvent.setup();
    const engine = buildEngine();
    const taggedCrm = resourceOf(
      ENGAGEMENT.id,
      ENGAGEMENT.entry.title!,
      ENGAGEMENT.entry.description!,
      ['crm', 'insights'],
    );
    const taggedFinance = resourceOf(
      LEDGER.id,
      LEDGER.entry.title!,
      LEDGER.entry.description!,
      ['finance', 'insights'],
    );

    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState([taggedCrm, taggedFinance])}
          tagLabels={{ crm: '客户关系', finance: '财务核算' }}
          hiddenTags={['insights']}
        />
      </ViewHost>,
    );

    expect(
      await screen.findByRole('button', { name: '客户关系 (1)' }),
    ).toBeTruthy();
    expect(screen.getByRole('button', { name: '财务核算 (1)' })).toBeTruthy();
    expect(screen.queryByRole('button', { name: /insights/i })).toBeNull();
    expect(document.body.textContent).not.toContain('insights');
    expect(document.body.textContent).not.toContain('crm');
    expect(document.body.textContent).not.toContain('finance');

    // Clicking localized topic pill filters by underlying raw tag.
    await user.click(screen.getByRole('button', { name: '客户关系 (1)' }));
    expect(
      document.querySelectorAll('[data-slot="dataset-plaza-card"]'),
    ).toHaveLength(1);
    expect(
      document.querySelector(`[data-dataset-id="${taggedCrm.id}"]`),
    ).not.toBeNull();

    // Reset topic filter and search using localized tag label.
    await user.click(screen.getByRole('button', { name: '全部' }));
    const search = screen.getByLabelText('搜索想看的数据、说明或指标…');
    await user.type(search, '财务核算');
    expect(
      document.querySelectorAll('[data-slot="dataset-plaza-card"]'),
    ).toHaveLength(1);
    expect(
      document.querySelector(`[data-dataset-id="${taggedFinance.id}"]`),
    ).not.toBeNull();

    // Enter a dataset and verify DatasetSwitcher option badges also apply tagLabels & hiddenTags.
    const financeCard = document.querySelector(
      `[data-dataset-id="${taggedFinance.id}"]`,
    ) as HTMLElement;
    await user.click(
      within(financeCard).getByRole('button', { name: /进入分析/ }),
    );
    await user.click(await screen.findByRole('button', { name: /^数据集 / }));
    const listbox = await screen.findByRole('listbox', { name: '切换数据表' });
    expect(listbox.textContent).toContain('客户关系');
    expect(listbox.textContent).toContain('财务核算');
    expect(listbox.textContent).not.toContain('insights');
    expect(listbox.textContent).not.toContain('crm');
    expect(listbox.textContent).not.toContain('finance');
  });

  it('gives WorkbenchShell under height="auto" a readable min-height floor and flex-1 growth', async () => {
    const engine = buildEngine();
    render(
      <ViewHost engine={engine} height="auto" locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState([ENGAGEMENT, SALES])}
          defaultView="dataset"
        />
      </ViewHost>,
    );

    await waitFor(() => {
      const workbenchSurface = document.querySelector(
        '[data-slot="view-surface"][data-height="auto"]',
      );
      expect(workbenchSurface).not.toBeNull();
      expect(workbenchSurface?.className).toContain('fve:flex-1');
      expect(workbenchSurface?.className).toContain(
        'fve:min-h-[var(--fve-workbench-min-height,36rem)]',
      );
    });
  });
});

describe('DatasetWorkbench leave guard and DatasetSwitcher keyboard handling (#10676)', () => {
  async function dirtyCurrentView(user: ReturnType<typeof userEvent.setup>) {
    await user.click(await screen.findByRole('button', { name: /筛选/ }));
    await user.click(await screen.findByRole('button', { name: '添加' }));
    const picker = await screen.findByRole('dialog');
    await user.click(within(picker).getByRole('checkbox', { name: '订单号' }));
    await user.click(screen.getByRole('button', { name: '完成' }));
    const valueInput = await screen.findByRole('combobox', {
      name: '订单号 值',
    });
    await user.type(valueInput, 'ORD-42');
    await user.keyboard('{Escape}');
    await waitFor(() => {
      expect(screen.getByText('已修改')).toBeTruthy();
      expect(
        (
          screen.getByRole('combobox', {
            name: '订单号 值',
          }) as HTMLInputElement
        ).value,
      ).toBe('ORD-42');
    });
  }

  it('asks before switching datasets with unsaved edits, stays on Stay, switches on Leave, and ignores the already-open dataset', async () => {
    const user = userEvent.setup();
    const onDatasetChange = vi.fn();
    const engine = buildEngine();

    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState([ENGAGEMENT, SALES, REFUNDS, LEDGER])}
          defaultView="dataset"
          onDatasetChange={onDatasetChange}
        />
      </ViewHost>,
    );

    expect(
      (await screen.findByRole('button', { name: /^数据集 / })).textContent,
    ).toContain('客户跟进活跃宽表');

    // A clean view switches without asking.
    await user.click(screen.getByRole('button', { name: /^数据集 / }));
    await user.click(
      await screen.findByRole('option', { name: /销售与商品全景/ }),
    );
    expect(screen.queryByRole('alertdialog')).toBeNull();
    expect(onDatasetChange).toHaveBeenCalledTimes(1);
    expect(onDatasetChange).toHaveBeenLastCalledWith(SALES.id);
    expect(
      (await screen.findByRole('button', { name: /^数据集 / })).textContent,
    ).toContain('销售与商品全景');

    // Make an unsaved edit on the open view.
    await dirtyCurrentView(user);

    // Picking the dataset that is already open asks nothing and keeps the edit.
    await user.click(screen.getByRole('button', { name: /^数据集 / }));
    await user.click(
      await screen.findByRole('option', { name: /销售与商品全景/ }),
    );
    expect(screen.queryByRole('alertdialog')).toBeNull();
    expect(screen.getByText('已修改')).toBeTruthy();
    expect(
      (screen.getByRole('combobox', { name: '订单号 值' }) as HTMLInputElement)
        .value,
    ).toBe('ORD-42');

    // Picking another dataset brings up the leave dialog; Stay keeps view, edit, and dataset.
    onDatasetChange.mockClear();
    await user.click(screen.getByRole('button', { name: /^数据集 / }));
    await user.click(
      await screen.findByRole('option', { name: /售后退款归因/ }),
    );
    const stayDialog = await screen.findByRole('alertdialog');
    expect(stayDialog.textContent).toContain('离开这个视图？');
    expect(onDatasetChange).not.toHaveBeenCalled();

    await user.click(within(stayDialog).getByRole('button', { name: '留下' }));
    await waitFor(() => {
      expect(screen.queryByRole('alertdialog')).toBeNull();
    });
    expect(onDatasetChange).not.toHaveBeenCalled();
    expect(
      screen.getByRole('button', { name: /^数据集 / }).textContent,
    ).toContain('销售与商品全景');
    expect(screen.getByText('已修改')).toBeTruthy();
    expect(
      (screen.getByRole('combobox', { name: '订单号 值' }) as HTMLInputElement)
        .value,
    ).toBe('ORD-42');

    // Leaving opens the other dataset and calls onDatasetChange.
    await user.click(screen.getByRole('button', { name: /^数据集 / }));
    await user.click(
      await screen.findByRole('option', { name: /售后退款归因/ }),
    );
    const leaveDialog = await screen.findByRole('alertdialog');
    await user.click(within(leaveDialog).getByRole('button', { name: '离开' }));
    await waitFor(() => {
      expect(
        screen.getByRole('button', { name: /^数据集 / }).textContent,
      ).toContain('售后退款归因');
    });
    expect(onDatasetChange).toHaveBeenCalledTimes(1);
    expect(onDatasetChange).toHaveBeenLastCalledWith(REFUNDS.id);
  });

  it('asks before returning to Data Plaza with unsaved edits and keeps view on Stay', async () => {
    const user = userEvent.setup();
    const onBackToPlaza = vi.fn();
    const engine = buildEngine();

    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState([ENGAGEMENT, SALES])}
          defaultView="dataset"
          onBackToPlaza={onBackToPlaza}
        />
      </ViewHost>,
    );

    expect(
      (await screen.findByRole('button', { name: /^数据集 / })).textContent,
    ).toContain('客户跟进活跃宽表');

    await dirtyCurrentView(user);

    await user.click(screen.getByRole('button', { name: /数据广场/ }));
    const stayDialog = await screen.findByRole('alertdialog');
    expect(stayDialog.textContent).toContain('离开这个视图？');
    expect(onBackToPlaza).not.toHaveBeenCalled();

    await user.click(within(stayDialog).getByRole('button', { name: '留下' }));
    await waitFor(() => {
      expect(screen.queryByRole('alertdialog')).toBeNull();
    });
    expect(onBackToPlaza).not.toHaveBeenCalled();
    expect(
      screen.getByRole('button', { name: /^数据集 / }).textContent,
    ).toContain('客户跟进活跃宽表');
    expect(screen.getByText('已修改')).toBeTruthy();
    expect(
      (screen.getByRole('combobox', { name: '订单号 值' }) as HTMLInputElement)
        .value,
    ).toBe('ORD-42');

    await user.click(screen.getByRole('button', { name: /数据广场/ }));
    const leaveDialog = await screen.findByRole('alertdialog');
    await user.click(within(leaveDialog).getByRole('button', { name: '离开' }));
    expect(
      await screen.findByRole('heading', { name: '数据广场' }),
    ).toBeTruthy();
    expect(onBackToPlaza).toHaveBeenCalledTimes(1);
  });

  it('ignores IME Enter (keyCode 229 / isComposing), lets Clear/Refresh handle Enter, and opens the focused option on Tab+Enter', async () => {
    const user = userEvent.setup();
    const onDatasetChange = vi.fn();
    const refresh = vi.fn();
    const engine = buildEngine();

    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState([ENGAGEMENT, SALES, REFUNDS, LEDGER], {
            refresh,
          })}
          defaultView="dataset"
          onDatasetChange={onDatasetChange}
        />
      </ViewHost>,
    );

    await user.click(await screen.findByRole('button', { name: /^数据集 / }));
    const search = (await screen.findByLabelText(
      '搜索想看的数据、说明或指标…',
    )) as HTMLInputElement;
    // Matches all 4 datasets via shared metric title "成交额", highlighting index 0.
    await user.type(search, '成交额');
    expect(screen.getAllByRole('option')).toHaveLength(4);

    // Confirming an IME composition must not open any dataset.
    fireEvent.keyDown(search, { key: 'Enter', keyCode: 229 });
    fireEvent.keyDown(search, { key: 'Enter', isComposing: true });
    expect(onDatasetChange).not.toHaveBeenCalled();
    expect(screen.getByRole('listbox', { name: '切换数据表' })).toBeTruthy();

    // Tab to the clear button and press Enter: clears the query and opens nothing.
    await user.tab();
    const clearBtn = screen.getByRole('button', { name: '清空' });
    expect(document.activeElement).toBe(clearBtn);
    await user.keyboard('{Enter}');
    expect(search.value).toBe('');
    expect(onDatasetChange).not.toHaveBeenCalled();
    expect(screen.getByRole('listbox', { name: '切换数据表' })).toBeTruthy();

    // Type again, then Tab to the Refresh button and press Enter: refreshes without opening a dataset.
    await user.click(search);
    await user.type(search, '成交额');
    const popover = document.querySelector(
      '[data-slot="dataset-switcher-popover"]',
    ) as HTMLElement;
    const refreshBtn = within(popover).getByRole('button', {
      name: /重新读取数据集/,
    });
    refreshBtn.focus();
    await user.keyboard('{Enter}');
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(onDatasetChange).not.toHaveBeenCalled();

    // Return to search, type a query matching all 4, then Tab to the third entry and press Enter.
    await user.click(search);
    await user.clear(search);
    await user.type(search, '成交额');
    // Tab 1 -> clear button, Tab 2 -> 1st option, Tab 3 -> 2nd option, Tab 4 -> 3rd option (REFUNDS).
    await user.tab();
    await user.tab();
    await user.tab();
    await user.tab();
    const thirdOption = screen.getByRole('option', { name: /售后退款归因/ });
    expect(document.activeElement).toBe(thirdOption);
    expect(thirdOption.getAttribute('data-highlighted')).toBe('true');

    await user.keyboard('{Enter}');
    expect(onDatasetChange).toHaveBeenCalledTimes(1);
    expect(onDatasetChange).toHaveBeenLastCalledWith(REFUNDS.id);
    expect(
      (await screen.findByRole('button', { name: /^数据集 / })).textContent,
    ).toContain('售后退款归因');
  });

  it('keeps ArrowDown, ArrowUp, Home, End, and Enter working when 3 or fewer datasets hide the search box', async () => {
    const user = userEvent.setup();
    const onDatasetChange = vi.fn();
    const engine = buildEngine();

    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState([ENGAGEMENT, SALES, REFUNDS])}
          defaultView="dataset"
          onDatasetChange={onDatasetChange}
        />
      </ViewHost>,
    );

    await user.click(await screen.findByRole('button', { name: /^数据集 / }));
    expect(
      document.querySelector('[data-slot="dataset-switcher-search"]'),
    ).toBeNull();
    await user.keyboard('{ArrowDown}{ArrowDown}{ArrowUp}{Home}{End}{Enter}');
    expect(onDatasetChange).toHaveBeenCalledTimes(1);
    expect(onDatasetChange).toHaveBeenLastCalledWith(REFUNDS.id);
  });

  it('exposes the keyboard-highlighted option via aria-activedescendant and option ids (#9952)', async () => {
    const user = userEvent.setup();
    const engine = buildEngine();

    render(
      <ViewHost engine={engine} locale="zh-CN">
        <DatasetWorkbench
          datasets={makeDatasetsState([ENGAGEMENT, SALES, REFUNDS, LEDGER])}
          defaultView="dataset"
        />
      </ViewHost>,
    );

    await user.click(await screen.findByRole('button', { name: /^数据集 / }));
    const search = (await screen.findByLabelText(
      '搜索想看的数据、说明或指标…',
    )) as HTMLInputElement;
    const listbox = screen.getByRole('listbox', { name: '切换数据表' });

    await user.click(search);
    await user.keyboard('{ArrowDown}');
    const activeId = search.getAttribute('aria-activedescendant');
    expect(activeId).toBeTruthy();
    expect(listbox.getAttribute('aria-activedescendant')).toBe(activeId);
    const activeOption = document.getElementById(activeId!);
    expect(activeOption?.getAttribute('role')).toBe('option');
    expect(activeOption?.getAttribute('data-highlighted')).toBe('true');

    await user.keyboard('{ArrowDown}');
    const secondId = search.getAttribute('aria-activedescendant');
    expect(secondId).toBeTruthy();
    expect(secondId).not.toBe(activeId);
    expect(
      document.getElementById(secondId!)?.getAttribute('data-highlighted'),
    ).toBe('true');
  });
});
