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
import { normalizeConfirmDecision } from '../core/approval.js';
import { toToolJsonValue } from '../core/budget.js';
import { confirmationBodyBound } from '../core/confirmationContent.js';
import {
  type ConfirmedPlanOutcome,
  defineConfirmedTool,
} from '../core/confirmedTool.js';
import type {
  ToolJsonObject,
  WowTool,
  WowToolErrorCode,
} from '../core/contract.js';
import { stableFingerprint } from '../core/snapshots.js';
import {
  type CommandConfirmationSnapshot,
  type CommandResolvedMode,
  commandSnapshotKey,
  resolveWaitPlan,
  WOW_COMMAND_PARAMETERS,
} from './commandSchema.js';
import { validateAndResolveCommand } from './commandValidation.js';
import { shownRequest } from './confirmationContent.js';
import { containsRedactedMarker, enrichClientError } from './errorHints.js';
import { sentText } from './exactNumbers.js';
import { readOptions } from './readOptions.js';
import { REDACTED_VALUE, redactToolValue } from './redact.js';
import { rejectForbiddenArgs } from './registryErrors.js';
import { SentWrites } from './sentWrites.js';
import {
  formatClientError,
  type ResolvedManifestCommand,
  type ServiceRegistry,
  toolError,
} from './serviceRegistry.js';
import {
  buildCommandConfirmationPrompt,
  buildCommandUnavailablePrompt,
  type ToolLocale,
} from './titles.js';
import type { WowCatalogAccessSubject, WowCommandPolicy } from './types.js';

type ValidatedCommand = Extract<
  Awaited<ReturnType<typeof validateAndResolveCommand>>,
  { readonly ok: true }
>;

type FrozenCommand = Omit<CommandConfirmationSnapshot, 'shownAt'>;

interface PlannedCommand {
  readonly checked: ValidatedCommand;
  readonly bodyFingerprint: string;
  readonly resolvedMode: CommandResolvedMode;
}

/**
 * Builds the `wow_command_execute` tool with allowlist enforcement,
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
  const locale: ToolLocale = options?.locale ?? 'en';
  const maxBodyBytes = confirmationBodyBound(policy.maxConfirmationBodyBytes);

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

  const validateAndResolve = (args: ToolJsonObject, signal?: AbortSignal) =>
    validateAndResolveCommand(
      { registry, policy, maxBodyBytes, canAccess: options?.canAccess },
      args,
      signal,
    );

  const writes = new SentWrites();

  return defineConfirmedTool<ToolJsonObject, PlannedCommand, FrozenCommand>({
    name: 'wow_command_execute',
    title: 'Execute Wow Command',
    description:
      'Execute an allowlisted Wow domain command via CommandClient.wait (or open and prefill its host form when preferForm is enabled) with explicit user confirmation.',
    domain: 'wow',
    risk: 'confirm',
    parameters: WOW_COMMAND_PARAMETERS,
    now: options?.now,
    ttlMs: options?.confirmationTtlMs,
    abortedMessage: 'Command execution was aborted.',
    abortedHint: 'Request was cancelled by the caller.',
    confirmationRequiredMessage:
      'Explicit user confirmation is required before executing a command.',
    confirmationRequiredHint:
      'Present the confirmation prompt to the user first and execute only after confirmation succeeds.',
    staleMissingMessage:
      'Confirmation snapshot is missing or expired. Request confirmation again.',
    staleMissingHint:
      'Request a fresh confirmation prompt with the intended command arguments before calling execute.',
    staleChangedMessage:
      'Command arguments changed after user confirmation. Aborting execution.',
    staleHint:
      'Re-run confirmation with the exact updated arguments and obtain fresh user approval.',

    beforeExecute: args => {
      const forbidden = rejectForbiddenArgs(args);
      return forbidden
        ? (toToolJsonValue(forbidden) as ToolJsonObject)
        : undefined;
    },

    plan: async (
      args,
      ctx,
      phase,
    ): Promise<ConfirmedPlanOutcome<PlannedCommand>> => {
      let checked: Awaited<ReturnType<typeof validateAndResolve>>;
      try {
        checked = await validateAndResolve(args, ctx.signal);
      } catch (error) {
        const formatted = formatClientError(error, ctx.signal);
        if (phase === 'execute') {
          return {
            ok: false,
            code: formatted.code,
            message: formatted.message,
            error: toToolJsonValue(
              enrichClientError(formatted, {
                command:
                  typeof args.command === 'string' ? args.command : undefined,
              }),
            ) as ToolJsonObject,
          };
        }
        return {
          ok: false,
          code: formatted.code,
          message: formatted.message,
        };
      }
      if (!checked.ok) {
        return {
          ok: false,
          code: checked.code as WowToolErrorCode,
          message: checked.message,
          error: toToolJsonValue(
            toolError(checked.code as WowToolErrorCode, checked.message, {
              hints: checked.hints,
              details: checked.details,
            }),
          ) as ToolJsonObject,
        };
      }
      if (phase !== 'execute' && policy.canExecute) {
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
          return {
            ok: false,
            code: 'forbidden',
            message:
              decision.reason ??
              `Command "${checked.resolved.fullName}" is forbidden by policy.`,
          };
        }
      }
      const canOpenForm =
        checked.preferForm &&
        policy.preferFormOpener?.canOpen(checked.resolved.fullName) === true;
      return {
        ok: true,
        plan: {
          checked,
          bodyFingerprint: stableFingerprint(checked.body),
          resolvedMode: canOpenForm ? 'open_form' : 'direct_execute',
        },
      };
    },

    fallbackKey: (_args, plan, ctx) =>
      commandSnapshotKey(
        ctx,
        plan.checked.service,
        plan.checked.resolved.fullName,
        plan.checked.aggregateId,
        plan.bodyFingerprint,
      ),

    freeze: ({ checked, bodyFingerprint, resolvedMode }) => ({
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
    }),

    afterTake: async ({ checked }, ctx) => {
      if (!policy.canExecute) return undefined;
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
        ) as ToolJsonObject;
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
        ) as ToolJsonObject;
      }
      return undefined;
    },

    matches: (snapshot, { checked, bodyFingerprint }) =>
      snapshot.service === checked.service &&
      snapshot.command === checked.resolved.fullName &&
      snapshot.targetAggregateKey === checked.targetAggregateKey &&
      snapshot.aggregateId === checked.aggregateId &&
      snapshot.expectedVersion === checked.expectedVersion &&
      snapshot.waitName === checked.waitName &&
      snapshot.preferForm === checked.preferForm &&
      snapshot.bodyFingerprint === bodyFingerprint &&
      snapshot.shown === shownRequest(checked.sent),

    prompt: ({ checked, resolvedMode }, args) => {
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

    unavailablePrompt: reason => buildCommandUnavailablePrompt(locale, reason),

    execute: async (args, ctx, { checked }, snapshot) => {
      try {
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
            ) as ToolJsonObject;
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
            ) as ToolJsonObject;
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
          return toToolJsonValue(endpoint.error) as ToolJsonObject;
        }

        const commandClient = new CommandClient(
          registry.clientOptionsOf(endpoint.endpoint),
          {
            manifest: checked.manifest,
            textNumbers: { [checked.resolved.fullName]: checked.numbers },
          },
        );
        const waitPlan = resolveWaitPlan(checked.waitName, policy.defaultWait);
        const aggregateType =
          checked.resolved.command.system === true &&
          checked.resolved.aggregate !== undefined
            ? {
                context: checked.resolved.context.name,
                name: checked.resolved.aggregate.name,
              }
            : undefined;

        return await writes.send({
          kind: 'command',
          identity: {
            conversation: ctx.conversationId,
            service: checked.service,
            command: checked.resolved.fullName,
            // A system command is named alike on every aggregate, and an
            // aggregate may be in two contexts.
            context: checked.resolved.context.name,
            aggregate: checked.resolved.aggregate?.name,
            aggregateId: checked.aggregateId,
            expectedVersion: checked.expectedVersion,
            body: sentText(checked.body, checked.numbers),
          },
          signal: ctx.signal,
          command: checked.resolved.fullName,
          call: async requestId => {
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
              ...readOptions(ctx.signal),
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

            const output: ToolJsonObject = {
              ok: true,
              mode: 'executed',
              service: checked.service,
              command: checked.resolved.fullName,
              commandId: result.commandId,
              // The result of a derived command names that command's own.
              requestId,
              aggregateId: result.ref.id,
              version: result.version ?? null,
              status: result.status,
              duplicate: result.duplicate,
              results: redactedResults,
              ...(warnings.length > 0 ? { warnings } : {}),
            };
            return {
              output,
              decided: result.duplicate || result.hop.stage !== 'accepted',
            };
          },
        });
      } catch (error) {
        return toToolJsonValue(
          enrichClientError(formatClientError(error, ctx.signal), {
            command:
              typeof args.command === 'string' ? args.command : undefined,
          }),
        ) as ToolJsonObject;
      }
    },
  });
}
