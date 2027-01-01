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

import { isUnsent, markUnsent } from './commandOutcome.js';
import type { TextNumbers } from './exactJson.js';
import { WowRequestError } from './requestError.js';
import {
  ANSWER_GRACE_MS,
  AnswerBound,
  LONGEST_WAIT_MS,
  manifestBoundError,
  unanswered,
  unknownOutcome,
} from './answerBound.js';
import {
  type Answer,
  executeCall,
  newRequestId,
  pathSegment,
  prepareCall,
  type PreparedCall,
  type RequestOptions,
  requestTarget,
  resolveClientOptions,
  type TargetScope,
  type WowClientOptions,
  WowHeaders,
} from './http.js';
import {
  type AggregateType,
  type CommandResult,
  CommandResultStatus,
  type RefusedResult,
  Stage,
} from './wire.js';
import {
  ManifestSource,
  type RouteManifest,
  type RoutingCommand,
  type RoutingManifest,
} from './manifest.js';
import type { CommandManifest } from './manifestTypes.js';
import {
  CommandFailedError,
  CommandRejectedError,
  isReadableResult,
  WowProblemError,
} from './problem.js';
import { RESULT_NUMBERS } from './recordNumbers.js';
import { withRequestId } from './requestId.js';
import {
  commandResults,
  type CommandResultStream,
  describeInvalidResultShape,
} from './streams.js';
import { formatWaitPlan, formatWaitTimeout, WaitPlan } from './wait.js';

/**
 * One command a {@link CommandClient} sends, and how: the TypeScript
 * `CommandRequest` of Kotlin's `me.ahoo.wow.api.client`, with the same
 * fields. Kotlin's `command` is the command object, whose class names it;
 * here `command` is the command's name and `body` its payload, as the wire
 * carries them.
 *
 * - `command`: the full type name, `context.aggregate.Command`, which names
 *   the aggregate type too; or a system command (`wow.*`, a lifecycle command
 *   of {@link LifecycleCommands} among them), which needs `type`.
 * - `aggregateId`: the aggregate's id, as Kotlin's
 *   `CommandRequest.aggregateId` names it beside the command's and the
 *   request's ids. Absent when the command names no aggregate id: a creation,
 *   whose id the server assigns, an `@Unaddressed` command, or any command of
 *   an aggregate whose id is its owner's (the Manifest's
 *   `idSource: "owner"`), which goes to the caller's own; the route without
 *   `{id}` then sends it. A command whose body names its aggregate (the
 *   Manifest's `idProperty`) goes by that route too, whether `aggregateId` is
 *   given or not: a given one is the one its body names, or is written into a
 *   body that names none.
 * - `targetScope`: the tenant and scope a caller allowed to act across
 *   scopes acts in (`Wow-Scope`), as Kotlin's `CommandRequest.targetScope`:
 *   its tenant, else the caller's; and its owner and space, else the
 *   caller's own when it names neither (a tenant alone keeps them on a node
 *   of this release; one of the release before reads it as no owner and no
 *   space), `null` naming none. One that names exactly the caller's own is no
 *   target.
 * - `wait` (`Wow-Wait`), a {@link WaitPlan}, and `timeout` in milliseconds
 *   (`Wow-Wait-Timeout`), which overrides the plan's: the plan the command
 *   waits with is `wait` within `timeout`, the server's default plan when
 *   only a timeout is given, and the server's default without either.
 * - `requestId` (`Wow-Request-Id`) and `expectedVersion` (`If-Match`).
 */
export interface CommandRequest extends Omit<RequestOptions, 'scope'> {
  /** The command's full type name, or a system command's. */
  readonly command: string;
  /** The command's body; `{}` when absent. */
  readonly body?: object;
  /**
   * The aggregate's id; absent for a creation, an unaddressed command or the
   * caller's own aggregate of one whose id is its owner's.
   */
  readonly aggregateId?: string;
  /**
   * The aggregate type, which `command` names unless it is a system command:
   * then it is required.
   */
  readonly type?: AggregateType;
  /**
   * The tenant, owner and space to act in, for a caller allowed to
   * (`Wow-Scope`): the tenant the caller's own where it is absent, and the
   * owner and space the caller's own where both are absent (a node of the
   * release before reads a tenant alone as no owner and no space). Naming either
   * names the scope, the other none; `null` names none (`{ tenantId: 't2',
   * ownerId: null, spaceId: null }`: no owner and no space). A target equal
   * to the caller's own is none, which any caller sends.
   */
  readonly targetScope?: TargetScope;
  /**
   * Not a command's: a query's `Wow-Scope`. A command names the scope it acts
   * in with `targetScope`, so a query's options spread into a command's fail
   * to compile rather than drop their scope.
   */
  readonly scope?: never;
  /** How far to wait for the command (`Wow-Wait`). */
  readonly wait?: WaitPlan;
  /** How long to wait, in milliseconds, over the plan's own timeout. */
  readonly timeout?: number;
  /**
   * The request id (`Wow-Request-Id`): a retry with the same one is
   * deduplicated, answered as the first commit's duplicate. When absent, the
   * client generates one ({@link newRequestId}), which a failure carries
   * ({@link requestIdOf}). A request sent again without one is another
   * request: for an application-level retry, set it (or keep the one the
   * failure carries) and send that request again. Over HTTP it must be
   * non-empty printable ASCII (`0x20..0x7E`) with no space at either end; any
   * other value is refused with a {@link WowRequestError} before anything is
   * sent.
   */
  readonly requestId?: string;
  /** The version the aggregate must be at (`If-Match`). */
  readonly expectedVersion?: number;
  /**
   * How `send` and `wait` reject a failed command
   * ({@link CommandResultStatus.FAILED}). The service answers a failed
   * result as a problem carrying the result, never as a success: when `true`
   * a failure no retry can help (`retry: 'none'`) rejects with
   * {@link CommandFailedError}, and one a retry may help (a wait that timed
   * out, a busy node) with its {@link WowProblemError} and the retry it
   * advises; when `false` (the default) every one with its
   * {@link WowProblemError}, whose `result` is the failed one. Not read by
   * `stream`, which emits every result.
   */
  readonly throwOnFailed?: boolean;
}

/** How a {@link CommandClient} sends, beside how it reaches the service. */
export interface CommandClientOptions {
  /**
   * The Manifest whose routes send each command: a whole Manifest, or the
   * routing part a generated client carries (`manifest.ts`). Without it the
   * client fetches the service's once, when it first sends
   * (`GET /wow/manifest`), and again after a failed fetch.
   */
  readonly manifest?: RoutingManifest;
  /**
   * The body numbers each command writes as their exact text, unquoted JSON
   * numbers (decision D122), by the command's full type name: a generated
   * client sets them for commands with `int64`, `bigint` or `decimal` fields,
   * which it types as `string`.
   */
  readonly textNumbers?: Readonly<Record<string, TextNumbers>>;
}

/**
 * The options of a generated client's command method: a {@link CommandRequest}
 * without what the method fixes, its command, body and type.
 */
export type CommandOptions = Omit<
  CommandRequest,
  'command' | 'body' | 'type' | 'aggregateId'
>;

/** The options of a command that may create its aggregate, with its id or not. */
export interface CreateCommandOptions extends CommandOptions {
  /**
   * The id of the aggregate to create (decision D176); the service generates
   * one when absent.
   */
  readonly aggregateId?: string;
}

/** The lifecycle commands an aggregate may list. */
export const LifecycleCommands = {
  DELETE_AGGREGATE: 'wow.lifecycle.DeleteAggregate',
  RESTORE_AGGREGATE: 'wow.lifecycle.RestoreAggregate',
  TRANSFER_OWNER: 'wow.lifecycle.TransferOwner',
  TRANSFER_SPACE: 'wow.lifecycle.TransferSpace',
} as const;

/** A {@link LifecycleCommands} value. */
export type LifecycleCommand =
  (typeof LifecycleCommands)[keyof typeof LifecycleCommands];

/** The body of `wow.lifecycle.TransferOwner`. */
export interface TransferOwner {
  readonly ownerId: string;
}

/** The body of `wow.lifecycle.TransferSpace`. */
export interface TransferSpace {
  readonly spaceId: string;
}

/** The prefix of the system commands' names, the lifecycle commands' among them. */
const SYSTEM_PREFIX = 'wow.';

/** The aggregate id of a route's path. */
const ID = '{id}';

/** Whether `plan` waits for acceptance alone. */
function acceptedOnly(plan: WaitPlan): boolean {
  return plan.hops.length === 1 && plan.hops[0].stage === Stage.ACCEPTED;
}

/**
 * The plan `request` waits with, as Kotlin's `CommandRequest.plan`: its
 * `wait` within its `timeout`, the default plan when only a timeout is given.
 */
function planOf(request: CommandRequest): WaitPlan | undefined {
  if (request.timeout === undefined) return request.wait;
  return (request.wait ?? WaitPlan.DEFAULT).within(request.timeout);
}

/**
 * (internal) The route of `request` among `routes`, by `id` (the request's
 * `aggregateId`, none for a command whose body names its aggregate): its
 * method and path, the id in it.
 * An empty id is refused before anything is sent: it would leave the path's
 * segment empty (`/<context>/<aggregate>//…`), a route no service has.
 */
export function routeOf(
  request: CommandRequest,
  routes: readonly RouteManifest[],
  id: string | undefined,
): { method: 'POST' | 'DELETE'; path: string } {
  const route = routes.find(
    item => item.path.includes(ID) === (id !== undefined),
  );
  if (route === undefined) {
    throw new WowRequestError(
      id === undefined
        ? `${request.command} has no route without an aggregate id: set the request's aggregateId.`
        : `${request.command} has no route to an aggregate by its id: send it without an aggregateId.`,
    );
  }
  if (id === '') {
    throw new WowRequestError(
      `The path ${route.path} of ${request.command} needs id.`,
    );
  }
  const method = route.method;
  if (method !== 'POST' && method !== 'DELETE') {
    throw new WowRequestError(
      `${request.command} is routed by ${method}: a command is sent by POST or DELETE.`,
    );
  }
  return {
    method,
    path:
      id === undefined
        ? route.path
        : route.path.replace(ID, pathSegment(id, 'The aggregate id')),
  };
}

/**
 * (internal) The body `request` sends, `{}` when it has none. Of a command whose body
 * names its aggregate in `idProperty`, the route has no id: the request's
 * `aggregateId`, when it names one, is the body's too, written into a body
 * that names none.
 *
 * @throws TypeError when the body names another aggregate than the request
 */
export function bodyOf(
  request: CommandRequest,
  idProperty: string | undefined,
): object {
  const body = request.body ?? {};
  const id = request.aggregateId;
  if (idProperty === undefined || id === undefined) return body;
  const named: unknown = (body as Record<string, unknown>)[idProperty];
  if (named === undefined || named === null) {
    return { ...body, [idProperty]: id };
  }
  if (named !== id) {
    throw new WowRequestError(
      `The request names the aggregate ${id}, but the body of ${request.command} names ${String(named)}: send it without an aggregateId.`,
    );
  }
  return body;
}

/** Resolved HTTP method, target URL, and JSON body that a command request would send. */
export interface CommandRequestPreview {
  /** HTTP method (`'POST'` or `'DELETE'`). */
  readonly method: 'POST' | 'DELETE';
  /** Resolved request target URL (base path + command route path). */
  readonly target: string;
  /** Resolved request body (`undefined` for `DELETE`). */
  readonly body?: object;
}

/**
 * Resolves the HTTP method, target URL, and JSON body that `request` would send
 * against `command` without issuing any network call.
 *
 * @throws TypeError when the route or aggregate id cannot be resolved
 */
export function previewCommandRequest(
  client: WowClientOptions,
  command: CommandManifest,
  request: CommandRequest,
): CommandRequestPreview {
  const idProperty = command.idProperty;
  const route = routeOf(
    request,
    command.routes,
    idProperty === undefined ? request.aggregateId : undefined,
  );
  const body =
    route.method === 'DELETE' ? undefined : bodyOf(request, idProperty);
  return {
    method: route.method,
    target: requestTarget(client, route.path),
    ...(body === undefined ? {} : { body }),
  };
}

/** The aggregate type a full type name `context.aggregate.Command` names. */
function typeNamed(command: string): AggregateType {
  const parts = command.split('.');
  if (parts.length < 3 || parts.some(part => part === '')) {
    throw new WowRequestError(
      `${command} is not a full type name, context.aggregate.Command: name it so, or set the request's type.`,
    );
  }
  return { context: parts[0], name: parts[1] };
}

/**
 * How long the whole answer of a request waiting with `plan` may take: the
 * wait it states, its plan's timeout, else the service's default wait
 * (`defaultWaitMs`, a minute when absent), and a grace after it.
 */
function boundOf(plan: WaitPlan | undefined, client: WowClientOptions): number {
  return (
    (plan?.timeout ??
      resolveClientOptions(client).defaultWaitMs ??
      LONGEST_WAIT_MS) + ANSWER_GRACE_MS
  );
}

function commandHeaders(
  request: CommandRequest,
  plan: WaitPlan | undefined,
  requestId: string,
  accept?: string,
): Record<string, string | undefined> {
  return {
    [WowHeaders.REQUEST_ID]: requestId,
    // The default plan is the service's to pick: it sends no plan.
    [WowHeaders.WAIT]:
      plan === undefined || plan.isDefault ? undefined : formatWaitPlan(plan),
    // Every plan states its timeout, as Kotlin's client does (10 seconds
    // unless `within` or the request's `timeout` says otherwise); a request
    // with no plan leaves the service its default.
    [WowHeaders.WAIT_TIMEOUT]:
      plan === undefined ? undefined : formatWaitTimeout(plan.timeout),
    [WowHeaders.IF_MATCH]:
      request.expectedVersion === undefined
        ? undefined
        : `"${request.expectedVersion}"`,
    Accept: accept,
  };
}

/**
 * Sends commands to the command routes of a Wow service as its Manifest lists
 * them (`POST /{context}/{aggregate}/{id}/{command}`, the route without
 * `{id}` for a request that names none, `DELETE /{context}/{aggregate}/{id}`
 * for `DeleteAggregate`): the Manifest the client is given, else the
 * service's, fetched once (`GET /wow/manifest`). The TypeScript
 * `CommandClient` of Kotlin's `me.ahoo.wow.api.client`: {@link send} answers
 * once the command is accepted, {@link wait} with the result its wait plan
 * ends with, {@link stream} with one result per hop. Generated aggregate
 * clients build on it.
 *
 * `send` and `wait` resolve only a result that succeeded. A rejected one,
 * by the aggregate or at admission, rejects with a
 * {@link CommandRejectedError}; anything else that did not succeed with a
 * {@link WowProblemError} (the table on {@link CommandRejectedError} says
 * which). Every command carries a request id, the request's or a generated
 * one, and whatever it rejects with carries that id ({@link requestIdOf}).
 *
 * A command's whole answer, its head, its body and a stream's every event,
 * is bounded by the wait it states and 5 seconds more, as the Kotlin
 * client's is. Every plan states its timeout (`Wow-Wait-Timeout`): the
 * plan's own, 10 seconds unless `within` says otherwise, or the request's
 * `timeout` over it. A request with neither `wait` nor `timeout` states
 * none, so its wait is the service's default, bounded by the client's
 * {@link WowClientOptions.defaultWaitMs} (a minute when absent, the longest
 * default a service takes unless its `wow.wait.max-timeout` is raised) and
 * the same grace. The service answers `wow.wait.timeout` at the wait's end,
 * so a node that has not answered by then never will: past the bound the
 * request is aborted, its connection closed, and the call rejects with
 * `wow.command.unknown`. So does any transport failure or shorter fetcher
 * timeout before the response head, and an answer lost or unreadable after it:
 * the command may have committed, and a retry with its request id is
 * answered as the duplicate it is. So does an abort of the request's own
 * `signal` once the command was handed to the fetcher, the abort's reason its
 * cause; one before that rejects with an `AbortError` of the call's own.
 */
export class CommandClient {
  private readonly manifest: ManifestSource;
  private readonly textNumbers: ReadonlyMap<string, TextNumbers>;

  /**
   * @param options - How the service is reached
   * @param contract - The service's Manifest, and the commands' exact numbers
   */
  constructor(
    private readonly options: WowClientOptions = {},
    contract: CommandClientOptions = {},
  ) {
    this.manifest = new ManifestSource(options, contract.manifest);
    this.textNumbers = new Map(Object.entries(contract.textNumbers ?? {}));
  }

  /**
   * Sends a command and answers once it is accepted (202), within the
   * request's timeout (10 seconds without one), stated as its wait, and the
   * grace after it, as Kotlin's `CommandClient.send`. A request whose `wait` waits
   * for more rejects with a `TypeError` before it is sent: {@link wait}
   * answers with that plan's result.
   *
   * @param request - The command and how to send it
   */
  async send<R = Record<string, unknown>>(
    request: CommandRequest,
  ): Promise<CommandResult<R>> {
    return this.exchange<R>(request, () => {
      const plan = planOf(request);
      if (plan !== undefined && !plan.isDefault && !acceptedOnly(plan)) {
        throw new WowRequestError(
          `send answers on acceptance: use wait() for the plan ${formatWaitPlan(plan)}.`,
        );
      }
      const timeout = request.timeout ?? WaitPlan.DEFAULT_TIMEOUT;
      return WaitPlan.ACCEPTED.within(timeout);
    });
  }

  /**
   * Sends a command and answers the result its wait plan ends with: 200, or
   * 202 for a plan that ends at `accepted`. Without a plan, the server's
   * default: the snapshot, or the commit where the aggregate keeps no
   * snapshot (decision D69).
   *
   * @param request - The command and how to send it
   */
  wait<R = Record<string, unknown>>(
    request: CommandRequest,
  ): Promise<CommandResult<R>> {
    return this.exchange<R>(request, () => planOf(request));
  }

  /**
   * Sends a command with `Accept: text/event-stream` and answers one result
   * per hop as the wait advances, whatever its status. An admission refusal
   * rejects with its problem; a rejection after admission is the stream's
   * last result. A 2xx answer of another content type, one JSON document an
   * intermediary sent whole, is read whole, as Kotlin's client reads it: its
   * result is the stream's one result ({@link CommandResultStream}).
   *
   * @param request - The command and how to send it
   */
  async stream<R = Record<string, unknown>>(
    request: CommandRequest,
  ): Promise<CommandResultStream<R>> {
    const requestId = request.requestId ?? newRequestId();
    return withRequestId(requestId, request.signal, async () => {
      const { answer, bound } = await this.post(
        request,
        planOf(request),
        requestId,
        'text/event-stream',
      );
      return commandResults<R>(answer, requestId, bound);
    });
  }

  private async exchange<R>(
    request: CommandRequest,
    planned: () => WaitPlan | undefined,
  ): Promise<CommandResult<R>> {
    const requestId = request.requestId ?? newRequestId();
    return withRequestId(requestId, request.signal, async () => {
      let sent: { answer: Answer; bound: AnswerBound };
      try {
        sent = await this.post(request, planned(), requestId);
      } catch (error) {
        // Not sent: the abort's reason or the Manifest's answer is not the command's.
        if (error === request.signal?.reason || isUnsent(error)) throw error;
        if (
          error instanceof WowProblemError &&
          isReadableResult(error.result) &&
          error.result.status === CommandResultStatus.REJECTED &&
          error.result.error != null
        ) {
          throw new CommandRejectedError(error.result, {
            problem: error.problem,
            cause: error,
          });
        }
        // The service answers a failed result as a problem, never a 2xx
        // (#9882): keep retryable failures as WowProblemError, and drop unreadable results.
        if (
          request.throwOnFailed === true &&
          error instanceof WowProblemError &&
          error.retry === 'none' &&
          isReadableResult(error.result) &&
          error.result.status === CommandResultStatus.FAILED
        ) {
          throw new CommandFailedError(error.result, {
            problem: error.problem,
            cause: error,
          });
        }
        throw error;
      }
      const { answer, bound } = sent;
      let result: unknown;
      try {
        result = await answer.json<unknown>();
      } catch (error) {
        // Past the head: the command was taken, and its answer is lost.
        throw unanswered(
          bound,
          requestId,
          error,
          `The command's answer did not come within ${bound.ms} ms, its wait and a grace: whether it committed is unknown.`,
          "The command's answer was lost, or could not be read, after it began: whether it committed is unknown.",
        );
      } finally {
        bound.clear();
      }
      const shapeIssue = describeInvalidResultShape(result);
      if (shapeIssue !== undefined) {
        throw unknownOutcome(
          `The command's answer is no result: whether it committed is unknown. ${shapeIssue}`,
          requestId,
        );
      }
      return settled(
        result as CommandResult<R>,
        requestId,
        request.throwOnFailed === true,
      );
    });
  }

  /**
   * Sends `request` and answers its head, with the bound its whole answer
   * is held to, which the reader of its body clears.
   */
  private async post(
    request: CommandRequest,
    plan: WaitPlan | undefined,
    requestId: string,
    accept?: string,
  ): Promise<{ answer: Answer; bound: AnswerBound }> {
    const bound = new AnswerBound(boundOf(plan, this.options), request.signal);
    let declared: RoutingCommand;
    try {
      declared = await this.commandOf(request, bound.signal);
    } catch (error) {
      bound.clear();
      if (error instanceof WowProblemError) {
        // The Manifest's answer, unless it is the reason, another command's.
        if (error !== bound.reason) markUnsent(error);
      } else if (bound.passed && !(error instanceof TypeError)) {
        throw manifestBoundError(bound.ms, error);
      }
      throw error;
    }
    let prepared: PreparedCall;
    try {
      if (bound.abandoned) throw request.signal?.reason;
      if (bound.passed) throw manifestBoundError(bound.ms, bound.signal.reason);
      const idProperty = declared.idProperty;
      const route = routeOf(
        request,
        declared.routes,
        idProperty === undefined ? request.aggregateId : undefined,
      );
      const bodyNumbers = this.textNumbers.get(request.command);
      const body =
        route.method === 'DELETE' ? {} : { body: bodyOf(request, idProperty) };
      prepared = prepareCall(this.options, {
        method: route.method,
        path: route.path,
        headers: commandHeaders(request, plan, requestId, accept),
        ...body,
        numbers: { body: bodyNumbers, answer: RESULT_NUMBERS },
        requireRefusalBody: true,
        options: {
          scope: request.targetScope,
          space: request.space,
          headers: request.headers,
          attributes: request.attributes,
          wideNumbersAsText: request.wideNumbersAsText,
          ...('signal' in bound.sending ? bound.sending : {}),
        },
        ...('abortController' in bound.sending ? bound.sending : {}),
      });
      // The body's own `toJSON` may have aborted it.
      if (bound.abandoned) throw bound.reason;
    } catch (error) {
      bound.clear();
      throw error;
    }
    try {
      return { answer: await executeCall(prepared), bound };
    } catch (error) {
      bound.clear();
      // The caller's own reason is no answer, though it may be another command's.
      if (
        error !== bound.reason &&
        (error instanceof WowRequestError || error instanceof WowProblemError)
      )
        throw error;
      throw unanswered(
        bound,
        requestId,
        error,
        `The command was not answered within ${bound.ms} ms, its wait and a grace: whether it committed is unknown.`,
        'The command was not answered before a response began, or its refusal was lost after it: whether it committed is unknown.',
      );
    }
  }

  /**
   * `request`'s command as the Manifest lists it, with its routes: a domain
   * command among its aggregate's commands, by name or former name, a former
   * name listed alone or as a full type name; a system
   * command among its type's, else among its context's (a job's).
   */
  private async commandOf(
    request: CommandRequest,
    signal: AbortSignal,
  ): Promise<RoutingCommand> {
    const command = request.command;
    const system = command.startsWith(SYSTEM_PREFIX);
    const type = request.type ?? (system ? undefined : typeNamed(command));
    if (type === undefined) {
      throw new WowRequestError(
        `${command} is a system command every aggregate takes: set the request's type.`,
      );
    }
    const prefix = `${type.context}.${type.name}.`;
    const name = command.startsWith(prefix)
      ? command.slice(prefix.length)
      : command;
    const context = (await this.manifest.read(signal)).contexts.find(
      item => item.name === type.context,
    );
    const declared =
      context?.aggregates
        ?.find(aggregate => aggregate.name === type.name)
        ?.commands?.find(
          item =>
            item.name === name ||
            item.aliases?.includes(name) === true ||
            // A former name the Manifest lists as a full type name, as the
            // Kotlin client matches it (`ManifestPeers.declared`).
            item.aliases?.includes(command) === true,
        ) ??
      (system
        ? context?.commands?.find(item => item.name === name)
        : undefined);
    if (declared?.routes === undefined) {
      throw new WowRequestError(
        `The Manifest lists no command ${name} of ${type.context}.${type.name}.`,
      );
    }
    return declared;
  }
}

/**
 * The result a command was answered with, when it succeeded; else the error
 * that says why it did not, as Kotlin's `HttpCommandClient` settles one: a
 * rejected result rejects with a {@link CommandRejectedError}, a status this
 * client does not know (a newer service's) as an unknown outcome (#10379).
 */
function settled<R>(
  result: CommandResult<R>,
  requestId: string,
  throwOnFailed: boolean,
): CommandResult<R> {
  if (result.status === CommandResultStatus.REJECTED) {
    if (!isReadableResult(result)) {
      throw unknownOutcome(
        result.error == null
          ? "The command's rejected answer has no error: whether it committed is unknown."
          : "The command's rejected answer is no result: whether it committed is unknown.",
        requestId,
      );
    }
    throw new CommandRejectedError(result);
  }
  if (throwOnFailed && result.status === CommandResultStatus.FAILED) {
    if (!isReadableResult(result))
      throw unknownOutcome(
        "The command's failed answer is no result: whether it committed is unknown.",
        requestId,
      );
    throw new CommandFailedError(result);
  }
  if (!KNOWN_STATUSES.has(result.status)) {
    // Not known to have failed: said so, a caller would send it again as a new command.
    throw unknownOutcome(
      `The command was answered with the status ${result.status}, which this client does not know, so whether it committed is unknown: the service is newer than this client, so upgrade it.`,
      requestId,
      undefined,
      result as RefusedResult,
    );
  }
  return result;
}

const KNOWN_STATUSES: ReadonlySet<string> = new Set(
  Object.values(CommandResultStatus),
);
