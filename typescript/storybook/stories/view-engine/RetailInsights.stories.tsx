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

import type { Meta, StoryObj } from '@storybook/react-vite';
import '@ahoo-wang/wow-view-engine/styles.css';
import { AppShell } from '../shared/AppShell.js';
import { DataPlazaScene } from './insights/DataPlazaScene.js';
import { CrossDatasetActionsScene } from './insights/CrossDatasetActionsScene.js';
import { MonthlySalesBoardScene } from './insights/MonthlySalesBoardScene.js';
import { GovernanceBoundariesScene } from './insights/GovernanceBoundariesScene.js';
import {
  CustomerProfileEmbedScene,
  ProductProfileEmbedScene,
} from './insights/EntityProfileEmbedScenes.js';

const description = `**业务场景 · 零售数据洞察（终端业务验收基线）**

面向零售运营、商品分析师与客服团队的六个真实业务场景，全程使用通俗的零售业务语言，不暴露任何底层技术术语：

1. **数据广场（发现与挑选宽表）**：按业务主题筛选宽表、关键词搜索、查看通俗指标口径与更新时间、收藏常用宽表并一键进入探索。
2. **跨表探索与行级业务操作**：在「销售与商品全景」中切换概览与明细、按商品跨表排查售后退款、点击订单/客户/商品打开实时业务快照抽屉，并通过按实体分组的行菜单执行发货、取消订单、客户加标签与核查商品。
3. **月度销售复盘联动看板**：同屏编排月度销售趋势、各渠道成交额、售后退款原因分布与退款偏高商品清单，支持按月/周/日切换与跨宽表联动筛选、编辑与分享配置。
4. **权限与数据更新边界态**：演练按大区裁剪与手机号脱敏（主表成交额保持准确）、无权查看的中性锁定态、宽表同步中的可重试恢复态，以及新口径发布后的非侵入式顶部刷新提示条（不丢失当前草稿）。
5. **客户详情页嵌入式宽表视图**：在客户「周涛 · C-8812」档案右侧直接嵌入近 90 天采购趋势与近期订单明细，支持图表切换、排序、导出、订单详情与铺满屏幕。
6. **商品详情页嵌入式宽表视图**：在商品「竹纤维浴巾 70×140」页面嵌入各渠道近 30 天销售额、退款原因分布与关联订单明细，支持按渠道联动筛选并一键跳转订单详情。`;

const meta = {
  title: 'View Engine/业务场景/零售数据洞察',
  parameters: {
    layout: 'fullscreen',
    docs: {
      description: { component: description },
    },
  },
  decorators: [
    Story => (
      <AppShell service={{ fixture: '栖木生活 · 零售数据洞察' }}>
        <Story />
      </AppShell>
    ),
  ],
} satisfies Meta;

export default meta;

type Story = StoryObj<typeof meta>;

export const DataPlaza: Story = {
  name: '1. 数据广场（发现与挑选宽表）',
  render: () => <DataPlazaScene />,
};

export const CrossDatasetActions: Story = {
  name: '2. 跨表探索与行级业务操作',
  render: () => <CrossDatasetActionsScene />,
};

export const MonthlySalesBoard: Story = {
  name: '3. 月度销售复盘联动看板',
  render: () => <MonthlySalesBoardScene />,
};

export const GovernanceBoundaries: Story = {
  name: '4. 权限与数据更新边界态',
  render: () => <GovernanceBoundariesScene />,
};

export const CustomerProfileEmbed: Story = {
  name: '5. 客户详情页嵌入式宽表视图',
  render: () => <CustomerProfileEmbedScene />,
};

export const ProductProfileEmbed: Story = {
  name: '6. 商品详情页嵌入式宽表视图',
  render: () => <ProductProfileEmbedScene />,
};
