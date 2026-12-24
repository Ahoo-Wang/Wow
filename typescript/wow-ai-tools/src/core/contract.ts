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
 * Readonly JSON array accepted and returned by protocol-neutral tools.
 * @experimental
 */
export type ToolJsonArray = readonly ToolJsonValue[];

/**
 * Readonly JSON object accepted and returned by protocol-neutral tools.
 * @experimental
 */
export type ToolJsonObject = { readonly [key: string]: ToolJsonValue };

/**
 * Recursive readonly JSON value compatible with standard JSON Schema and
 * downstream read-only tool protocols.
 * @experimental
 */
export type ToolJsonValue =
  string | number | boolean | null | ToolJsonArray | ToolJsonObject;

/**
 * Side-effect safety classification of a Wow tool:
 * - `'read'`: read-only inspection, querying, aggregation, or exploration with zero persistence writes.
 * - `'draft'`: modifies in-memory form or dashboard drafts without persisting or submitting.
 * - `'write'`: executes domain commands, actions, persistent view changes, or write routes.
 * @experimental
 */
export type ToolSafety = 'read' | 'draft' | 'write';

/**
 * Semantic risk classification of a Wow tool or a specific invocation.
 *
 * - `'safe'`: read-only or non-persistent draft operation requiring no user approval.
 * - `'confirm'`: standard write operation that prompts in `'review'` mode and auto-approves in `'auto'` and `'turbo'` modes.
 * - `'destructive'`: irreversible or high-impact operation that still prompts in `'auto'` mode and only auto-approves in `'turbo'` mode.
 * @experimental
 */
export type ToolRisk = 'safe' | 'confirm' | 'destructive';

/**
 * Three-tier execution approval mode governing how confirming write tools are authorized before execution.
 *
 * - `'review'`: prompt the user before every tool that declares `confirm: 'user'`, writes, or carries a risk.
 * - `'auto'`: auto-approve non-destructive write operations while still prompting on `'destructive'` invocations.
 * - `'turbo'`: auto-approve all confirming write operations while preserving host gates, `precheck`, anti-TOCTOU `confirmation()` capture, and `confirmedAt` auditing.
 * @experimental
 */
export type ToolApprovalMode = 'review' | 'auto' | 'turbo';

/**
 * Recorded outcome of the confirmation step for a confirming tool invocation.
 * @experimental
 */
export type ToolApprovalOutcome =
  'confirmed' | 'auto_approved' | 'declined' | 'expired';

/**
 * Decision returned by a host confirmation handler when user approval is required.
 * @experimental
 */
export type ToolApprovalDecision =
  | 'confirmed'
  | 'declined'
  | 'expired'
  | {
      readonly outcome: 'confirmed' | 'declined' | 'expired';
      readonly reason?: string;
    };

/**
 * Preset capability profile controlling which tools are enabled by default.
 * @experimental
 */
export type ToolProfile = 'readonly' | 'analyst' | 'operator' | 'full';

/**
 * Capability domain a Wow tool belongs to.
 * @experimental
 */
export type WowToolDomain = 'catalog' | 'view' | 'form' | 'wow';

/**
 * JSON Schema 2020-12 object describing a tool's top-level input parameters.
 * @experimental
 */
export type ToolSchemaObject = ToolJsonObject;

/**
 * Context passed to a tool's optional host-side {@link WowTool.precheck} gate.
 * @experimental
 */
export interface ToolPrecheckContext {
  /** Optional abort signal for precheck cancellation or timeout bounding. */
  readonly signal?: AbortSignal;
}

/**
 * Runtime context passed to a tool's confirmation builder and executor.
 * @experimental
 */
export interface ToolCallContext {
  /** Optional unique identifier for this tool invocation. */
  readonly callId?: string;
  /** Optional identifier for the conversation turn that triggered this call. */
  readonly turnId?: string;
  /** Optional conversation identifier associated with this call. */
  readonly conversationId?: string | null;
  /** Abort signal cancelled on timeout, user stop, or host disposal. */
  readonly signal: AbortSignal;
  /** Timestamp (ms since epoch) set by the host after explicit user approval. */
  readonly confirmedAt?: number;
}

/**
 * Decision returned by a host-side {@link WowTool.precheck} gate.
 * @experimental
 */
export type ToolConfirmDecision =
  boolean | { readonly allowed: boolean; readonly reason?: string };

/**
 * Single summary line rendered on a user confirmation prompt.
 * @experimental
 */
export interface ToolConfirmationLine {
  /** Optional short label identifying the line. */
  readonly label?: string;
  /** Human-readable value shown to the user. */
  readonly value: string;
}

/**
 * Characters a prompt would draw as nothing, out of their order or as a
 * replacement mark: controls (`Cc`), format characters (`Cf`: zero-width
 * and bidirectional marks, the soft hyphen, tag characters), line and
 * paragraph separators, every default-ignorable code point (variation
 * selectors, fillers), and a surrogate without its pair.
 */
const HIDDEN =
  /[\p{Cc}\p{Cf}\p{Zl}\p{Zp}\p{Default_Ignorable_Code_Point}\ud800-\udfff]/gu;

/** `codePoint` as its escape: `\uXXXX`, or `\u{XXXXX}` past the first plane. */
function escapeOf(codePoint: number): string {
  const hex = codePoint.toString(16);
  return codePoint > 0xffff ? `\\u{${hex}}` : `\\u${hex.padStart(4, '0')}`;
}

/**
 * `text` as a confirmation prompt shows it: each character it would draw as
 * nothing or out of its order spelled as its `\uXXXX` escape (`\u{XXXXX}`
 * past the first plane), so what the user reads is every character that is
 * sent. A write tool, of this package or another, passes through it every
 * value a {@link ToolConfirmationLine} or a prompt's note shows that a model
 * or a stored record wrote.
 * @experimental
 */
export function visibleText(text: string): string {
  return text.replace(HIDDEN, char => escapeOf(char.codePointAt(0) ?? 0));
}

/**
 * Structured confirmation prompt presented to the user before running a write tool.
 * @experimental
 */
export interface ToolConfirmationPrompt {
  /** Short title displayed at the top of the confirmation prompt. */
  readonly title: string;
  /** Summary lines describing the target and effect of the operation. */
  readonly lines: readonly ToolConfirmationLine[];
  /** Optional explanatory note shown below the summary lines. */
  readonly note?: string;
  /** Optional custom label for the approval action. */
  readonly allowLabel?: string;
  /** Optional custom label for the rejection action. */
  readonly denyLabel?: string;
  /** Visual severity tone of the prompt. */
  readonly tone?: 'default' | 'danger';
  /** Semantic risk classification for this invocation, independent of visual styling. */
  readonly risk?: 'confirm' | 'destructive';
}

/**
 * Standard machine-readable error codes returned by Wow tools.
 *
 * `'outcome_unknown'` is a write that was sent and got no answer that says
 * what came of it: it may have been applied. `'aborted'` is one stopped before
 * it was sent, `'rejected'` one the service decided against. `'failed'` is
 * any other failure, which is not always a decision against the write: a
 * command that failed past its own commit may have been carried out, and says
 * so (`details.mayBeCarriedOut`).
 * @experimental
 */
export type WowToolErrorCode =
  | 'invalid_arguments'
  | 'validation_failed'
  | 'forbidden'
  | 'forbidden_argument'
  | 'not_allowed'
  | 'not_found'
  | 'ambiguous'
  | 'kind_mismatch'
  | 'disabled'
  | 'refused'
  | 'rejected'
  | 'conflict'
  | 'stale_confirmation'
  | 'body_too_large'
  | 'confirmation_required'
  | 'blocked_dirty'
  | 'unsupported'
  | 'aborted'
  | 'failed'
  | 'outcome_unknown'
  | (string & {});

/**
 * Protocol-neutral tool contract shared by `@ahoo-wang/wow-ai-tools/client` and
 * `@ahoo-wang/wow-ai-tools/view` with zero third-party AI SDK dependencies.
 * @experimental
 */
export interface WowTool<Args extends ToolJsonObject = ToolJsonObject> {
  /** Unique tool name matching `/^[a-zA-Z0-9_-]{1,64}$/`. */
  readonly name: string;
  /** Short human-readable title for UI and logs. */
  readonly title: string;
  /** Concise description guiding callers on when and how to invoke the tool. */
  readonly description: string;
  /** Capability domain this tool belongs to. */
  readonly domain: WowToolDomain;
  /** Side-effect safety classification of this tool. */
  readonly safety: ToolSafety;
  /** Optional static risk hint used when no dynamic risk is reported by {@link confirmation}. */
  readonly risk?: ToolRisk;
  /** JSON Schema 2020-12 object describing the tool's input arguments. */
  readonly parameters: ToolSchemaObject;
  /** Static declaration requiring explicit user confirmation before execution. */
  readonly confirm?: 'user';
  /** Optional host-side gate evaluated before presenting any confirmation prompt. */
  readonly precheck?: (
    args: Args,
    ctx?: ToolPrecheckContext,
  ) => ToolConfirmDecision | Promise<ToolConfirmDecision>;
  /** Builds the user confirmation prompt from live state and captures anti-TOCTOU state. */
  readonly confirmation?: (
    args: Args,
    ctx: ToolCallContext,
  ) => ToolConfirmationPrompt | Promise<ToolConfirmationPrompt>;
  /**
   * Forgets what {@link confirmation} captured for this call once its prompt
   * was not approved (declined, expired or aborted), so that an `execute` of
   * the same call afterwards is refused. A runner calls it on each of those
   * ends; a tool whose confirmation captures nothing leaves it out.
   */
  readonly discardConfirmation?: (
    args: Args,
    ctx: ToolCallContext,
  ) => void | Promise<void>;
  /** Executes the tool and returns a JSON-serializable payload. */
  readonly execute: (
    args: Args,
    ctx: ToolCallContext,
  ) => Promise<ToolJsonValue> | ToolJsonValue;
}

/**
 * Catalog listing scope accepted by {@link WowCatalogProvider.listCatalog}.
 * @experimental
 */
export type WowCatalogScope =
  'contexts' | 'aggregates' | 'commands' | 'datasets' | 'routes' | 'all';

/**
 * Query model kind accepted by {@link WowCatalogProvider.describeModel}.
 * @experimental
 */
export type WowCatalogModelKind = 'snapshot' | 'events' | 'dataset';

/**
 * Input parameters for {@link WowCatalogProvider.listCatalog}.
 * @experimental
 */
export interface WowCatalogListInput {
  /** Subset of catalog entries to list; defaults to `'all'`. */
  readonly scope?: WowCatalogScope;
  /** Optional service key in a multi-service configuration. */
  readonly service?: string;
  /** Optional bounded context name filter. */
  readonly context?: string;
  /** Optional keyword matched against identifiers, titles, tags, or descriptions. */
  readonly keyword?: string;
  /** Optional dataset topic tag filter. */
  readonly tag?: string;
  /** Maximum number of entries returned per section. */
  readonly limit?: number;
  /** Optional abort signal for cancellation. */
  readonly signal?: AbortSignal;
}

/**
 * Input parameters for {@link WowCatalogProvider.describeModel}.
 * @experimental
 */
export interface WowCatalogDescribeModelInput {
  /** Query model kind (`'snapshot'`, `'events'`, or `'dataset'`). */
  readonly kind: WowCatalogModelKind;
  /** Bounded context name owning the aggregate or dataset. */
  readonly context: string;
  /** Aggregate or dataset name within the context. */
  readonly name: string;
  /** Optional service key in a multi-service configuration. */
  readonly service?: string;
  /** Optional case-insensitive keyword filter applied to descriptor fields. */
  readonly keyword?: string;
  /** Optional abort signal for cancellation. */
  readonly signal?: AbortSignal;
}

/**
 * Input parameters for {@link WowCatalogProvider.describeCommand}.
 * @experimental
 */
export interface WowCatalogDescribeCommandInput {
  /** Fully qualified command name (for example `crm.customer.CreateCustomer`). */
  readonly command: string;
  /** Optional service key in a multi-service configuration. */
  readonly service?: string;
  /** Optional abort signal for cancellation. */
  readonly signal?: AbortSignal;
}

/**
 * Input parameters for {@link WowCatalogProvider.listRoutes}.
 * @experimental
 */
export interface WowCatalogListRoutesInput {
  /** Optional service key in a multi-service configuration. */
  readonly service?: string;
  /** Optional bounded context name filter. */
  readonly context?: string;
  /** Optional abort signal for cancellation. */
  readonly signal?: AbortSignal;
}

/**
 * Protocol-side catalog discovery port implemented by `@ahoo-wang/wow-ai-tools/client`
 * and optionally injected into `@ahoo-wang/wow-ai-tools/view`.
 * @experimental
 */
export interface WowCatalogProvider {
  /** Lists contexts, aggregates, commands, datasets, or routes across services. */
  listCatalog(input: WowCatalogListInput): Promise<ToolJsonObject>;
  /** Describes a snapshot, events, or dataset query model with its fields and limits. */
  describeModel(input: WowCatalogDescribeModelInput): Promise<ToolJsonObject>;
  /** Describes a command's metadata, route, and resolved JSON Schema from the Manifest. */
  describeCommand(
    input: WowCatalogDescribeCommandInput,
  ): Promise<ToolJsonObject>;
  /** Lists custom service routes declared in the Manifest. */
  listRoutes(input: WowCatalogListRoutesInput): Promise<ToolJsonObject>;
}

/**
 * Input parameters for {@link CommandFormOpener.open}.
 * @experimental
 */
export interface CommandFormOpenInput {
  /** Fully qualified command name to open in a form drawer or dialog. */
  readonly command: string;
  /** Optional target aggregate identifier for update or action commands. */
  readonly aggregateId?: string;
  /** Optional initial draft values to prefill into the opened form. */
  readonly initialValues?: ToolJsonObject;
  /** Optional abort signal for cancellation. */
  readonly signal?: AbortSignal;
}

/**
 * Result returned by {@link CommandFormOpener.open}.
 * @experimental
 */
export type CommandFormOpenResult =
  | {
      /** Indicates the command form was opened and prefilled. */
      readonly ok: true;
      /** Registered form identifier for follow-up inspection or editing. */
      readonly formId: string;
      /** Human-readable title of the opened form. */
      readonly title: string;
    }
  | {
      /** Indicates the command form could not be opened. */
      readonly ok: false;
      /** Human-readable reason explaining why the form did not open. */
      readonly message: string;
    };

/**
 * Optional host-registered opener allowing command execution tools to open and
 * prefill an interactive command form instead of issuing a raw HTTP command.
 * @experimental
 */
export interface CommandFormOpener {
  /** Returns true when a host command form is currently available for `command`. */
  canOpen(command: string): boolean;
  /** Opens and optionally prefills the command form for user review. */
  open(input: CommandFormOpenInput): Promise<CommandFormOpenResult>;
}
