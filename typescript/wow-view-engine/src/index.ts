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
 * Root entry of `@ahoo-wang/wow-view-engine`.
 *
 * The headless layers, in the order `docs/design/` fixes: `model`, `filter`,
 * `record` / `analysis` / `dashboard`, `runtime`, `store`. React lives in
 * the `/react` and `/ui` entries of its own. Dependency rules between the
 * layers are enforced by `test/architecture.test.ts`.
 *
 * Every public name is written here by name, grouped by the file that
 * declares it, and no entry re-exports a whole module (D64): an `export` a
 * file writes for its neighbours stays inside the package until a line
 * here makes it a promise.
 */
// model — the definition and config types, and their constants.
export {
  type AnalysisColumn,
  type DateDiffUnitName,
  type AggregationDatePartName,
  type AggregationDateUnitName,
  type AnalysisDerivedExpression,
  type AnalysisElement,
  type AnalysisExpression,
  type AggregationExpressionOperatorName,
  type AggregationFunctionName,
  type AnalysisGroup,
  type AggregationGroupTypeName,
  type AnalysisHavingExpression,
  type AnalysisLayout,
  type AnalysisMetric,
  type AnalysisNamed,
  type AnalysisSort,
  type AnalysisTableSpec,
  type AnalysisTop,
  type AnalysisViewConfig,
  type DerivedFormat,
} from './model/analysis.js';
export {
  type AxisSpec,
  type CartesianMissing,
  type CartesianSeries,
  type CartesianSpec,
  type DerivedKind,
  type DerivedSeries,
  type ReferenceBand,
  type ReferenceLine,
  type ReferenceStatistic,
} from './model/cartesian.js';
export {
  type BoxplotSpec,
  type CalendarSpec,
  type CandlestickSpec,
  type ChartSpec,
  type ChartType,
  type FunnelSpec,
  type FunnelStages,
  type GaugeSpec,
  type HeatmapSpec,
  type HierarchySpec,
  type MapSpec,
  type MetricAgainst,
  type MetricCardSpec,
  type MetricHeadline,
  type MetricTrend,
  type ParallelSpec,
  type PieSpec,
  type RadarSpec,
  type SankeySpec,
  type ScatterSpec,
  type ThemeRiverSpec,
  type TreemapSpec,
  type ValueFormat,
  type WaterfallSpec,
} from './model/chart.js';
export {
  type DataViewConfig,
  type DataViewConfigBase,
  type RefreshConfig,
  type ViewConfig,
  type ViewConfigBase,
  type ViewKind,
} from './model/config.js';
export type { CurrencyReading } from './model/currency.js';
export {
  type DashboardValueSource,
  type DashboardContentPanel,
  type DashboardField,
  type DashboardFilterType,
  type DashboardFilters,
  type DashboardLink,
  type DashboardPanel,
  type DashboardPanelBase,
  type DashboardTab,
  type DashboardTimeGrouping,
  type DashboardViewConfig,
  type DashboardViewPanel,
  type DashboardWidth,
  type OwnedView,
  type PanelBinding,
  type PanelClick,
  type PanelLayout,
  type PanelPresentation,
  type DashboardViewPanelBase,
} from './model/dashboard.js';
export {
  type AggregationFieldCapability,
  type AnalysisCapability,
  type AnalysisElementCapability,
  type AnalysisLimits,
  type AnalysisSpec,
  type WindowFunctionName,
  type DashboardDefinition,
  type DataViewDefinition,
  type DefinitionDescribed,
  type DefinitionNarrowing,
  type FieldAnalysisSpec,
  type FieldGroupDefinition,
  type OpenCapabilities,
  type RecordCapability,
  type SystemView,
  type ViewDefinition,
  isSystemInstanceId,
  systemInstanceId,
} from './model/definition.js';
export {
  type BuiltinFieldKindId,
  type FieldCellId,
  type FieldDefinition,
  type FieldDuration,
  type FieldKindId,
  type FieldOption,
  type FieldReference,
  type FieldSensitivity,
  type FieldTone,
  type MetadataFieldKindId,
  type SearchModeName,
  type StringComparisonName,
  type SummaryFunction,
} from './model/field.js';
export {
  type DecimalNumeric,
  type FieldNumeric,
  type FixedMoneyNumeric,
  type NumberFormat,
  type RowMoneyNumeric,
} from './model/fieldNumeric.js';
export {
  TEMPORAL_FIELD_KIND_IDS,
  type DateTemporal,
  type EpochTemporal,
  type EpochTimeUnit,
  type FieldTemporal,
  type TimePrecision,
} from './model/fieldTemporal.js';
export {
  type FilterGroup,
  type FilterGroupOperator,
  type FilterLeaf,
  type FilterMode,
  type FilterNode,
  type FilterOperatorName,
  type FilterTree,
  type FilterValue,
} from './model/filter.js';
export {
  MAX_VIEW_CONFIG_BYTES,
  MAX_VIEW_TITLE_LENGTH,
  type ViewAudience,
  type ViewInstance,
  type ViewInstanceSummary,
  type ViewPreferences,
  type ViewScope,
} from './model/instance.js';
export type { Issue, IssuePath, IssueSeverity } from './model/issue.js';
export type { JsonValue, LiteralEnums } from './model/json.js';
export { DEFAULT_RUNTIME_LIMITS, type RuntimeLimits } from './model/limits.js';
export {
  type RecordPagingMode,
  type RecordCardSpec,
  type RecordColumn,
  type RecordData,
  type RecordKanbanSpec,
  type RecordKey,
  type RecordLayout,
  type RecordPageTarget,
  type RecordSort,
  type RecordSummary,
  type RecordTableSpec,
  type RecordViewConfig,
  type SortDirectionName,
} from './model/record.js';
export {
  type ConflictingState,
  VIEW_STORE_ERROR_CODES,
  ViewStoreError,
  type ViewStoreErrorCode,
  isViewStoreError,
} from './model/storeError.js';
export {
  type Text,
  type TextResolver,
  text,
  textKeyOf,
  withText,
} from './model/text.js';
// filter — the filter kernel and the `FieldKind` registry.
export { type FilterCompileContext, compileFilter } from './filter/compile.js';
export {
  type FieldKindDescription,
  type FilterSummaryItem,
  type FilterSummaryRelation,
  type FilterSummaryValue,
} from './filter/describe.js';
export {
  EDITOR_INPUTS,
  type EditorDescriptor,
  type EditorInput,
  type FieldKind,
  type FieldKindBlankContext,
  type FieldKindCompileContext,
  type FieldKindDescribeContext,
  type FieldKindRegistry,
  type FieldKindValidateContext,
  type NestedTree,
  createFieldKindRegistry,
  issue,
  withFieldKinds,
} from './filter/fieldKind.js';
export {
  BUILTIN_FIELD_KINDS,
  builtinFieldKindRegistry,
} from './filter/kinds/index.js';
export { type FilterPath } from './filter/tree.js';
export {
  type ValidateFilterOptions,
  validateFilter,
} from './filter/validate.js';
export {
  type DateTimePreset,
  type ComparisonOperatorName,
  type ReferenceFilterValue,
  type ReferenceItem,
  type RelativeDateDirection,
  type RelativeDateUnit,
} from './filter/values.js';
// record — the record kernel.
export { compileRecord, type CompileRecordOptions } from './record/compile.js';
export { defaultRecordConfig } from './record/defaults.js';
export {
  type CsvOptions,
  type ExportColumn,
  type ExportFormat,
  serializeCsv,
} from './record/export.js';
export {
  type CursorPaging,
  type PagedPaging,
  type RecordPaging,
} from './record/paging.js';
export {
  type ColumnEdge,
  type ElementTitleView,
  type RecordCardField,
  type RecordCardView,
  type RecordColumnView,
  type RecordLaneView,
  type RecordRow,
  type RecordProjection,
  projectRecord,
  type ProjectRecordOptions,
} from './record/project.js';
export { type SummaryCell, type SummaryRow } from './record/summaries.js';
export {
  type ValidateRecordOptions,
  validateRecord,
} from './record/validate.js';
// analysis — the analysis kernel.
export {
  type ValueCandidate,
  type ValueCandidates,
} from './analysis/candidates.js';
export {
  type ChartData,
  type HeatmapData,
  type PieData,
  type PieSlice,
  type ScatterData,
  type ShapeContext,
} from './analysis/chart.js';
export {
  type MetricCardData,
  type MetricPeriod,
} from './analysis/metricCard.js';
export type { WaterfallData, WaterfallStep } from './analysis/waterfall.js';
export type { TreemapData, TreemapTile } from './analysis/treemap.js';
export type { BoxplotBox, BoxplotData } from './analysis/boxplot.js';
export type { Candle, CandlestickData } from './analysis/candlestick.js';
export type { GaugeData } from './analysis/gauge.js';
export type { MapData, MapRegion } from './analysis/map.js';
export type {
  CalendarData,
  CalendarDay,
  RiverStream,
  ThemeRiverData,
} from './analysis/timeCharts.js';
export type {
  HierarchyData,
  HierarchyNode,
  SankeyData,
  SankeyLink,
  SankeyNode,
} from './analysis/hierarchy.js';
export type {
  ChartProfile,
  ParallelData,
  RadarData,
} from './analysis/profiles.js';
export type { CartesianData } from './analysis/cartesian.js';
export type {
  CartesianGap,
  DerivedGap,
  DerivedLine,
} from './analysis/derived.js';
export type { PlacedLine, SeriesExtremes } from './analysis/references.js';
export type { FunnelData, FunnelStage } from './analysis/funnel.js';
export { type ChartUnfit } from './analysis/chartFamilies.js';
export { type Picked } from './analysis/chartOptions.js';
export {
  compileAnalysis,
  type CompileAnalysisOptions,
} from './analysis/compile.js';
export { defaultAnalysisConfig } from './analysis/defaults.js';
export { type AnalysisLimitBounds } from './analysis/limitBounds.js';
export { type ChartFit } from './analysis/fitCharts.js';
export { type Dropped } from './analysis/expand.js';
export { type HavingOperator, type HavingRow } from './analysis/having.js';
export { type MetricCondition } from './analysis/metricCondition.js';
export { type MetricFunction } from './analysis/metricFormat.js';
export {
  type AnalysisProjection,
  projectAnalysis,
  type ProjectAnalysisOptions,
} from './analysis/project.js';
export {
  type AnalysisColumnView,
  type ColumnCurrency,
} from './analysis/columns.js';
export {
  type ValidateAnalysisOptions,
  validateAnalysis,
} from './analysis/validate.js';
export {
  crossDatasetDrillConditions,
  type CrossDatasetDrillMatch,
  type CrossDatasetDrillResult,
  type DrillContext,
} from './analysis/drill.js';
// dashboard — the dashboard kernel.
export { emptyDashboardConfig } from './dashboard/defaults.js';
export {
  type NewContentPanel,
  type NewPanel,
  type NewPanelPlacement,
  type NewViewPanel,
} from './dashboard/edit.js';
export { type NewFilter } from './dashboard/filterEdit.js';
export { type PanelSize, type SizedPanel, inRows } from './dashboard/layout.js';
export {
  type PanelDefinition,
  type PanelReference,
  type PanelReferences,
  type ValidateDashboardOptions,
  validateDashboard,
} from './dashboard/validate.js';
export { type FilterReach, sameEntityReference } from './dashboard/wiring.js';
// runtime — the engine, the runtime contracts and the types their
// signatures name; never a part the runtime is built from.
export { ViewEngine } from './runtime/viewEngine.js';
export type {
  ViewEngineOptions,
  ViewResource,
  ViewListing,
} from './runtime/viewEngineOptions.js';
export type { ConflictChoice, WriteTarget } from './runtime/writeLedger.js';
export {
  type ValidateDefinitionOptions,
  validateDefinition,
} from './runtime/validateDefinition.js';
export {
  type DefineViewOptions,
  defineView,
} from './runtime/define/defineView.js';
export {
  type DefineDatasetSpec,
  defineDataset,
} from './runtime/define/defineDataset.js';
export {
  type SynthesizeDatasetViewsOptions,
  synthesizeDefaultDatasetViews,
} from './runtime/define/defaultDatasetViews.js';
export {
  type EnumLabelExtractor,
  type EnumOptionsFromDescriptorOptions,
  enumOptionsFromDescriptor,
} from './runtime/define/enumOptions.js';
export {
  type DatasetActionsSender,
  type DatasetActionsSourceLike,
  type DatasetCommandInput,
  type DatasetEntityActionGroup,
  type DatasetReferenceActions,
  type DatasetReferenceActionsOptions,
  type DatasetReferenceActionsResult,
  type DatasetReferenceCommand,
  type DatasetReferenceField,
  type EntityActionsOverride,
  datasetReferenceActions,
} from './runtime/datasetActions.js';
export {
  type CachedDatasetEntry,
  invalidateDatasetDirectoryCache,
  listDatasetsCached,
  resolveDatasetEntry,
} from './runtime/datasetCatalogCache.js';
export {
  type CapabilityAwareViewStore,
  type HttpFetcherLike,
  type HttpResponseLike,
  type ViewRolePreset,
  type ViewStoreCapabilitiesSnapshot,
  permissionsForRolePreset,
  probeRemoteViewStoreCapabilities,
  viewPermissionsFromCapabilities,
} from './runtime/viewStoreCapabilities.js';
export {
  type DatasetCatalog,
  type DatasetDuplicate,
  type DatasetDirectoryEntry,
  type DatasetOverrides,
  type DatasetRefresh,
  type DatasetRegistrar,
  type DatasetResource,
  DatasetResources,
  type DatasetResourcesOptions,
  type DatasetWordingEditor,
  type DatasetWordingStore,
  type StoredDatasetWording,
} from './runtime/datasetResources.js';
export type {
  DefineViewSpec,
  FieldSpec,
  OptionSpec,
} from './runtime/define/spec.js';
export {
  type AnalysisViewRuntime,
  type AnyViewRuntime,
  type CreateInput,
  type DefinitionFor,
  type OpenOptions,
  type QueryStatus,
  type RecordViewRuntime,
  type RuntimeFor,
  type ViewQueryState,
  type ViewResult,
  type ViewRuntime,
  type ViewRuntimeState,
  type SaveAsInput,
  hasAsked,
  hasResult,
} from './runtime/viewRuntimeTypes.js';
export { isRecordRuntime } from './runtime/recordRuntime.js';
export type {
  RoutedTarget,
  ViewDestination,
  ViewEphemeralState,
  ViewLocation,
  ViewRoute,
  ViewRouteOf,
  ViewRouteState,
  ViewRouter,
} from './runtime/routes.js';
export {
  type ActionConfirm,
  type ActionContext,
  type ActionFieldOptionsResolver,
  type ActionForm,
  type ActionFormField,
  type ActionFormOptionsContext,
  type ActionInput,
  type ActionPlace,
  type ActionTone,
  type Availability,
  type RecordAction,
  type RecordActions,
  type RefusalGroup,
  actions,
  ActionInputError,
  isActionInputError,
  type ActionRefusal,
  type ActionRow,
} from './runtime/actions.js';
export {
  ExportCancelledError,
  type ExportRowsOptions,
  type ExportedRows,
  isExportCancelledError,
} from './runtime/exportRows.js';
export type { ValueCandidateSource } from './runtime/valueCandidates.js';
export type {
  DashboardRuntime,
  DashboardRuntimeState,
  HeldFilters,
} from './runtime/dashboard/contract.js';
export type { DashboardPanelState } from './runtime/dashboard/panels.js';
export type {
  DashboardEditing,
  DashboardFilterEditing,
} from './runtime/dashboard/editing.js';
export type {
  EditCommand,
  EditHistoryState,
  EditStep,
} from './runtime/dashboard/history.js';
export type { PanelGrouping } from './runtime/dashboard/grouping.js';
export type {
  CrossFilterOutcome,
  DestinationDashboard,
  PressDestination,
} from './runtime/dashboard/press.js';
export type {
  DashboardOrigin,
  DashboardTarget,
  GroupNaming,
  HandOver,
  SavedViewTarget,
  UnsavedViewTarget,
  ViewHandOver,
  ViewNavigation,
} from './runtime/navigation.js';
export {
  ViewCommandError,
  ViewWriteError,
  type WriteAction,
  type WriteHandle,
  type WritePayload,
  type WriteState,
  isViewCommandError,
  isViewWriteError,
} from './runtime/write.js';
export type {
  ViewChange,
  ViewChangeKind,
  ViewChangeListener,
} from './runtime/viewChanges.js';
export {
  type RuntimeEnvironment,
  type ViewErrorEvent,
  type ViewErrorKind,
  type ChartStage,
  type ExportOperation,
  type QueryOperation,
  type StoreOperation,
  type ViewErrorContexts,
  type ViewErrorPlace,
  type VisibilitySource,
  defaultRuntimeEnvironment,
} from './runtime/environment.js';
export type {
  OptionSource,
  ProjectedAnalysis,
  ProjectedBase,
  ProjectedRecord,
  ProjectedView,
  SourceOptions,
  ViewSource,
} from './runtime/source.js';
export {
  type LocalSourceOptions,
  type LocalViewSource,
  type SnapshotSourceOptions,
  type SourceScope,
  localSource,
  scopedSource,
  snapshotSource,
} from './runtime/sources.js';
export {
  ReferenceLabelTimeoutError,
  isReferenceLabelTimeoutError,
  type ReferenceId,
  type ReferenceLabel,
  type ReferenceLabelReader,
} from './runtime/referenceLabels.js';
// store — the `ViewStore` port, the in-memory one and its local snapshot.
export {
  type EphemeralViewStoreOptions,
  ephemeralViewStore,
} from './store/ephemeralViewStore.js';
export {
  type LocalViewStore,
  type LocalViewStoreOptions,
  type ViewBundleImportOptions,
  type ViewBundleImportResult,
  localViewStore,
} from './store/localViewStore.js';
export {
  type LocalStorageSnapshotOptions,
  localStorageSnapshot,
} from './store/localStorageSnapshot.js';
export {
  type MemorySnapshot,
  type MemoryState,
  MemoryViewStore,
  type MemoryViewStoreOptions,
} from './store/MemoryViewStore.js';
export {
  type InstancePermissions,
  type ReadOptions,
  type ViewListOptions,
  type ViewListPage,
  type ViewPermissions,
  type ViewStore,
  type WriteOptions,
  emptyPreferences,
} from './store/ViewStore.js';
export type { DefinitionLookup } from './dashboard/declared.js';
export type { MetricMove, MetricMoveStop } from './analysis/metricOrder.js';
