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
import { formatMessage, zhCN } from '@ahoo-wang/wow-view-engine/ui';
import displayMeta, {
  CrossDatasetDashboard as DisplayCrossDatasetDashboard,
  DatasetDiscovery as DisplayDatasetDiscovery,
  DatasetPlazaWorkbench as DisplayDatasetPlazaWorkbench,
  AutoHeightDatasetWorkbench as DisplayAutoHeightDatasetWorkbench,
  WordingAndOverrides as DisplayWordingAndOverrides,
} from './DatasetIntegration.stories.js';
import { chartsDrawn } from './chartDom.js';
import { findDataTable, readColumn, readHeaders } from './readTable.js';
import { headerOf } from './recordWorkbenchTest.js';

const meta = {
  ...displayMeta,
  title: 'View Engine/能力/数据集集成/回归',
  tags: ['!dev', '!autodocs', 'test'],
  parameters: { ...displayMeta.parameters },
};

export default meta;

type Story = StoryObj<typeof displayMeta>;

/**
 * Discovers all three datasets over real Wow 10 Dataset HTTP wire routes
 * (`GET /wow/dataset`, `GET .../query`, `POST .../query`), verifies
 * sensitivity narrowing (`CONFIDENTIAL` non-sortable), and switches to the
 * cursor-paged `fulfillment.shipments` dataset.
 */
export const DiscoversAndSwitchesDatasets: Story = {
  ...DisplayDatasetDiscovery,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="dataset-count"]'),
      ).toHaveTextContent('已自动发现 3 个数据集'),
    );
    await expect(
      canvasElement.querySelector('[data-slot="dataset-paging-mode"]'),
    ).toHaveTextContent('页码分页（paged）');

    const salesTable = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(salesTable, '订单编号')).toContain('SO-202609-1001'),
    );

    // Wire calls went through DatasetClient -> FakeDatasetServer.
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="dataset-wire-latest"]'),
      ).toHaveTextContent('/wow/dataset/ordering/sales/query'),
    );

    // Sensitivity enforcement: `order_no` is sortable, while `CONFIDENTIAL`
    // `cost_secret` (`采购成本秘钥`) has sorting disabled by `defineDataset`.
    await expect(
      headerOf(salesTable, '订单编号').querySelector('button'),
    ).not.toBeNull();
    await expect(
      headerOf(salesTable, '采购成本秘钥').querySelector('button'),
    ).toBeNull();

    // Switch dataset via DatasetWorkbench picker to cursor-paged shipments.
    const picker = canvas.getByRole('button', {
      name: new RegExp(`^${zhCN['label.dataset.picker']} `),
    });
    await userEvent.click(picker);
    const shipmentsOption = await screen.findByRole('option', {
      name: /履约运单/,
    });
    await expect(shipmentsOption.textContent).not.toContain(
      'fulfillment.shipments',
    );
    await userEvent.click(shipmentsOption);

    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="dataset-paging-mode"]'),
      ).toHaveTextContent('游标分页（cursor）'),
    );
    await waitFor(async () => {
      const shipmentsTable = await findDataTable(canvasElement);
      expect(readColumn(shipmentsTable, '运单编号')).toContain(
        'SF-202609-2001',
      );
    });
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="dataset-wire-latest"]'),
      ).toHaveTextContent('/wow/dataset/fulfillment/shipments/query [cursor]'),
    );
  },
};

/**
 * Verifies host code overrides (`tenant_id` hidden, Chinese column names),
 * then opens ViewManager -> 措辞 (`DatasetWordingForm`), renames the dataset
 * title and a field label, saves, and asserts both store revision and live
 * workbench wording update.
 */
export const EditsDatasetWordingInViewManager: Story = {
  ...DisplayWordingAndOverrides,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    const table = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(table, '订单号')).toContain('SO-202609-1001'),
    );
    const initialHeaders = readHeaders(table);
    await expect(initialHeaders).toContain('销售大区');
    await expect(initialHeaders).not.toContain('租户标识');
    await expect(
      canvasElement.querySelector('[data-slot="wording-revision"]'),
    ).toHaveTextContent('v0');

    // Open ViewManager and switch to the 措辞 (Wording) tab.
    await userEvent.click(
      await canvas.findByRole('button', { name: zhCN['label.manage.open'] }),
    );
    const dialog = await within(document.body).findByRole('dialog');
    await userEvent.click(
      within(dialog).getByRole('tab', {
        name: zhCN['label.manage.tab.wording'],
      }),
    );

    const titleInput = within(dialog).getByLabelText(
      zhCN['label.wording.title'],
    );
    await userEvent.clear(titleInput);
    await userEvent.type(titleInput, '零售订单中心');

    const regionLabel = formatMessage(zhCN, 'label.wording.field.label', {
      field: '销售区域',
    });
    const regionInput = within(dialog).getByLabelText(regionLabel);
    await userEvent.clear(regionInput);
    await userEvent.type(regionInput, '业务大区');

    await userEvent.click(
      within(dialog).getByRole('button', { name: zhCN['label.wording.save'] }),
    );
    await waitFor(() =>
      expect(within(dialog).getByRole('status')).toHaveTextContent(
        zhCN['label.wording.saved'],
      ),
    );
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="wording-revision"]'),
      ).toHaveTextContent('v1'),
    );

    // Close the manager: the workbench heading reflects the new title right
    // away, and views opened from now on read the new field labels.
    await userEvent.keyboard('{Escape}');
    await waitFor(() =>
      expect(within(document.body).queryByRole('dialog')).toBeNull(),
    );

    await waitFor(() =>
      expect(
        canvas.getByRole('heading', { name: '零售订单中心' }),
      ).toBeVisible(),
    );

    // Re-open the dataset's view by switching to shipments and back.
    const picker = canvas.getByRole('button', {
      name: new RegExp(`^${zhCN['label.dataset.picker']} `),
    });
    await userEvent.click(picker);
    await userEvent.click(
      await screen.findByRole('option', {
        name: /履约运单/,
      }),
    );
    await waitFor(async () => {
      const shipmentsTable = await findDataTable(canvasElement);
      expect(readColumn(shipmentsTable, '运单号')).toContain('SF-202609-2001');
    });

    await userEvent.click(picker);
    await userEvent.click(
      await screen.findByRole('option', {
        name: /零售订单中心/,
      }),
    );
    await waitFor(() =>
      expect(
        canvas.getByRole('heading', { name: '零售订单中心' }),
      ).toBeVisible(),
    );
    await waitFor(async () => {
      const updatedTable = await findDataTable(canvasElement);
      expect(readHeaders(updatedTable)).toContain('业务大区');
    });
  },
};

/**
 * Multi-catalog `DatasetResources` wakes up cross-dataset dashboard panels via
 * `retryReferences`, surfaces duplicate catalog entries, dynamically adds and
 * removes `marketing.campaigns` on refresh, and navigates between the board
 * and dataset workbenches through `datasetBindings` + `useViewNavigation`.
 */
export const CrossDatasetDashboardAndDynamicRefresh: Story = {
  ...DisplayCrossDatasetDashboard,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    // All 4 panels across ordering.sales, fulfillment.shipments, finance.settlements
    // recover once DatasetResources finishes its initial refresh.
    for (const panelTitle of [
      '各销售大区实付金额（ordering.sales）',
      '各承运商平均履约时效（fulfillment.shipments）',
      '各支付渠道结算占比（finance.settlements）',
      '最新销售订单明细（ordering.sales）',
    ]) {
      await waitFor(() => expect(canvas.getByText(panelTitle)).toBeVisible());
    }

    await chartsDrawn(canvasElement);
    await waitFor(() =>
      expect(
        canvasElement.querySelectorAll('[data-slot="panel-unavailable"]'),
      ).toHaveLength(0),
    );
    await waitFor(() =>
      expect(
        canvasElement.querySelectorAll(
          '[data-slot="status-strip"][data-tone="error"]',
        ),
      ).toHaveLength(0),
    );

    // Record panel inside the board renders ordering.sales rows.
    const boardTable = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(boardTable, '订单号').length).toBeGreaterThan(0),
    );

    // Duplicate notice reported because both catalogs list ordering.sales.
    await waitFor(() =>
      expect(
        canvasElement.querySelector('[data-slot="duplicate-notice"]'),
      ).toHaveTextContent('ordering.sales'),
    );

    // Navigation lists board + 3 core datasets; marketing.campaigns is off.
    const nav = within(
      canvas.getByRole('navigation', { name: '跨数据集导航' }),
    );
    await expect(
      nav.getByRole('link', { name: '跨数据集经营总览' }),
    ).toHaveAttribute('aria-current', 'page');
    await expect(nav.queryByRole('link', { name: '营销活动宽表' })).toBeNull();

    // Enable dynamic dataset & refresh -> appears in navigation and opens.
    await userEvent.click(
      canvas.getByRole('button', { name: '上线 marketing.campaigns 并刷新' }),
    );
    const campaignsLink = await nav.findByRole('link', {
      name: '营销活动宽表',
    });
    await userEvent.click(campaignsLink);
    await waitFor(() =>
      expect(campaignsLink).toHaveAttribute('aria-current', 'page'),
    );
    await waitFor(async () => {
      const campaignsTable = await findDataTable(canvasElement);
      expect(readColumn(campaignsTable, '活动编号')).toContain('CMP-2026-101');
    });

    // Navigate back to the cross-dataset dashboard and disable dynamic dataset.
    const boardLink = nav.getByRole('link', { name: '跨数据集经营总览' });
    await userEvent.click(boardLink);
    await waitFor(() =>
      expect(boardLink).toHaveAttribute('aria-current', 'page'),
    );
    await waitFor(() =>
      expect(
        canvas.getByText('各支付渠道结算占比（finance.settlements）'),
      ).toBeVisible(),
    );

    await userEvent.click(
      canvas.getByRole('button', { name: '下线 marketing.campaigns 并刷新' }),
    );
    await waitFor(() =>
      expect(nav.queryByRole('link', { name: '营销活动宽表' })).toBeNull(),
    );
  },
};

/**
 * Verifies #9600 end-to-end in real Chromium under `<ViewHost locale="zh-CN">`
 * (without passing `messages={zhCN}`):
 * - Data Plaza renders 100% Chinese cards with zero `(context.dataset)` developer IDs
 * - Clicking "进入分析" opens the explorer with "数据广场" back button & zero English leaks
 * - Opening the searchable Dataset Switcher Popover renders non-overlapping title & checkmark boxes
 * - Switching datasets and returning to Data Plaza works smoothly
 */
export const PlazaToExplorerZeroJargonAndNoOverlap: Story = {
  ...DisplayDatasetPlazaWorkbench,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);

    // Data Plaza opens in Chinese automatically under locale="zh-CN".
    await waitFor(() =>
      expect(canvas.getByRole('heading', { name: '数据广场' })).toBeVisible(),
    );
    const plazaRoot = canvasElement.querySelector(
      '[data-slot="dataset-workbench"]',
    ) as HTMLElement;
    await expect(plazaRoot.textContent).not.toContain('Data Plaza');
    await expect(plazaRoot.textContent).not.toContain('ordering.sales');
    await expect(plazaRoot.textContent).not.toContain('fulfillment.shipments');

    // Click "进入分析" on the first dataset card.
    const salesCard = canvasElement.querySelector(
      '[data-dataset-id="ordering.sales"]',
    ) as HTMLElement;
    await expect(salesCard).not.toBeNull();
    await userEvent.click(
      within(salesCard).getByRole('button', { name: /进入分析/ }),
    );

    const salesTable = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(salesTable, '订单编号')).toContain('SO-202609-1001'),
    );

    // Zero leaked English labels anywhere in the workbench.
    await expect(plazaRoot.textContent).not.toContain('Showing');
    await expect(plazaRoot.textContent).not.toContain('All records');
    await expect(plazaRoot.textContent).not.toContain('Save as');
    await expect(plazaRoot.textContent).not.toContain('Dataset');
    await expect(plazaRoot.textContent).not.toContain('ordering.sales');

    // Open searchable Dataset Switcher popover and verify real Chromium bounding boxes.
    const switcher = canvas.getByRole('button', { name: /^数据集 / });
    await userEvent.click(switcher);
    const listbox = await screen.findByRole('listbox', { name: '切换数据表' });
    await expect(listbox.textContent).not.toContain('ordering.sales');
    await expect(listbox.textContent).not.toContain('fulfillment.shipments');

    const activeOption = listbox.querySelector(
      '[data-dataset-option="ordering.sales"]',
    ) as HTMLElement;
    const titleEl = activeOption.querySelector(
      '[data-slot="dataset-option-title"]',
    ) as HTMLElement;
    const checkEl = activeOption.querySelector(
      '[data-slot="dataset-option-check"]',
    ) as HTMLElement;
    const titleRect = titleEl.getBoundingClientRect();
    const checkRect = checkEl.getBoundingClientRect();
    await expect(titleRect.width).toBeGreaterThan(0);
    await expect(checkRect.width).toBeGreaterThan(0);
    await expect(titleRect.right).toBeLessThanOrEqual(checkRect.left + 1);

    // Switch to shipments and verify rows load.
    await userEvent.click(
      within(listbox).getByRole('option', { name: /履约运单/ }),
    );
    await waitFor(async () => {
      const shipmentsTable = await findDataTable(canvasElement);
      expect(readColumn(shipmentsTable, '运单编号')).toContain(
        'SF-202609-2001',
      );
    });

    // Click "数据广场" back button and return cleanly to Data Plaza.
    await userEvent.click(canvas.getByRole('button', { name: /数据广场/ }));
    await waitFor(() =>
      expect(canvas.getByRole('heading', { name: '数据广场' })).toBeVisible(),
    );
  },
};

/**
 * Verifies #9628 in real Chromium:
 * - Under `<ViewHost height="auto" locale="zh-CN">`, the record table scrollport
 *   keeps a generous readable height (>= 450px) instead of collapsing to 192px (~4 rows).
 * - Opening Field Guide ("查看口径说明") hides internal `tenant_id` by default.
 */
export const AutoHeightTableDoesNotCollapse: Story = {
  ...DisplayAutoHeightDatasetWorkbench,
  play: async ({ canvasElement }) => {
    const canvas = within(canvasElement);
    const salesTable = await findDataTable(canvasElement);
    await waitFor(() =>
      expect(readColumn(salesTable, '订单编号')).toContain('SO-202609-1001'),
    );

    const scrollPort = canvasElement.querySelector(
      '[data-slot="record-table"][data-scrolls]',
    ) as HTMLElement;
    await expect(scrollPort).not.toBeNull();
    const rect = scrollPort.getBoundingClientRect();
    // Previously collapsed to 12rem (192px); now keeps >= 30rem (480px).
    await expect(rect.height).toBeGreaterThanOrEqual(450);

    // Field Guide hides raw internal system fields like tenant_id by default.
    await userEvent.click(canvas.getByRole('button', { name: /查看口径说明/ }));
    const dialog = await screen.findByRole('dialog');
    await expect(dialog.textContent).toContain('订单编号');
    await expect(dialog.textContent).not.toContain('tenant_id');
    await userEvent.keyboard('{Escape}');
  },
};
