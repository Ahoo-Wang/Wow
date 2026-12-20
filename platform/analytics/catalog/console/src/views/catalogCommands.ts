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
  CommandRejectedError,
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
 */
export interface CatalogCommands {
  draftSource(database: string, table: string, id: string): Promise<unknown>;
  /** `expectedVersion`: the version the form was opened from, refused once the source moved on. */
  reviseSource(
    id: string,
    revision: ReviseSource,
    expectedVersion?: number,
  ): Promise<unknown>;
  reviewSensitivity(
    id: string,
    fields: FieldSensitivity[],
    expectedVersion?: number,
  ): Promise<unknown>;
  markReviewed(id: string, seen: number): Promise<unknown>;
  approveSource(id: string, seen: number): Promise<unknown>;
  /** `keys`: the pending values shown, the only ones approved; never none. */
  approveSensitivityChange(
    id: string,
    keys: readonly string[],
    seen: number,
  ): Promise<unknown>;
  draftDataset(
    context: string,
    name: string,
    definition: DatasetDefinition,
    title?: string,
  ): Promise<unknown>;
  reviseDataset(
    id: string,
    definition: DatasetDefinition,
    title?: string,
    expectedVersion?: number,
  ): Promise<unknown>;
  publish(id: string, seen: number): Promise<unknown>;
  approvePublication(id: string, seen: number): Promise<unknown>;
  refusePublication(id: string, reason: string, seen: number): Promise<unknown>;
  rollback(id: string, version: number, seen: number): Promise<unknown>;
  retire(id: string, seen: number): Promise<unknown>;
}

/** Each command waits for the snapshot of its record (`Wow-Wait`). */
const OPTIONS: CommandOptions = {
  wait: WaitPlan.of(AnalyticsCatalogContract.Wait.snapshot()),
};

/** The options of an edit made from a form opened at `expectedVersion` (`If-Match`). */
function editedFrom(expectedVersion: number | undefined): CommandOptions {
  return expectedVersion === undefined ? OPTIONS : { ...OPTIONS, expectedVersion };
}

/** The options of a decision made over the record at `seen` (`If-Match`). */
function decidedOver(seen: number): CommandOptions {
  return { ...OPTIONS, expectedVersion: seen };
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
    draftSource: (database, table, id) =>
      sources.draftSource({ database, table }, { ...OPTIONS, aggregateId: id }),
    reviseSource: (id, revision, expectedVersion) =>
      sources.reviseSource(id, revision, editedFrom(expectedVersion)),
    reviewSensitivity: (id, fields, expectedVersion) =>
      sources.reviewSourceSensitivity(
        id,
        { fields },
        editedFrom(expectedVersion),
      ),
    markReviewed: (id, seen) =>
      sources.markSourceReviewed(id, {}, decidedOver(seen)),
    approveSource: (id, seen) =>
      sources.approveSource(id, {}, decidedOver(seen)),
    approveSensitivityChange: async (id, keys, seen) => {
      // The service reads no keys as every pending one, at decision time.
      if (keys.length === 0) throw new Error("Nothing pending was named.");
      return sources.approveSensitivityChange(
        id,
        { keys: [...keys] },
        decidedOver(seen),
      );
    },
    draftDataset: (context, name, definition, title) =>
      datasets.draftDataset(
        { context, name, definition, ...titleOf(title) },
        { ...OPTIONS, aggregateId: `${context}.${name}` },
      ),
    reviseDataset: (id, definition, title, expectedVersion) =>
      datasets.reviseDataset(
        id,
        { definition, ...titleOf(title) },
        editedFrom(expectedVersion),
      ),
    publish: (id, seen) => datasets.publishDataset(id, {}, decidedOver(seen)),
    approvePublication: (id, seen) =>
      datasets.approveDatasetPublication(id, {}, decidedOver(seen)),
    refusePublication: (id, reason, seen) =>
      datasets.refuseDatasetPublication(id, { reason }, decidedOver(seen)),
    rollback: (id, version, seen) =>
      datasets.rollbackDataset(id, { version }, decidedOver(seen)),
    retire: (id, seen) => datasets.retireDataset(id, {}, decidedOver(seen)),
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

/**
 * What a data owner reads of a failure: the problem's own words and its code
 * (RFC 9457, `application/problem+json`), such as
 * `… nothing is not a column … (analytics.catalog.definition-invalid)`;
 * else the error's message.
 */
export function problemText(error: unknown): string {
  // A rejection reads as the problem it came in, else as its result's error.
  if (error instanceof CommandRejectedError) {
    if (error.cause instanceof WowProblemError) return problemText(error.cause);
    const words = error.result.error?.message ?? error.message;
    return error.code ? `${words} (${error.code})` : words;
  }
  if (error instanceof WowProblemError) {
    const { problem } = error;
    const words = problem.detail ?? problem.title ?? `HTTP ${problem.status}`;
    const violations = error.violations
      .map((violation) => violation.message)
      .filter(Boolean);
    const said = [words, ...violations].join(" ");
    return error.code ? `${said} (${error.code})` : said;
  }
  return error instanceof Error ? error.message : String(error);
}
