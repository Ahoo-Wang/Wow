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

import { readFileSync } from "node:fs";
import { join } from "node:path";
import type {
  AggregateManifest,
  CommandManifest,
  ContextManifest,
  Manifest,
  SubscriptionManifest,
} from "@ahoo-wang/wow-client";
import { expect } from "vitest";
import {
  topologyOf,
  type ContextRead,
  type TopologyNode,
  type TopologyReads,
} from "./topologyOf.ts";

const ESHOP = join(import.meta.dirname, "../../../../../examples/eshop");
const SERVICES = ["catalog", "basket", "ordering", "inventory", "payment"];

/** The five eShop services' Manifest baselines, read in place (tests only). */
export const eshopManifests = (): Manifest[] =>
  SERVICES.map(
    (service) =>
      JSON.parse(
        readFileSync(
          join(ESHOP, service, `${service}-server/manifest/baseline.json`),
          "utf8",
        ),
      ) as Manifest,
  );

/* Builders of minimal Manifests, for the rule tables. */

export const command = (
  name: string,
  extra: Partial<CommandManifest> = {},
): CommandManifest => ({
  name,
  aliases: [],
  schema: `#/$defs/${name}`,
  creation: "none",
  routes: [],
  ...extra,
});

export const aggregate = (
  name: string,
  commands: CommandManifest[],
  events: string[],
  extra: Partial<AggregateManifest> = {},
): AggregateManifest => ({
  name,
  state: { schema: `#/$defs/${name}` },
  snapshot: { enabled: false },
  commands,
  events: events.map((it) => ({
    name: it,
    aliases: [],
    revision: 1,
    schema: `#/$defs/${it}`,
  })),
  queries: [],
  ...extra,
});

/** A subscription `<processor>.<fn>` of `context`, reading `source`. */
export const subscription = (
  context: string,
  name: string,
  kind: "saga" | "reactor" | "projection" | string,
  extra: Partial<SubscriptionManifest> = {},
): SubscriptionManifest => {
  const [processor, fn] = name.split(".");
  return {
    name,
    kind,
    source: { aggregates: [], events: [] },
    function: { kind: "saga", context, processor, name: fn },
    ...extra,
  };
};

export const context = (
  name: string,
  aggregates: AggregateManifest[],
  subscriptions: SubscriptionManifest[] = [],
  extra: Partial<ContextManifest> = {},
): ContextManifest => ({
  name,
  aggregates,
  subscriptions,
  published: [],
  errors: [],
  ...extra,
});

export const manifest = (
  contexts: ContextManifest[],
  service: { name: string; version?: string } = { name: "svc" },
): Manifest => ({ format: 1, service, contexts, errors: [], $defs: {} });

/** By UTF-16 code unit, as the topology sorts, whatever the locale. */
export const compare = (a: string, b: string): number =>
  a < b ? -1 : a > b ? 1 : 0;

export interface Case {
  rule: string;
  reads: TopologyReads;
  /** Every edge, as `kind from -> to`, in any order. */
  edges: string[];
  nodes?: TopologyNode[];
  absent?: string[];
  contexts?: ContextRead[];
}

/** Context `a` with aggregate `x`: commands `Make` → `Made` and `Undo` → `Undone`. */
export const ax = (extra: Partial<AggregateManifest> = {}) =>
  aggregate(
    "x",
    [
      command("Make", { produces: ["Made"] }),
      command("Undo", { produces: ["Undone"] }),
    ],
    ["Made", "Undone"],
    extra,
  );

/** Checks one row: its edges (in any order), its nodes, absent ids and contexts, and that the output is sorted and closed. */
export function checkCase({
  reads,
  edges,
  nodes,
  absent,
  contexts,
}: Case): void {
  const topology = topologyOf(reads);
  const lines = topology.edges.map((it) => `${it.kind} ${it.from} -> ${it.to}`);
  expect([...lines].sort()).toEqual([...edges].sort());
  expect(topology.edges).toEqual(
    [...topology.edges].sort(
      (a, b) =>
        compare(a.from, b.from) ||
        compare(a.to, b.to) ||
        compare(a.kind, b.kind),
    ),
  );
  expect(topology.nodes).toEqual(expect.arrayContaining(nodes ?? []));
  const ids = topology.nodes.map((it) => it.id);
  for (const id of absent ?? []) expect(ids).not.toContain(id);
  if (contexts) expect(topology.contexts).toEqual(contexts);
  expect(ids).toEqual([...ids].sort());
  for (const edge of topology.edges) {
    expect(ids).toContain(edge.from);
    expect(ids).toContain(edge.to);
  }
}
