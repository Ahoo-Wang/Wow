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

import type { Fetcher } from '@ahoo-wang/fetcher';
import type {
  CommandFormOpener,
  ToolConfirmDecision,
  ToolJsonObject,
  ToolJsonValue,
  ToolProfile,
  WowCatalogModelKind,
  WowToolErrorCode,
} from '../core/contract.js';
import type { TextNumbers } from '@ahoo-wang/wow-client';
import type { Manifest } from '@ahoo-wang/wow-client';
import type { ServiceRouteNumbers } from '@ahoo-wang/wow-client/routes';
import type { WaitPlan } from '@ahoo-wang/wow-client';

/**
 * Configuration for a single Wow service endpoint accessed by protocol tools.
 * @experimental
 */
export interface WowServiceEndpoint {
  /** Fetcher carrying the current caller's credentials and interceptors. */
  readonly fetcher: Fetcher;
  /** Optional URL path prefix prepended to all service requests. */
  readonly basePath?: string;
  /** Optional default command wait bound in milliseconds. */
  readonly defaultWaitMs?: number;
  /** Optional custom space header name (for example `CoSec-Space-Id`). */
  readonly spaceHeader?: string;
  /**
   * Optional preloaded full or trimmed Manifest; fetched via `GET /wow/manifest`
   * on demand when omitted and {@link allowManifestFetch} is not `false`.
   *
   * Browser applications behind CoSec gateways should prefer injecting a
   * trimmed build-time/static Manifest subset here (and setting
   * `allowManifestFetch: false`) rather than fetching `/wow/manifest` at
   * runtime, since ordinary business users are typically not granted access to
   * full server Manifests.
   */
  readonly manifest?: Manifest;
  /**
   * Whether runtime `GET /wow/manifest` requests are permitted when
   * {@link manifest} is not provided; defaults to `true`.
   *
   * When `false` and no static {@link manifest} is injected, tools skip runtime
   * `GET /wow/manifest` calls cleanly with zero network requests and report
   * partial degradation in catalog discovery. Browser applications should
   * prefer injecting a trimmed build-time/static Manifest subset.
   *
   * The read tools hold the aggregate a model names to the Manifest: one a
   * Manifest that was read does not list is refused, and nothing is sent for
   * it. When this is `false` and no {@link manifest} is injected, or when the
   * Manifest cannot be read (a gateway that routes the business paths but
   * not `/wow/**`, a caller not granted it), there is nothing to hold the
   * names to: the read tools send the context and name the model gives, each
   * one encoded path segment of this service's routes, and the service
   * decides whether the caller may read that aggregate. A read after a failed
   * Manifest read says so in its warnings; a Manifest read answered 404 or 501
   * is not tried again by the same tools, another failure is.
   */
  readonly allowManifestFetch?: boolean;
  /**
   * Exact-number marks for command bodies, keyed by full command name, beside
   * those the tools read from the Manifest's schemas: for a number a schema
   * does not say. One on what the Manifest says is a string is refused.
   */
  readonly bodyNumbers?: Readonly<Record<string, TextNumbers>>;
  /** Optional path prefix override for custom service routes. */
  readonly routesBasePath?: string;
  /**
   * Exact-number marks for custom service routes, keyed by `<context>.<route>`:
   * `request` beside those of the Manifest, as `bodyNumbers`; `response` in
   * place of the Manifest's.
   */
  readonly routeNumbers?: Readonly<Record<string, ServiceRouteNumbers>>;
}

/**
 * Context passed to {@link WowCommandPolicy.canExecute} for host-side command checks.
 * @experimental
 */
export interface WowCommandExecutionContext {
  /** Logical service key resolved for the command. */
  readonly service: string;
  /** Fully qualified command name. */
  readonly command: string;
  /** Target aggregate identifier, when applicable. */
  readonly aggregateId?: string;
  /** Command payload body, when provided. */
  readonly body?: ToolJsonObject;
}

/**
 * Fail-closed execution policy governing the `wow_command_execute` tool.
 * @experimental
 */
export interface WowCommandPolicy {
  /** Must be explicitly `true` to register `wow_command_execute`. */
  readonly enabled: boolean;
  /** Explicit whitelist of full command names permitted for execution. */
  readonly allowedCommands: readonly string[];
  /** Whether system commands, `DELETE` routes, and lifecycle commands are permitted; defaults to `false`. */
  readonly allowDestructive?: boolean;
  /** Default wait plan used when the tool call omits `wait`; defaults to `WaitPlan.DEFAULT`. */
  readonly defaultWait?: WaitPlan;
  /** Optional host command form opener used when `preferForm` is not `false`. */
  readonly preferFormOpener?: CommandFormOpener;
  /**
   * The largest command body, in UTF-8 bytes of its JSON, that the
   * confirmation shows whole; a larger one is refused (`body_too_large`) and
   * never sent. Defaults to 16 KiB.
   */
  readonly maxConfirmationBodyBytes?: number;
  /** Optional host-side policy precheck run before presenting confirmation. */
  readonly canExecute?: (
    ctx: WowCommandExecutionContext,
  ) => ToolConfirmDecision | Promise<ToolConfirmDecision>;
}

/**
 * Fail-closed policy governing the `wow_service_route` tool.
 * @experimental
 */
export interface WowRoutePolicy {
  /** Must be explicitly `true` to register `wow_service_route`. */
  readonly enabled: boolean;
  /** Explicit whitelist of routes formatted as `<context>:<routeName>`. */
  readonly allowedRoutes: readonly string[];
  /** Whether non-`GET` routes are permitted; defaults to `false`. */
  readonly allowWriteMethods?: boolean;
  /**
   * The largest request body, in UTF-8 bytes of its JSON, that the
   * confirmation shows whole; a larger one is refused (`body_too_large`) and
   * never sent. Defaults to 16 KiB.
   */
  readonly maxConfirmationBodyBytes?: number;
}

/**
 * Row and commit limits enforced by `wow_query`.
 * @experimental
 */
export interface WowQueryLimits {
  /** Default row count when a list, paged, or cursor call omits size; defaults to `20`. */
  readonly defaultSize?: number;
  /** Hard upper bound on row count per query call; defaults to `100`. */
  readonly maxSize?: number;
  /** Hard upper bound on commits returned by a state trace; defaults to `50`. */
  readonly maxTraceCommits?: number;
}

/**
 * Identifies a snapshot, event stream, or dataset query model.
 *
 * @experimental
 */
export interface WowModelTarget {
  /** Query model kind (`'snapshot'`, `'events'`, or `'dataset'`). */
  readonly kind: WowCatalogModelKind;
  /** Bounded context name owning the aggregate or dataset. */
  readonly context: string;
  /** Aggregate or dataset name within the context. */
  readonly name: string;
}

/**
 * Identifies a catalog or protocol resource evaluated by
 * {@link WowCatalogProviderOptions.canAccess} so host applications (for example
 * with the CoSec permission check of their own UI) can filter out unauthorized
 * aggregates, commands, datasets, and routes before exposing them to an LLM.
 *
 * @experimental
 */
export interface WowCatalogAccessSubject {
  /** Resource category being checked. */
  readonly kind: 'aggregate' | 'command' | 'dataset' | 'route';
  /** Logical service key from {@link WowCatalogProviderOptions.services}. */
  readonly service: string;
  /** Bounded context name owning the resource, when applicable. */
  readonly context?: string;
  /** Aggregate name owning the resource, when applicable. */
  readonly aggregate?: string;
  /** Resource name (aggregate name, full command name, dataset name, or route name). */
  readonly name: string;
  /** Canonical identifier (`<context>.<name>`, full command name, dataset name, or `<context>:<route>`). */
  readonly id?: string;
  /** HTTP method for custom service routes (for example `GET`, `POST`, `DELETE`). */
  readonly method?: string;
}

/**
 * Describes a catalog discovery endpoint that degraded gracefully (for example
 * after a CoSec gateway `403 Forbidden`, `404 Not Found`, or disabled runtime
 * Manifest fetch) without collapsing the rest of the catalog response.
 *
 * @experimental
 */
export interface WowCatalogDegradedItem {
  /** Logical service key where degradation occurred. */
  readonly service: string;
  /** Discovery source that degraded. */
  readonly source: 'manifest' | 'datasets' | 'model_descriptor' | 'routes';
  /** Machine-readable degradation reason. */
  readonly reason:
    'forbidden' | 'not_found' | 'manifest_fetch_disabled' | 'error';
  /** Optional HTTP status code reported by the gateway or service (for example `403` or `404`). */
  readonly status?: number;
  /** Optional target identifier (for example a dataset name, a service a dataset listing misses, a command name, or `<kind>:<context>.<name>`). */
  readonly target?: string;
  /** Human-readable explanation of the degradation. */
  readonly message: string;
}

/**
 * Configuration options for {@link createWowCatalogProvider}.
 *
 * @experimental
 */
export interface WowCatalogProviderOptions {
  /** Configured Wow services keyed by logical service name. */
  readonly services: Readonly<Record<string, WowServiceEndpoint>>;
  /** Default service key used when a call omits `service`. */
  readonly defaultService?: string;
  /** Optional command policy used to annotate allowlist status in catalog output. */
  readonly commandPolicy?: WowCommandPolicy;
  /** Optional route policy used to annotate allowlist status in catalog output. */
  readonly routePolicy?: WowRoutePolicy;
  /**
   * Optional host access predicate (for example wired to the permission check
   * of the host's own UI) evaluated before exposing aggregates, commands,
   * datasets, or custom routes to the LLM and before executing protocol tools
   * against them.
   */
  readonly canAccess?: (subject: WowCatalogAccessSubject) => boolean;
  /** Soft UTF-8 byte budget for catalog tool outputs; defaults to `24_576`. */
  readonly maxOutputBytes?: number;
}

/**
 * Configuration options for {@link createWowClientTools}.
 *
 * @experimental
 */
export interface CreateWowClientToolsOptions extends WowCatalogProviderOptions {
  /** Preset capability profile controlling enabled tool tiers; defaults to `'full'`. */
  readonly profile?: ToolProfile;
  /** When `true`, also registers the standalone `catalog_discover` tool. */
  readonly includeCatalogTool?: boolean;
  /** Row and trace commit limits applied by `wow_query`. */
  readonly queryLimits?: WowQueryLimits;
  /** Optional mapper returning a view definition ID for `wow_aggregate` chart suggestions. */
  readonly resolveDefinitionId?: (target: WowModelTarget) => string | null;
  /** Anti-TOCTOU confirmation snapshot TTL in milliseconds; defaults to `600_000`. */
  readonly confirmationTtlMs?: number;
  /** Optional clock override in epoch milliseconds, primarily for deterministic tests. */
  readonly now?: () => number;
  /**
   * Locale used for built-in `WowTool.title` labels and confirmation prompt
   * copy; defaults to `'en'`.
   */
  readonly locale?: 'zh-CN' | 'en';
  /**
   * Optional per-tool title overrides keyed by tool `name`. Non-empty trimmed
   * values take precedence over built-in localized titles.
   */
  readonly toolTitles?: Readonly<Partial<Record<string, string>>>;
}

/**
 * Execution mode accepted by the `wow_query` tool.
 * @experimental
 */
export type WowQueryMode =
  | 'single'
  | 'list'
  | 'paged'
  | 'count'
  | 'cursor'
  | 'state'
  | 'own_state'
  | 'trace'
  | 'events';

/**
 * Structured error payload returned by any `@ahoo-wang/wow-ai-tools/client` tool on failure.
 * @experimental
 */
export interface WowToolErrorOutput {
  /** Always `false` for error results. */
  readonly ok: false;
  /** Machine-readable error code. */
  readonly code: WowToolErrorCode;
  /** Human-readable explanation suitable for self-correction or user display. */
  readonly message: string;
  /** Optional structured error details (for example validation violations). */
  readonly details?: ToolJsonValue;
  /** Optional remediation hints for the caller. */
  readonly hints?: readonly string[];
  /** Optional `Wow-Request-Id` associated with a failed command or route call. */
  readonly requestId?: string;
  /** Optional retry advice reported by the service problem. */
  readonly retry?: string;
  /** Optional retry delay in milliseconds reported by the service. */
  readonly retryAfterMs?: number;
}

/**
 * Successful output payload returned by the `wow_query` tool.
 *
 * @experimental
 */
export interface WowQueryOutput {
  /** Always `true` for successful queries. */
  readonly ok: true;
  /** Service key queried. */
  readonly service: string;
  /** Target query model. */
  readonly target: WowModelTarget;
  /** Executed query mode. */
  readonly mode: WowQueryMode;
  /** Result payload shaped according to `mode`. */
  readonly data: ToolJsonValue;
  /** Whether results were trimmed to stay within the soft output byte budget. */
  readonly outputTruncated: boolean;
}

/**
 * Visual chart suggestion attached to {@link WowAggregateOutput} for one-step
 * interactive exploration.
 *
 * @experimental
 */
export interface WowVisualSuggestion {
  /** Optional view definition ID resolved by the host. */
  readonly definitionId: string | null;
  /** Recommended chart type for the aggregation shape. */
  readonly recommendedChartType: string;
  /** Suggested analysis view configuration compatible with ad-hoc exploration. */
  readonly suggestedAnalysisConfig: ToolJsonObject;
}

/**
 * Successful output payload returned by the `wow_aggregate` tool.
 *
 * @experimental
 */
export interface WowAggregateOutput {
  /** Always `true` for successful aggregations. */
  readonly ok: true;
  /** Service key queried. */
  readonly service: string;
  /** Target query model. */
  readonly target: WowModelTarget;
  /** Total rows returned by the backend before soft-budget slicing. */
  readonly rowCount: number;
  /** Whether there may be more groups: as many rows came back as were asked for, or rows were sliced for budget. */
  readonly truncated: boolean;
  /** Aggregated result rows. */
  readonly rows: readonly ToolJsonObject[];
  /** Optional visual chart suggestion for interactive exploration. */
  readonly visualSuggestion?: WowVisualSuggestion;
  /** Whether rows were trimmed to stay within the soft output byte budget. */
  readonly outputTruncated: boolean;
}

/**
 * Successful output payload returned by the `wow_command_execute` tool.
 * @experimental
 */
export type WowCommandExecuteOutput =
  | {
      /** Always `true` when the host command form opened. */
      readonly ok: true;
      /** Indicates the command was routed to an interactive host form instead of direct HTTP execution. */
      readonly mode: 'opened_form';
      /** Logical service key. */
      readonly service: string;
      /** Fully qualified command name. */
      readonly command: string;
      /** Registered form identifier for follow-up inspection or editing. */
      readonly formId: string;
      /** Human-readable title of the opened form. */
      readonly title: string;
    }
  | {
      /** Always `true` when the command call completed without an error response; check `status` and `hop` because `'accepted'` has not committed yet. */
      readonly ok: true;
      /** Indicates the command was sent directly via `CommandClient.wait`. */
      readonly mode: 'executed';
      /** Logical service key. */
      readonly service: string;
      /** Fully qualified command name. */
      readonly command: string;
      /** Server-assigned command identifier. */
      readonly commandId: string;
      /** Deduplication request identifier (`Wow-Request-Id`). */
      readonly requestId: string;
      /** Target aggregate identifier after execution. */
      readonly aggregateId: string;
      /** Aggregate version after execution, or `null` if unavailable. */
      readonly version: number | null;
      /** Final hop status reported by the server (`'accepted'` when only accepted and not yet committed). */
      readonly status: string;
      /** Projected wait hop reached by the command result. */
      readonly hop: ToolJsonValue;
      /** Whether the wait chain ended before reaching all planned hops. */
      readonly chainEnded?: boolean;
      /** Remaining planned wait hops when the wait chain ended early. */
      readonly pending?: readonly ToolJsonValue[];
      /** Whether the request was deduplicated as an already-committed command. */
      readonly duplicate: boolean;
      /** Redacted command result map returned by the decide function. */
      readonly results: ToolJsonValue;
      /** Warnings attached to the execution result (e.g. accepted-only, chainEnded, duplicate, redaction). */
      readonly warnings?: readonly string[];
    };

/**
 * Successful output payload returned by the `wow_service_route` tool.
 * @experimental
 */
export interface WowServiceRouteOutput {
  /** Always `true` for successful route invocations. */
  readonly ok: true;
  /** Logical service key. */
  readonly service: string;
  /** Bounded context owning the route. */
  readonly context: string;
  /** Manifest route name. */
  readonly route: string;
  /** HTTP method declared in the Manifest. */
  readonly method: string;
  /** Deduplication request identifier (`Wow-Request-Id`). */
  readonly requestId: string;
  /** Redacted response body, or `null` for `204 No Content`. */
  readonly data: ToolJsonValue;
  /** Whether output was trimmed to stay within the soft output byte budget. */
  readonly outputTruncated: boolean;
}
