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
import {
  entityTag,
  newRequestId,
  pathSegment,
  type RequestOptions,
  send,
  withRequestId,
  type WowClientOptions,
  WowHeaders,
} from './http.js';
import { readQueryJson } from './queries.js';
import type { ShapeField } from './streams.js';
import { formatWaitPlan, formatWaitTimeout, WaitPlan } from './wait.js';
import type {
  AccessValues,
  CommandResult,
  DatasetEntry,
  Snapshot,
} from './wire.js';

/**
 * One input property of a dataset reference command's flat body.
 *
 * @experimental
 */
export interface CommandInput {
  /** Property name in the command body. */
  readonly name: string;
  /** JSON Schema primitive type of the input. */
  readonly type: 'string' | 'number' | 'integer' | 'boolean' | (string & {});
  /** Whether the input must be supplied. */
  readonly required: boolean;
  /** Whether `null` is an accepted value. */
  readonly nullable?: boolean;
  /** Enumerated choices when the input is restricted to fixed values. */
  readonly options?: readonly string[] | null;
  /** Human-readable description of the input. */
  readonly description?: string | null;
  /**
   * Optional JSON Schema format such as `int64`, `bigint`, or `decimal`
   * indicating exact-number serialization.
   */
  readonly format?: string | null;
}

/**
 * One command offered on the aggregate a dataset reference field points to.
 *
 * @experimental
 */
export interface ReferenceCommand {
  /** Command name accepted by `POST {actionsPath}/{field}/{command}`. */
  readonly name: string;
  /** Human-readable description of the command, when declared. */
  readonly description?: string | null;
  /** Flat input parameters of the command body. */
  readonly inputs: readonly CommandInput[];
}

/**
 * One reference field of a dataset, the target aggregate it points to,
 * whether live state preview is available, and the commands offered on it.
 *
 * @experimental
 */
export interface ReferenceField {
  /** Logical field path on the dataset row holding the target aggregate id. */
  readonly field: string;
  /** Optional display label for the reference entity. */
  readonly label?: string | null;
  /** Bounded context of the referenced aggregate. */
  readonly context: string;
  /** Name of the referenced aggregate. */
  readonly aggregate: string;
  /** Optional sibling field path holding the target aggregate's tenant id. */
  readonly tenantField?: string | null;
  /**
   * Whether live state preview is enabled at the relative subpath
   * `GET {actionsPath}/{field}/state?id={id}&tenantId={tenantId?}`.
   */
  readonly statePreview?: boolean;
  /** Commands offered on the referenced aggregate. */
  readonly commands: readonly ReferenceCommand[];
}

/**
 * What `GET {actionsPath}` answers: the reference fields of a dataset and
 * their available row commands.
 *
 * @experimental
 */
export interface ReferenceActions {
  /** `{context}.{dataset}` identifier of the dataset. */
  readonly dataset: string;
  /** Reference fields exposing row actions or state preview. */
  readonly fields: readonly ReferenceField[];
}

/**
 * Conditional read result of `GET {actionsPath}` (`ETag` / `304`): the
 * discovered actions and current entity tag, or `notModified` when the
 * caller's version is still current.
 *
 * @experimental
 */
export type ReferenceActionsResult =
  | {
      readonly notModified: false;
      readonly version?: string;
      readonly actions: ReferenceActions;
    }
  | {
      readonly notModified: true;
      readonly version: string;
    };

/**
 * Identifies the target aggregate instance for a dataset row action or live
 * state preview.
 *
 * @experimental
 */
export interface DatasetActionTarget {
  /** Target aggregate id read from the dataset row's reference field. */
  readonly id: string;
  /** Target aggregate tenant id, when cross-tenant or explicitly supplied. */
  readonly tenantId?: string;
}

/**
 * Request body sent to `POST {actionsPath}/{field}/{command}`.
 *
 * @experimental
 */
export interface DatasetActionRequest {
  /** The target aggregate instance to send the command to. */
  readonly target: DatasetActionTarget;
  /** Command payload properties; `{}` when omitted. */
  readonly body?: Readonly<Record<string, unknown>>;
}

/**
 * Options for {@link DatasetActionsClient.send}: forwards `Wow-Request-Id`,
 * `Wow-Wait` / `Wow-Wait-Timeout`, `If-Match`, exact-number marks for the
 * command payload, and standard request options.
 *
 * @experimental
 */
export interface DatasetActionSendOptions extends RequestOptions {
  /** `Wow-Request-Id`; generated with {@link newRequestId} when absent. */
  readonly requestId?: string;
  /** How far to wait for the command (`Wow-Wait`). */
  readonly wait?: WaitPlan;
  /** How long to wait in milliseconds, overriding the plan's timeout. */
  readonly timeout?: number;
  /** Expected aggregate version sent as `If-Match: "<version>"`. */
  readonly expectedVersion?: number;
  /** Exact-number marks for serializing `body` properties as unquoted numbers. */
  readonly textNumbers?: TextNumbers;
}

/**
 * Identifies a dataset's actions route: either a {@link DatasetEntry} (using
 * its authoritative `actionsPath`) or an `actionsPath` string directly.
 *
 * @experimental
 */
export type DatasetActionsSource = Pick<DatasetEntry, 'actionsPath'> | string;

const REFERENCE_ACTIONS_FIELDS: readonly ShapeField[] = [
  ['dataset', 'string', value => typeof value === 'string'],
  ['fields', 'array', Array.isArray],
];

function resolveActionsPath(entryOrPath: DatasetActionsSource): string {
  const raw =
    typeof entryOrPath === 'string' ? entryOrPath : entryOrPath.actionsPath;
  if (typeof raw !== 'string' || raw.trim() === '') {
    throw new TypeError(
      'Dataset actionsPath is required to call dataset reference actions.',
    );
  }
  return raw.replace(/\/+$/, '');
}

function requireTargetId(target: DatasetActionTarget): string {
  if (typeof target.id !== 'string' || target.id === '') {
    throw new TypeError('The target aggregate id must be a non-empty string.');
  }
  return target.id;
}

function resolveWaitPlan(
  options?: DatasetActionSendOptions,
): WaitPlan | undefined {
  if (options?.timeout === undefined) return options?.wait;
  return (options.wait ?? WaitPlan.DEFAULT).within(options.timeout);
}

/**
 * Client for dataset reference row actions and live state preview
 * (`GET {actionsPath}`, `POST {actionsPath}/{field}/{command}`, and
 * `GET {actionsPath}/{field}/state?id={id}&tenantId={tenantId?}`).
 *
 * Treats `actionsPath` as an authoritative route prefix (supporting federated
 * BFF rewritten prefixes) and always resolves state preview via the relative
 * `{actionsPath}/{field}/state` subpath.
 *
 * @experimental
 */
export class DatasetActionsClient {
  /** @param options - How the service or BFF is reached */
  constructor(private readonly options: WowClientOptions = {}) {}

  /**
   * Lists the reference row actions declared for a dataset (`GET {actionsPath}`),
   * conditionally on a previously held `ETag` `version`.
   */
  async list(
    entryOrPath: DatasetActionsSource,
    version?: string,
    options?: RequestOptions,
  ): Promise<ReferenceActionsResult> {
    const basePath = resolveActionsPath(entryOrPath);
    const answer = await send(this.options, {
      method: 'GET',
      path: basePath,
      headers: {
        [WowHeaders.IF_NONE_MATCH]:
          version === undefined ? undefined : `"${version}"`,
      },
      numbers: {},
      options,
      notModified: true,
    });
    const tag = entityTag(answer.response);
    if (answer.response.status === 304) {
      return { notModified: true, version: tag ?? version ?? '' };
    }
    return {
      notModified: false,
      ...(tag === undefined ? {} : { version: tag }),
      actions: await readQueryJson<ReferenceActions>(
        answer,
        'reference actions',
        REFERENCE_ACTIONS_FIELDS,
      ),
    };
  }

  /**
   * Sends a row command (`POST {actionsPath}/{field}/{command}`) carrying
   * `{ target: { id, tenantId? }, body }` and forwarding `Wow-Request-Id`,
   * `Wow-Wait` / `Wow-Wait-Timeout`, and `If-Match`. Preserves the owning
   * service's `CommandResult` on success and `WowProblemError` on refusal.
   */
  async send<R = Record<string, unknown>>(
    entryOrPath: DatasetActionsSource,
    field: string,
    command: string,
    request: DatasetActionRequest,
    options?: DatasetActionSendOptions,
  ): Promise<CommandResult<R>> {
    const basePath = resolveActionsPath(entryOrPath);
    const fieldSeg = pathSegment(field, 'The reference field');
    const commandSeg = pathSegment(command, 'The command');
    const id = requireTargetId(request.target);
    const requestId = options?.requestId ?? newRequestId();
    const plan = resolveWaitPlan(options);
    const payload = {
      target:
        request.target.tenantId === undefined
          ? { id }
          : { id, tenantId: request.target.tenantId },
      body: request.body ?? {},
    };
    return withRequestId(requestId, async () => {
      const answer = await send(this.options, {
        method: 'POST',
        path: `${basePath}/${fieldSeg}/${commandSeg}`,
        headers: {
          [WowHeaders.REQUEST_ID]: requestId,
          [WowHeaders.WAIT]:
            plan === undefined || plan.isDefault
              ? undefined
              : formatWaitPlan(plan),
          [WowHeaders.WAIT_TIMEOUT]:
            plan === undefined ? undefined : formatWaitTimeout(plan.timeout),
          [WowHeaders.IF_MATCH]:
            options?.expectedVersion === undefined
              ? undefined
              : `"${options.expectedVersion}"`,
        },
        body: payload,
        numbers:
          options?.textNumbers === undefined
            ? {}
            : { body: { body: options.textNumbers } },
        options,
      });
      return answer.json<CommandResult<R>>();
    });
  }

  /**
   * Reads the live aggregate state preview for a dataset row via the relative
   * convention subpath `GET {actionsPath}/{field}/state?id={id}&tenantId={tenantId?}`.
   */
  async readState<S = unknown, A = AccessValues>(
    entryOrPath: DatasetActionsSource,
    field: string,
    target: DatasetActionTarget,
    options?: RequestOptions,
  ): Promise<Snapshot<S, A>> {
    const basePath = resolveActionsPath(entryOrPath);
    const fieldSeg = pathSegment(field, 'The reference field');
    const id = requireTargetId(target);
    const answer = await send(this.options, {
      method: 'GET',
      path: `${basePath}/${fieldSeg}/state`,
      query: {
        id,
        ...(target.tenantId === undefined ? {} : { tenantId: target.tenantId }),
      },
      numbers: {},
      options,
    });
    return answer.json<Snapshot<S, A>>();
  }
}
