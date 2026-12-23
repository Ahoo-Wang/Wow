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
 * `@ahoo-wang/wow-ai-tools/view`: headless view-engine AI tools
 * ({@link createViewEngineTools}) and composed client + view toolset factory
 * ({@link composeWowTools}).
 *
 * Free of React and DOM imports so it can be lazy-loaded in browsers when an
 * assistant opens or run headlessly in Node.
 */
export {
  composeWowTools,
  computeStableFingerprint,
  createViewEngineTools,
  createViewToolRegistry,
  isSensitiveFieldName,
  isWithheldToken,
  projectAnalysisView,
  projectDashboardView,
  projectForAssistant,
  projectRecordView,
  redactSensitiveValues,
  withheldSafeError,
  type AnalysisInspectOutput,
  type AnalysisSurfaceBinding,
  type ComposeWowToolsOptions,
  type CreateViewEngineToolsOptions,
  type CreateViewToolRegistryOptions,
  type DashboardInspectOutput,
  type DashboardSurfaceBinding,
  type ExportCsvColumn,
  type ExportCsvHandler,
  type ExportCsvPayload,
  type FormFieldConstraints,
  type FormFieldDescriptor,
  type FormFieldOption,
  type FormFieldType,
  type FormMode,
  type FormOptionCandidate,
  type FormOptionSearchResult,
  type FormPrefillOptions,
  type FormPrefillPatch,
  type FormPrefillResult,
  type FormRegistrationEntry,
  type FormRiskLevel,
  type FormSnapshot,
  type FormSubmitPolicy,
  type FormSubmitResult,
  type FormToolHandle,
  type HostDatasetList,
  type HostDatasetSummary,
  type ProjectViewOptions,
  type ProjectedAnalysisElement,
  type ProjectedAnalysisView,
  type ProjectedDashboardFilter,
  type ProjectedDashboardView,
  type ProjectedRecordView,
  type ProjectedViewSnapshot,
  type RecordDetailBridge,
  type RecordInspectOutput,
  type RecordInspectPaging,
  type RecordSurfaceBinding,
  type RedactSensitiveValuesOptions,
  type RegistryResolveResult,
  type SurfaceBindingBase,
  type SurfaceKind,
  type SurfaceRegistrationEntry,
  type SurfaceResolveResult,
  type SurfaceRole,
  type SurfaceToolBinding,
  type ToolHostContext,
  type ViewActionPolicy,
  type ViewInspectBase,
  type ViewInspectOutput,
  type ViewInspectTargetSummary,
  type ViewInspectViewEntry,
  type ViewManagePolicy,
  type ViewToolRegistry,
  type WithheldToken,
  type Withholds,
  type WithholdsPath,
  type WorkbenchActionDescriptor,
  type WorkbenchActionPlace,
  type WorkbenchActionProvider,
  type WorkbenchActionRunInput,
  type WorkbenchActionRunResult,
  type WorkbenchActionTone,
  type WorkbenchBulkActionSummary,
  type WorkbenchExploreBridge,
  type WorkbenchSwitchResult,
  type WowToolObservation,
  type WowToolObserver,
} from './view/index.js';
