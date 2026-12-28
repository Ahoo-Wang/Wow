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
 * The `/react/surface-host` entry: zero-engine React contexts and hooks for
 * host shells and extensions (`@ahoo-wang/wow-ai-tools/registry`, command
 * palettes, devtools) that observe mounted view surfaces without pulling in
 * the view-engine runtime.
 */
export {
  type MountedAnalysisSurface,
  type MountedDashboardSurface,
  type MountedRecordSurface,
  type MountedSurfaceBase,
  type MountedViewSurface,
  type SurfaceDetailBridge,
  type SurfaceExploreBridge,
  type SurfaceHostContextData,
  type SurfaceHostDatasetList,
  type SurfaceHostDatasetSummary,
  type SurfaceHostRole,
  SurfaceScope,
  type SurfaceScopeProps,
  type SurfaceSwitchResult,
  useRegisterMountedActionController,
  useRegisterMountedSurface,
  useSurfaceHost,
  type ViewSurfaceHost,
  ViewSurfaceHostContext,
} from './surfaceHost.js';
