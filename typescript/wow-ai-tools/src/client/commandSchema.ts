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

import { WaitPlan } from '@ahoo-wang/wow-client';
import type {
  ToolConfirmDecision,
  ToolSchemaObject,
} from '../core/contract.js';
import { snapshotKeyOf } from '../core/snapshots.js';

export type WaitOptionName = 'default' | 'accepted' | 'committed' | 'snapshot';
export type CommandResolvedMode = 'open_form' | 'direct_execute';

export interface CommandConfirmationSnapshot {
  readonly service: string;
  readonly command: string;
  readonly targetAggregateKey?: string;
  readonly aggregateId?: string;
  readonly expectedVersion?: number;
  readonly waitName: WaitOptionName;
  readonly preferForm: boolean;
  readonly bodyFingerprint: string;
  readonly resolvedMode: CommandResolvedMode;
  /** What the prompt showed of the request: its endpoint and body. */
  readonly shown: string;
  readonly shownAt: number;
}

export const VALID_WAITS: ReadonlySet<string> = new Set<WaitOptionName>([
  'default',
  'accepted',
  'committed',
  'snapshot',
]);

export const WOW_COMMAND_PARAMETERS: ToolSchemaObject = {
  type: 'object',
  additionalProperties: false,
  required: ['command'],
  properties: {
    service: {
      type: 'string',
      description: 'Optional logical service name in a multi-service setup.',
    },
    command: {
      type: 'string',
      description:
        'Full command name (e.g. crm.customer.CreateCustomer). Inspect its schema with catalog_discover first.',
    },
    targetAggregate: {
      type: 'object',
      additionalProperties: false,
      required: ['context', 'name'],
      properties: {
        context: { type: 'string' },
        name: { type: 'string' },
      },
      description:
        'Optional aggregate disambiguator required when a system/lifecycle command is declared on multiple aggregates.',
    },
    aggregateId: {
      type: 'string',
      description:
        'Target aggregate ID; omit for creation commands with server-assigned IDs or owner-sourced aggregates.',
    },
    body: {
      type: 'object',
      description:
        'Command payload validated against Manifest $defs. Pass the digits of every int64/bigint/decimal value, or integer without a format where no text may stand too, as a string ("19.90"), as you read them: a JSON number there is refused unless it is a whole number up to 9007199254740991, and one rounded to a whole number before it came here cannot be told.',
    },
    expectedVersion: {
      type: 'integer',
      minimum: 0,
      description:
        'Optional optimistic concurrency version mapped to If-Match.',
    },
    wait: {
      type: 'string',
      enum: ['default', 'accepted', 'committed', 'snapshot'],
      description: 'Wait stage mapped to V10 WaitPlan (defaults to "default").',
    },
    preferForm: {
      type: 'boolean',
      description:
        'When true (default), opens and prefills the host command form if available instead of sending a raw HTTP command.',
    },
    summary: {
      type: 'string',
      maxLength: 200,
      description: 'Short user-facing summary of the intent for confirmation.',
    },
  },
};

export function normalizeConfirmDecision(decision: ToolConfirmDecision): {
  readonly allowed: boolean;
  readonly reason?: string;
} {
  return typeof decision === 'boolean' ? { allowed: decision } : decision;
}

export function resolveWaitPlan(
  waitName: WaitOptionName,
  defaultWait?: WaitPlan,
): WaitPlan {
  if (waitName === 'accepted') return WaitPlan.ACCEPTED;
  if (waitName === 'committed') return WaitPlan.COMMITTED;
  if (waitName === 'snapshot') return WaitPlan.SNAPSHOT;
  return defaultWait ?? WaitPlan.DEFAULT;
}

export function commandSnapshotKey(
  ctx: { readonly turnId?: string; readonly callId?: string },
  service: string,
  command: string,
  aggregateId: string | undefined,
  bodyFingerprint: string,
): string {
  return snapshotKeyOf(
    ctx,
    `${service}:${command}:${aggregateId ?? ''}:${bodyFingerprint}`,
  );
}

/**
 * Builds the P2 `wow_command_execute` tool enforcing fail-closed allowlists,
 * Manifest `$defs` validation, `preferForm` mode freezing, and anti-TOCTOU
 * confirmation verification.
 */
