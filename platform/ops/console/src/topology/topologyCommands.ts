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

import type { TopologyRecord, TopoSubscription } from "./topologyGraph.ts";

/**
 * The one placeholder context of commands whose target context the Manifest does not name — commands referred to by
 * their class (`#/$defs/...`) and system commands (`wow.*`, which target a runtime context and may even be the
 * referring context's own). No bounded context has this name (`ContextName` starts with a lower-case letter).
 */
export const UNNAMED_CONTEXT = "?";

const DEFS_PREFIX = "#/$defs/";

export interface ParsedRef {
  context: string | null;
  aggregate: string | null;
  name: string;
}

/**
 * Reads a command reference as a Manifest writes it: `context.aggregate.Command`, a system command's name (`wow.…`),
 * or its class's schema reference (`#/$defs/...`). System commands keep their full wire name under `UNNAMED_CONTEXT`,
 * since no aggregate or context owns their namespace; a domain class reference's key starts with the context that
 * refers, not the one that decides, so only its last segment, the class's simple name, is read.
 */
export function parseFullRef(fullName: string | null | undefined): ParsedRef {
  if (typeof fullName !== "string" || !fullName) {
    return { context: null, aggregate: null, name: "" };
  }
  const byClass = fullName.startsWith(DEFS_PREFIX);
  const key = byClass ? fullName.slice(DEFS_PREFIX.length) : fullName;
  const system = key.startsWith("wow.");
  if (byClass || system) {
    return {
      context: UNNAMED_CONTEXT,
      aggregate: null,
      name: system ? key : key.replace(/^.*[.$]/, ""),
    };
  }
  const parts = fullName.split(".");
  if (parts.length < 3 || fullName.startsWith("#/")) {
    return { context: null, aggregate: null, name: fullName };
  }
  return {
    context: parts[0],
    aggregate: parts[1],
    name: parts.slice(2).join("."),
  };
}

export type ReceiptKind = "committed" | "rejected";

/** A command one of a subscription's lists refers to, as `full`; `receiptKind` is set on a receipt it takes. */
export interface SubscriptionCommand {
  protocol: "derive" | "call" | "schedule" | "receipt";
  receiptKind?: ReceiptKind;
  full: string;
  ref: ParsedRef;
}

/**
 * The commands whose receipts `sub` takes. An empty list stands for every command its processor sends, as the runtime
 * hands receipts out (`SagaReceipts`): of what its event handlers derive, and for a rejection also call. Not of what
 * they schedule, nor of what a receipt handler sends, and a handler that names the command goes before this one
 * (a sibling typed on a supertype cannot be matched to concrete subtypes without a class hierarchy, so names are
 * compared as written).
 */
function receiptsOf(
  record: TopologyRecord,
  sub: TopoSubscription,
  kind: ReceiptKind,
): string[] {
  const listed = sub[kind];
  if (!listed || listed.length > 0) return listed ?? [];
  const siblings = record.subscriptions.filter(
    (s) => s.processor === sub.processor,
  );
  const named = new Set(siblings.flatMap((s) => s[kind] ?? []));
  const sent = siblings
    .filter((s) => !s.committed && !s.rejected)
    .flatMap((s) =>
      kind === "rejected" ? [...s.derives, ...s.calls] : s.derives,
    );
  return [...new Set(sent)].filter((command) => !named.has(command));
}

/** Every command a subscription of `record` sends or takes a receipt of, in the order the maps draw them. */
export function subscriptionCommands(
  record: TopologyRecord,
  sub: TopoSubscription,
): SubscriptionCommand[] {
  const list = (
    protocol: SubscriptionCommand["protocol"],
    commands: readonly string[],
    receiptKind?: ReceiptKind,
  ) =>
    commands
      .filter((full): full is string => typeof full === "string" && full.length > 0)
      .map((full) => ({
        protocol,
        receiptKind,
        full,
        ref: parseFullRef(full),
      }));
  return [
    ...list("derive", sub.derives),
    ...list("call", sub.calls),
    ...list("schedule", sub.schedules),
    ...list("receipt", receiptsOf(record, sub, "committed"), "committed"),
    ...list("receipt", receiptsOf(record, sub, "rejected"), "rejected"),
  ];
}
