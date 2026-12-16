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

import type { StoryObj } from '@storybook/react-vite';
import { expect, screen, userEvent, waitFor, within } from 'storybook/test';
import displayMeta, {
  CrossDatasetActions as DisplayCrossDatasetActions,
  CustomerProfileEmbed as DisplayCustomerProfileEmbed,
  DataPlaza as DisplayDataPlaza,
  GovernanceBoundaries as DisplayGovernanceBoundaries,
  MonthlySalesBoard as DisplayMonthlySalesBoard,
  ProductProfileEmbed as DisplayProductProfileEmbed,
} from './RetailInsights.stories.js';
import { chartsDrawn } from './chartDom.js';
import { findDataTable, readColumn } from './readTable.js';
import { findDeveloperJargon } from './insights/fakeInsightsServer.js';

const meta = {
  ...displayMeta,
  title: 'View Engine/业务场景/零售数据洞察/回归',
  tags: ['!dev', '!autodocs', 'test'],
  parameters: { ...displayMeta.parameters },
};

export default meta;

type Story = StoryObj<typeof displayMeta>;

function assertZeroDeveloperJargon(container: HTMLElement) {
  const hits = findDeveloperJargon(container.textContent ?? '');
  expect(hits).toEqual([]);
}

/**
 * Scenario 1: Data Plaza — filter by topic, search by keyword, star favorite,
 * open dataset exploration, and verify zero developer jargon.
 */
export const DataPlazaJourney: Story = {
  ...DisplayDataPlaza,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    await waitFor(() =>
      expect(canvasElement.querySelectorAll('[data-dataset-card]').length).toBe(
        4,
      ),
    );
    assertZeroDeveloperJargon(canvasElement);

    // Filter by business topic 「售后归因」
    const topicBar = within(
      canvas.getByRole('group', { name: '业务主题筛选' }),
    );
    await userEvent.click(topicBar.getByRole('button', { name: '售后归因' }));
    await waitFor(() =>
      expect(canvasElement.querySelectorAll('[data-dataset-card]').length).toBe(
        1,
      ),
    );
    await expect(canvas.getByText('售后退款归因')).toBeVisible();

    // Star 「售后退款归因」 and reset to all topics
    await userEvent.click(
      canvas.getByRole('button', { name: '收藏 售后退款归因' }),
    );
    await userEvent.click(topicBar.getByRole('button', { name: '全部主题' }));

    // Toggle favorites-only filter (now 2 starred datasets)
    await userEvent.click(canvas.getByRole('button', { name: /仅看收藏/ }));
    await waitFor(() =>
      expect(canvasElement.querySelectorAll('[data-dataset-card]').length).toBe(
        2,
      ),
    );
    await userEvent.click(canvas.getByRole('button', { name: /仅看收藏/ }));

    // Keyword search by plain business glossary term
    const searchInput = canvas.getByLabelText('搜索宽表');
    await userEvent.type(searchInput, '客单价');
    await waitFor(() =>
      expect(canvasElement.querySelectorAll('[data-dataset-card]').length).toBe(
        1,
      ),
    );

    // One-click enter exploration -> renders live table
    await userEvent.click(canvas.getByRole('button', { name: '进入探索' }));
    const table = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(table, '订单号')).toContain('ORD-20260925-01'),
    );
    assertZeroDeveloperJargon(canvasElement);
  },
};

/**
 * Scenario 2: Cross-dataset exploration, live entity state drawer, entity-grouped
 * row actions, and cross-dataset drill into refund attribution.
 */
export const CrossDatasetActionsJourney: Story = {
  ...DisplayCrossDatasetActions,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    const salesTable = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(salesTable, '订单号')).toContain('ORD-20260925-01'),
    );
    assertZeroDeveloperJargon(canvasElement);

    // Open live state drawer for order ORD-20260925-01
    await userEvent.click(
      canvas.getByRole('button', { name: '订单 ORD-20260925-01' }),
    );
    const drawer = await waitFor(() => {
      const el = canvasElement.querySelector(
        '[data-slot="live-entity-drawer"]',
      );
      expect(el).not.toBeNull();
      return el as HTMLElement;
    });
    await expect(drawer).toHaveTextContent('待发货');
    await expect(drawer).toHaveTextContent('苏州中心仓');

    // Open entity-grouped row action menu on first row and run 「发货」
    const actionButtons = within(salesTable).getAllByRole('button', {
      name: '业务操作',
    });
    await userEvent.click(actionButtons[0]);
    await waitFor(() => {
      expect(
        screen.getByRole('group', { name: '订单操作' }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole('group', { name: '客户操作' }),
      ).toBeInTheDocument();
      expect(
        screen.getByRole('group', { name: '商品操作' }),
      ).toBeInTheDocument();
    });
    await userEvent.click(screen.getByRole('menuitem', { name: '发货' }));

    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="action-outcome-banner"]'),
      ).toHaveTextContent('已为订单 ORD-20260925-01 安排出库发货'),
    );

    // Re-read live order state to confirm mutation reflected immediately
    await userEvent.click(
      canvas.getByRole('button', { name: '订单 ORD-20260925-01' }),
    );
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="live-entity-drawer"]'),
      ).toHaveTextContent('已发货'),
    );

    // Cross-dataset drill into 「售后退款归因」 on 竹纤维浴巾
    await userEvent.click(
      canvas.getByRole('button', { name: '跨表排查「竹纤维浴巾」售后' }),
    );
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="cross-drill-banner"]'),
      ).toHaveTextContent('售后退款归因'),
    );
    await waitFor(async () => {
      const refundTable = await findDataTable(canvasElement);
      expect(readColumn(refundTable, '退款单号')).toContain('RF-20260926-01');
    });
    assertZeroDeveloperJargon(canvasElement);
  },
};

/**
 * Scenario 3: Monthly sales review cross-dataset board — verifies all 4 panels,
 * time grain toggle, board sharing banner, and zero developer jargon.
 */
export const MonthlySalesBoardJourney: Story = {
  ...DisplayMonthlySalesBoard,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    for (const title of [
      '月度销售趋势',
      '各渠道成交额',
      '售后退款原因分布',
      '退款偏高商品清单',
    ]) {
      await waitFor(() => expect(canvas.getByText(title)).toBeVisible());
    }
    const unavailable = [
      ...canvasElement.querySelectorAll(
        '[data-slot="panel-unavailable"], [data-slot="status-strip"]',
      ),
    ].map(el => el.textContent);
    expect(unavailable).toEqual([]);

    await chartsDrawn(canvasElement);
    const refundTable = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(refundTable, '商品名称')).toContain(
        '竹纤维浴巾 70×140',
      ),
    );

    // Switch global time grain to 按周 and verify board stays healthy
    const weeklyButton = canvas.queryByRole('radio', { name: '按周' });
    if (weeklyButton) {
      await userEvent.click(weeklyButton);
      await chartsDrawn(canvasElement);
    }

    // Share board configuration in plain language (zero JSON jargon)
    await userEvent.click(canvas.getByRole('button', { name: '分享看板配置' }));
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="board-share-banner"]'),
      ).toHaveTextContent('已打包当前复盘看板'),
    );
    assertZeroDeveloperJargon(canvasElement);
  },
};

/**
 * Scenario 4: Governance boundaries — scoped access strip + masked phone,
 * 403 neutral lock (no retry), 409 syncing clock + retry recovery, and
 * non-intrusive new-version refresh strip preserving draft note.
 */
export const GovernanceBoundariesJourney: Story = {
  ...DisplayGovernanceBoundaries,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    // 1. Scoped access strip + accurate GMV + masked customer phone
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="dataset-access-strip"]'),
      ).not.toBeNull(),
    );
    const scopedTable = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(scopedTable, '客户手机号')).toContain('138****0137'),
    );
    assertZeroDeveloperJargon(canvasElement);

    // 2. Forbidden (403): neutral lock, NO retry button
    await userEvent.click(canvas.getByRole('button', { name: '无权查看' }));
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-boundary="forbidden"]'),
      ).not.toBeNull(),
    );
    await expect(
      canvasElement.querySelector('[data-slot="view-open-retry"]'),
    ).toBeNull();
    assertZeroDeveloperJargon(canvasElement);

    // 3. Unavailable/Syncing (409): clock + retry button, recovers cleanly
    await userEvent.click(canvas.getByRole('button', { name: '宽表同步中' }));
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-boundary="unavailable"]'),
      ).not.toBeNull(),
    );
    await expect(
      canvasElement.querySelector('[data-slot="view-open-retry"]'),
    ).not.toBeNull();
    await userEvent.click(
      canvas.getByRole('button', { name: '模拟同步完成并重试' }),
    );
    const recoveredTable = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(recoveredTable, '订单号')).toContain('ORD-20260925-01'),
    );

    // 4. New version refresh strip preserves user draft note
    await userEvent.click(
      canvas.getByRole('button', { name: '新口径发布提示' }),
    );
    const draftInput = canvas.getByLabelText('当前复盘草稿');
    await userEvent.type(draftInput, '（待跟进）');
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="version-refresh-strip"]'),
      ).toHaveTextContent('2026.09.28'),
    );
    await userEvent.click(canvas.getByRole('button', { name: '刷新最新数据' }));
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="version-refresh-strip"]'),
      ).toBeNull(),
    );
    await expect(draftInput).toHaveValue('重点核查华东卫浴类目退货（待跟进）');
    assertZeroDeveloperJargon(canvasElement);
  },
};

/**
 * Scenario 5: Customer profile embedded analysis + table for 周涛 · C-8812,
 * verifying locked customer scope, expand toggle, and zero developer jargon.
 */
export const CustomerProfileEmbedJourney: Story = {
  ...DisplayCustomerProfileEmbed,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    await expect(canvas.getByText('周涛 · C-8812')).toBeVisible();
    await chartsDrawn(canvasElement);

    const ordersTable = await findDataTable(canvasElement);
    await waitFor(() => {
      const customers = readColumn(ordersTable, '客户姓名');
      expect(customers.length).toBeGreaterThan(0);
      expect(customers.every(name => name === '周涛')).toBe(true);
    });

    // Expand embedded table full-screen and exit cleanly
    await userEvent.click(canvas.getByRole('button', { name: '铺满屏幕' }));
    await expect(
      canvas.getByRole('button', { name: '退出全屏' }),
    ).toBeVisible();
    await userEvent.click(canvas.getByRole('button', { name: '退出全屏' }));
    assertZeroDeveloperJargon(canvasElement);
  },
};

/**
 * Scenario 6: Product profile embedded channel sales + refund reasons + orders
 * for 竹纤维浴巾 70×140, verifying channel linkage and order jump-back.
 */
export const ProductProfileEmbedJourney: Story = {
  ...DisplayProductProfileEmbed,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    await expect(
      canvas.getByRole('heading', { name: '竹纤维浴巾 70×140' }),
    ).toBeVisible();
    await chartsDrawn(canvasElement);

    const ordersTable = await findDataTable(canvasElement);
    await waitFor(() => {
      const products = readColumn(ordersTable, '商品名称');
      expect(products.length).toBeGreaterThan(0);
      expect(products.every(p => p === '竹纤维浴巾 70×140')).toBe(true);
    });

    // Click channel filter 「天猫旗舰店」 -> linked table narrows to 天猫旗舰店
    const channelGroup = within(
      canvas.getByRole('group', { name: '按渠道联动筛选' }),
    );
    await userEvent.click(
      channelGroup.getByRole('button', { name: '天猫旗舰店' }),
    );
    await waitFor(() => {
      const channels = readColumn(ordersTable, '销售渠道');
      expect(channels.length).toBeGreaterThan(0);
      expect(channels.every(ch => ch === '天猫旗舰店')).toBe(true);
    });

    // Click 「查看订单」 -> triggers order detail navigation banner
    const viewOrderButtons = within(ordersTable).getAllByRole('button', {
      name: '查看订单',
    });
    await userEvent.click(viewOrderButtons[0]);
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="order-jump-banner"]'),
      ).toHaveTextContent('ORD-20260925-01'),
    );
    assertZeroDeveloperJargon(canvasElement);
  },
};
