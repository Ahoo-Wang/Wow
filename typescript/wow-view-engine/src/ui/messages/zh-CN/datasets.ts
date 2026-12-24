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

import type { datasetMessages } from '../datasets.js';

/**
 * `datasetMessages` 的简体中文，逐键对应（`../datasets.ts`）。
 *
 * `satisfies` 让本区少一个键或多一个键都成为编译错误；
 * 各区在 `../zh-CN.ts` 合成 `zhCN`。
 */
export const datasetsZhCN = {
  // 独立的数据集视图：数据广场、切换器，以及还没有数据集时说什么。
  'label.dataset.picker': '数据集',
  'label.dataset.switcher': '切换数据表',
  'label.dataset.search': '搜索想看的数据、说明或指标…',
  'label.dataset.no-match': '没有找到匹配的数据表',
  'label.dataset.no-match-hint': '试试调整主题筛选或搜索关键词。',
  'label.dataset.reset-filters': '重置筛选',
  'label.dataset.plaza.title': '数据广场',
  'label.dataset.plaza.subtitle':
    '挑一张整理好的业务宽表直接开始分析，无需关心底层数据来自哪个系统。',
  'label.dataset.plaza.all-topics': '全部',
  'label.dataset.plaza.favorites': '仅看收藏',
  'label.dataset.plaza.favorite-add': '收藏 {title}',
  'label.dataset.plaza.favorite-remove': '取消收藏 {title}',
  'label.dataset.plaza.metrics': '常用指标',
  'label.dataset.plaza.metric-count': '{count} 项指标',
  'label.dataset.plaza.metric-count-one': '1 项指标',
  'label.dataset.plaza.scoped': '权限范围内',
  'label.dataset.plaza.masked': '部分字段已脱敏',
  'label.dataset.plaza.explore': '进入分析',
  'label.dataset.plaza.guide': '查看口径说明',
  'label.dataset.plaza.guide-title': '口径说明 · {title}',
  'label.dataset.plaza.guide-fields': '主要字段与口径说明',
  'label.dataset.plaza.guide-system-show': '显示系统字段（{count}）',
  'label.dataset.plaza.guide-system-hide': '收起系统字段',
  'label.dataset.plaza.guide-open': '打开这张表开始分析',
  'label.dataset.plaza.back': '数据广场',
  'label.dataset.plaza.count': '显示 {shown} / {total} 张数据表',
  'label.dataset.plaza.total': '共 {count} 张数据表',
  'label.dataset.plaza.total-one': '共 1 张数据表',
  'label.dataset.none': '还没有数据集',
  'label.dataset.none-hint': '目录提供数据集之后，它就出现在这里。',
  'label.dataset.missing': '这里可能少了数据集：{services} 没有给出清单。',
  'label.dataset.resolved-with-missing':
    '打开这个数据集时，{services} 没有给出清单；当前显示的可能是其他服务的同名数据集。',
  'label.dataset.missing-datasets': '部分数据集未能读取：{datasets}。',
  'label.dataset.missing-catalogs':
    '有 {count} 个数据集目录未能读取，部分数据集可能未显示。',
  'label.dataset.missing-catalogs-one':
    '有 1 个数据集目录未能读取，部分数据集可能未显示。',
  'label.dataset.missing-wordings':
    '未能读取自定义数据集文案，当前显示默认或此前读取的名称。',
  'label.dataset.loading': '正在读取数据集…',
  'label.dataset.refresh': '重新读取数据集',
  'label.dataset.view.overview': '趋势概览',
  'label.dataset.view.detail': '明细列表',
  'label.dataset.access.scoped': '当前仅展示您权限范围内的数据。',
  'label.dataset.access.masked': '部分敏感字段已按权限脱敏（{count} 项）。',
  'label.dataset.access.masked-one': '部分敏感字段已按权限脱敏（1 项）。',
  'label.dataset.access.scoped-and-masked':
    '当前仅展示您权限范围内的数据，{count} 项敏感字段已脱敏。',
  'label.dataset.access.scoped-and-masked-one':
    '当前仅展示您权限范围内的数据，1 项敏感字段已脱敏。',
  'label.dataset.access.masked-column': '已脱敏字段：{column}',
  'label.dataset.access.join-mask':
    '关联的 {source} 字段在越权时自动脱敏：{columns}',
  'dataset.read.failed': '读不到可用的数据集：{reason}',
} satisfies Record<keyof typeof datasetMessages, string>;
