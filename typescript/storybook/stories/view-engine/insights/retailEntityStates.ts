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

import type { ReferenceActions } from '@ahoo-wang/wow-client';
import { RETAIL_DATASET_IDS } from './retailData.js';

/**
 * Developer terms that must NEVER leak into user-facing retail insight screens.
 * Checked by both unit tests and Chromium Storybook interactions.
 */
export const FORBIDDEN_JARGON: readonly string[] = [
  'Manifest',
  'AST',
  'ClickHouse',
  'ETag',
  'AggregateRef',
  'ViewStore',
  'QueryModelDescriptor',
  'SQL',
  'RPC',
  'JSON',
  'actionsPath',
  'statePath',
  'tenantField',
];

const JARGON_PATTERNS: readonly { term: string; pattern: RegExp }[] = [
  ...FORBIDDEN_JARGON.map(term => ({
    term,
    pattern: new RegExp(`\\b${term}\\b`, 'i'),
  })),
  { term: 'L0/L1/L2', pattern: /\bL[0-3]\b/ },
];

/** Returns any forbidden developer terms found in visible UI text. */
export function findDeveloperJargon(text: string): string[] {
  const hits: string[] = [];
  for (const { term, pattern } of JARGON_PATTERNS) {
    if (pattern.test(text)) hits.push(term);
  }
  return hits;
}

export function defaultEntityStates(): Record<string, Record<string, unknown>> {
  return {
    'ordering.order:ORD-20260925-01': {
      订单号: 'ORD-20260925-01',
      当前状态: '待发货',
      下单客户: '周涛',
      商品名称: '竹纤维浴巾 70×140',
      实付金额: '¥276.00',
      收货地区: '上海市浦东新区',
      发货仓库: '苏州中心仓',
    },
    'ordering.order:ORD-20260922-02': {
      订单号: 'ORD-20260922-02',
      当前状态: '已发货',
      下单客户: '林清',
      商品名称: '竹纤维浴巾 70×140',
      实付金额: '¥207.00',
      收货地区: '广州市天河区',
      发货仓库: '广州华南仓',
    },
    'ordering.order:ORD-20260918-03': {
      订单号: 'ORD-20260918-03',
      当前状态: '已完成',
      下单客户: '周涛',
      商品名称: '纯棉四件套 200×230',
      实付金额: '¥598.00',
      收货地区: '上海市浦东新区',
      发货仓库: '苏州中心仓',
    },
    'crm.customer:C-8812': {
      客户编号: 'C-8812',
      客户姓名: '周涛',
      会员等级: '黑金会员',
      所属大区: '华东大区',
      信用额度: '¥200,000',
      客户标签: '高复购、家居偏好',
    },
    'crm.customer:C-8845': {
      客户编号: 'C-8845',
      客户姓名: '林清',
      会员等级: '黄金会员',
      所属大区: '华南大区',
      信用额度: '¥80,000',
      客户标签: '直播首购',
    },
    'catalog.product:SKU-BT-70140': {
      商品编号: 'SKU-BT-70140',
      商品名称: '竹纤维浴巾 70×140',
      所属类目: '卫浴织物',
      零售标价: '¥69.00',
      在售库存: '1,240 件',
      近30天退货关注度: '偏高（手感与尺码反馈集中）',
    },
    'catalog.product:SKU-BD-200230': {
      商品编号: 'SKU-BD-200230',
      商品名称: '纯棉四件套 200×230',
      所属类目: '床品家纺',
      零售标价: '¥598.00',
      在售库存: '360 套',
      近30天退货关注度: '平稳',
    },
  };
}

export function buildReferenceActions(datasetId: string): ReferenceActions {
  const fields: ReferenceActions['fields'][number][] = [];
  if (
    datasetId === RETAIL_DATASET_IDS.SALES_PANORAMA ||
    datasetId === RETAIL_DATASET_IDS.LIVE_ORDER_LEDGER ||
    datasetId === RETAIL_DATASET_IDS.REFUND_ATTRIBUTION
  ) {
    fields.push(
      {
        field: 'order_no',
        label: '订单操作',
        context: 'ordering',
        aggregate: 'order',
        tenantField: 'tenant_id',
        statePreview: true,
        commands: [
          {
            name: 'ship',
            description: '发货',
            inputs: [
              {
                name: 'carrier',
                type: 'string',
                required: false,
                description: '承运商',
              },
            ],
          },
          {
            name: 'cancel',
            description: '取消订单',
            inputs: [
              {
                name: 'reason',
                type: 'string',
                required: false,
                description: '取消原因',
              },
            ],
          },
        ],
      },
      {
        field: 'customer_id',
        label: '客户操作',
        context: 'crm',
        aggregate: 'customer',
        tenantField: 'tenant_id',
        statePreview: true,
        commands: [
          {
            name: 'tag-customer',
            description: '查看客户并加标签',
            inputs: [
              {
                name: 'tag',
                type: 'string',
                required: false,
                description: '新增客户标签',
              },
            ],
          },
        ],
      },
      {
        field: 'product_id',
        label: '商品操作',
        context: 'catalog',
        aggregate: 'product',
        tenantField: 'tenant_id',
        statePreview: true,
        commands: [
          {
            name: 'inspect-product',
            description: '核查商品',
            inputs: [],
          },
        ],
      },
    );
  } else {
    fields.push({
      field: 'customer_id',
      label: '客户操作',
      context: 'crm',
      aggregate: 'customer',
      tenantField: 'tenant_id',
      statePreview: true,
      commands: [
        {
          name: 'tag-customer',
          description: '查看客户并加标签',
          inputs: [],
        },
      ],
    });
  }
  return { dataset: datasetId, fields };
}
