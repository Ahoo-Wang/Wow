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

import { CommandClient } from '../commands.js';
import type {
  ToolConfirmationPrompt,
  ToolConfirmDecision,
  ToolJsonObject,
  ToolJsonValue,
  ToolSchemaObject,
  WowTool,
} from '../dsl/toolContract.js';
import { newRequestId } from '../http.js';
import type { Manifest } from '../manifestTypes.js';
import { WaitPlan } from '../wait.js';
import { toToolJsonValue, truncateTextToBudget } from './budget.js';
import { isPlainObject } from './descriptorValidation.js';
import { redactToolValue } from './redact.js';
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
} from './snapshots.js';
import {
  buildCommandConfirmationPrompt,
  buildCommandUnavailablePrompt,
  type ToolLocale,
} from './titles.js';
import type { WowCatalogAccessSubject, WowCommandPolicy } from './types.js';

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
        if (!(req in value) || value[req] === undefined) {
          issues.push(
            `Missing required property "${path ? `${path}.${req}` : req}".`,
          );
        }
      }
    }
    const props = isPlainObject(schema.properties) ? schema.properties : {};
    for (const [key, entry] of Object.entries(value)) {
      const childPath = path ? `${path}.${key}` : key;
      if (key in props) {
        validateSchemaValue(entry, props[key], childPath, issues);
      } else if (schema.additionalProperties === false) {
        issues.push(`Unknown property "${childPath}" is not allowed.`);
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
      }
    | { readonly ok: false; readonly code: string; readonly message: string }
  > => {
    const forbidden = rejectForbiddenArgs(args);
    if (forbidden) {
      return { ok: false, code: forbidden.code, message: forbidden.message };
    }
    const commandName = args.command;
    if (typeof commandName !== 'string' || commandName.trim() === '') {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: '"command" must be a non-empty full command name.',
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
        };
      }
      targetAggregate = {
        context: args.targetAggregate.context,
        name: args.targetAggregate.name,
      };
    }

    const waitRaw = args.wait ?? 'default';
    if (typeof waitRaw !== 'string' || !VALID_WAITS.has(waitRaw)) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: `Invalid wait stage "${String(waitRaw)}". Expected default, accepted, committed, or snapshot.`,
      };
    }
    const waitName = waitRaw as WaitOptionName;
    const preferForm = args.preferForm !== false;

    if (args.body !== undefined && !isPlainObject(args.body)) {
      return {
        ok: false,
        code: 'invalid_arguments',
        message: '"body" must be a JSON object.',
      };
    }
    const body: ToolJsonObject =
      (args.body as ToolJsonObject | undefined) ?? {};

    const aggregateId =
      typeof args.aggregateId === 'string' && args.aggregateId !== ''
        ? args.aggregateId
        : undefined;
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
      };
    }

    const serviceResolved = registry.resolve(
      typeof args.service === 'string' ? args.service : undefined,
    );
    if (!serviceResolved.ok) {
      return {
        ok: false,
        code: serviceResolved.error.code,
        message: serviceResolved.error.message,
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
      };
    }
    const lookup = registry.findCommand(
      serviceResolved.name,
      manifest,
      commandName,
      targetAggregate,
    );
    if (lookup.status === 'not_found') {
      return {
        ok: false,
        code: 'not_found',
        message: `Command "${commandName}" was not found in service "${serviceResolved.name}".`,
      };
    }
    if (lookup.status === 'ambiguous') {
      return {
        ok: false,
        code: 'ambiguous',
        message: `Command "${commandName}" matches multiple targets (${lookup.candidates.join(', ')}); pass "targetAggregate": { context, name } or a full command name.`,
      };
    }
    const found = lookup.match;
    if (found.command.internal === true) {
      return {
        ok: false,
        code: 'forbidden',
        message: `Command "${found.fullName}" is internal and cannot be invoked by tools.`,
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
      };
    }
    if (!policy.allowedCommands.includes(found.fullName)) {
      return {
        ok: false,
        code: 'not_allowed',
        message: `Command "${found.fullName}" is not in allowedCommands.`,
      };
    }
    if (found.destructive && policy.allowDestructive !== true) {
      return {
        ok: false,
        code: 'forbidden',
        message: `Command "${found.fullName}" is classified as ${found.safetyClass} and blocked unless allowDestructive is enabled.`,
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
      };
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
    };
  };

  return {
    name: 'wow_command_execute',
    title: 'Execute Wow Command',
    description:
      'Execute an allowlisted Wow domain command via CommandClient.wait (or open and prefill its host form when preferForm is enabled) with explicit user confirmation.',
    domain: 'wow',
    safety: 'write',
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
      const checked = await validateAndResolve(args, ctx.signal);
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
          shownAt: now(),
        },
        ctx.signal,
      );

      const summary =
        typeof args.summary === 'string' && args.summary.trim() !== ''
          ? args.summary.trim()
          : undefined;
      const redactedPreview = truncateTextToBudget(
        JSON.stringify(redactToolValue(checked.body)),
        512,
      );
      return buildCommandConfirmationPrompt(locale, {
        service: checked.service,
        command: checked.resolved.fullName,
        aggregateId: checked.aggregateId,
        expectedVersion: checked.expectedVersion,
        summary,
        payloadPreview: redactedPreview,
        waitName: checked.waitName,
        openForm: resolvedMode === 'open_form',
        destructive: checked.resolved.destructive,
      });
    },

    async execute(args, ctx): Promise<ToolJsonValue> {
      const forbidden = rejectForbiddenArgs(args);
      if (forbidden) return toToolJsonValue(forbidden);

      if (ctx.confirmedAt === undefined) {
        return toToolJsonValue(
          toolError(
            'confirmation_required',
            'Explicit user confirmation is required before executing a command.',
          ),
        );
      }

      try {
        const checked = await validateAndResolve(args, ctx.signal);
        if (!checked.ok) {
          return toToolJsonValue(toolError(checked.code, checked.message));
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
                : toolError('forbidden', formatted.message),
            );
          }
          if (!decision.allowed) {
            return toToolJsonValue(
              toolError(
                'forbidden',
                decision.reason ??
                  `Command "${checked.resolved.fullName}" is forbidden by policy.`,
              ),
            );
          }
        }

        if (!snapshot) {
          return toToolJsonValue(
            toolError(
              'stale_confirmation',
              'Confirmation snapshot is missing or expired. Request confirmation again.',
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
          snapshot.bodyFingerprint === bodyFingerprint;
        if (!matchesSnapshot) {
          return toToolJsonValue(
            toolError(
              'stale_confirmation',
              'Command arguments changed after user confirmation. Aborting execution.',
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
            return toToolJsonValue(toolError('failed', opened.message));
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
          results: redactToolValue(toToolJsonValue(result.results)),
        };
      } catch (error) {
        return toToolJsonValue(formatClientError(error, ctx.signal));
      }
    },
  };
}
