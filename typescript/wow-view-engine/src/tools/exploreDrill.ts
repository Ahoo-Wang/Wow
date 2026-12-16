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

import type { ToolJsonObject } from '@ahoo-wang/wow-client/dsl';
import type {
  AnalysisViewConfig,
  RecordData,
  RecordViewConfig,
  TextResolver,
} from '../model/index.js';
import {
  analysisScope,
  drillGroups,
  focusOn,
  groupFor,
  momentMetrics,
  splitBy,
} from '../analysis/index.js';
import {
  crossDatasetDrillConditions,
  drillGap,
  drillRecordConditions,
  drillSpan,
} from '../analysis/drill.js';
import { defaultRecordConfig } from '../record/index.js';
import type { AnalysisViewRuntime } from '../runtime/index.js';
import type { SurfaceRegistrationEntry } from './types.js';
import { applyOutputBudget } from './budget.js';
import {
  isRecordObject,
  resolveJsonText,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';

function handleCrossDatasetDrill(
  entry: SurfaceRegistrationEntry,
  analysisRuntime: AnalysisViewRuntime,
  row: RecordData,
  args: ToolJsonObject,
  drillContext: {
    readonly timeZone: string;
    readonly labelOf: (remote: string, id: string | number) => string;
  },
  resolver: TextResolver,
  maxBytes: number,
): ToolJsonObject {
  const targetDefId =
    typeof args.targetDefinitionId === 'string' ? args.targetDefinitionId : '';
  if (!targetDefId) {
    return toolError(
      'invalid_arguments',
      'action="cross_dataset_drill" requires targetDefinitionId.',
    );
  }
  const targetDef = entry.binding.engine.definitions.get(targetDefId);
  if (!targetDef || targetDef.kind !== 'data') {
    return toolError(
      'not_found',
      `Target dataset definition "${targetDefId}" was not found.`,
    );
  }
  const snap = analysisRuntime.getSnapshot();
  const mapped = crossDatasetDrillConditions(
    snap.applied,
    analysisRuntime.definition.fields,
    targetDef.fields,
    analysisRuntime.kinds,
    row,
    drillContext,
  );
  if (!mapped) {
    return toolError(
      'unsupported',
      'No group in the selected row could be mapped onto target dataset fields.',
    );
  }
  if (!entry.binding.explore?.navigate) {
    return toolError(
      'unsupported',
      'This surface does not expose a workbench navigate bridge.',
    );
  }
  const baseRecord = defaultRecordConfig(targetDef);
  const drilledConfig: RecordViewConfig = {
    ...baseRecord,
    filter: { op: baseRecord.filter.op, children: mapped.conditions },
  };
  entry.binding.explore.navigate({
    kind: 'unsaved',
    definitionId: targetDef.id,
    title: resolveText(targetDef.title, resolver),
    config: drilledConfig,
    scopeFilter: null,
  });
  return applyOutputBudget(
    resolveJsonText(
      toToolJsonObject({
        ok: true,
        action: 'cross_dataset_drill',
        targetDefinitionId: targetDef.id,
        matched: mapped.matched,
        unmatched: mapped.unmatched,
        conditionCount: mapped.conditions.length,
      }),
      resolver,
    ) as ToolJsonObject,
    maxBytes,
  );
}

/** Handles analysis drill, cross-dataset drill, focus_group, and split_by actions for `view_explore`. */
export async function handleAnalysisDrillAction(
  entry: SurfaceRegistrationEntry,
  analysisRuntime: AnalysisViewRuntime,
  action: string,
  args: ToolJsonObject,
  resolver: TextResolver,
  maxBytes: number,
): Promise<ToolJsonObject> {
  const row = isRecordObject(args.row) ? (args.row as RecordData) : null;
  if (!row) {
    return toolError(
      'invalid_arguments',
      `action="${action}" requires a bucket row object.`,
    );
  }
  const snap = analysisRuntime.getSnapshot();
  const config = snap.applied;
  const def = analysisRuntime.definition;
  const drillContext = {
    timeZone: analysisRuntime.environment.timeZone,
    labelOf: (remote: string, id: string | number) => {
      const label = analysisRuntime.labels.label(remote, id);
      return label.status === 'resolved' ? label.option.label : String(id);
    },
  };

  if (action === 'cross_dataset_drill') {
    return handleCrossDatasetDrill(
      entry,
      analysisRuntime,
      row,
      args,
      drillContext,
      resolver,
      maxBytes,
    );
  }

  const throughRow = isRecordObject(args.throughRow)
    ? (args.throughRow as RecordData)
    : null;
  const drilled = throughRow
    ? drillSpan(
        config,
        def.fields,
        analysisRuntime.kinds,
        row,
        throughRow,
        drillContext,
      )
    : drillGroups(config, def.fields, analysisRuntime.kinds, row, drillContext);

  if (!drilled) {
    return toolError(
      'unsupported',
      'The selected analysis bucket cannot be inverted into filter conditions.',
    );
  }

  if (action === 'drill_records' || action === 'drill_to_records') {
    const gap = drillGap(config);
    if (gap) {
      return toolError(
        'unsupported',
        `Cannot drill to records because analysis uses ${gap}.`,
        { gap },
      );
    }
    const conditions = drillRecordConditions(
      config,
      def.fields,
      analysisRuntime.kinds,
      drilled,
    );
    if (!conditions) {
      return toolError(
        'unsupported',
        'Record drill conditions could not be constructed for this analysis.',
      );
    }
    if (!entry.binding.explore?.drill) {
      return toolError(
        'unsupported',
        'This surface does not expose a workbench drill bridge.',
      );
    }
    const title = `${resolveText(def.title, resolver)} (Drilled)`;
    await entry.binding.explore.drill(conditions, title);
    return toToolJsonObject({
      ok: true,
      action: 'drill_records',
      conditionCount: conditions.length,
      title,
    });
  }

  if (action === 'focus_group') {
    const conditions = drilled.flatMap(item => item.conditions);
    const patched: AnalysisViewConfig = {
      ...config,
      ...focusOn(config, conditions),
    };
    if (!entry.binding.explore?.follow) {
      return toolError(
        'unsupported',
        'This surface does not expose a workbench follow bridge.',
      );
    }
    const title = `${resolveText(snap.title, resolver)} (Focused)`;
    await entry.binding.explore.follow(patched, title, conditions);
    return toToolJsonObject({
      ok: true,
      action: 'focus_group',
      conditionCount: conditions.length,
      title,
    });
  }

  if (action === 'split_by') {
    const splitFieldName =
      typeof args.splitField === 'string' ? args.splitField : '';
    if (!splitFieldName) {
      return toolError(
        'invalid_arguments',
        'action="split_by" requires splitField.',
      );
    }
    const cap = def.analysis;
    if (!cap) {
      return toolError(
        'unsupported',
        `Definition "${def.id}" has no analysis capability.`,
      );
    }
    const scope = analysisScope(def, cap, config);
    const fieldDef = scope.fields.get(splitFieldName);
    const fieldCap = scope.aggregations.get(splitFieldName);
    if (!fieldDef || !fieldCap || fieldCap.groups.length === 0) {
      return toolError(
        'not_found',
        `Field "${splitFieldName}" cannot be used as a split dimension.`,
        {
          availableSplitFields: [...scope.aggregations.values()]
            .filter(item => item.groups.length > 0)
            .map(item => item.field),
        },
      );
    }
    const conditions = drilled.flatMap(item => item.conditions);
    const nextGroup = groupFor(
      fieldDef,
      {
        groups: fieldCap.groups,
        dateUnits: fieldCap.dateUnits ?? [],
        missingKey: fieldCap.missingKey,
      },
      analysisRuntime.kinds.get(fieldDef.kind),
    );
    const moments = momentMetrics(config.metrics, scope.fields);
    const patched: AnalysisViewConfig = {
      ...config,
      ...splitBy(config, conditions, nextGroup, moments),
    };
    if (!entry.binding.explore?.follow) {
      return toolError(
        'unsupported',
        'This surface does not expose a workbench follow bridge.',
      );
    }
    const title = `${resolveText(snap.title, resolver)} by ${resolveText(fieldDef.label, resolver)}`;
    await entry.binding.explore.follow(patched, title, conditions);
    return toToolJsonObject({
      ok: true,
      action: 'split_by',
      splitField: splitFieldName,
      title,
    });
  }

  return toolError(
    'invalid_arguments',
    `Unsupported explore action "${action}".`,
  );
}
