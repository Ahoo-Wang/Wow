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

/**
 * `@ahoo-wang/wow-view-engine/spi`: experimental headless extension primitives
 * for companion packages such as `@ahoo-wang/wow-ai-tools`.
 *
 * Loads zero React and zero UI code. Every export (except `MetricFunction` and
 * `NewFilter`, which the root entry also exports) is marked `@experimental` and
 * may narrow or change in minor releases as higher-level runtime facades settle.
 */
export { valueCandidateField } from './analysis/candidates.js';
export {
  type AnalysisScope,
  type AnalysisScopeElement,
  analysisScope,
} from './analysis/capability.js';
export { analysisCellValue } from './analysis/chartRows.js';
export { fitChartSlots } from './analysis/chartSlots.js';
export { switchChartType } from './analysis/chartSwitch.js';
export { asksForWhole } from './analysis/compile.js';
export { movingWindow } from './analysis/derived.js';
export {
  type DrillGap,
  type DrilledGroup,
  drillGap,
  drillGroups,
  drillRecordConditions,
  drillSpan,
  focusOn,
  groupFor,
  splitBy,
} from './analysis/drill.js';
export { drillFilter } from './analysis/drillFilter.js';
export { type ChartShape, fitCharts } from './analysis/fitCharts.js';
export { wordReferences } from './analysis/formula.js';
export { stageValue } from './analysis/funnel.js';
export { limitBounds } from './analysis/limitBounds.js';
export {
  type MappedFilter,
  mapFilterAcross,
  targetFieldOf,
} from './analysis/mapAcross.js';
export { type MetricFunction, momentMetrics } from './analysis/metricFormat.js';
export { hiddenMetrics } from './analysis/serverLines.js';
export { foldsSplit } from './analysis/splitOther.js';
export { stepValue } from './analysis/waterfall.js';
export { removePanel, replacePanelView } from './dashboard/panelEdits.js';
export {
  type NewFilter,
  addFilter,
  removeFilter,
  retypeFilter,
} from './dashboard/filterCore.js';
export { filtersOf } from './dashboard/filters.js';
export {
  bindingsOf,
  isSafeContentUrl,
  isViewPanel,
  panelsOf,
  panelTab,
} from './dashboard/panels.js';
export { URL_PLACEHOLDER } from './dashboard/placeholders.js';
export { removeTab } from './dashboard/tabs.js';
export {
  type PanelTime,
  timeFilterOf,
  withTimeBindings,
} from './dashboard/timeBindings.js';
export {
  type DataPanelSource,
  type PanelFields,
  bindPanel,
  unbindPanels,
} from './dashboard/bind.js';
export { scopeHandedOn } from './runtime/scopeHold.js';
export {
  type DescribeFilterOptions,
  describeFilter,
} from './filter/describe.js';
export { isBlankLeafValue, operatorsOf } from './filter/fieldKind.js';
export { type DateInstant, readInstant } from './filter/kinds/dateTime.js';
export { isPresenceOperator } from './filter/kinds/presence.js';
export { rootSearch, searchFieldOf, withRootSearch } from './filter/search.js';
export {
  countLeaves,
  isEmptyFilter,
  isFilterGroup,
  isFilterLeaf,
  isFilterNode,
  isSimpleTree,
} from './filter/tree.js';
export {
  type AbsoluteDateTimeValue,
  type DateTimeFilterValue,
  type PresetDateTimeValue,
  type RelativeDateTimeValue,
  isDateTimeFilterValue,
  isReferenceFilterValue,
} from './filter/values.js';
export { expressionFieldsOf, groupFieldsOf } from './model/analysis.js';
export { canonicalFieldPath } from './model/canonicalPath.js';
export { type ChartFamily, CHART_FAMILY, CHART_TYPES } from './model/chart.js';
export {
  DASHBOARD_FILTER_TYPES,
  DASHBOARD_GRID_COLUMNS,
  MAX_HEADING_LENGTH,
  MAX_MARKDOWN_LENGTH,
  MAX_PANEL_LINKS,
  boardWidth,
  filterTypeOf,
} from './model/dashboard.js';
export { isMaskedColumn, isWithheldField } from './model/fieldSensitivity.js';
export { currencyPathOf } from './model/fieldNumeric.js';
export { epochUnitOf, temporalOf } from './model/fieldTemporal.js';
export { CODE_REVISION } from './model/instance.js';
export { columnHidden, columnPinned } from './model/record.js';
export { isNamedError } from './model/storeError.js';
export { type TextWords, say } from './model/text.js';
export { validateKanban } from './record/kanban.js';
export { rowNameOf } from './record/path.js';
export {
  type ActionChoice,
  type ActionSplit,
  type ActionState,
  actionState,
  asksFirst,
  choiceOf,
  confirmOf,
  initialInput,
  offeredAt,
  refusalsByReason,
  runOne,
  splitFor,
} from './runtime/actions.js';
export { type SettledAction, settleAction } from './runtime/settleAction.js';
export { actionsOver } from './runtime/actionNeeds.js';
export { boardFindings } from './runtime/dashboard/panels.js';
export {
  definitionInForce,
  definitionOnceDescribed,
} from './runtime/definitionInForce.js';
export {
  type KernelContext,
  drawnResultIssues,
  validateDataConfig,
} from './runtime/execute.js';
export {
  type QueryFailureReporter,
  type QueryReadOperation,
} from './runtime/failure/failures.js';
export {
  LedgerFeed,
  type SettledWriteOutcome,
  callerStays,
  ledgerOf,
  sameCaller,
} from './runtime/ledgerFeed.js';
export {
  type InstanceAbilities,
  instanceAbilities,
} from './runtime/permissions.js';
export { type RecordSource } from './runtime/source.js';
export {
  scopeRefusal,
  withScopeFilter,
  withoutScopeModeWarning,
} from './runtime/scope.js';
export {
  type FileColumn,
  type PlainFile,
  type PlainReading,
  plainFile,
} from './runtime/viewFile.js';
export { parseCapabilities } from './runtime/viewStoreCapabilities.js';
