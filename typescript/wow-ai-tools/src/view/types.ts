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

import type { RecordActionsController } from '@ahoo-wang/wow-view-engine/react';
import type {
  CommandFormOpener,
  ToolConfirmDecision,
  ToolJsonValue,
  ToolProfile,
  WowCatalogProvider,
  WowTool,
} from '../core/contract.js';
import type {
  AnalysisViewConfig,
  FilterNode,
  RecordData,
  RecordKey,
  RecordViewConfig,
  ViewInstanceSummary,
} from '@ahoo-wang/wow-view-engine';
import type {
  AnalysisViewRuntime,
  DashboardRuntime,
  RecordViewRuntime,
  ViewEngine,
  ViewNavigation,
} from '@ahoo-wang/wow-view-engine';
import type { RecordActions } from '@ahoo-wang/wow-view-engine';
import type { ViewRouter } from '@ahoo-wang/wow-view-engine';

/** Polymorphic view surface kind tracked by {@link ViewToolRegistry}. */
export type SurfaceKind = 'record' | 'analysis' | 'dashboard';

/** Role priority of a mounted surface: `modal > workbench > embed`. */
export type SurfaceRole = 'workbench' | 'embed' | 'modal';

/** Location where a workbench action is offered. */
export type WorkbenchActionPlace = 'global' | 'bulk' | 'row' | 'detail';

/** Visual severity tone of a workbench action. */
export type WorkbenchActionTone = 'default' | 'danger';

/** Bulk selection eligibility summary attached to a bulk action descriptor. */
export interface WorkbenchBulkActionSummary {
  /** Number of rows currently selected. */
  readonly selectedCount: number;
  /** Number of selected rows eligible to run the action. */
  readonly ableCount: number;
  /** Number of selected rows refused by the action rules. */
  readonly refusedCount: number;
  /** Most frequent refusal reasons across the refused rows. */
  readonly topRefusalReasons: readonly {
    readonly reason: string;
    readonly count: number;
  }[];
}

/** Normalized descriptor of a record surface action, including its disabled reason. */
export interface WorkbenchActionDescriptor {
  /** Stable identifier of the action. */
  readonly id: string;
  /** Human-readable action label. */
  readonly label: string;
  /** Placement where this action is offered. */
  readonly place: WorkbenchActionPlace;
  /** Visual tone indicating whether the action is destructive (`'danger'`). */
  readonly tone: WorkbenchActionTone;
  /** Whether the action is emphasized as primary. */
  readonly primary?: boolean;
  /** Whether the action can currently execute. */
  readonly available: boolean;
  /** Human-readable business reason when `available` is `false`; otherwise `null`. */
  readonly disabledReason: string | null;
  /** Whether invoking the action asks for confirmation before running. */
  readonly asksFirst: boolean;
  /** Whether invoking the action opens a form for additional input. */
  readonly hasForm: boolean;
  /** Kanban lane field modified when this action performs a lane move. */
  readonly movesField?: string;
  /** Optional bulk availability breakdown when `place === 'bulk'`. */
  readonly bulkSummary?: WorkbenchBulkActionSummary;
  /**
   * For an action that is a choice (its form is one field of options): the
   * field and the options it runs with, one of which `view_run_action`
   * takes as `choice`.
   */
  readonly choice?: {
    readonly field: string;
    readonly options: readonly {
      readonly value: string | number;
      readonly label: string;
    }[];
  };
}

/** Input passed to {@link WorkbenchActionProvider.runAction}. */
export interface WorkbenchActionRunInput {
  /** Target action identifier. */
  readonly actionId: string;
  /** Placement from which the action is invoked. */
  readonly place: WorkbenchActionPlace;
  /** Target row keys for row, detail, or bulk actions. */
  readonly rowKeys?: readonly RecordKey[];
  /** Target lane value when executing a kanban move action. */
  readonly moveToLane?: string;
  /** Abort signal cancelled on timeout or user abort. */
  readonly signal: AbortSignal;
}

/** Outcome returned by {@link WorkbenchActionProvider.runAction}. */
export type WorkbenchActionRunResult =
  | {
      readonly ok: true;
      readonly kind: 'completed';
      readonly message?: string;
      readonly succeededKeys?: readonly RecordKey[];
      readonly failed?: readonly {
        readonly key: RecordKey;
        readonly reason: string;
      }[];
    }
  | {
      readonly ok: true;
      readonly kind: 'opened_form';
      readonly formId: string;
      readonly title: string;
      readonly message?: string;
    }
  | {
      readonly ok: false;
      readonly code: 'not_found' | 'disabled' | 'refused' | 'failed';
      readonly message: string;
    };

/** Host-provided action adapter exposing custom and declared actions on a record surface. */
export interface WorkbenchActionProvider {
  /** Lists global toolbar actions available on the view. */
  listGlobalActions?(): readonly WorkbenchActionDescriptor[];
  /** Lists bulk actions evaluated for `selectedKeys`. */
  listBulkActions?(
    selectedKeys: readonly RecordKey[],
  ): readonly WorkbenchActionDescriptor[];
  /** Lists row-level actions evaluated for one record. */
  listRowActions?(
    row: RecordData,
    rowKey: RecordKey,
  ): readonly WorkbenchActionDescriptor[];
  /** Executes a custom or declared action. */
  runAction?(input: WorkbenchActionRunInput): Promise<WorkbenchActionRunResult>;
}

/** Result of switching the active view inside a workbench. */
export type WorkbenchSwitchResult =
  | { readonly ok: true; readonly instanceId: string; readonly title: string }
  | {
      readonly ok: false;
      readonly blockedBy:
        'dirty' | 'unknown_write' | 'not_found' | 'unsupported';
      readonly message: string;
    };

/** Bridge to a record surface's slide-over detail drawer. */
export interface RecordDetailBridge {
  /** Row key currently open in the detail drawer, or `null` when closed. */
  readonly openKey: RecordKey | null;
  /** Loading state of the active detail record. */
  readonly status: 'idle' | 'loading' | 'success' | 'error';
  /** Current record data held by the detail drawer, or `null`. */
  readonly record: RecordData | null;
  /** Opens the detail drawer for `rowKey`. */
  open(
    rowKey: RecordKey,
  ): Promise<{ readonly ok: boolean; readonly message?: string }> | void;
  /** Closes the detail drawer. */
  close(): void;
}

/** Bridge to a workbench's drill, follow-up, and navigation stack. */
export interface WorkbenchExploreBridge {
  /** Whether `back()` can return to a previous held view. */
  readonly canBack: boolean;
  /** Whether `toDashboard()` can return to an originating dashboard. */
  readonly canReturnToDashboard: boolean;
  /** Opens a drilled record view narrowed by `conditions`. */
  drill?(
    conditions: readonly FilterNode[],
    title: string,
    subject?: string,
  ): Promise<void> | void;
  /** Opens a follow-up view config beside the active view. */
  follow?(
    config: AnalysisViewConfig | RecordViewConfig,
    title: string,
    conditions?: readonly FilterNode[],
    subject?: string,
  ): Promise<void> | void;
  /** Returns to the previous held view origin. */
  back?(): void;
  /** Returns to the originating dashboard when handed over from one. */
  toDashboard?(): void;
  /** Navigates via the host's view navigation callback. */
  navigate?(target: ViewNavigation): void;
}

/** Shared registration properties for all view surfaces. */
export interface SurfaceBindingBase {
  /** Stable identifier addressing this mounted surface. */
  readonly targetId: string;
  /** Role used for default target priority resolution (`modal > workbench > embed`). */
  readonly surfaceRole: SurfaceRole;
  /** Optional human-readable title overriding the runtime title. */
  readonly title?: string;
  /**
   * Whether leaving this surface now would lose the user's work, by the
   * surface's own leave rule (a workbench's leave guard). Absent, a draft
   * that differs from its saved view counts. An `'embed'` surface never
   * holds such work: it has no save.
   */
  readonly unsavedWork?: () => boolean;
  /** Owning view engine instance. */
  readonly engine: ViewEngine;
  /** Optional localized text words resolving marked keys. */
  readonly textWords?: Readonly<Record<string, string | undefined>>;
  /** Optional provider listing presets and saved views for this surface's definition. */
  readonly listViews?: () => readonly ViewInstanceSummary[];
  /**
   * Optional callback switching the active view. A view with unsaved changes
   * is not left (`blockedBy: 'dirty'`), unless the caller passes
   * `forceDiscardDirty`, which throws the reader's changes away without
   * asking them: only a caller that has asked the reader passes it. The
   * built-in tools never do.
   */
  readonly switchView?: (
    instanceId: string,
    options?: { readonly forceDiscardDirty?: boolean },
  ) => Promise<WorkbenchSwitchResult>;
  /** Optional drill/follow-up/navigation bridge. */
  readonly explore?: WorkbenchExploreBridge;
  /** Optional current page path and label metadata. */
  readonly pageContext?: () => {
    readonly path?: string;
    readonly label?: string;
  };
}

/** Registration binding for a record view surface. */
export interface RecordSurfaceBinding extends SurfaceBindingBase {
  readonly kind: 'record';
  readonly runtime: RecordViewRuntime;
  readonly declaredActions?: RecordActions;
  readonly actionProvider?: WorkbenchActionProvider;
  readonly detail?: RecordDetailBridge;
}

/** Registration binding for an analysis view surface. */
export interface AnalysisSurfaceBinding extends SurfaceBindingBase {
  readonly kind: 'analysis';
  readonly runtime: AnalysisViewRuntime;
}

/** Registration binding for a dashboard view surface. */
export interface DashboardSurfaceBinding extends SurfaceBindingBase {
  readonly kind: 'dashboard';
  readonly runtime: DashboardRuntime;
  /** Whether draft layout/filter editing is permitted (`false` on embedded dashboards). */
  readonly editable?: boolean;
  /** Optional callback opening a dashboard panel in the host workbench. */
  readonly openPanelInWorkbench?: (
    panelId: string,
  ) => Promise<boolean> | boolean;
}

/** Union of all view surface bindings registered in {@link ViewToolRegistry}. */
export type SurfaceToolBinding =
  RecordSurfaceBinding | AnalysisSurfaceBinding | DashboardSurfaceBinding;

/** Operating mode of a registered command or action form. */
export type FormMode = 'create' | 'edit' | 'action';

/** Risk level of submitting a registered form. */
export type FormRiskLevel = 'safe' | 'confirm' | 'destructive';

/** Semantic input type of a form field. */
export type FormFieldType =
  | 'string'
  | 'text'
  | 'number'
  | 'integer'
  | 'boolean'
  | 'enum'
  | 'multi_enum'
  | 'reference'
  | 'multi_reference'
  | 'date'
  | 'datetime'
  | 'tags'
  | 'object'
  | 'array'
  | 'secret';

/** Static or preloaded selectable option of a form field. */
export interface FormFieldOption {
  readonly value: string | number | boolean;
  readonly label: string;
  readonly description?: string;
  readonly group?: string;
  readonly disabled?: boolean;
}

/** Validation and display constraints declared for a form field. */
export interface FormFieldConstraints {
  readonly min?: number;
  readonly max?: number;
  readonly exclusiveMinimum?: number;
  readonly exclusiveMaximum?: number;
  readonly minLength?: number;
  readonly maxLength?: number;
  readonly minItems?: number;
  readonly maxItems?: number;
  readonly pattern?: string;
  readonly format?: string;
  readonly scale?: number;
  readonly unit?: string;
}

/** Structural descriptor of one field inside a registered form. */
export interface FormFieldDescriptor {
  readonly path: string;
  readonly label: string;
  readonly type: FormFieldType;
  readonly widget?: string;
  readonly required: boolean;
  readonly visible: boolean;
  readonly readOnly: boolean;
  readonly disabled: boolean;
  readonly sensitive?: boolean;
  /** Optional dot/wildcard paths within this field (e.g. `'apiKey'`, `'connection.apiKey'`, `'*.secret'`, `'items.*.secret'`) that must be redacted on inspect and blocked on prefill. */
  readonly sensitivePaths?: readonly string[];
  readonly description?: string;
  readonly placeholder?: string;
  readonly options?: readonly FormFieldOption[];
  readonly searchable?: boolean;
  readonly constraints?: FormFieldConstraints;
}

/** Live snapshot of a mounted form used for inspection, prefill, and anti-TOCTOU checks. */
export interface FormSnapshot {
  readonly formId: string;
  /** Monotonic session identifier rotated every time the form opens. */
  readonly sessionId: string;
  readonly title: string;
  readonly commandName?: string;
  readonly mode: FormMode;
  readonly aggregateId?: string;
  /**
   * The ids of every record the submission is sent to, when it acts on
   * records (a record action over a selection): `form_submit` shows and
   * binds them.
   */
  readonly targetIds?: readonly string[];
  readonly risk: FormRiskLevel;
  readonly readOnly: boolean;
  readonly submitting: boolean;
  readonly dirty: boolean;
  readonly dirtyFields: readonly string[];
  readonly valid: boolean;
  readonly requiresManualHandling?: boolean;
  readonly submitBlockedReason: string | null;
  readonly fields: readonly FormFieldDescriptor[];
  /** Optional form-level dot/wildcard paths (e.g. `'connection.apiKey'`, `'items.*.secret'`, `'headers.*.authorization'`) that must be redacted on inspect and blocked on prefill. */
  readonly sensitivePaths?: readonly string[];
  readonly values: Readonly<Record<string, unknown>>;
  readonly displayValues?: Readonly<Record<string, string>>;
  readonly fieldErrors: Readonly<Record<string, string>>;
  readonly formErrors: readonly string[];
  readonly fingerprint?: string;
}

/** Structured draft patch applied by `form_prefill`. */
export interface FormPrefillPatch {
  readonly values: Readonly<Record<string, ToolJsonValue>>;
  readonly labels?: Readonly<Record<string, string | readonly string[]>>;
}

/** Options controlling `form_prefill` behavior. */
export interface FormPrefillOptions {
  /**
   * Whether the handle may change a field the user edited. `form_prefill`
   * always passes `false`: a field in `dirtyFields` is never changed by it.
   */
  readonly overwriteDirty?: boolean;
  readonly validate?: boolean;
  readonly signal?: AbortSignal;
}

/** Structured outcome returned by {@link FormToolHandle.prefill}. */
export interface FormPrefillResult {
  readonly applied: readonly {
    readonly path: string;
    readonly value: ToolJsonValue;
    readonly displayValue?: string;
  }[];
  readonly skipped: readonly {
    readonly path: string;
    readonly reason: 'user_dirty' | 'unchanged';
  }[];
  readonly rejected: readonly {
    readonly path: string;
    readonly reason:
      | 'unknown_path'
      | 'read_only'
      | 'disabled'
      | 'hidden'
      | 'sensitive'
      | 'type_mismatch'
      | 'invalid_option';
    readonly message: string;
  }[];
  readonly valid: boolean;
  readonly dirtyFields: readonly string[];
  readonly fieldErrors: Readonly<Record<string, string>>;
  readonly formErrors: readonly string[];
}

/** Single candidate item returned by {@link FormToolHandle.searchOptions}. */
export interface FormOptionCandidate {
  readonly value: string | number;
  readonly label: string;
  readonly description?: string;
  readonly disabled?: boolean;
}

/** Paginated result returned by {@link FormToolHandle.searchOptions}. */
export interface FormOptionSearchResult {
  readonly items: readonly FormOptionCandidate[];
  readonly nextCursor: string | null;
}

/** Structured outcome returned by {@link FormToolHandle.submit}. */
export type FormSubmitResult =
  | {
      readonly ok: true;
      readonly commandId?: string;
      readonly aggregateId?: string;
      readonly message?: string;
      readonly data?: ToolJsonValue;
    }
  | {
      readonly ok: false;
      readonly code:
        | 'validation_failed'
        | 'conflict'
        | 'forbidden'
        | 'not_found'
        | 'rejected'
        | 'aborted'
        | 'failed';
      readonly message: string;
      readonly fieldErrors?: Readonly<Record<string, string>>;
      readonly formErrors?: readonly string[];
    };

/** Headless handle bridging a command form or action dialog into {@link ViewToolRegistry}. */
export interface FormToolHandle {
  readonly formId: string;
  isOpen(): boolean;
  snapshot(): FormSnapshot;
  validate(): Promise<
    readonly { readonly path: string | null; readonly message: string }[]
  >;
  prefill(
    patch: FormPrefillPatch,
    options?: FormPrefillOptions,
  ): Promise<FormPrefillResult> | FormPrefillResult;
  searchOptions?(
    path: string,
    query: string,
    options?: {
      readonly cursor?: string;
      readonly limit?: number;
      readonly signal?: AbortSignal;
    },
  ): Promise<FormOptionSearchResult>;
  submit?(options: { readonly signal: AbortSignal }): Promise<FormSubmitResult>;
}

/** Registered view surface entry with registration and focus timestamps. */
export interface SurfaceRegistrationEntry {
  readonly targetId: string;
  readonly binding: SurfaceToolBinding;
  readonly registeredAt: number;
  readonly activatedAt: number;
  readonly explicitlyFocused: boolean;
}

/** Registered form entry with registration and activation timestamps. */
export interface FormRegistrationEntry {
  readonly formId: string;
  readonly handle: FormToolHandle;
  readonly registeredAt: number;
  readonly activatedAt: number;
}

/** Resolution outcome for looking up a registered surface or form. */
export type RegistryResolveResult<T> =
  | { readonly status: 'ok'; readonly entry: T }
  | { readonly status: 'empty' }
  | {
      readonly status: 'not_found';
      readonly requestedId: string;
      readonly available: readonly T[];
    }
  | { readonly status: 'ambiguous'; readonly candidates: readonly T[] };

/** Resolution outcome for looking up a view surface with optional kind filtering. */
export type SurfaceResolveResult =
  | RegistryResolveResult<SurfaceRegistrationEntry>
  | {
      readonly status: 'kind_mismatch';
      readonly entry: SurfaceRegistrationEntry;
      readonly actualKind: SurfaceKind;
      readonly expectedKinds: readonly SurfaceKind[];
    };

/** Dataset summary item optionally exposed by host context for catalog discovery. */
export interface HostDatasetSummary {
  readonly id: string;
  readonly title: string;
  readonly tags?: readonly string[];
  readonly description?: string;
}

/** The datasets a host serves, exposed by host context for catalog discovery. */
export interface HostDatasetList {
  readonly datasets: readonly HostDatasetSummary[];
  /** The services that gave no listing: datasets of theirs may exist. Absent when the list is whole. */
  readonly missing?: readonly string[];
}

/** Host-level context attached to {@link ViewToolRegistry} for blank-page discovery and routing. */
export interface ToolHostContext {
  readonly engine?: ViewEngine;
  readonly router?: ViewRouter;
  readonly textWords?: Readonly<Record<string, string | undefined>>;
  readonly commandFormOpener?: CommandFormOpener;
  readonly listDatasets?: () => Promise<HostDatasetList>;
}

/** Policy gating `view_manage` persistent view lifecycle mutations (fail-closed by default). */
export interface ViewManagePolicy {
  /** Must be explicitly `true` to register `view_manage`. */
  readonly enabled: boolean;
  /** Allows saving or renaming personal views once enabled; defaults to `true`. */
  readonly allowSavePersonal?: boolean;
  /** Allows creating, modifying, or sharing team views; defaults to `false`. */
  readonly allowSaveShared?: boolean;
  /** Allows publishing or editing stored system views; defaults to `false`. */
  readonly allowPublishSystem?: boolean;
  /** Allows deleting saved views or dashboards; defaults to `false`. */
  readonly allowDelete?: boolean;
}

/** Policy gating `form_submit` mutations (fail-closed by default). */
export interface FormSubmitPolicy {
  /** Must be explicitly `true` to register `form_submit`. */
  readonly enabled: boolean;
  /** Whitelisted fully qualified command names permitted for submission. */
  readonly allowedCommands?: readonly string[];
  /** Whitelisted form IDs permitted for submission. */
  readonly allowedFormIds?: readonly string[];
  /** Whether destructive forms may be submitted; defaults to `false`. */
  readonly allowDestructive?: boolean;
  /** Optional host-side guard evaluated during precheck. */
  readonly canSubmit?: (
    snapshot: FormSnapshot,
  ) => ToolConfirmDecision | Promise<ToolConfirmDecision>;
}

/** Policy gating `view_run_action` mutations (fail-closed by default). */
export interface ViewActionPolicy {
  /** Must be explicitly `true` to register `view_run_action`. */
  readonly enabled: boolean;
  /** Whitelist of action IDs (`'<definitionId>:<actionId>'` or `'<actionId>'`). */
  readonly allowedActions: readonly string[];
  /** Maximum number of rows permitted in one bulk invocation; defaults to `20`. */
  readonly maxBulkCount?: number;
  /** Whether actions with `tone === 'danger'` are allowed; defaults to `false`. */
  readonly allowDanger?: boolean;
}

/** Column descriptor included in an {@link ExportCsvPayload}. */
export interface ExportCsvColumn {
  /** Field path (record view) or group/metric alias (analysis view). */
  readonly field: string;
  /** Localized column header label written to the CSV header row. */
  readonly label: string;
}

/** Redacted, formula-neutralized CSV export payload delivered to {@link CreateViewEngineToolsOptions.onExportCsv}. */
export interface ExportCsvPayload {
  /** Suggested download filename (for example `"orders.csv"`). */
  readonly filename: string;
  /** Projected columns in display order with localized header labels. */
  readonly columns: readonly ExportCsvColumn[];
  /** Redacted row objects matching the exported CSV rows. */
  readonly rows: readonly Record<string, unknown>[];
  /** Complete RFC-4180 UTF-8 CSV (with BOM and formula neutralization) built from the redacted rows. */
  readonly csv: string;
  /** Total number of exported rows (excluding the header row). */
  readonly rowCount: number;
  /** Whether exported rows were capped or truncated at the runtime's export or group limit. */
  readonly truncated: boolean;
}

/**
 * Host callback `view_export` hands a generated CSV file to, once the user
 * approved the prompt showing what it exports.
 */
export type ExportCsvHandler = (
  payload: ExportCsvPayload,
) => void | boolean | Promise<void | boolean>;

/** Options configuring {@link createViewEngineTools}. */
export interface CreateViewEngineToolsOptions {
  /** Active view and form registry. */
  readonly registry: ViewToolRegistry;
  /** Optional protocol catalog provider injected from `@ahoo-wang/wow-ai-tools/client`. */
  readonly catalogProvider?: WowCatalogProvider;
  /** Capability profile preset; defaults to `'operator'`. */
  readonly profile?: ToolProfile;
  /** Default text words used to localize marked definition keys. */
  readonly textWords?: Readonly<Record<string, string | undefined>>;
  /** Enables in-memory dashboard draft editing; defaults to `true` in `analyst` and `full` profiles. */
  readonly allowDashboardDraftEdit?: boolean;
  /** Soft UTF-8 byte budget for read tool responses; defaults to `24_576`. */
  readonly maxOutputBytes?: number;
  /** Fail-closed policy enabling persistent view management. */
  readonly viewManagePolicy?: ViewManagePolicy;
  /** Fail-closed policy enabling controlled form submission. */
  readonly submitPolicy?: FormSubmitPolicy;
  /** Fail-closed policy enabling whitelisted record actions. */
  readonly actionPolicy?: ViewActionPolicy;
  /** Optional clock source used for anti-TOCTOU snapshot TTL checks. */
  readonly now?: () => number;
  /**
   * Locale used for built-in `WowTool.title` labels and confirmation prompt
   * copy. When omitted, derives `'zh-CN'` automatically if `textWords` (or
   * the registry's host `textWords`) contains Chinese wording; otherwise
   * defaults to `'en'`.
   */
  readonly locale?: 'zh-CN' | 'en';
  /**
   * Optional per-tool title overrides keyed by tool `name`. Non-empty trimmed
   * values take precedence over built-in localized titles.
   */
  readonly toolTitles?: Readonly<Partial<Record<string, string>>>;
  /**
   * Optional host callback a CSV export is handed to. Set, the tools gain
   * `view_export` (every profile but `'readonly'`): it shows the user the
   * view, its filters, the row count and limit, the columns and the file
   * name, and hands over exactly that file once approved. Returning
   * `false` declines delivery. `view_explore(action: "export_csv")` only
   * previews and never calls it.
   */
  readonly onExportCsv?: ExportCsvHandler;
  /**
   * Origins (`https://host[:port]`) an absolute URL the model writes into a
   * dashboard panel may lead to: an image's `src` or `href`, a link's
   * `href`, a page click's `url`, a link or image inside markdown. Left out
   * or empty, the model may write only paths inside the application and
   * `#fragments`. An entry that is not an http or https origin (a path, a
   * query, credentials, another scheme) throws when the tools are created.
   */
  readonly allowedContentOrigins?: readonly string[];
}

/** Options configuring {@link createViewToolRegistry}. */
export interface CreateViewToolRegistryOptions {
  /** Optional monotonic clock source used for registration and focus timestamps. */
  readonly now?: () => number;
}

/** Registry tracking active view surfaces and open command/action forms. */
export interface ViewToolRegistry {
  /** Merges host-level context (`engine`, `router`, `textWords`, `listDatasets`, `commandFormOpener`). */
  setHostContext(ctx: ToolHostContext): void;
  /** Returns the current host context snapshot. */
  getHostContext(): ToolHostContext;
  /** Registers a view surface and returns an idempotent token-guarded unregister function. */
  registerSurface(binding: SurfaceToolBinding): () => void;
  /** Updates an existing surface's binding in place without altering focus timestamps. */
  updateSurface(binding: SurfaceToolBinding): void;
  /** Marks a registered surface as explicitly focused at the current timestamp. */
  focusSurface(targetId: string): void;
  /** Registers a form handle and returns an idempotent token-guarded unregister function. */
  registerForm(handle: FormToolHandle): () => void;
  /** Updates an existing form handle in place without changing stack order. */
  updateForm(handle: FormToolHandle): void;
  /** Moves an existing form to the top of the focus stack. */
  focusForm(formId: string): void;
  /** Resolves a target surface by explicit ID or role/focus priority, optionally filtered by kinds. */
  resolveSurface(
    targetId?: string,
    kinds?: readonly SurfaceKind[],
  ): SurfaceResolveResult;
  /** Resolves an open form by explicit ID or LIFO stack top. */
  resolveForm(formId?: string): RegistryResolveResult<FormRegistrationEntry>;
  /** Returns a read-only snapshot of registered surfaces and forms. */
  getSnapshot(): {
    readonly surfaces: readonly SurfaceRegistrationEntry[];
    readonly forms: readonly FormRegistrationEntry[];
  };
  /** Subscribes to registry mutations and returns an unsubscribe function. */
  subscribe(listener: () => void): () => void;
  /**
   * Synchronizes a mounted record action dialog controller with the registry
   * (`null` when unmounted). Implements `ViewSurfaceHost.syncActionController`.
   */
  syncActionController?(
    id: string,
    controller: RecordActionsController | null,
  ): void;
  /** Clears all registrations and listeners. */
  dispose(): void;
}

/** Factory signature creating the view engine tool set. */
export type ViewEngineToolList = readonly WowTool[];
