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
 * The `/ui/dashboard` entry: `DashboardWorkbench`, `EmbeddedDashboard`,
 * `DashboardGrid`, content panels, and dashboard authoring extensions.
 */
export {
  DashboardWorkbench,
  type DashboardWorkbenchProps,
} from './DashboardWorkbench.js';
export {
  EmbeddedDashboard,
  type EmbeddedDashboardProps,
} from './EmbeddedDashboard.js';
export {
  DashboardGrid,
  type DashboardGridProps,
} from './dashboard/DashboardGrid.js';
export { type PanelHeadingLevel } from './dashboard/DashboardPanelCard.js';
export {
  HeadingPanel,
  type HeadingPanelProps,
  ImagePanel,
  type ImagePanelProps,
  LinksPanel,
  type LinksPanelProps,
  MarkdownPanel,
  type MarkdownPanelProps,
} from './dashboard/DashboardPanels.js';
export {
  type DashboardEditExtensions,
  DashboardEditExtensionsContext,
  type NewPanelSpot,
} from './dashboard/extensions.js';
export {
  type DashboardExtensionsOptions,
  useDashboardExtensions,
} from './dashboard/building.js';
export type {
  DashboardFilterModes,
  DashboardFilterMode,
} from './dashboard/filterModes.js';
export {
  ViewSurface,
  type ViewSurfaceProps,
  type ColorMode,
  useSurfaceDisplay,
} from './kit/ViewSurface.js';
export { en } from './messages/en.js';
export { zhCN } from './messages/zh-CN.js';
export {
  MessagesProvider,
  type MessagesProviderProps,
} from './kit/MessagesProvider.js';
