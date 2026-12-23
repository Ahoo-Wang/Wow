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
  AggregationFunctions,
  AggregationMetricTypes,
} from '../../../model/index.js';
import { fileWords } from '../../../runtime/reading/words.js';
import { wireKey } from '../wireKey.js';
import type { recordMessages } from '../record.js';

/**
 * `recordMessages` 的简体中文，逐键对应（`../record.ts`）。
 *
 * `satisfies` 让本区少一个键或多一个键都成为编译错误；
 * 各区在 `../zh-CN.ts` 合成 `zhCN`。
 */
export const recordZhCN = {
  // 记录视图：布局、工具栏、分页、行与汇总。
  'label.layout.table': '表格',
  'label.layout.chart': '图表',
  'label.card.title': '卡片设置',
  'label.card.hint': '卡片的标题、正文与图片按这里画。',
  'label.card.title-field': '标题',
  'label.card.image-field': '图片',
  'label.card.no-image': '不显示图片',
  'label.card.fields': '正文',
  'label.card.per-row': '每行几张',
  'label.card.per-row-option': '每行 {count} 张',
  'label.layout.cards': '卡片',
  'label.layout.kanban': '看板视图',
  'label.kanban.title': '看板视图设置',
  'label.kanban.hint': '栏取自一个字段的选项；卡片的标题、正文与图片在这里设。',
  'label.kanban.lane-field': '分栏字段',
  'label.kanban.lanes': '显示的栏',
  'label.kanban.lanes-max': '一次最多显示 {max} 栏。',
  'label.kanban.other': '其他',
  'label.kanban.load-more': '加载更多',
  'label.kanban.load-more-rest': '加载更多（还有 {count} 条）',
  'label.kanban.empty-lane': '没有记录',
  'label.kanban.lane': '{lane}，{count} 条',
  'label.kanban.lane-loaded': '{lane}，已显示 {count} 条',
  'label.kanban.more': '{count}+',
  'label.toolbar.title': '结果工具栏',
  'label.toolbar.layout': '布局',
  'label.toolbar.columns': '列设置',
  'label.toolbar.card': '卡片设置',
  'label.toolbar.kanban': '看板视图设置',
  'label.toolbar.refresh': '刷新',
  'label.toolbar.arrange': '表格设置',
  'label.toolbar.freshness': '数据新鲜度',
  // 量词：记录数一律「条」（已选、共 N 条记录、导出 N 条），配置项、条件与
  // 检查发现一律「项」（N 项未应用、N 项待修正、还有 N 项）。
  'label.toolbar.selected': '已选 {count} 条',
  'label.toolbar.selected-on-page': '本页已选 {count} 条',
  'label.toolbar.clear-selection': '清除选择',
  'label.toolbar.actions': '操作',
  'label.toolbar.page': '第 {index} 页',
  'label.toolbar.page-of': '第 {index} / {pages} 页',
  'label.toolbar.previous': '上一页',
  'label.toolbar.next': '下一页',
  'label.pagination.nav': '分页',
  'label.pagination.total': '共 {count} 条记录',
  'label.pagination.total-one': '共 1 条记录',
  'label.pagination.total-at-least': '至少 {count} 条记录',
  'label.pagination.on-page': '本页 {count} 条记录',
  'label.pagination.page-size': '每页',
  'label.pagination.page-size-option': '{size} 条',
  'label.pagination.go-to': '跳到第…页',
  'label.pagination.window': '只能翻到前 {count} 条，其余的请缩小范围后查看',
  'label.record.empty': '没有可显示的内容',
  'label.record.empty-hint': '没有记录符合当前条件。',
  'label.record.empty-clear': '清空条件',
  'label.record.empty-add': '添加条件',
  'label.record.empty-restore': '回到保存的条件',
  'label.record.empty-edit': '修改条件',
  'label.record.empty-view': '这个视图现在没有记录。',
  'label.record.empty-none': '还没有任何记录。',
  'label.record.filter-required': '先添加一个条件',
  'label.record.filter-required-hint':
    '这个数据源不一次列出全部记录，先加一个条件缩小范围。',
  'label.record.select-all': '选择本页的行',
  'label.record.select': '选择 {key}',
  'label.record.select.hint':
    '按住 Shift 勾选，从上一次勾选的那条到这一条之间的记录一并选中或取消。',
  'label.record.detail': '记录详情',
  'label.record.detail.hint':
    '按 Enter 或空格打开这条记录，方向键在记录间移动。',
  'label.record.detail.loading': '正在读取完整记录…',
  'label.record.detail.missing':
    '这条记录已不在了——可能已被删除，或已不在你能看到的范围内。',
  'label.record.detail.partial': '下面是列表里已有的字段。',
  'label.record.detail.other-running':
    '另一条命令正在执行，不在这条记录上。这里的操作要等它结束。',
  'label.record.detail.other': '其他',
  'label.record.detail.element': '第 {index} 项',
  'label.record.detail.retry': '重新加载',
  'label.record.detail.back': '返回 {key}',
  'label.record.detail.previous': '上一条',
  'label.record.detail.next': '下一条',
  'label.record.detail.first': '已是本页第一条',
  'label.record.detail.last': '已是本页最后一条',
  'label.record.detail.position': '第 {index} / {total} 条',
  'label.copy-of': '复制 {value}',
  'label.copied': '已复制',
  'label.copy-failed': '复制失败，请选中后手动复制',
  'label.summary.of': '{field}的{fn}',
  'label.value.yes': '是',
  'label.value.no': '否',
  'label.value.items': '{count} 项',
  'label.value.items-one': '1 项',
  'label.value.fields': '{count} 个字段',
  'label.value.fields-one': '1 个字段',
  'label.value.mixed-currencies':
    fileWords['zh-CN']['label.value.mixed-currencies'],
  'label.value.untitled': '未命名',
  'label.value.more': '+{count}',
  // The column's label leads, set off by a comma, so a word segmenter never merges it with the verb before it:
  // 「取消按下单时间排序」 split as 按下／单, and the button's name lost the label it shows (WCAG 2.5.3, axe 4.14).
  'label.sort.ascending': '{field}，升序排序',
  'label.sort.descending': '{field}，降序排序',
  'label.sort.none': '{field}，取消排序',
  'label.sort.restore': '{field}，恢复排序前的顺序',
  'label.sort.waiting.asc': '升序待应用',
  'label.sort.waiting.desc': '降序待应用',
  'label.sort.waiting.none': '取消排序待应用',
  'label.sort.at': '第 {position} 个排序条件，共 {count} 个',
  'label.sort.additive': '按住 Shift 追加排序',
  'label.sort.by-id': '按 ID',
  'label.sort.by-id-hint': '按存储的 ID 排序，不是显示的名称。',
  'label.sort.by-id-field': '{field}（按 ID）',
  'label.summary.total': '合计',
  'label.summary.scope.page': '本页',
  'label.summary.scope.total': '全部',
  'label.summary.fn.none': '不汇总',
  [wireKey('label.summary.fn', AggregationFunctions.SUM)]: '总和',
  [wireKey('label.summary.fn', AggregationFunctions.AVG)]: '平均',
  [wireKey('label.summary.fn', AggregationFunctions.MIN)]: '最小',
  [wireKey('label.summary.fn', AggregationFunctions.MAX)]: '最大',
  [wireKey('label.summary.fn', AggregationMetricTypes.COUNT)]: '计数',
  [wireKey('label.summary.fn.date', AggregationFunctions.MIN)]: '最早',
  [wireKey('label.summary.fn.date', AggregationFunctions.MAX)]: '最晚',
  [wireKey('label.summary.fn', AggregationFunctions.STDDEV)]: '标准差',
  [wireKey('label.summary.fn', AggregationFunctions.VARIANCE)]: '方差',
  [wireKey('label.summary.fn', AggregationMetricTypes.DISTINCT_COUNT)]:
    '去重计数',
  [wireKey('label.summary.fn', AggregationMetricTypes.PERCENTILE)]: '百分位',
  [wireKey('label.summary.fn', AggregationMetricTypes.FIRST)]: '期初值',
  [wireKey('label.summary.fn', AggregationMetricTypes.LAST)]: '期末值',
  [wireKey('label.summary.fn', AggregationMetricTypes.ANY)]: '任一值',
  [`${wireKey('label.summary.fn', AggregationMetricTypes.ANY)}.item` as const]:
    '任一值（不保证每次一样）',
  'label.summary.unavailable': '—',
  'label.summary.offscreen.more': '等 {count} 项',
  'label.summary.offscreen.go': '，不在视野内，滚动到{field}',
  'label.summary.offscreen.go-in-scope': '，{scope}，不在视野内，滚动到{field}',
  'label.columns.title': '列设置',
  'label.columns.hint': '表格按这里列出的顺序绘制各列。',
  'label.columns.resize-keys':
    '在表头上按 Alt+← 或 Alt+→ 调整列宽（加 Shift 一次多调），Alt+Enter 恢复随内容。',
  'label.columns.width': '{field} 的宽度（像素）',
  'label.columns.width-auto': '自动',
  'label.columns.width-invalid': '请输入整数像素；留空则随内容。',
  'label.columns.filtered': '清空搜索即可调整列的顺序。',
  'label.columns.drag': '调整 {field} 的顺序',
  'label.columns.moved': '{field} 已移到第 {index} 位，共 {total} 位',
  'label.columns.picked': '已拾起 {field}',
  'label.columns.cancelled': '移动已取消，{field} 保持原位',
  'label.columns.show': '显示 {field}',
  'label.columns.primary-required':
    '主键列始终显示：它说明每一行是哪一条记录。',
  'label.columns.hidden': '先把这一列显示出来，才能固定或加汇总。',
  'label.columns.unknown': '这一列已不在这份数据里，取消勾选即可移除。',
  'label.columns.summary-unknown':
    '只剩一条汇总指向这个字段，而它已不在这份数据里；取消勾选即可移除这条汇总。',
  'label.columns.keep-summary': '保留 {field} 的汇总',
  'label.columns.summary': '{field} 的汇总',
  'label.columns.resize': '调整 {field} 宽度',
  'label.columns.resized': '{field} 宽 {width} 像素',
  'label.columns.resized-auto': '{field} 宽度随内容',
  'label.columns.pin': '固定 {field}',
  'label.columns.pin.none': '不固定',
  'label.columns.pin.left': '固定在左侧',
  'label.columns.not-shown': '未显示',
  'label.columns.pin-released': '栏太窄，暂时未冻结',
  'label.columns.pinned.none': '{field} 已取消固定',
  'label.columns.pinned.left': '{field} 已固定到左侧',
  'label.sort.title': '排序',
  'label.sort.button': '{field}，{direction}排序',
  'label.sort.hint': '先按第一个字段排序，相同时再按下一个。',
  'label.sort.unsorted': '这些行没有指定顺序。',
  'label.sort.asc': '升序',
  'label.sort.desc': '降序',
  'label.sort.more': '+{count}',
  'label.sort.direction': '{field} 的排序方向',
  'label.sort.add': '添加排序字段',
  'label.sort.full': '这些行最多按 {max} 个字段排序。',
  'label.sort.groups.none': '未排序',
  'label.sort.groups.hint': '先按第一项排序，相同时再按下一项。',
  'label.sort.groups.unsorted': '这些组没有指定顺序。',
  'label.sort.groups.add': '按维度或指标排序',
  'label.sort.groups.full': '最多按 {max} 个维度或指标排序。',
  'label.sort.drag': '调整 {field} 的排序优先级',
  'label.sort.moved': '{field} 已移到第 {index} 位，共 {total} 位',
  'label.sort.picked': '已拾起 {field}',
  'label.sort.cancelled': '移动已取消，{field} 保持原位',
  'record.capability.missing': '{definition} 不再提供记录视图。',
  'record.card.invalid': '卡片设置无法读取。',
  'record.column.duplicate': '列「{field}」列了两次。',
  'record.column.hidden-invalid':
    '列 {field} 的隐藏值是 {hidden}，那不是隐藏一列的写法。',
  'record.column.pin-invalid':
    '列 {field} 的固定值是 {pinned}，那不是固定一列的写法。',
  'record.column.width-invalid':
    '列「{field}」的宽度是 {width}，那不是像素数。',
  'record.field.not-a-column':
    '「{field}」是搜索或元数据句柄，不是一行里的内容。',
  'record.field.unknown': '列「{field}」已不存在。',
  'record.layout.unsupported': '这里没有「{layout}」布局。',
  'record.kanban.invalid': '看板视图的设置读不出来。',
  'record.kanban.missing': '看板视图还没有分栏字段。',
  'record.kanban.lane-sensitive':
    '「{field}」是敏感字段，它的值被遮掩；按它分栏的看板会显示每条记录的值。',
  'record.kanban.lane-not-enum': '「{field}」没有选项，不能用来分栏。',
  'record.kanban.too-many-lanes':
    '看板视图显示了 {count} 栏，最多 {max} 栏，请收起几栏。',
  'record.filter.required': '这个数据源只在有条件时列出记录：先添加一个条件。',
  'record.pageSize.not-positive': '每页条数必须是正数。',
  'record.pageSize.too-large': '每页条数不能超过 {max}。',
  'record.sort.direction-invalid':
    '「{field}」的排序方向既不是升序也不是降序。',
  'record.sort.duplicate': '排序已经按「{field}」排过了。',
  'record.sort.parallel-arrays':
    '数据源不能同时按 {fields} 排序：只留其中一个。',
  'record.sort.invalid': '排序设置无法读取。',
  'record.sort.not-sortable': '「{field}」不能用来排序。',
  'record.sort.reference-label':
    '「{field}」显示名称、存的是 id，服务端只能按 id 排序。把名称冗余进读模型（例如 customerName），按那个字段排序。',
  'record.sort.too-many': '游标视图最多按 {max} 个字段排序。',
  'record.summaries.invalid': '汇总设置无法读取。',
  'record.summary.duplicate': '「{field}」的{fn}汇总列了两次。',
  'record.summary.unsupported': '「{field}」不提供{fn}汇总。',
  'record.table.invalid': '表格设置无法读取。',
} satisfies Record<keyof typeof recordMessages, string>;
