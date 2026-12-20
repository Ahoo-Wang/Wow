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

import type { Manifest } from '@ahoo-wang/wow-client';
import type { ToolJsonObject, ToolJsonValue } from '../core/contract.js';
import { VALID_WAITS, validateSchemaValue, type WaitOptionName } from './commandSchema.js';
import { commandSent } from './confirmationContent.js';
import { isPlainObject } from './descriptorValidation.js';
import { enrichClientError, formatBoundedList, suggestClosestNames } from './errorHints.js';
import { isAccessAllowed, rejectForbiddenArgs, type ResolvedManifestCommand, resolveManifestSchema, type ServiceRegistry } from './serviceRegistry.js';
import type { WowCatalogAccessSubject, WowCommandPolicy } from './types.js';

export async function validateAndResolveCommand(
  deps: {
    readonly registry: ServiceRegistry;
    readonly policy: WowCommandPolicy;
    readonly maxBodyBytes: number;
    readonly canAccess?: (subject: WowCatalogAccessSubject) => boolean;
  },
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
  > {
  const { registry, policy, maxBodyBytes, canAccess } = deps;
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
      !isAccessAllowed(canAccess, {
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
}
