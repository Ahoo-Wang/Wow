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

import { CommandClient } from '@ahoo-wang/wow-client';
import type {
  ToolConfirmationPrompt,
  ToolConfirmDecision,
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../core/contract.js';
import { newRequestId } from '@ahoo-wang/wow-client';
import type { Manifest } from '@ahoo-wang/wow-client';
import { WaitPlan } from '@ahoo-wang/wow-client';
import { toToolJsonValue } from '../core/budget.js';
import {
  commandSent,
  confirmationBodyBound,
  shownRequest,
} from './confirmationContent.js';
import { isPlainObject } from './descriptorValidation.js';
import {
  containsRedactedMarker,
  enrichClientError,
  formatBoundedList,
  suggestClosestNames,
} from './errorHints.js';
import { REDACTED_VALUE, redactToolValue } from './redact.js';
import {
  formatClientError,
  isAccessAllowed,
  rejectForbiddenArgs,
  type ResolvedManifestCommand,
  resolveManifestSchema,
  type ServiceRegistry,
  toolError,
} from './serviceRegistry.js';
import {
  ConfirmationSnapshotStore,
  snapshotKeyOf,
  stableFingerprint,
} from '../core/snapshots.js';
import {
  buildCommandConfirmationPrompt,
  buildCommandUnavailablePrompt,
  type ToolLocale,
} from './titles.js';
import type { WowCatalogAccessSubject, WowCommandPolicy } from './types.js';
import { hasOwnKey, ownValue } from '../core/ownKeys.js';

type WaitOptionName = 'default' | 'accepted' | 'committed' | 'snapshot';
type CommandResolvedMode = 'open_form' | 'direct_execute';

interface CommandConfirmationSnapshot {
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

const VALID_WAITS: ReadonlySet<string> = new Set<WaitOptionName>([
  'default',
  'accepted',
  'committed',
  'snapshot',
]);

const EXACT_NUMBER_FORMATS: ReadonlySet<string> = new Set([
  'int64',
  'bigint',
  'decimal',
]);

const WOW_COMMAND_PARAMETERS: ToolSchemaObject = {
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

function normalizeConfirmDecision(decision: ToolConfirmDecision): {
  readonly allowed: boolean;
  readonly reason?: string;
} {
  return typeof decision === 'boolean' ? { allowed: decision } : decision;
}

function resolveWaitPlan(
  waitName: WaitOptionName,
  defaultWait?: WaitPlan,
): WaitPlan {
  if (waitName === 'accepted') return WaitPlan.ACCEPTED;
  if (waitName === 'committed') return WaitPlan.COMMITTED;
  if (waitName === 'snapshot') return WaitPlan.SNAPSHOT;
  return defaultWait ?? WaitPlan.DEFAULT;
}

function validateSchemaValue(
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

function matchesJsonType(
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

function commandSnapshotKey(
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
export function createWowCommandTool(
  registry: ServiceRegistry,
  policy: WowCommandPolicy,
  options?: {
    readonly confirmationTtlMs?: number;
    readonly now?: () => number;
    readonly canAccess?: (subject: WowCatalogAccessSubject) => boolean;
    readonly locale?: ToolLocale;
  },
): WowTool {
  const now = options?.now ?? Date.now;
  const locale: ToolLocale = options?.locale ?? 'en';
  const maxBodyBytes = confirmationBodyBound(policy.maxConfirmationBodyBytes);
  const snapshots = new ConfirmationSnapshotStore<CommandConfirmationSnapshot>({
    ttlMs: options?.confirmationTtlMs,
    now,
  });

  const checkPolicyCanExecute = async (checked: {
    readonly service: string;
    readonly resolved: ResolvedManifestCommand;
    readonly aggregateId?: string;
    readonly body: ToolJsonObject;
  }): Promise<{ readonly allowed: boolean; readonly reason?: string }> => {
    if (!policy.canExecute) {
      return { allowed: true };
    }
    return normalizeConfirmDecision(
      await policy.canExecute({
        service: checked.service,
        command: checked.resolved.fullName,
        aggregateId: checked.aggregateId,
        body: checked.body,
      }),
    );
  };

  const validateAndResolve = async (
    args: ToolJsonObject,
    signal?: AbortSignal,
  ): Promise<
    | {
        readonly ok: true;
        readonly service: string;
        readonly manifest: Manifest;
        readonly resolved: ResolvedManifestCommand;
        readonly targetAggregateKey?: string;
        readonly aggregateId?: string;
        readonly expectedVersion?: number;
        readonly waitName: WaitOptionName;
        readonly preferForm: boolean;
        readonly body: ToolJsonObject;
        readonly sent: Extract<ReturnType<typeof commandSent>, { ok: true }>;
      }
    | {
        readonly ok: false;
        readonly code: string;
        readonly message: string;
        readonly hints?: readonly string[];
        readonly details?: ToolJsonValue;
      }
  > => {
    const forbidden = rejectForbiddenArgs(args);
    if (forbidden) {
      return {
        ok: false,
        code: forbidden.code,
        message: forbidden.message,
        details: forbidden.details,
        hints: [
          'Remove forbidden override keys (headers, tenant, scope, space); caller identity is injected by the host.',
        ],
      };
    }
    const commandName = args.command;
    if (typeof commandName !== 'string' || commandName.trim() === '') {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: '"command" must be a non-empty full command name.',
        hints: [
          'Call catalog_discover(action: "list", scope: "commands") to obtain exact full command names.',
        ],
      };
    }

    let targetAggregate:
      { readonly context: string; readonly name: string } | undefined;
    if (args.targetAggregate !== undefined) {
      if (
        !isPlainObject(args.targetAggregate) ||
        typeof args.targetAggregate.context !== 'string' ||
        args.targetAggregate.context.trim() === '' ||
        typeof args.targetAggregate.name !== 'string' ||
        args.targetAggregate.name.trim() === ''
      ) {
        return {
          ok: false,
          code: 'invalid_arguments',
          message:
            '"targetAggregate" must be an object with non-empty "context" and "name".',
          hints: [
            'Pass targetAggregate: { context: "<context>", name: "<aggregate>" } using canonical names from catalog_discover(action: "list", scope: "aggregates").',
          ],
        };
      }
      targetAggregate = {
        context: args.targetAggregate.context,
        name: args.targetAggregate.name,
      };
    }

    if ('waitStage' in args && args.wait === undefined) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message:
          'Use "wait" (not "waitStage") to select the command wait stage.',
        hints: [
          'Set wait to one of: "default", "accepted", "committed", or "snapshot".',
        ],
      };
    }
    const waitRaw = args.wait ?? 'default';
    if (typeof waitRaw !== 'string' || !VALID_WAITS.has(waitRaw)) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: `Invalid wait stage "${String(waitRaw)}". Expected default, accepted, committed, or snapshot.`,
        hints: [
          'Set wait to one of: "default", "accepted", "committed", or "snapshot".',
        ],
      };
    }
    const waitName = waitRaw as WaitOptionName;
    const preferForm = args.preferForm !== false;

    if (args.body !== undefined && !isPlainObject(args.body)) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: '"body" must be a JSON object.',
        hints: [
          `Pass body as a JSON object matching catalog_discover(action: "command_schema", command: "${commandName}").`,
        ],
      };
    }
    const body: ToolJsonObject =
      (args.body as ToolJsonObject | undefined) ?? {};

    if (
      args.aggregateId !== undefined &&
      (typeof args.aggregateId !== 'string' ||
        args.aggregateId.trim() === '' ||
        args.aggregateId === '.' ||
        args.aggregateId === '..')
    ) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message:
          '"aggregateId" must be a valid non-empty string (cannot be "." or "..").',
        hints: [
          'Pass a valid aggregateId string (or omit aggregateId for server-assigned creation commands).',
        ],
      };
    }
    const aggregateId =
      typeof args.aggregateId === 'string' ? args.aggregateId : undefined;
    const expectedVersion =
      typeof args.expectedVersion === 'number' &&
      Number.isInteger(args.expectedVersion) &&
      args.expectedVersion >= 0
        ? args.expectedVersion
        : undefined;

    if (args.expectedVersion !== undefined && expectedVersion === undefined) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: '"expectedVersion" must be a non-negative integer.',
        hints: [
          'Pass a non-negative integer version from wow_query(mode: "state"), or omit expectedVersion.',
        ],
      };
    }

    const serviceResolved = registry.resolve(
      typeof args.service === 'string' ? args.service : undefined,
    );
    if (!serviceResolved.ok) {
      const enriched = enrichClientError(serviceResolved.error);
      return {
        ok: false,
        code: enriched.code,
        message: enriched.message,
        hints: enriched.hints,
        details: enriched.details,
      };
    }

    const manifest = await registry.getManifestOrUndefined(
      serviceResolved.name,
      signal,
    );
    if (manifest === undefined) {
      return {
        ok: false,
        code: 'disabled',
        message: `Runtime manifest fetch is disabled for service "${serviceResolved.name}" and no static manifest was provided.`,
        hints: [
          'This service has no manifest available for command discovery; do not retry wow_command_execute on it.',
        ],
      };
    }
    const lookup = registry.findCommand(
      serviceResolved.name,
      manifest,
      commandName,
      targetAggregate,
    );
    if (lookup.status === 'not_found') {
      const suggestions = suggestClosestNames(
        commandName,
        policy.allowedCommands,
      );
      return {
        ok: false,
        code: 'not_found',
        message: `Command "${commandName}" was not found in service "${serviceResolved.name}".`,
        ...(suggestions.length > 0
          ? { details: { allowedCommands: [...suggestions] } }
          : {}),
        hints: [
          suggestions.length > 0
            ? `Call catalog_discover(action: "list", scope: "commands") to inspect exact full command names. Closest/sample allowed commands: ${suggestions.join(', ')}.`
            : 'Call catalog_discover(action: "list", scope: "commands") to obtain exact full command names.',
        ],
      };
    }
    if (lookup.status === 'ambiguous') {
      return {
        ok: false,
        code: 'ambiguous',
        message: `Command "${commandName}" matches multiple targets (${lookup.candidates.join(', ')}); pass "targetAggregate": { context, name } or a full command name.`,
        details: { candidates: [...lookup.candidates] },
        hints: [
          `Disambiguate by passing targetAggregate: { context, name } or choosing one of: ${formatBoundedList(lookup.candidates)}.`,
        ],
      };
    }
    const found = lookup.match;
    if (found.command.internal === true) {
      return {
        ok: false,
        code: 'forbidden',
        message: `Command "${found.fullName}" is internal and cannot be invoked by tools.`,
        hints: [
          'Internal commands cannot be invoked by tools; do not retry this command.',
        ],
      };
    }
    if (
      !isAccessAllowed(options?.canAccess, {
        kind: 'command',
        service: serviceResolved.name,
        context: found.context.name,
        ...(found.aggregate === undefined
          ? {}
          : { aggregate: found.aggregate.name }),
        name: found.fullName,
        id: found.fullName,
      })
    ) {
      return {
        ok: false,
        code: 'forbidden',
        message: `Access denied to command "${found.fullName}" in service "${serviceResolved.name}".`,
        hints: [
          'Caller lacks permission for this command. Do not retry the same call; inform the user.',
        ],
      };
    }
    if (!policy.allowedCommands.includes(found.fullName)) {
      const suggestions = suggestClosestNames(
        found.fullName,
        policy.allowedCommands,
      );
      return {
        ok: false,
        code: 'not_allowed',
        message: `Command "${found.fullName}" is not in allowedCommands.`,
        ...(suggestions.length > 0
          ? { details: { allowedCommands: [...suggestions] } }
          : {}),
        hints: [
          suggestions.length > 0
            ? `This command is not allowlisted; do not retry it. Allowed commands include: ${suggestions.join(', ')}.`
            : 'This command is not allowlisted by commandPolicy; do not retry it and inform the user.',
        ],
      };
    }
    if (found.destructive && policy.allowDestructive !== true) {
      return {
        ok: false,
        code: 'forbidden',
        message: `Command "${found.fullName}" is classified as ${found.safetyClass} and blocked unless allowDestructive is enabled.`,
        hints: [
          'Destructive/system commands are disabled by commandPolicy; do not retry and ask the user to perform this action manually.',
        ],
      };
    }

    const needsId =
      found.command.idProperty === undefined &&
      !found.command.routes.some(route => !route.path.includes('{id}'));
    if (needsId && aggregateId === undefined) {
      return {
        ok: false,
        code: 'validation_failed',
        message: `Command "${found.fullName}" requires an "aggregateId".`,
        hints: [
          'Pass "aggregateId" (discover existing IDs via wow_query(mode: "list" or "paged") first).',
        ],
      };
    }

    const resolvedSchema = resolveManifestSchema(
      found.command.schema,
      manifest.$defs,
    );
    const schemaIssues: string[] = [];
    validateSchemaValue(
      body,
      resolvedSchema,
      '',
      schemaIssues,
      aggregateId !== undefined ? found.command.idProperty : undefined,
    );
    if (schemaIssues.length > 0) {
      return {
        ok: false,
        code: 'validation_failed',
        message: schemaIssues.join(' '),
        details: { issues: schemaIssues },
        hints: [
          `Call catalog_discover(action: "command_schema", command: "${found.fullName}") to inspect required fields, types, and exact-number string formats (int64/bigint/decimal).`,
        ],
      };
    }

    const sent = commandSent({
      fullName: found.fullName,
      command: found.command,
      aggregateId,
      body,
      client: registry.clientOptionsOf(serviceResolved.endpoint),
      maxBodyBytes,
    });
    if (!sent.ok) {
      return { ok: false, code: sent.code, message: sent.message };
    }

    return {
      ok: true,
      service: serviceResolved.name,
      manifest,
      resolved: found,
      ...(targetAggregate === undefined
        ? {}
        : {
            targetAggregateKey: `${targetAggregate.context}.${targetAggregate.name}`,
          }),
      aggregateId,
      expectedVersion,
      waitName,
      preferForm,
      body,
      sent,
    };
  };

  return {
    name: 'wow_command_execute',
    title: 'Execute Wow Command',
    description:
      'Execute an allowlisted Wow domain command via CommandClient.wait (or open and prefill its host form when preferForm is enabled) with explicit user confirmation.',
    domain: 'wow',
    safety: 'write',
    risk: 'confirm',
    confirm: 'user',
    parameters: WOW_COMMAND_PARAMETERS,

    async precheck(args, ctx): Promise<ToolConfirmDecision> {
      try {
        const checked = await validateAndResolve(args, ctx?.signal);
        if (!checked.ok) {
          return { allowed: false, reason: checked.message };
        }
        return await checkPolicyCanExecute(checked);
      } catch (error) {
        return {
          allowed: false,
          reason: formatClientError(error, ctx?.signal).message,
        };
      }
    },

    async confirmation(args, ctx): Promise<ToolConfirmationPrompt> {
      let checked: Awaited<ReturnType<typeof validateAndResolve>>;
      try {
        checked = await validateAndResolve(args, ctx.signal);
      } catch (error) {
        return buildCommandUnavailablePrompt(
          locale,
          formatClientError(error, ctx.signal).message,
        );
      }
      if (!checked.ok) {
        return buildCommandUnavailablePrompt(locale, checked.message);
      }
      if (policy.canExecute) {
        let decision: { readonly allowed: boolean; readonly reason?: string };
        try {
          decision = await checkPolicyCanExecute(checked);
        } catch (error) {
          decision = {
            allowed: false,
            reason: formatClientError(error, ctx.signal).message,
          };
        }
        if (!decision.allowed) {
          return buildCommandUnavailablePrompt(
            locale,
            decision.reason ??
              `Command "${checked.resolved.fullName}" is forbidden by policy.`,
          );
        }
      }
      const canOpenForm =
        checked.preferForm &&
        policy.preferFormOpener?.canOpen(checked.resolved.fullName) === true;
      const resolvedMode: CommandResolvedMode = canOpenForm
        ? 'open_form'
        : 'direct_execute';
      const bodyFingerprint = stableFingerprint(checked.body);
      const key = commandSnapshotKey(
        ctx,
        checked.service,
        checked.resolved.fullName,
        checked.aggregateId,
        bodyFingerprint,
      );
      snapshots.put(
        key,
        {
          service: checked.service,
          command: checked.resolved.fullName,
          targetAggregateKey: checked.targetAggregateKey,
          aggregateId: checked.aggregateId,
          expectedVersion: checked.expectedVersion,
          waitName: checked.waitName,
          preferForm: checked.preferForm,
          bodyFingerprint,
          resolvedMode,
          shown: shownRequest(checked.sent),
          shownAt: now(),
        },
        ctx.signal,
      );

      const summary =
        typeof args.summary === 'string' && args.summary.trim() !== ''
          ? args.summary.trim()
          : undefined;
      const { resolved, sent } = checked;
      const openForm = resolvedMode === 'open_form';
      return buildCommandConfirmationPrompt(locale, {
        service: checked.service,
        command: resolved.fullName,
        target:
          resolved.aggregate === undefined
            ? resolved.context.name
            : `${resolved.context.name}.${resolved.aggregate.name}`,
        targetIsContext: resolved.aggregate === undefined,
        aggregateId: sent.aggregateId,
        expectedVersion: checked.expectedVersion,
        ...(openForm ? {} : { endpoint: sent.endpoint }),
        summary,
        payload: openForm ? stableFingerprint(checked.body) : sent.payload,
        waitName: checked.waitName,
        openForm,
        destructive: resolved.destructive,
      });
    },

    async discardConfirmation(args, ctx): Promise<void> {
      if (ctx.callId !== undefined && ctx.callId !== '') {
        snapshots.delete(snapshotKeyOf(ctx));
        return;
      }
      const checked = await validateAndResolve(args, ctx.signal);
      if (checked.ok) {
        snapshots.delete(
          commandSnapshotKey(
            ctx,
            checked.service,
            checked.resolved.fullName,
            checked.aggregateId,
            stableFingerprint(checked.body),
          ),
        );
      }
    },

    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);

      if (ctx.confirmedAt === undefined) {
        return toToolJsonValue(
          toolError(
            'confirmation_required',
            'Explicit user confirmation is required before executing a command.',
            {
              hints: [
                'Present the confirmation prompt to the user first and execute only after confirmation succeeds.',
              ],
            },
          ),
        );
      }

      try {
        const checked = await validateAndResolve(args, ctx.signal);
        if (!checked.ok) {
          return toToolJsonValue(
            toolError(checked.code, checked.message, {
              hints: checked.hints,
              details: checked.details,
            }),
          );
        }

        const bodyFingerprint = stableFingerprint(checked.body);
        const key = commandSnapshotKey(
          ctx,
          checked.service,
          checked.resolved.fullName,
          checked.aggregateId,
          bodyFingerprint,
        );
        const snapshot = snapshots.consume(key);

        if (policy.canExecute) {
          let decision: { readonly allowed: boolean; readonly reason?: string };
          try {
            decision = await checkPolicyCanExecute(checked);
          } catch (error) {
            const formatted = formatClientError(error, ctx.signal);
            return toToolJsonValue(
              formatted.code === 'aborted'
                ? formatted
                : toolError('forbidden', formatted.message, {
                    hints: [
                      'Host command execution precheck failed; do not retry without resolving the policy error.',
                    ],
                  }),
            );
          }
          if (!decision.allowed) {
            return toToolJsonValue(
              toolError(
                'forbidden',
                decision.reason ??
                  `Command "${checked.resolved.fullName}" is forbidden by policy.`,
                {
                  hints: [
                    'Host policy blocked this command; do not retry the same call and inform the user.',
                  ],
                },
              ),
            );
          }
        }

        if (!snapshot) {
          return toToolJsonValue(
            toolError(
              'stale_confirmation',
              'Confirmation snapshot is missing or expired. Request confirmation again.',
              {
                hints: [
                  'Request a fresh confirmation prompt with the intended command arguments before calling execute.',
                ],
              },
            ),
          );
        }

        const matchesSnapshot =
          ctx.confirmedAt >= snapshot.shownAt &&
          snapshot.service === checked.service &&
          snapshot.command === checked.resolved.fullName &&
          snapshot.targetAggregateKey === checked.targetAggregateKey &&
          snapshot.aggregateId === checked.aggregateId &&
          snapshot.expectedVersion === checked.expectedVersion &&
          snapshot.waitName === checked.waitName &&
          snapshot.preferForm === checked.preferForm &&
          snapshot.bodyFingerprint === bodyFingerprint &&
          snapshot.shown === shownRequest(checked.sent);
        if (!matchesSnapshot) {
          return toToolJsonValue(
            toolError(
              'stale_confirmation',
              'Command arguments changed after user confirmation. Aborting execution.',
              {
                hints: [
                  'Re-run confirmation with the exact updated arguments and obtain fresh user approval.',
                ],
              },
            ),
          );
        }

        if (snapshot.resolvedMode === 'open_form') {
          if (
            !policy.preferFormOpener ||
            !policy.preferFormOpener.canOpen(checked.resolved.fullName)
          ) {
            return toToolJsonValue(
              toolError(
                'stale_confirmation',
                'The command form is no longer available; refusing to fall back to direct command execution.',
                {
                  hints: [
                    'Re-request confirmation (pass preferForm: false only if direct HTTP execution is intended and allowed).',
                  ],
                },
              ),
            );
          }
          const opened = await policy.preferFormOpener.open({
            command: checked.resolved.fullName,
            ...(checked.aggregateId === undefined
              ? {}
              : { aggregateId: checked.aggregateId }),
            initialValues: checked.body,
            signal: ctx.signal,
          });
          if (!opened.ok) {
            return toToolJsonValue(
              toolError('failed', opened.message, {
                hints: [
                  'Opening the host command form failed; inspect the error message or inform the user.',
                ],
              }),
            );
          }
          return {
            ok: true,
            mode: 'opened_form',
            service: checked.service,
            command: checked.resolved.fullName,
            formId: opened.formId,
            title: opened.title,
          };
        }

        const endpoint = registry.resolve(checked.service);
        if (!endpoint.ok) {
          return toToolJsonValue(endpoint.error);
        }

        const commandClient = new CommandClient(
          registry.clientOptionsOf(endpoint.endpoint),
          {
            manifest: checked.manifest,
            ...(endpoint.endpoint.bodyNumbers === undefined
              ? {}
              : { textNumbers: endpoint.endpoint.bodyNumbers }),
          },
        );
        const requestId = newRequestId();
        const waitPlan = resolveWaitPlan(checked.waitName, policy.defaultWait);
        const aggregateType =
          checked.resolved.command.system === true &&
          checked.resolved.aggregate !== undefined
            ? {
                context: checked.resolved.context.name,
                name: checked.resolved.aggregate.name,
              }
            : undefined;

        const result = await commandClient.wait({
          command: checked.resolved.fullName,
          body: checked.body,
          ...(checked.aggregateId === undefined
            ? {}
            : { aggregateId: checked.aggregateId }),
          ...(aggregateType === undefined ? {} : { type: aggregateType }),
          ...(checked.expectedVersion === undefined
            ? {}
            : { expectedVersion: checked.expectedVersion }),
          wait: waitPlan,
          requestId,
          throwOnFailed: true,
          signal: ctx.signal,
        });

        const redactedResults = redactToolValue(
          toToolJsonValue(result.results),
        );
        const warnings: string[] = [];
        if (result.duplicate) {
          warnings.push(
            'Command was deduplicated as an already-committed request (duplicate: true); no duplicate state change was applied.',
          );
        }
        if (containsRedactedMarker(redactedResults, REDACTED_VALUE)) {
          warnings.push(
            'One or more sensitive fields in command results were redacted ([REDACTED]).',
          );
        }

        return {
          ok: true,
          mode: 'executed',
          service: checked.service,
          command: checked.resolved.fullName,
          commandId: result.commandId,
          requestId: result.requestId,
          aggregateId: result.ref.id,
          version: result.version ?? null,
          status: result.status,
          duplicate: result.duplicate,
          results: redactedResults,
          ...(warnings.length > 0 ? { warnings } : {}),
        };
      } catch (error) {
        return toToolJsonValue(
          enrichClientError(formatClientError(error, ctx.signal), {
            command:
              typeof args.command === 'string' ? args.command : undefined,
          }),
        );
      }
    },
  };
}
