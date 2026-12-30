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

import type { Fetcher } from "@ahoo-wang/fetcher";
import {
  type CommandOptions,
  FrameworkErrorCodes,
  WaitPlan,
  WowProblemError,
} from "@ahoo-wang/wow-client";
import {
  AnalyticsCatalogClient,
  AnalyticsCatalogContract,
  type DatasetDefinition,
  type FieldSensitivity,
  type ReviseSource,
} from "@/generated/index.ts";

/**
 * What a data owner sends the catalog (D251 ②): an analyst's sources and
 * datasets, and an approver's decisions. Each resolves once the record's
 * snapshot holds it, so the view read right after shows it. `seen` is the
 * version of the record the caller decided over: the catalog refuses the
 * command once the record moved on, so nobody approves, refuses, publishes
 * or retires what they were not shown.
 *
 * `requestId` is what the command is sent under (`Wow-Request-Id`), the
 * client's own without one. A command whose outcome is unknown is sent again
 * under the same one, which the catalog carries out at most once.
 */
export interface CatalogCommands {
  draftSource(
    database: string,
    table: string,
    id: string,
    requestId?: string,
  ): Promise<unknown>;
  /** `expectedVersion`: the version the form was opened from, refused once the source moved on. */
  reviseSource(
    id: string,
    revision: ReviseSource,
    expectedVersion?: number,
    requestId?: string,
  ): Promise<unknown>;
  reviewSensitivity(
    id: string,
    fields: FieldSensitivity[],
    expectedVersion?: number,
    requestId?: string,
  ): Promise<unknown>;
  markReviewed(id: string, seen: number, requestId?: string): Promise<unknown>;
  approveSource(id: string, seen: number, requestId?: string): Promise<unknown>;
  /** `keys`: the pending values shown, the only ones approved; never none. */
  approveSensitivityChange(
    id: string,
    keys: readonly string[],
    seen: number,
    requestId?: string,
  ): Promise<unknown>;
  draftDataset(
    context: string,
    name: string,
    definition: DatasetDefinition,
    title?: string,
    requestId?: string,
  ): Promise<unknown>;
  reviseDataset(
    id: string,
    definition: DatasetDefinition,
    title?: string,
    expectedVersion?: number,
    requestId?: string,
  ): Promise<unknown>;
  publish(id: string, seen: number, requestId?: string): Promise<unknown>;
  approvePublication(
    id: string,
    seen: number,
    requestId?: string,
  ): Promise<unknown>;
  refusePublication(
    id: string,
    reason: string,
    seen: number,
    requestId?: string,
  ): Promise<unknown>;
  rollback(
    id: string,
    version: number,
    seen: number,
    requestId?: string,
  ): Promise<unknown>;
  retire(id: string, seen: number, requestId?: string): Promise<unknown>;
}

/** Each command waits for the snapshot of its record (`Wow-Wait`), under `requestId` if there is one. */
function sentUnder(requestId: string | undefined): CommandOptions {
  return {
    wait: WaitPlan.of(AnalyticsCatalogContract.Wait.snapshot()),
    ...(requestId ? { requestId } : {}),
  };
}

/** The options of an edit made from a form opened at `expectedVersion` (`If-Match`). */
function editedFrom(
  expectedVersion: number | undefined,
  requestId: string | undefined,
): CommandOptions {
  return {
    ...sentUnder(requestId),
    ...(expectedVersion === undefined ? {} : { expectedVersion }),
  };
}

/** The options of a decision made over the record at `seen` (`If-Match`). */
function decidedOver(
  seen: number,
  requestId: string | undefined,
): CommandOptions {
  return { ...sentUnder(requestId), expectedVersion: seen };
}

/** A blank title is no title. */
function titleOf(title: string | undefined): { title?: string } {
  const trimmed = title?.trim();
  return trimmed ? { title: trimmed } : {};
}

/** The commands over the catalog's generated client. */
export function catalogCommands(fetcher: Fetcher): CatalogCommands {
  const catalog = new AnalyticsCatalogClient({ fetcher });
  const sources = catalog.source.commands;
  const datasets = catalog.dataset.commands;
  return {
    draftSource: (database, table, id, requestId) =>
      sources.draftSource(
        { database, table },
        { ...sentUnder(requestId), aggregateId: id },
      ),
    reviseSource: (id, revision, expectedVersion, requestId) =>
      sources.reviseSource(
        id,
        revision,
        editedFrom(expectedVersion, requestId),
      ),
    reviewSensitivity: (id, fields, expectedVersion, requestId) =>
      sources.reviewSourceSensitivity(
        id,
        { fields },
        editedFrom(expectedVersion, requestId),
      ),
    markReviewed: (id, seen, requestId) =>
      sources.markSourceReviewed(id, {}, decidedOver(seen, requestId)),
    approveSource: (id, seen, requestId) =>
      sources.approveSource(id, {}, decidedOver(seen, requestId)),
    approveSensitivityChange: async (id, keys, seen, requestId) => {
      // The service requires at least one key; refuse an empty list before sending.
      if (keys.length === 0) throw new Error("Nothing pending was named.");
      return sources.approveSensitivityChange(
        id,
        { keys: [...keys] },
        decidedOver(seen, requestId),
      );
    },
    draftDataset: (context, name, definition, title, requestId) =>
      datasets.draftDataset(
        { context, name, definition, ...titleOf(title) },
        { ...sentUnder(requestId), aggregateId: `${context}.${name}` },
      ),
    reviseDataset: (id, definition, title, expectedVersion, requestId) =>
      datasets.reviseDataset(
        id,
        { definition, ...titleOf(title) },
        editedFrom(expectedVersion, requestId),
      ),
    publish: (id, seen, requestId) =>
      datasets.publishDataset(id, {}, decidedOver(seen, requestId)),
    approvePublication: (id, seen, requestId) =>
      datasets.approveDatasetPublication(id, {}, decidedOver(seen, requestId)),
    refusePublication: (id, reason, seen, requestId) =>
      datasets.refuseDatasetPublication(
        id,
        { reason },
        decidedOver(seen, requestId),
      ),
    rollback: (id, version, seen, requestId) =>
      datasets.rollbackDataset(id, { version }, decidedOver(seen, requestId)),
    retire: (id, seen, requestId) =>
      datasets.retireDataset(id, {}, decidedOver(seen, requestId)),
  };
}

/** Whether `error` is the refusal of a write made from an older version. */
export function isVersionConflict(error: unknown): boolean {
  const code =
    error instanceof WowProblemError
      ? error.code
      : (error as { code?: unknown } | null)?.code;
  return code === FrameworkErrorCodes.AGGREGATE_VERSION_MISMATCH;
}
