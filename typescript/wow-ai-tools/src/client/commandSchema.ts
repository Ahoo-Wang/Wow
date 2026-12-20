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
  ToolJsonValue,
  ToolSchemaObject,
} from '../core/contract.js';
import { hasOwnKey, ownValue } from '../core/ownKeys.js';
import { snapshotKeyOf } from '../core/snapshots.js';
import { isPlainObject } from './descriptorValidation.js';
import { formatBoundedList } from './errorHintCatalog.js';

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

export const EXACT_NUMBER_FORMATS: ReadonlySet<string> = new Set([
  'int64',
  'bigint',
  'decimal',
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
        'Command payload validated against Manifest $defs; pass exact int64/bigint/decimal values as strings.',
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

export function validateSchemaValue(
  value: ToolJsonValue,
  schema: ToolJsonValue,
  path: string,
  issues: string[],
  ignoredRequired?: string,
): void {
  if (!isPlainObject(schema)) return;
  if (Array.isArray(schema.enum) && !schema.enum.includes(value)) {
    issues.push(
      `Field "${path}" must be one of: ${schema.enum.map(String).join(', ')}.`,
    );
    return;
  }

  const rawType = schema.type;
  const types = Array.isArray(rawType)
    ? rawType.filter((t): t is string => typeof t === 'string')
    : typeof rawType === 'string'
      ? [rawType]
      : [];

  if (types.length > 0) {
    const format =
      typeof schema.format === 'string' ? schema.format : undefined;
    const ok = types.some(expected => matchesJsonType(value, expected, format));
    if (!ok) {
      issues.push(
        `Field "${path}" has invalid type; expected ${types.join(' | ')}.`,
      );
      return;
    }
  }

  if (typeof value === 'string') {
    if (
      typeof schema.minLength === 'number' &&
      value.length < schema.minLength
    ) {
      issues.push(
        `Field "${path}" length must be at least ${schema.minLength}.`,
      );
    }
    if (
      typeof schema.maxLength === 'number' &&
      value.length > schema.maxLength
    ) {
      issues.push(
        `Field "${path}" length must be at most ${schema.maxLength}.`,
      );
    }
  }

  if (typeof value === 'number') {
    if (typeof schema.minimum === 'number' && value < schema.minimum) {
      issues.push(`Field "${path}" must be >= ${schema.minimum}.`);
    }
    if (typeof schema.maximum === 'number' && value > schema.maximum) {
      issues.push(`Field "${path}" must be <= ${schema.maximum}.`);
    }
  }

  if (Array.isArray(value)) {
    if (typeof schema.minItems === 'number' && value.length < schema.minItems) {
      issues.push(
        `Field "${path}" must have at least ${schema.minItems} items.`,
      );
    }
    if (typeof schema.maxItems === 'number' && value.length > schema.maxItems) {
      issues.push(
        `Field "${path}" must have at most ${schema.maxItems} items.`,
      );
    }
    if (schema.items !== undefined) {
      value.forEach((item, index) =>
        validateSchemaValue(item, schema.items, `${path}[${index}]`, issues),
      );
    }
    return;
  }

  if (isPlainObject(value)) {
    if (Array.isArray(schema.required)) {
      for (const req of schema.required) {
        if (typeof req !== 'string') continue;
        if (req === ignoredRequired) continue;
        if (ownValue(value, req) === undefined) {
          issues.push(
            `Missing required property "${path ? `${path}.${req}` : req}".`,
          );
        }
      }
    }
    const props = isPlainObject(schema.properties) ? schema.properties : {};
    for (const [key, entry] of Object.entries(value)) {
      const childPath = path ? `${path}.${key}` : key;
      if (hasOwnKey(props, key)) {
        validateSchemaValue(entry, props[key], childPath, issues);
      } else if (schema.additionalProperties === false) {
        const allowedKeys = Object.keys(props);
        const suffix =
          allowedKeys.length > 0
            ? ` Allowed properties: ${formatBoundedList(allowedKeys)}.`
            : '';
        issues.push(`Unknown property "${childPath}" is not allowed.${suffix}`);
      }
    }
  }
}

export function matchesJsonType(
  value: ToolJsonValue,
  expected: string,
  format?: string,
): boolean {
  if (expected === 'null') return value === null;
  if (expected === 'string') return typeof value === 'string';
  if (expected === 'boolean') return typeof value === 'boolean';
  if (expected === 'array') return Array.isArray(value);
  if (expected === 'object') return isPlainObject(value);
  if (expected === 'integer') {
    if (typeof value === 'number') return Number.isInteger(value);
    return (
      typeof value === 'string' &&
      format !== undefined &&
      EXACT_NUMBER_FORMATS.has(format) &&
      /^-?\d+$/.test(value)
    );
  }
  if (expected === 'number') {
    if (typeof value === 'number') return Number.isFinite(value);
    return (
      typeof value === 'string' &&
      format !== undefined &&
      EXACT_NUMBER_FORMATS.has(format) &&
      /^-?\d+(?:\.\d+)?$/.test(value)
    );
  }
  return true;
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
