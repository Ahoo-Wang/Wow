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

import type { ToolJsonObject } from '../core/contract.js';
import { FilterOperators } from './wire.js';
import type {
  AnalysisViewConfig,
  DataViewConfig,
  DataViewDefinition,
  FilterNode,
  FilterTree,
  RecordData,
  RecordViewConfig,
  TextResolver,
} from '@ahoo-wang/wow-view-engine';
import {
  analysisScope,
  definitionInForce,
  drillFilter,
  drillGroups,
  focusOn,
  groupFor,
  isSimpleTree,
  momentMetrics,
  splitBy,
} from '@ahoo-wang/wow-view-engine/spi';
import { crossDatasetDrillConditions } from '@ahoo-wang/wow-view-engine';
import {
  drillGap,
  drillRecordConditions,
  drillSpan,
} from '@ahoo-wang/wow-view-engine/spi';
import { defaultRecordConfig } from '@ahoo-wang/wow-view-engine';
import type {
  AnalysisViewRuntime,
  ViewRuntime,
} from '@ahoo-wang/wow-view-engine';
import {
  isEmptyFilter,
  mapFilterAcross,
  scopeHandedOn,
} from '@ahoo-wang/wow-view-engine/spi';
import {
  admitsUnshown,
  admittedOn,
  carriedScopeRefusal,
  namedAsIn,
  refusedFor,
  scopeNotCarried,
  shownAcross,
  whyNotCarried,
} from './carriedScope.js';
import { underCurrentNames } from './definitionFields.js';
import { overlappingGroupsIn } from './overlappingGroups.js';
import type { SurfaceRegistrationEntry, ToolHostContext } from './types.js';
import { unknownDefinition } from './unknownDefinition.js';
import { applyOutputBudget } from '../core/budget.js';
import { questionsOf, withheldGroups } from './withheldConditions.js';
import {
  safePanelViewTitle,
  safeViewTitle,
  titledByTool,
} from './withheldTitles.js';
import { maskedGroupRefusal } from './withheldToken.js';
import {
  formatBoundedList,
  isRecordObject,
  resolveJsonText,
  resolveText,
  toolError,
  toToolJsonObject,
} from './text.js';

async function handleCrossDatasetDrill(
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
  beforeLeave: (what: string) => ToolJsonObject | undefined,
  host: ToolHostContext,
): Promise<ToolJsonObject> {
  const dataDefIds = [...entry.binding.engine.definitions.values()]
    .filter(def => def.kind === 'data')
    .map(def => def.id);
  const targetDefId =
    typeof args.targetDefinitionId === 'string' ? args.targetDefinitionId : '';
  if (!targetDefId) {
    return toolError(
      'invalid_arguments',
      'action="cross_dataset_drill" requires targetDefinitionId.',
      {
        ...(dataDefIds.length > 0 ? { availableDefinitions: dataDefIds } : {}),
        hint:
          dataDefIds.length > 0
            ? `Pass targetDefinitionId from available dataset definitions: ${formatBoundedList(dataDefIds)}.`
            : 'Call catalog_discover to inspect available dataset definition IDs, then pass targetDefinitionId.',
      },
    );
  }
  const targetDef = definitionInForce(entry.binding.engine, targetDefId);
  if (!targetDef || targetDef.kind !== 'data') {
    const message = `Target dataset definition "${targetDefId}" was not found.`;
    const extra = {
      ...(dataDefIds.length > 0 ? { availableDefinitions: dataDefIds } : {}),
      hint:
        dataDefIds.length > 0
          ? `Pick targetDefinitionId from registered datasets: ${formatBoundedList(dataDefIds)}.`
          : 'Call catalog_discover to list valid dataset definition IDs.',
    };
    return targetDef
      ? toolError('not_found', message, extra)
      : unknownDefinition(host, targetDefId, message, extra);
  }
  const snap = analysisRuntime.getSnapshot();
  const config = questionsOf(snap)[0];
  const named = namedAsIn(analysisRuntime.definition, targetDef);
  const isShown = shownAcross(analysisRuntime.definition, named);
  const mapped = crossDatasetDrillConditions(
    config,
    analysisRuntime.definition.fields.filter(
      field =>
        !isShown(field.name) ||
        config.groups.every(
          group => group.field !== field.name || row[group.alias] == null,
        ),
    ),
    named.fields,
    analysisRuntime.kinds,
    row,
    drillContext,
  );
  if (!mapped) {
    return toolError(
      'unsupported',
      'No group in the selected row could be mapped onto target dataset fields.',
      {
        hint: `Target dataset "${targetDef.id}" shares no mappable group fields with the current analysis; pick another dataset or use action: "drill_records" on the current dataset.`,
      },
    );
  }
  if (!entry.binding.explore?.navigate) {
    return toolError(
      'unsupported',
      'This surface does not expose a workbench navigate bridge.',
      {
        hint: 'Use view_explore(action: "open_ad_hoc", targetDefinitionId, adHoc: { kind: "record", config, showInWorkbench: false }) to query the target dataset headlessly.',
      },
    );
  }
  // The question the bucket answered travels with it (#9914): the source
  // view's own filter, with a part that cannot be carried left behind and
  // named, and the host's scope, carried whole or the drill is refused.
  const carried = carryFilterAndScope(analysisRuntime, named);
  if ('error' in carried) return carried.error;
  // Joined as every followed-up group is: a group on a field the filter is
  // on already is a second question, which one group may not ask (#10512).
  const filter = underCurrentNames(
    targetDef,
    drillFilter(
      carried.filter ?? { op: FilterOperators.AND, children: [] },
      mapped.conditions,
    ),
  );
  const scope = carried.scope && underCurrentNames(targetDef, carried.scope);
  const drilledConfig: RecordViewConfig = {
    ...defaultRecordConfig(targetDef),
    filter,
    ...(isSimpleTree(filter) ? {} : { filterMode: 'advanced' as const }),
  };
  // Admitted on the target as the runtime will admit it, which asks
  // nothing where it refuses a scope.
  const refused = scope
    ? carriedScopeRefusal(targetDef, drilledConfig, scope, entry.binding.engine)
    : [];
  if (refused.length > 0)
    return scopeNotCarried(targetDef.id, refusedFor(refused));
  const left = beforeLeave('Opening the drilled records');
  if (left) return left;
  entry.binding.explore.navigate({
    kind: 'unsaved',
    definitionId: targetDef.id,
    title: resolveText(targetDef.title, resolver),
    config: drilledConfig,
    scopeFilter: scope,
  });
  const filteredElements = (config.elements ?? [])
    .filter(element => element.filter && !isEmptyFilter(element.filter))
    .map(element => element.path);
  const warnings = [
    ...(mapped.unmatched.length > 0
      ? [
          `Some analysis groups could not be mapped onto "${targetDef.id}" and were omitted: ${formatBoundedList(mapped.unmatched)}.`,
        ]
      : []),
    ...(filteredElements.length > 0
      ? [
          `The view's filter on expanded list ${formatBoundedList(filteredElements)} cannot be carried onto "${targetDef.id}" and was left behind: the records are not narrowed by it.`,
        ]
      : []),
    ...carried.warnings,
  ];
  return applyOutputBudget(
    resolveJsonText(
      toToolJsonObject({
        ok: true,
        action: 'cross_dataset_drill',
        targetDefinitionId: targetDef.id,
        matched: mapped.matched,
        unmatched: mapped.unmatched,
        conditionCount: mapped.conditions.length,
        ...(warnings.length > 0 ? { warnings } : {}),
      }),
      resolver,
    ) as ToolJsonObject,
    maxBytes,
  );
}

/**
 * A source view's filter and scope carried onto another dataset, each
 * condition onto a target field that admits it as written: the filter with
 * the parts that cannot be carried left behind (a warning names them), the
 * scope whole, or an error where any of it cannot be: a host's scope is a
 * boundary, and leaving part of it behind would widen it.
 */
export function carryFilterAndScope(
  runtime: AnalysisViewRuntime | ViewRuntime<DataViewConfig>,
  target: DataViewDefinition,
):
  | {
      readonly filter: FilterTree | null;
      readonly scope: FilterTree | null;
      readonly warnings: readonly string[];
    }
  | { readonly error: ToolJsonObject } {
  const source = runtime.definition;
  const sourceFields = source.fields;
  const admits = admitsUnshown(
    admittedOn(target.fields, runtime.kinds),
    source,
    target,
  );
  // A view held by a scope it cannot take hands that scope on.
  const handed = scopeHandedOn(runtime);
  const scope = mapFilterAcross(handed, sourceFields, target.fields, admits);
  if (scope.unmapped.length > 0) {
    return {
      error: scopeNotCarried(
        target.id,
        whyNotCarried(scope.unmapped, handed, source, target),
      ),
    };
  }
  const snap = runtime.getSnapshot();
  const own = mapFilterAcross(
    (snap.result?.own ?? questionsOf(snap)[0]).filter,
    sourceFields,
    target.fields,
    admits,
  );
  return {
    filter: own.filter,
    scope: scope.filter,
    warnings:
      own.unmapped.length > 0
        ? [
            `The view's filter on ${formatBoundedList(own.unmapped)} has no field in "${target.id}" that admits it and was left behind (along with any conditions joined to them by "any of" or "none of"): the records are not narrowed by it.`,
          ]
        : [],
  };
}

/** The title a follow-up is named by: the surface's view's, or its panel's. */
function followedTitle(
  { binding }: SurfaceRegistrationEntry,
  runtime: AnalysisViewRuntime,
  { panelId }: ToolJsonObject,
): string {
  return binding.kind === 'dashboard' && typeof panelId === 'string'
    ? safePanelViewTitle(runtime, binding.runtime, binding.engine, panelId)
    : safeViewTitle(runtime, binding.engine);
}

async function handleSplitByAction(params: {
  readonly entry: SurfaceRegistrationEntry;
  readonly analysisRuntime: AnalysisViewRuntime;
  readonly args: ToolJsonObject;
  readonly conditions: FilterNode[];
  readonly resolver: TextResolver;
}): Promise<ToolJsonObject> {
  const { entry, analysisRuntime, args, conditions, resolver } = params;
  const snap = analysisRuntime.getSnapshot();
  const config = questionsOf(snap)[0];
  const own = snap.result?.own ?? config;
  const def = analysisRuntime.definition;
  const cap = def.analysis;
  if (!cap) {
    return toolError(
      'unsupported',
      `Definition "${def.id}" has no analysis capability.`,
      {
        hint: 'This dataset does not support analysis grouping; use record filtering via view_query instead.',
      },
    );
  }
  const scope = analysisScope(def, cap, config);
  const availableSplitFields = [...scope.aggregations.values()]
    .filter(item => item.groups.length > 0)
    .map(item => item.field);
  const splitFieldName =
    typeof args.splitField === 'string' ? args.splitField : '';
  if (!splitFieldName) {
    return toolError(
      'invalid_arguments',
      'action="split_by" requires splitField.',
      {
        availableSplitFields,
        hint:
          availableSplitFields.length > 0
            ? `Pass splitField from available groupable fields: ${formatBoundedList(availableSplitFields)}.`
            : 'Call view_inspect(include: ["schema"]) to inspect groupable fields.',
      },
    );
  }
  const fieldDef = scope.fields.get(splitFieldName);
  const fieldCap = scope.aggregations.get(splitFieldName);
  if (!fieldDef || !fieldCap || fieldCap.groups.length === 0) {
    return toolError(
      'not_found',
      `Field "${splitFieldName}" cannot be used as a split dimension.`,
      {
        availableSplitFields,
        hint:
          availableSplitFields.length > 0
            ? `Pick splitField from availableSplitFields: ${formatBoundedList(availableSplitFields)}.`
            : 'No groupable split fields are available for this analysis.',
      },
    );
  }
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
  const overlapping = overlappingGroupsIn(def, {
    ...config,
    groups: [nextGroup],
  });
  const patched: AnalysisViewConfig = {
    ...own,
    ...splitBy(own, conditions, nextGroup, moments, overlapping),
  };
  delete patched.top;
  if (!entry.binding.explore?.follow) {
    return toolError(
      'unsupported',
      'This surface does not expose a workbench follow bridge.',
      {
        hint: 'Update groups directly via view_query({ analysis: { groups: [...] } }) or use view_explore(action: "open_ad_hoc", adHoc: { kind: "analysis", config, showInWorkbench: false }).',
      },
    );
  }
  const title = `${resolveText(followedTitle(entry, analysisRuntime, args), resolver)} by ${resolveText(fieldDef.label, resolver)}`;
  titledByTool(entry.binding.engine, title);
  await entry.binding.explore.follow(patched, title, conditions);
  return toToolJsonObject({
    ok: true,
    action: 'split_by',
    splitField: splitFieldName,
    title,
  });
}

/** Handles analysis drill, cross-dataset drill, focus_group, and split_by actions for `view_explore`. */
export async function handleAnalysisDrillAction(
  entry: SurfaceRegistrationEntry,
  analysisRuntime: AnalysisViewRuntime,
  action: string,
  args: ToolJsonObject,
  resolver: TextResolver,
  maxBytes: number,
  beforeLeave: (what: string) => ToolJsonObject | undefined,
  host: ToolHostContext,
): Promise<ToolJsonObject> {
  const row = isRecordObject(args.row) ? (args.row as RecordData) : null;
  const snap = analysisRuntime.getSnapshot();
  const config = questionsOf(snap)[0];
  const own = snap.result?.own ?? config;
  const groupAliases = config.groups.map(g => g.alias);
  if (!row) {
    return toolError(
      'invalid_arguments',
      `action="${action}" requires a bucket row object.`,
      {
        hint:
          groupAliases.length > 0
            ? `Pass row as a bucket object from view_inspect(include: ["data"]) containing group keys: ${formatBoundedList(groupAliases)}.`
            : 'Pass row as one of the bucket row objects returned by view_inspect(include: ["data"]).',
      },
    );
  }
  const def = analysisRuntime.definition;
  const drillContext = {
    timeZone: analysisRuntime.environment.timeZone,
    labelOf: (remote: string, id: string | number) => {
      const label = analysisRuntime.labels.label(remote, id);
      return label.status === 'resolved' ? label.option.label : String(id);
    },
  };

  const throughRow = isRecordObject(args.throughRow)
    ? (args.throughRow as RecordData)
    : null;
  const masked = maskedGroupRefusal(
    [...withheldGroups(def, config)],
    row,
    throughRow,
  );
  if (masked) return masked;

  if (action === 'cross_dataset_drill') {
    return handleCrossDatasetDrill(
      entry,
      analysisRuntime,
      row,
      args,
      drillContext,
      resolver,
      maxBytes,
      beforeLeave,
      host,
    );
  }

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
      {
        hint:
          groupAliases.length > 0
            ? `Ensure row uses exact group alias keys (${formatBoundedList(groupAliases)}) copied from view_inspect(include: ["data"]).`
            : 'Ensure the analysis has at least one invertible group and row comes from view_inspect(include: ["data"]).',
      },
    );
  }

  if (action === 'drill_records') {
    const gap = drillGap(config);
    if (gap) {
      return toolError(
        'unsupported',
        `Cannot drill to records because analysis uses ${gap}.`,
        {
          gap,
          hint: `Remove ${gap} via view_query if record drill-down is required, or inspect the aggregated rows directly.`,
        },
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
        {
          hint: 'Filter the underlying record view directly via view_query or view_explore(action: "open_ad_hoc").',
        },
      );
    }
    if (!entry.binding.explore?.drill) {
      return toolError(
        'unsupported',
        'This surface does not expose a workbench drill bridge.',
        {
          hint: 'Use view_explore(action: "open_ad_hoc", adHoc: { kind: "record", config, showInWorkbench: false }) to query matching records headlessly.',
        },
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

  // The analysis asked again of this group: its conditions join the view's own
  // filter, which is on the record whatever is expanded. A group by a field
  // of an element, and one a field takes no condition for, would open a view
  // that is refused (#10512).
  const conditions = drillRecordConditions(
    { ...config, elements: [] },
    def.fields,
    analysisRuntime.kinds,
    drilled,
  );
  if (!conditions) {
    return toolError(
      'unsupported',
      "The view's own filter cannot ask for this group: a field it is grouped by takes no such condition, or belongs to an expanded element.",
      {
        hint: 'Filter by a field that takes a condition via view_query. Over expanded elements, action: "drill_records" opens the records behind the group.',
      },
    );
  }

  if (action === 'focus_group') {
    const patched: AnalysisViewConfig = {
      ...own,
      ...focusOn(own, conditions),
    };
    if (!entry.binding.explore?.follow) {
      return toolError(
        'unsupported',
        'This surface does not expose a workbench follow bridge.',
        {
          hint: 'Apply the group filter directly via view_query({ filter: { mode: "merge", conditions: [...] } }) or view_explore(action: "open_ad_hoc", adHoc: { kind: "analysis", config, showInWorkbench: false }).',
        },
      );
    }
    const title = `${resolveText(followedTitle(entry, analysisRuntime, args), resolver)} (Focused)`;
    titledByTool(entry.binding.engine, title);
    await entry.binding.explore.follow(patched, title, conditions);
    return toToolJsonObject({
      ok: true,
      action: 'focus_group',
      conditionCount: conditions.length,
      title,
    });
  }

  if (action === 'split_by') {
    return handleSplitByAction({
      entry,
      analysisRuntime,
      args,
      conditions,
      resolver,
    });
  }

  return toolError(
    'invalid_arguments',
    `Unsupported explore action "${action}".`,
    {
      hint: 'Use one of: drill_records, focus_group, split_by, cross_dataset_drill, open_ad_hoc, open_view, navigate, back, to_dashboard, export_csv.',
    },
  );
}
