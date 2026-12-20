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

import { CommandClient, newRequestId } from '@ahoo-wang/wow-client';
import { toToolJsonValue } from '../core/budget.js';
import { confirmationBodyBound } from '../core/confirmationContent.js';
import type {
  ToolConfirmationPrompt,
  ToolConfirmDecision,
  ToolJsonObject,
  ToolJsonValue,
  WowTool,
} from '../core/contract.js';
import {
  ConfirmationSnapshotStore,
  snapshotKeyOf,
  stableFingerprint,
} from '../core/snapshots.js';
import {
  type CommandConfirmationSnapshot,
  type CommandResolvedMode,
  commandSnapshotKey,
  normalizeConfirmDecision,
  resolveWaitPlan,
  WOW_COMMAND_PARAMETERS,
} from './commandSchema.js';
import { validateAndResolveCommand } from './commandValidation.js';
import { shownRequest } from './confirmationContent.js';
import { containsRedactedMarker, enrichClientError } from './errorHints.js';
import { REDACTED_VALUE, redactToolValue } from './redact.js';
import { rejectForbiddenArgs } from './registryErrors.js';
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

  const validateAndResolve = (args: ToolJsonObject, signal?: AbortSignal) =>
    validateAndResolveCommand(
      { registry, policy, maxBodyBytes, canAccess: options?.canAccess },
      args,
      signal,
    );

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
        const snapshot = snapshots.take(key);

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
