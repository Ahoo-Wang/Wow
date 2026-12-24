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
 * Public export list of `@ahoo-wang/wow-ai-tools/view` (re-exported via
 * `export *` from `../view.ts`): every value and type export is named
 * explicitly here so the published entry surface stays audited.
 */

import type { ToolProfile, WowTool } from '../core/contract.js';
import type { CreateViewEngineToolsOptions } from './types.js';
import { composeWowToolsWith, type ComposeWowToolsOptions } from './compose.js';
import { createCatalogDiscoverTool } from './catalog.js';
import { contentUrlRuleOf } from './contentUrls.js';
import { createDashboardControlTool } from './controlDashboard.js';
import { createViewExploreTool } from './exploreView.js';
import { createFormInspectTool } from './inspectForm.js';
import { createViewInspectTool } from './inspectView.js';
import { createFieldLookupValuesTool } from './lookupValues.js';
import { createViewManageTool } from './manageView.js';
import { createViewExportTool } from './exportView.js';
import { createFormPrefillTool } from './prefillForm.js';
import { createViewQueryTool } from './queryView.js';
import { createViewRunActionTool } from './runAction.js';
import { createFormSubmitTool } from './submitForm.js';
import {
  localizeViewEngineTools,
  resolveViewEngineToolLocale,
} from './titles.js';
import { DATA_IS_DATA } from './text.js';

/** The tools whose results carry records, labels or the application's text. */
const RETURNS_DATA: ReadonlySet<string> = new Set([
  'view_inspect',
  'view_query',
  'view_explore',
  'field_lookup_values',
  'catalog_discover',
  'dashboard_control',
  'form_inspect',
  'form_prefill',
  'form_submit',
  'view_run_action',
  'view_manage',
]);

/**
 * Builds the headless, framework-neutral `wow-view-engine` toolset for the
 * active {@link ViewToolRegistry}.
 *
 * Profiles control which tools are included by default:
 * - `'readonly'`: `catalog_discover`, `field_lookup_values`, `view_inspect`,
 *   `view_query`, and read-only `dashboard_control`.
 * - `'analyst'`: `readonly` + `view_explore` + draft-enabled `dashboard_control`
 *   (+ `view_manage` when `viewManagePolicy.enabled === true`).
 * - Every profile but `'readonly'` adds `view_export` when `onExportCsv` is
 *   set: a confirming tool that hands a view's rows to it only after the
 *   user approved what is exported. `view_explore`'s `export_csv` is a
 *   preview and never calls `onExportCsv`.
 * - `'operator'` (default): `readonly` + `view_explore` + `form_inspect` +
 *   `form_prefill` (+ `view_manage` / `form_submit` / `view_run_action` when
 *   their respective policies explicitly set `enabled: true`).
 * - `'full'`: all tools with draft dashboard editing enabled; mutation tools
 *   still require their corresponding policy `enabled: true` (fail-closed).
 * @experimental
 */
export function createViewEngineTools(
  options: CreateViewEngineToolsOptions,
): readonly WowTool[] {
  const profile: ToolProfile = options.profile ?? 'operator';
  const locale = resolveViewEngineToolLocale(
    options.locale,
    options.textWords,
    options.registry.getHostContext().textWords,
  );
  const allowDraftEdit =
    options.allowDashboardDraftEdit ??
    (profile === 'analyst' || profile === 'full');
  // Thrown here, when the tools are made, for an entry that is no origin.
  const contentUrls = contentUrlRuleOf(options.allowedContentOrigins);
  const allowSaveAsPersonal =
    profile !== 'readonly' &&
    options.viewManagePolicy?.enabled === true &&
    options.viewManagePolicy.allowSavePersonal !== false;

  const tools: WowTool[] = [
    createCatalogDiscoverTool({
      registry: options.registry,
      catalogProvider: options.catalogProvider,
      textWords: options.textWords,
      maxOutputBytes: options.maxOutputBytes,
    }),
    createFieldLookupValuesTool({
      registry: options.registry,
      textWords: options.textWords,
      maxOutputBytes: options.maxOutputBytes,
    }),
    createViewInspectTool({
      registry: options.registry,
      textWords: options.textWords,
      maxOutputBytes: options.maxOutputBytes,
      allowDashboardDraftEdit: allowDraftEdit,
    }),
    createViewQueryTool({
      registry: options.registry,
      textWords: options.textWords,
    }),
  ];

  if (profile !== 'readonly') {
    tools.push(
      createViewExploreTool({
        registry: options.registry,
        textWords: options.textWords,
        maxOutputBytes: options.maxOutputBytes,
        onExportCsv: options.onExportCsv,
        locale,
      }),
    );
    if (options.onExportCsv) {
      tools.push(
        createViewExportTool({
          registry: options.registry,
          onExportCsv: options.onExportCsv,
          locale,
          textWords: options.textWords,
        }),
      );
    }
  }

  tools.push(
    createDashboardControlTool({
      registry: options.registry,
      allowDraftEdit,
      allowSaveAsPersonal,
      textWords: options.textWords,
      contentUrls,
    }),
  );

  if (profile === 'operator' || profile === 'full') {
    tools.push(
      createFormInspectTool({
        registry: options.registry,
        maxOutputBytes: options.maxOutputBytes,
      }),
      createFormPrefillTool({
        registry: options.registry,
      }),
    );
  }

  if (profile !== 'readonly' && options.viewManagePolicy?.enabled === true) {
    tools.push(
      createViewManageTool({
        registry: options.registry,
        policy: options.viewManagePolicy,
        textWords: options.textWords,
        now: options.now,
        locale,
      }),
    );
  }

  if (
    (profile === 'operator' || profile === 'full') &&
    options.submitPolicy?.enabled === true
  ) {
    tools.push(
      createFormSubmitTool({
        registry: options.registry,
        policy: options.submitPolicy,
        now: options.now,
        locale,
        maxOutputBytes: options.maxOutputBytes,
      }),
    );
  }

  if (
    (profile === 'operator' || profile === 'full') &&
    options.actionPolicy?.enabled === true
  ) {
    tools.push(
      createViewRunActionTool({
        registry: options.registry,
        policy: options.actionPolicy,
        textWords: options.textWords,
        now: options.now,
        locale,
      }),
    );
  }

  return localizeViewEngineTools(
    tools.map(tool =>
      RETURNS_DATA.has(tool.name)
        ? { ...tool, description: tool.description + DATA_IS_DATA }
        : tool,
    ),
    locale,
    options.toolTitles,
  );
}

/**
 * Composes view-engine tools, Wow protocol client tools, and optional extra
 * tools with automatic shared `WowCatalogProvider` wiring, unified `locale`
 * propagation, optional `observer` telemetry, `wow_aggregate` `resolveLabels`
 * enrichment when both toolsets are present, and deterministic priority
 * deduplication (`viewEngine > wowClient > extraTools`).
 *
 * @experimental
 */
export function composeWowTools(
  options: ComposeWowToolsOptions,
): readonly WowTool[] {
  return composeWowToolsWith(options, createViewEngineTools);
}

export { createViewToolRegistry } from '../registry/registry.js';
export type {
  ComposeWowToolsOptions,
  WowToolObservation,
  WowToolObserver,
} from './compose.js';
export {
  type RedactSensitiveValuesOptions,
  isSensitiveFieldName,
  redactSensitiveValues,
} from './redact.js';
export {
  type ProjectViewOptions,
  type ProjectedAnalysisElement,
  type ProjectedAnalysisView,
  type ProjectedDashboardFilter,
  type ProjectedDashboardView,
  type ProjectedRecordView,
  type ProjectedViewSnapshot,
  type WithheldToken,
  isWithheldToken,
  projectAnalysisView,
  projectDashboardView,
  projectForAssistant,
  projectRecordView,
  withheldSafeError,
} from './projectedView.js';
export type { Withholds, WithholdsPath } from './withheldConditions.js';
export { computeStableFingerprint } from '../core/snapshots.js';

export type {
  AnalysisSurfaceBinding,
  CreateViewEngineToolsOptions,
  CreateViewToolRegistryOptions,
  DashboardSurfaceBinding,
  ExportCsvColumn,
  ExportCsvHandler,
  ExportCsvPayload,
  FormFieldConstraints,
  FormFieldDescriptor,
  FormFieldOption,
  FormFieldType,
  FormMode,
  FormOptionCandidate,
  FormOptionSearchResult,
  FormPrefillOptions,
  FormPrefillPatch,
  FormPrefillResult,
  FormRegistrationEntry,
  FormRiskLevel,
  FormSnapshot,
  FormSubmitPolicy,
  FormSubmitResult,
  FormToolHandle,
  HostDatasetList,
  HostDatasetSummary,
  RecordDetailBridge,
  RecordSurfaceBinding,
  RegistryResolveResult,
  SurfaceBindingBase,
  SurfaceKind,
  SurfaceRegistrationEntry,
  SurfaceResolveResult,
  SurfaceRole,
  SurfaceToolBinding,
  ToolHostContext,
  ViewActionPolicy,
  ViewManagePolicy,
  ViewToolRegistry,
  WorkbenchActionDescriptor,
  WorkbenchActionPlace,
  WorkbenchActionProvider,
  WorkbenchActionRunInput,
  WorkbenchActionRunResult,
  WorkbenchActionTone,
  WorkbenchBulkActionSummary,
  WorkbenchExploreBridge,
  WorkbenchSwitchResult,
} from './types.js';

export type {
  AnalysisInspectOutput,
  DashboardInspectOutput,
  RecordInspectOutput,
  RecordInspectPaging,
  ViewInspectBase,
  ViewInspectOutput,
  ViewInspectTargetSummary,
  ViewInspectViewEntry,
} from './inspectTypes.js';
