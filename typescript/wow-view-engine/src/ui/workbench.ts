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
 * The `/ui/workbench` entry: `ViewHost`, `createWowViewApp`, `DataWorkbench`,
 * `DatasetWorkbench`, `ViewManager`, `bind`, `bindEntity`, `datasetBindings`,
 * and workbench header/toolbar/save primitives.
 */
export {
  ViewHost,
  type ViewHostProps,
  type ViewTokenSource,
} from './ViewHost.js';
export type {
  HostCellRenderers,
  ViewHostHeight,
} from './workbench/ViewEngineProvider.js';
export {
  createWowViewApp,
  type WowViewApp,
  type WowViewAppDatasetsOptions,
  type WowViewAppOptions,
  type WowViewAppReady,
  type WowViewAppStoreOption,
  type WowViewStoreTier,
} from './workbench/viewApp.js';
export {
  bind,
  type ViewBinding,
  type ViewBindingOptions,
} from './workbench/bindings.js';
export {
  bindEntity,
  type EntityBinding,
  type EntityBindingOptions,
  type EntityChipContext,
} from './workbench/entityBindings.js';
export {
  type DatasetBindingOptions,
  datasetBindings,
} from './datasetBindings.js';
export {
  type DataViewKind,
  DataWorkbench,
  type DataWorkbenchProps,
  type EditorFoldTarget,
  type EditorOpenChangeDetail,
} from './DataWorkbench.js';
export { DatasetPlaza, type DatasetPlazaProps } from './DatasetPlaza.js';
export {
  DatasetWorkbench,
  type DatasetWorkbenchDefaultView,
  type DatasetWorkbenchProps,
} from './DatasetWorkbench.js';
export { ViewManager, type ViewManagerProps } from './manage/ViewManager.js';
export {
  ViewHeader,
  type ViewHeaderProps,
  type ViewHeaderState,
  type HeadingLevel,
} from './workbench/ViewHeader.js';
export { EditorBand, type EditorBandProps } from './workbench/EditorBand.js';
export {
  ResultToolbar,
  type ResultToolbarProps,
} from './workbench/ResultToolbar.js';
export { SaveActions, type SaveActionsProps } from './workbench/SaveActions.js';
export { LeaveDialog, type LeaveDialogProps } from './workbench/LeaveGuard.js';
export { RecordKanban, type RecordKanbanProps } from './record/RecordKanban.js';
export { type KanbanMove } from './record/kanbanDrag.js';
export {
  type ColorModeControl,
  type HostColorMode,
  useColorMode,
} from './colorMode.js';
export {
  useViewNavigation,
  type ViewNavigationItem,
  type ViewNavigationView,
} from './viewNavigation.js';
export type { WorkbenchFeatures } from './kit/features.js';
export { type WorkbenchLandmark } from './workbench/WorkbenchShell.js';
export {
  type RecordDetailOptions,
  type RecordViewOptions,
} from './workbench/RecordParts.js';
export { type ViewWriteCallbacks } from './workbench/WriteOutcome.js';
export type {
  RoutedTarget,
  ViewDestination,
  ViewEphemeralState,
  ViewLocation,
  ViewRoute,
  ViewRouteState,
  ViewRouter,
} from '../runtime/routes.js';
export {
  ViewSurface,
  type ViewSurfaceProps,
  type ColorMode,
  useSurfaceDisplay,
} from './kit/ViewSurface.js';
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
