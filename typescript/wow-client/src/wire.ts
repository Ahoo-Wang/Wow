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

import type { TextNumbers } from './exactJson.js';
import type { Hop } from './wait.js';
import type { Violation } from './dsl/violation.js';

export type { Violation } from './dsl/violation.js';

/**
 * The wire model of a Wow service: what its routes answer, as the server
 * writes it (`wow-api`'s `CommandResult`, the edge's state views, the query
 * records). Types and wire values only.
 */

/** An aggregate type: its bounded context and its name. */
export interface AggregateType {
  readonly context: string;
  readonly name: string;
  /**
   * Which numbers of its states, events and commands are read and written
   * as their exact text (review R4-Q, Q-9): the `int64`, `bigint` and
   * `decimal` fields of its Manifest, as wow-generator writes them.
   */
  readonly textNumbers?: AggregateTextNumbers;
}

/** The numbers of an aggregate type kept as their exact text ({@link TextNumbers}). */
export interface AggregateTextNumbers {
  /** Those of its state. */
  readonly state?: TextNumbers;
  /**
   * Those of each event's body, by the event's name as the server sends it,
   * or under `'*'` alone those of every event's, whatever its name, as an
   * events descriptor marks them (`events.body`).
   */
  readonly events?: Readonly<Record<string, TextNumbers>>;
  /** Those of each command's body, by the command's full name, as a request names it. */
  readonly commands?: Readonly<Record<string, TextNumbers>>;
  /**
   * Those of its access attributes, by name: the integer ones, which a record
   * keeps as a `Long` (`int64`).
   */
  readonly access?: TextNumbers;
}

/** One aggregate: its type, its tenant and its id. */
export interface AggregateRef {
  readonly type: AggregateType;
  readonly tenantId: string;
  readonly id: string;
}

/**
 * The aggregate a command names: an {@link AggregateRef} whose `id` is null
 * while admission has not chosen it, as for a creation that leaves its id to
 * the server and was refused before one was chosen. The Kotlin client holds
 * such an id as `AggregateRef.UNASSIGNED`.
 */
export interface CommandRef {
  readonly type: AggregateType;
  readonly tenantId: string;
  readonly id: string | null;
}

/**
 * Who sent a command: the opaque id of the authenticated
 * subject, its own tenant, and whether it acted in another tenant or scope.
 * Resolve the id to a display name in the application, never from Wow.
 */
export interface Operator {
  readonly id: string;
  readonly tenantId: string;
  readonly actedElsewhere: boolean;
}

/** How far a command has come. */
export const Stage = {
  /** The command passed admission. */
  ACCEPTED: 'accepted',
  /** The command's events are appended to the log. */
  COMMITTED: 'committed',
  /** A named subscription has handled the commit. */
  HANDLED: 'handled',
} as const;

/** A {@link Stage} value. */
export type Stage = (typeof Stage)[keyof typeof Stage];

/** The kind of function that produced a result. */
export const FunctionKind = {
  /** The aggregate's command function. */
  COMMAND: 'command',
  /** A projection. */
  PROJECT: 'project',
  /** An event handler that reacts. */
  REACT: 'react',
  /** A saga. */
  SAGA: 'saga',
  /**
   * A built-in subscription of Wow's, such as the one that writes snapshots:
   * its `processor` and `name` say which.
   */
  SYSTEM: 'system',
} as const;

/** A {@link FunctionKind} value. */
export type FunctionKind = (typeof FunctionKind)[keyof typeof FunctionKind];

/** Who produced a result: a function of `kind` in `context`. */
export interface FunctionInfo {
  /**
   * The kind; a server newer than this client may answer one it does not
   * list.
   */
  readonly kind: FunctionKind | (string & {});
  readonly context: string;
  readonly processor: string;
  readonly name: string;
}

/** Why a command was rejected or failed. */
export interface ErrorInfo {
  /** A framework code (`wow.*`) or the domain's own. */
  readonly code: string;
  readonly message: string;
  readonly violations?: readonly Violation[];
  /**
   * The rejection's structured data (decision D211), which a problem
   * writes as its extension members.
   */
  readonly extensions?: Readonly<Record<string, unknown>>;
}

/** How a command ended at a hop. */
export const CommandResultStatus = {
  /** The command reached the hop. */
  SUCCEEDED: 'succeeded',
  /** The domain or admission refused the command. */
  REJECTED: 'rejected',
  /** A technical failure stopped the command. */
  FAILED: 'failed',
} as const;

/** A {@link CommandResultStatus} value. */
export type CommandResultStatus =
  (typeof CommandResultStatus)[keyof typeof CommandResultStatus];

/**
 * The command a request named before a transformer turned it into the one
 * that ran.
 */
export interface TransformedFrom {
  /** The full type name, `context.aggregate.Command`. */
  readonly command: string;
  readonly aggregateId?: string | null;
}

/**
 * The one outward result of a command: what it reached at one
 * hop of its wait chain. A command route answers the last one; its event
 * stream sends one per hop.
 *
 * A chain can end before its plan does (decision D212): a hop, such as a
 * saga's that sent no command (a declined payment, say), leaves nothing to
 * reach the later hops. Its result is then the last one, at that hop with its
 * own status, `chainEnded` and the hops not reached in `pending`; a server
 * before D212 sends neither, so read them as `false` and empty when absent.
 *
 * @typeParam R - The shape of `results`, what the command's decide function
 * answered with.
 */
export interface CommandResult<R = Record<string, unknown>> {
  readonly format: number;
  readonly commandId: string;
  readonly requestId: string;
  readonly correlationId: string;
  /** The aggregate: a result that succeeded always names its id. */
  readonly ref: AggregateRef;
  readonly hop: Hop;
  readonly function: FunctionInfo;
  /**
   * The status; a server newer than this client may answer one it does not
   * list, which did not succeed as far as this client knows.
   */
  readonly status: CommandResultStatus | (string & {});
  /** The aggregate's version after the commit, or the unchanged one. */
  readonly version?: number | null;
  /** The request was already committed: it was not decided again. */
  readonly duplicate: boolean;
  /** Set when `status` is `rejected` or `failed`. */
  readonly error?: ErrorInfo | null;
  readonly results: R;
  /** On a saga's hop, the ids of the commands it derived. */
  readonly derived: readonly string[];
  /** When it was produced, in epoch milliseconds. */
  readonly signalTime: number;
  readonly transformedFrom?: TransformedFrom | null;
  /**
   * The chain ended at this hop before its plan did (decision D212): the
   * hops in `pending` will not come.
   */
  readonly chainEnded?: boolean;
  /** When `chainEnded`, the hops of the plan not reached, in order. */
  readonly pending?: readonly Hop[];
}

/**
 * A result that may not have succeeded, as a rejection or a problem carries
 * it (`CommandRejectedError.result`, `WowProblemError.result`): a command
 * refused before an aggregate id was decided names none
 * ({@link CommandRef}). The Kotlin client has no type of its own
 * for it: its `CommandResult.ref` holds such an id as
 * `AggregateRef.UNASSIGNED`.
 *
 * @typeParam R - The results' type.
 */
export interface RefusedResult<R = Record<string, unknown>> extends Omit<
  CommandResult<R>,
  'ref'
> {
  readonly ref: CommandRef;
}

/**
 * An access attribute's value as a record carries it: a single attribute's
 * value or null, a multiple one's values, distinct and sorted. An integer is
 * a `Long` on the server: wow-generator types it `string` and marks it to be
 * read as its exact text ({@link AggregateTextNumbers.access}).
 */
export type AccessValue =
  string | number | boolean | null | readonly (string | number | boolean)[];

/**
 * A record's access attributes by name, as the aggregate declares them
 * (`@Access` on its state, the Manifest's `access`): a generated client types
 * them as an `<Aggregate>Access` interface instead.
 */
export type AccessValues = Readonly<Record<string, AccessValue>>;

/**
 * The access attributes of an aggregate that declares none: a record's
 * `access` is then empty, and a query names no `access.<name>`.
 */
export type NoAccess = Readonly<Record<never, never>>;

/**
 * The `access` of an event stream: the aggregate's current owner and space
 * beside its declared access attributes `A`.
 */
export type StreamAccess<A = AccessValues> = A & {
  readonly owner?: string | null;
  readonly space?: string | null;
};

/** The `access.<name>` field paths of the access attributes `A`. */
export type AccessField<A> = `access.${keyof A & string}`;

/**
 * An event as Wow reads it now: under its current name, upgraded to its latest revision. Kotlin's `CommittedEvent`. The `events` query gives
 * every stored event so, however old its record, and leaves out the events its aggregate retired, so a generated
 * `<Aggregate>Event` union, with {@link SystemEvent}, covers each event it returns.
 *
 * @typeParam N - The event's name.
 * @typeParam B - The event's body.
 */
export interface CommittedEvent<N extends string = string, B = unknown> {
  readonly name: N;
  readonly revision: number;
  readonly body: B;
}

/** The body of `wow.lifecycle.OwnerTransferred`: the aggregate's new owner. */
export interface OwnerTransferred {
  readonly ownerId: string;
}

/** The body of `wow.lifecycle.SpaceTransferred`: the aggregate's new space. */
export interface SpaceTransferred {
  readonly spaceId: string;
}

/**
 * The body of `wow.schedule.ScheduleSet`: the aggregate set its
 * schedule `key`, to send `target` the command of type `commandType`
 * (`command` its body, a JSON object) as `rule` says. `command` is `null`
 * when the node holds no schema of `commandType` (no Manifest or peer
 * contract it reads defines it), or `commandType` is one of Wow's own
 * (`wow.schedule.SetSchedule`, `wow.lifecycle.*`): it cannot tell what in it
 * is sensitive, so it answers none of it.
 */
export interface ScheduleSet {
  readonly key: string;
  readonly rule: ScheduleRule;
  readonly target: CommandRef;
  readonly commandType: string;
  readonly command: Readonly<Record<string, unknown>> | null;
}

/** The body of `wow.schedule.ScheduleCancelled`. */
export interface ScheduleCancelled {
  readonly key: string;
}

/**
 * The system events the kernel gives every aggregate:
 * the lifecycle events and the schedule events. A state trace and an event
 * stream carry them beside the aggregate's own events, so the event union
 * `wow-generator` writes for an aggregate includes this one.
 */
export type SystemEvent =
  | CommittedEvent<
      'wow.lifecycle.AggregateDeleted',
      Readonly<Record<string, never>>
    >
  | CommittedEvent<
      'wow.lifecycle.AggregateRestored',
      Readonly<Record<string, never>>
    >
  | CommittedEvent<'wow.lifecycle.OwnerTransferred', OwnerTransferred>
  | CommittedEvent<'wow.lifecycle.SpaceTransferred', SpaceTransferred>
  | CommittedEvent<'wow.schedule.ScheduleSet', ScheduleSet>
  | CommittedEvent<'wow.schedule.ScheduleCancelled', ScheduleCancelled>;

/**
 * One commit of a state trace: the event stream record, with its access
 * attributes as of that commit (`owner` and `space` included), plus the
 * aggregate's `deleted` mark and `state` after it.
 *
 * @typeParam S - The state's type.
 * @typeParam E - The events' type.
 * @typeParam A - The aggregate's declared access attributes.
 */
export interface CommitView<
  S = unknown,
  E extends CommittedEvent = CommittedEvent,
  A = AccessValues,
> extends EventStream<E, A> {
  /** Null when the aggregate had none (`Scope.NONE`). */
  readonly ownerId: string | null;
  readonly spaceId: string | null;
  /** Null for an anonymous caller (decision D163). */
  readonly operator: Operator | null;
  /**
   * The aggregate's access attributes after the commit, its built-in `owner`
   * and `space` among them.
   */
  readonly access: StreamAccess<A>;
  readonly deleted: boolean;
  readonly state: S;
}

/**
 * What `GET /{context}/{aggregate}/{id}/state/trace` answers: the aggregate,
 * its commits in version order, and the next page's `from` version.
 */
export interface StateTrace<
  S = unknown,
  E extends CommittedEvent = CommittedEvent,
  A = AccessValues,
> {
  readonly ref: AggregateRef;
  readonly commits: readonly CommitView<S, E, A>[];
  /**
   * The next page's `from` version, or `null` at the end of the trace (the
   * aggregate's head, or `to` when earlier).
   */
  readonly next: number | null;
}

/**
 * An aggregate's latest committed state, as a record of the `snapshot` query
 * model and as `GET /{context}/{aggregate}/{id}/state` answer it: the
 * aggregate's system fields and its state. Kotlin's `Snapshot`.
 *
 * @typeParam S - The state's type.
 * @typeParam A - The aggregate's access attributes.
 */
export interface Snapshot<S = unknown, A = AccessValues> {
  readonly tenantId: string;
  readonly aggregateId: string;
  readonly version: number;
  readonly ownerId: string | null;
  readonly spaceId: string | null;
  readonly deleted: boolean;
  /**
   * Its declared access attributes. A snapshot written before an attribute
   * was declared lacks it.
   */
  readonly access: A;
  /** The first commit's time, in epoch milliseconds. */
  readonly firstEventTime: number;
  /** The last commit's time, in epoch milliseconds. */
  readonly lastEventTime: number;
  /** Who sent the last command; null for an anonymous caller. */
  readonly operator: Operator | null;
  /** Who created the aggregate; null for an anonymous caller. */
  readonly firstOperator: Operator | null;
  /**
   * The schedules the aggregate keeps (decision D198): each rule, `{type,
   * ...}`, by its key.
   */
  readonly schedules: Readonly<Record<string, ScheduleRule>>;
  readonly state: S;
}

/**
 * The system fields of a snapshot record a query can filter, sort and
 * project on; a state field is `state.<path>`.
 */
export type SnapshotSystemField =
  | 'tenantId'
  | 'aggregateId'
  | 'version'
  | 'ownerId'
  | 'spaceId'
  | 'deleted'
  | 'access'
  | 'firstEventTime'
  | 'lastEventTime'
  | 'operator'
  | 'operator.id'
  | 'operator.tenantId'
  | 'operator.actedElsewhere'
  | 'firstOperator'
  | 'firstOperator.id'
  | 'firstOperator.tenantId'
  | 'firstOperator.actedElsewhere'
  | 'schedules';

/** A schedule rule of a snapshot's `schedules`. */
export interface ScheduleRule {
  /** The rule's type: `at`, `after`, `cron`, … */
  readonly type: string;
  readonly [property: string]: unknown;
}

/**
 * A record of the `events` query model: one commit of one
 * aggregate and its events. Kotlin's `EventStream`.
 *
 * @typeParam E - The events' type.
 * @typeParam A - The aggregate's declared access attributes.
 */
export interface EventStream<
  E extends CommittedEvent = CommittedEvent,
  A = AccessValues,
> {
  readonly aggregateId: string;
  readonly tenantId: string;
  readonly version: number;
  /** When it was committed, in epoch milliseconds. */
  readonly commitTime: number;
  readonly commandId: string;
  readonly requestId: string;
  readonly commandType: string;
  /** Null when the stream has none (`Scope.NONE`). */
  readonly ownerId?: string | null;
  readonly spaceId?: string | null;
  /** Null for an anonymous caller (decision D163). */
  readonly operator?: Operator | null;
  /**
   * The aggregate's current access attributes, its owner and space among
   * them, kept current as they change (decision D390); null while the stream
   * is not stamped (appended before the log recorded them, or imported
   * without them).
   */
  readonly access?: StreamAccess<A> | null;
  readonly events: readonly E[];
}

/**
 * The fields of an event stream record a query names: its
 * system fields, `access` and its built-in `owner` and `space` (a declared
 * attribute is an {@link AccessField}), and `events`, the array an
 * `elementMatch` filter and an aggregation's `elements` reach an event
 * through, by the event's own `name`, `revision` and `body.*`.
 */
export type EventStreamField =
  | 'aggregateId'
  | 'tenantId'
  | 'version'
  | 'commitTime'
  | 'commandId'
  | 'requestId'
  | 'commandType'
  | 'ownerId'
  | 'spaceId'
  | 'operator'
  | 'operator.id'
  | 'operator.tenantId'
  | 'operator.actedElsewhere'
  | 'access'
  | 'access.owner'
  | 'access.space'
  | 'events';

/**
 * One dataset of `GET /wow/dataset`.
 *
 * `path` is the authoritative route to query it by, a federated BFF's
 * rewritten prefix included.
 */
export interface DatasetEntry {
  /** `{context}.{dataset}`. */
  readonly name: string;
  readonly context: string;
  readonly dataset: string;
  readonly title?: string | null;
  /** Human-readable description of the dataset, when declared. */
  readonly description?: string;
  /** The authoritative path of its query route. */
  readonly path: string;
  /** Current descriptor version (matching the descriptor ETag), when provided. */
  readonly version?: string;
  /** Discovery tags for grouping and filtering datasets. */
  readonly tags?: readonly string[];
}

/**
 * What `GET /wow/dataset` answers: the datasets the caller sees, and whose
 * are missing among them.
 */
export interface DatasetList {
  readonly datasets: readonly DatasetEntry[];
  /**
   * The upstreams of a federated dataset BFF that gave it no listing, by their
   * names there: their datasets may exist, and are not in `datasets`. Absent
   * when the listing is whole, as a service's own always is. An upstream that
   * refused the caller is not named.
   */
  readonly missing?: readonly string[];
}

/**
 * Write permissions for personal or shared views reported by
 * `GET /view-store/capabilities`.
 */
export interface ViewStoreAudienceWriteCapabilities {
  /** Whether the caller may create views in this audience. */
  readonly create: boolean;
  /** Whether the caller may save updates to views in this audience. */
  readonly save: boolean;
  /** Whether the caller may rename views in this audience. */
  readonly rename: boolean;
  /** Whether the caller may delete views in this audience. */
  readonly delete: boolean;
}

/**
 * Write permissions for stored system views reported by
 * `GET /view-store/capabilities`.
 */
export interface ViewStoreSystemCapabilities {
  /** Whether the caller may create and edit stored system views. */
  readonly edit: boolean;
}

/**
 * Per-audience write capabilities reported by `GET /view-store/capabilities`.
 */
export interface ViewStoreAudienceCapabilities {
  /** Personal view permissions. */
  readonly personal: ViewStoreAudienceWriteCapabilities;
  /** Shared view permissions. */
  readonly shared: ViewStoreAudienceWriteCapabilities;
  /** Stored system view permissions. */
  readonly system: ViewStoreSystemCapabilities;
}

/**
 * View preference write permissions reported by `GET /view-store/capabilities`.
 */
export interface ViewStorePreferenceCapabilities {
  /** Whether the caller may persist view ordering. */
  readonly reorder: boolean;
  /** Whether the caller may persist the default view selection. */
  readonly setDefault: boolean;
}

/**
 * Dataset wording edit permissions reported by `GET /view-store/capabilities`.
 */
export interface ViewStoreDatasetWordingCapabilities {
  /** Whether the caller may edit tenant-level dataset wording. */
  readonly edit: boolean;
}

/**
 * Optional server-enforced storage limits reported by
 * `GET /view-store/capabilities`.
 */
export interface ViewStoreLimits {
  /** Maximum page size accepted when listing views, when bounded. */
  readonly maxPageSize?: number | null;
  /** Maximum serialized size of one view configuration in bytes, when bounded. */
  readonly maxViewConfigBytes?: number | null;
  /** Additional backend-declared limit keys. */
  readonly [limit: string]: number | null | undefined;
}

/**
 * Wire contract for `GET /view-store/capabilities`, mapping 1:1 to view-store
 * permissions so clients do not guess capabilities from role names.
 */
export interface ViewStoreCapabilities {
  /** Whether the remote view store is available for the current caller. */
  readonly available: boolean;
  /** Per-audience write capabilities. */
  readonly audiences: ViewStoreAudienceCapabilities;
  /** Whether the caller may move views between personal and shared audiences. */
  readonly changeAudience: boolean;
  /** View ordering and default-selection permissions. */
  readonly preferences: ViewStorePreferenceCapabilities;
  /** Tenant-level dataset wording permissions. */
  readonly datasetWording: ViewStoreDatasetWordingCapabilities;
  /** Optional server-enforced storage limits. */
  readonly limits?: ViewStoreLimits;
}
