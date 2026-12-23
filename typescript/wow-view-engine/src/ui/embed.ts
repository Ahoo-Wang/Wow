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
 * The `/ui/embed` entry: L1 direct-embed dataset widgets (`QuickAnalysis`,
 * `QuickTable`), `EmbeddedView`, charts, tables, cards, filters, and surface
 * primitives — with zero dashboard grid (`react-grid-layout`) or drag-and-drop
 * (`@dnd-kit`) dependency.
 *
 * Pair with `@ahoo-wang/wow-view-engine/embed.css` (or `styles.css`).
 */
export {
  QuickAnalysis,
  type QuickAnalysisProps,
  type QuickDatasetProps,
} from './QuickAnalysis.js';
export { QuickTable, type QuickTableProps } from './QuickTable.js';
export { scopeEquals, type QuickScopeFilter } from './embed/scopeFilter.js';
export type { QuickDatasetTarget } from './embed/useQuickDataset.js';
export { EmbeddedView, type EmbeddedViewProps } from './EmbeddedView.js';
export type {
  EmbedBaseProps,
  EmbedInteraction,
  EmbedSize,
} from './embed/options.js';
export {
  AnalysisChart,
  type AnalysisChartProps,
} from './analysis/AnalysisChart.js';
export {
  AnalysisTable,
  type AnalysisTableProps,
} from './analysis/AnalysisTable.js';
export {
  registerChartMap,
  type ChartMapGeoJson,
  type ChartMapSource,
} from './charts/maps.js';
export {
  type RecordCell,
  RecordTable,
  type RecordTableProps,
} from './record/RecordTable.js';
export { RecordCards, type RecordCardsProps } from './record/RecordCards.js';
export {
  RecordPagination,
  type RecordPaginationProps,
  type RecordPaginationTable,
} from './record/RecordPagination.js';
export { RowActions, type RowActionsProps } from './record/RowActions.js';
export { FilterPanel, type FilterPanelProps } from './filter/FilterPanel.js';
export { AppliedBar, type AppliedBarProps } from './filter/AppliedBar.js';
export { StatusStrip, type StatusStripProps } from './kit/StatusStrip.js';
export { type AlertTone } from './kit/alerts.js';
export type { HostColorMode } from './colorMode.js';
export {
  ViewSurface,
  type ViewSurfaceProps,
  type ColorMode,
  useSurfaceDisplay,
} from './kit/ViewSurface.js';
export { type ViewExpansion, useViewExpansion } from './kit/ViewExpansion.js';
export { cellValue, type CellSurface } from './record/cells.js';
export { cellText } from './kit/display.js';
export {
  displayValue,
  type DisplayContext,
  type DisplayField,
  type ElementField,
  type ElementTitleField,
} from '../runtime/reading/display.js';
export {
  type MessageKey,
  type MessageOverrides,
  type ViewMessages,
  formatIssue,
  formatMessage,
} from './kit/messages.js';
export { en } from './messages/en.js';
export { zhCN } from './messages/zh-CN.js';
export {
  type MessageFormatters,
  MessagesProvider,
  type MessagesProviderProps,
  type Say,
  useSay,
  useViewMessages,
} from './kit/MessagesProvider.js';
export {
  BUILTIN_PRESETS,
  type BuiltinPreset,
  type ViewDensity,
  type ViewPreset,
} from './kit/presets.js';
export type { FveToken, TokenName } from './theme/tokens.js';
export type { RecordDetailOptions } from './workbench/RecordParts.js';
export {
  type ExportOffer,
  type ExportWindowOptions,
} from './kit/ExportDialog.js';
export type { ExportedFile } from './record/exportOffer.js';
export type { EmptyWayOut } from './record/emptyWayOut.js';
export type { HeaderSorting } from './analysis/headerSort.js';
export type { OnPick } from './charts/family.js';
export type { ReleasedPins } from './record/pinCap.js';
export type { SelectionContext } from './record/SelectionBar.js';
export type { PickAnchor } from './kit/anchor.js';
export {
  type RenderBoundaryName,
  type RenderFailure,
  type RenderFailureHandler,
} from './kit/RenderBoundary.js';
