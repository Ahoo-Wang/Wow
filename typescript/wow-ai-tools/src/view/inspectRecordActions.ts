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

import type { RecordKey, TextResolver } from '@ahoo-wang/wow-view-engine';
import {
  actionState,
  asksFirst,
  choiceOf,
  offeredAt,
  refusalsByReason,
  splitFor,
} from '@ahoo-wang/wow-view-engine/spi';
import type { RecordAction, RecordActions } from '@ahoo-wang/wow-view-engine';
import type {
  RecordSurfaceBinding,
  WorkbenchActionDescriptor,
} from './types.js';
import type { RecordInspectOutput } from './inspectTypes.js';
import { resolveText } from './text.js';

/** A choice action's field and options, as `view_run_action` takes them. */
function choiceSummary(
  action: RecordAction,
  resolver: TextResolver,
): Pick<WorkbenchActionDescriptor, 'choice'> {
  const choice = action.moves === undefined ? choiceOf(action) : null;
  if (!choice) return {};
  return {
    choice: {
      field: choice.name,
      options: choice.options.map(option => ({
        value: option.value,
        label: resolveText(option.label, resolver),
      })),
    },
  };
}

function summarizeDeclaredRecordActions(
  actions: RecordActions | undefined,
  place: 'row' | 'detail',
  row: { key: RecordKey; data: Record<string, unknown> },
  now: Date,
  resolver: TextResolver,
): WorkbenchActionDescriptor[] {
  return offeredAt(actions, place).flatMap(action => {
    const state = actionState(action, row, { now });
    if (state.hidden) return [];
    const hasForm = action.form !== undefined && choiceOf(action) === null;
    return [
      {
        id: action.id,
        label: resolveText(action.label, resolver),
        place,
        tone: action.tone ?? 'default',
        ...(action.primary ? { primary: true } : {}),
        available: state.available,
        disabledReason:
          state.reason === null ? null : resolveText(state.reason, resolver),
        asksFirst: asksFirst(action, place, {}, [row]),
        hasForm,
        ...(action.moves ? { movesField: action.moves } : {}),
        ...choiceSummary(action, resolver),
      },
    ];
  });
}

function summarizeDeclaredBulkActions(
  actions: RecordActions | undefined,
  selectedKeys: readonly RecordKey[],
  rowByKey: ReadonlyMap<
    RecordKey,
    { key: RecordKey; data: Record<string, unknown> }
  >,
  now: Date,
  resolver: TextResolver,
): WorkbenchActionDescriptor[] {
  if (selectedKeys.length === 0) return [];
  return offeredAt(actions, 'bulk').map(action => {
    const split = splitFor(action, selectedKeys, key => rowByKey.get(key), {
      now,
    });
    const refusals = refusalsByReason(split.refused);
    const hasForm = action.form !== undefined && choiceOf(action) === null;
    return {
      id: action.id,
      label: resolveText(action.label, resolver),
      place: 'bulk',
      tone: action.tone ?? 'default',
      ...(action.primary ? { primary: true } : {}),
      available: split.able.length > 0,
      disabledReason:
        split.able.length === 0
          ? resolveText(refusals[0]?.reason ?? 'Unavailable', resolver)
          : null,
      asksFirst: true,
      hasForm,
      ...choiceSummary(action, resolver),
      bulkSummary: {
        selectedCount: selectedKeys.length,
        ableCount: split.able.length,
        refusedCount: split.refused.length,
        topRefusalReasons: refusals.slice(0, 5).map(group => ({
          reason: resolveText(group.reason, resolver),
          count: group.keys.length,
        })),
      },
    };
  });
}

/** Evaluates global, bulk, row-level, and open detail actions (including disabledReason) for `view_inspect`. */
export function buildRecordActionsSummary(params: {
  readonly declaredActions?: RecordActions;
  readonly actionProvider?: RecordSurfaceBinding['actionProvider'];
  readonly allRows: readonly {
    key: RecordKey;
    data: Record<string, unknown>;
  }[];
  readonly detailRow?: {
    key: RecordKey;
    data: Record<string, unknown>;
  } | null;
  readonly selectedKeys: readonly RecordKey[];
  readonly actionRowKeys?: readonly RecordKey[];
  readonly now: Date;
  readonly resolver: TextResolver;
}): NonNullable<RecordInspectOutput['actions']> {
  const {
    declaredActions,
    actionProvider,
    allRows,
    detailRow,
    selectedKeys,
    actionRowKeys,
    now,
    resolver,
  } = params;
  const rowByKey = new Map(allRows.map(row => [row.key, row]));
  const global = actionProvider?.listGlobalActions?.() ?? [];
  const bulk = [
    ...summarizeDeclaredBulkActions(
      declaredActions,
      selectedKeys,
      rowByKey,
      now,
      resolver,
    ),
    ...(actionProvider?.listBulkActions?.(selectedKeys) ?? []),
  ];
  const targetKeys =
    actionRowKeys && actionRowKeys.length > 0
      ? actionRowKeys
      : selectedKeys.length > 0
        ? selectedKeys.slice(0, 5)
        : allRows.slice(0, 5).map(row => row.key);
  const byRow = targetKeys.flatMap(key => {
    const row = rowByKey.get(key);
    if (!row) return [];
    const rowActions = [
      ...summarizeDeclaredRecordActions(
        declaredActions,
        'row',
        row,
        now,
        resolver,
      ),
      ...(actionProvider?.listRowActions?.(row.data, key) ?? []),
    ];
    return [{ rowKey: key, actions: rowActions }];
  });
  const detail = detailRow
    ? {
        rowKey: detailRow.key,
        actions: summarizeDeclaredRecordActions(
          declaredActions,
          'detail',
          detailRow,
          now,
          resolver,
        ),
      }
    : undefined;
  return { global, bulk, byRow, ...(detail ? { detail } : {}) };
}
