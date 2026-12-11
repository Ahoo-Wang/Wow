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

/**
 * One row per rule of `topologyOf`: a minimal hand-written Manifest, the
 * edges it must give (all of them), nodes it must contain and ids it must
 * not. How references resolve is `topologyOf.references.test.ts`.
 */

import { describe, expect, it } from "vitest";
import {
  aggregate,
  ax,
  checkCase,
  command,
  context,
  manifest,
  subscription,
  type Case,
} from "./testing.ts";
import { topologyOf, type TopologyReads } from "./topologyOf.ts";

const CASES: Case[] = [
  {
    rule: "a bare name in produces belongs to its aggregate",
    reads: { manifests: [manifest([context("a", [ax()])])] },
    edges: ["produces a.x.Make -> a.x.Made", "produces a.x.Undo -> a.x.Undone"],
    nodes: [
      { id: "a", kind: "context", context: "a", label: "a" },
      { id: "a.x", kind: "aggregate", context: "a", parent: "a", label: "x" },
      {
        id: "a.x.Make",
        kind: "command",
        context: "a",
        parent: "a.x",
        label: "Make",
      },
      {
        id: "a.x.Made",
        kind: "event",
        context: "a",
        parent: "a.x",
        label: "Made",
      },
    ],
  },
  {
    rule: "a dotted name in produces is used as written, a wow.* one is system",
    reads: {
      manifests: [
        manifest([
          context("a", [
            aggregate(
              "x",
              [
                command("End", {
                  produces: ["Ended", "wow.lifecycle.AggregateDeleted"],
                }),
                command("wow.lifecycle.DeleteAggregate", { system: true }),
              ],
              ["Ended"],
            ),
          ]),
        ]),
      ],
    },
    edges: [
      "produces a.x.End -> a.x.Ended",
      "produces a.x.End -> wow.lifecycle.AggregateDeleted",
    ],
    nodes: [
      {
        id: "wow.lifecycle.AggregateDeleted",
        kind: "event",
        context: "wow",
        label: "AggregateDeleted",
        system: true,
      },
      {
        id: "wow.lifecycle.DeleteAggregate",
        kind: "command",
        context: "wow",
        label: "DeleteAggregate",
        system: true,
      },
    ],
    absent: ["a.x.wow.lifecycle.DeleteAggregate"],
  },
  {
    rule: "source.events empty means every event of source.aggregates",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [ax(), aggregate("y", [], ["Other"])],
            [
              subscription("a", "R.on", "reactor", {
                source: { context: "a", aggregates: ["x"], events: [] },
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "produces a.x.Make -> a.x.Made",
      "subscribes a.x.Made -> a/R.on",
      "produces a.x.Undo -> a.x.Undone",
      "subscribes a.x.Undone -> a/R.on",
    ],
  },
  {
    rule: "source.aggregates empty means every aggregate of source.context",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [aggregate("x", [], ["Made"]), aggregate("y", [], ["Other"])],
            [
              subscription("a", "R.on", "reactor", {
                source: { context: "a", aggregates: [], events: [] },
              }),
            ],
          ),
        ]),
      ],
    },
    edges: ["subscribes a.x.Made -> a/R.on", "subscribes a.y.Other -> a/R.on"],
  },
  {
    rule: "source.context absent means the subscription's own context",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [aggregate("x", [], ["Made", "Undone"])],
            [
              subscription("a", "R.on", "reactor", {
                source: { aggregates: ["x"], events: ["Made"] },
              }),
            ],
          ),
        ]),
      ],
    },
    edges: ["subscribes a.x.Made -> a/R.on"],
  },
  {
    rule: "a handler stays a node between the events it reads and the commands it sends",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [ax()],
            [
              subscription("a", "S.on", "saga", {
                source: { aggregates: ["x"], events: ["Made", "Undone"] },
                derives: ["a.x.Make", "a.x.Undo"],
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "derives a/S.on -> a.x.Make",
      "derives a/S.on -> a.x.Undo",
      "produces a.x.Make -> a.x.Made",
      "subscribes a.x.Made -> a/S.on",
      "produces a.x.Undo -> a.x.Undone",
      "subscribes a.x.Undone -> a/S.on",
    ],
    nodes: [
      {
        id: "a/S.on",
        kind: "handler",
        context: "a",
        parent: "a",
        label: "S.on",
        handler: "saga",
        processor: "S",
      },
    ],
  },
  {
    rule: "produces null marks the command undeclared; produces [] draws nothing and is not",
    reads: {
      manifests: [
        manifest([
          context("a", [
            aggregate(
              "x",
              [command("Vague"), command("Quiet", { produces: [] })],
              [],
            ),
          ]),
        ]),
      ],
    },
    edges: [],
    nodes: [
      {
        id: "a.x.Vague",
        kind: "command",
        context: "a",
        parent: "a.x",
        label: "Vague",
        undeclared: true,
      },
      {
        id: "a.x.Quiet",
        kind: "command",
        context: "a",
        parent: "a.x",
        label: "Quiet",
      },
    ],
  },
  {
    rule: "derives [] draws nothing, nor a projection's or a reactor's null derives",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [aggregate("x", [], ["Made"])],
            [
              subscription("a", "S.on", "saga", {
                source: { aggregates: ["x"], events: ["Made"] },
                derives: [],
              }),
              subscription("a", "P.on", "projection", {
                source: { aggregates: ["x"], events: ["Made"] },
              }),
              subscription("a", "R.on", "reactor", {
                source: { aggregates: ["x"], events: ["Made"] },
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "subscribes a.x.Made -> a/P.on",
      "subscribes a.x.Made -> a/R.on",
      "subscribes a.x.Made -> a/S.on",
    ],
  },
  {
    rule: "rejected [] and committed [] mean every command the processor derives or calls; a receipt handler subscribes to nothing",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [ax(), aggregate("y", [command("Ping", { produces: [] })], [])],
            [
              subscription("a", "S.on", "saga", {
                source: { aggregates: ["x"], events: ["Made"] },
                derives: ["a.x.Undo"],
                calls: ["a.y.Ping"],
              }),
              subscription("a", "S.onRejected", "saga", {
                derives: [],
                rejected: [],
              }),
              subscription("a", "S.onCommitted", "saga", {
                committed: [],
              }),
              subscription("a", "T.other", "saga", {
                source: { aggregates: ["x"], events: ["Undone"] },
                derives: ["a.x.Make"],
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "calls a/S.on -> a.y.Ping",
      "derives a/S.on -> a.x.Undo",
      "derives a/T.other -> a.x.Make",
      "produces a.x.Make -> a.x.Made",
      "subscribes a.x.Made -> a/S.on",
      "produces a.x.Undo -> a.x.Undone",
      "committed a.x.Undo -> a/S.onCommitted",
      "rejected a.x.Undo -> a/S.onRejected",
      "subscribes a.x.Undone -> a/T.other",
      "committed a.y.Ping -> a/S.onCommitted",
      "rejected a.y.Ping -> a/S.onRejected",
    ],
  },
  {
    rule: "a named receipt draws from that command only",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [ax()],
            [
              subscription("a", "S.on", "saga", {
                source: { aggregates: ["x"], events: ["Made"] },
                derives: ["a.x.Undo", "a.x.Make"],
              }),
              subscription("a", "S.onBoth", "saga", {
                rejected: ["a.x.Undo"],
                committed: ["a.x.Undo"],
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "derives a/S.on -> a.x.Make",
      "derives a/S.on -> a.x.Undo",
      "produces a.x.Make -> a.x.Made",
      "subscribes a.x.Made -> a/S.on",
      "produces a.x.Undo -> a.x.Undone",
      "committed a.x.Undo -> a/S.onBoth",
      "rejected a.x.Undo -> a/S.onBoth",
    ],
  },
  {
    rule: "a job handler gets a job node and a ticks edge, no subscribes from <context>.schedule",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [ax()],
            [
              subscription("a", "J.onSchedule", "saga", {
                source: { context: "a", aggregates: ["schedule"], events: [] },
                derives: ["a.x.Make"],
                job: {
                  name: "nightly",
                  cron: "0 0 1 * * *",
                  timeZone: "UTC",
                  scope: "system",
                  misfire: "coalesce",
                },
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "derives a/J.onSchedule -> a.x.Make",
      "ticks a/job/nightly -> a/J.onSchedule",
      "produces a.x.Make -> a.x.Made",
      "produces a.x.Undo -> a.x.Undone",
    ],
    nodes: [
      {
        id: "a/job/nightly",
        kind: "job",
        context: "a",
        parent: "a",
        label: "nightly (0 0 1 * * * UTC)",
      },
    ],
    absent: ["a.schedule", "?a.schedule"],
  },
  {
    rule: "a projection of every event keeps one edge per event",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [aggregate("x", [], ["Made", "Undone", "Gone"])],
            [
              subscription("a", "P.onEvent", "projection", {
                source: { context: "a", aggregates: ["x"], events: [] },
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "subscribes a.x.Gone -> a/P.onEvent",
      "subscribes a.x.Made -> a/P.onEvent",
      "subscribes a.x.Undone -> a/P.onEvent",
    ],
  },
  {
    rule: "wow.* system names are marked system; retired events are not drawn",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [aggregate("x", [], ["Made"], { retired: ["Old"] })],
            [
              subscription("a", "R.on", "reactor", {
                source: {
                  aggregates: ["x"],
                  events: ["Made", "Old", "wow.lifecycle.AggregateRestored"],
                },
              }),
              subscription("a", "S.on", "saga", {
                derives: ["wow.lifecycle.DeleteAggregate"],
              }),
            ],
            { commands: [command("wow.schedule.EnableJob", { system: true })] },
          ),
        ]),
      ],
    },
    edges: [
      "derives a/S.on -> wow.lifecycle.DeleteAggregate",
      "subscribes a.x.Made -> a/R.on",
      "subscribes a.x.Made -> a/S.on",
      "subscribes wow.lifecycle.AggregateRestored -> a/R.on",
    ],
    nodes: [
      {
        id: "wow.lifecycle.AggregateRestored",
        kind: "event",
        context: "wow",
        label: "AggregateRestored",
        system: true,
      },
      {
        id: "wow.schedule.EnableJob",
        kind: "command",
        context: "wow",
        label: "EnableJob",
        system: true,
      },
    ],
    absent: ["a.x.Old", "?a.x.Old"],
  },
  {
    rule: "each ContextRead carries the service's name and version",
    reads: {
      manifests: [
        manifest([context("a", [])], { name: "svc-a", version: "1.2.3" }),
        { ...manifest([context("b", [])]), service: undefined },
      ],
    },
    edges: [],
    contexts: [
      { context: "a", status: "read", service: "svc-a", version: "1.2.3" },
      { context: "b", status: "read" },
    ],
  },
  {
    rule: "an aggregate's schedules draw from the aggregate, a handler's from the handler",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [ax({ schedules: ["a.x.Undo"] })],
            [
              subscription("a", "S.on", "saga", {
                source: { aggregates: ["x"], events: ["Made"] },
                schedules: ["a.x.Undo"],
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "schedules a.x -> a.x.Undo",
      "produces a.x.Make -> a.x.Made",
      "subscribes a.x.Made -> a/S.on",
      "produces a.x.Undo -> a.x.Undone",
      "schedules a/S.on -> a.x.Undo",
    ],
  },
  {
    rule: "a mounted command transforms into its commands and is not undeclared",
    reads: {
      manifests: [
        manifest([
          context("a", [
            aggregate(
              "x",
              [
                command("Notify", {
                  mounted: true,
                  transformsTo: ["a.x.Undo"],
                }),
                command("Undo", { produces: ["Undone"] }),
              ],
              ["Undone"],
            ),
          ]),
        ]),
      ],
    },
    edges: [
      "transforms a.x.Notify -> a.x.Undo",
      "produces a.x.Undo -> a.x.Undone",
    ],
    nodes: [
      {
        id: "a.x.Notify",
        kind: "command",
        context: "a",
        parent: "a.x",
        label: "Notify",
      },
    ],
  },
];

describe("topologyOf rules", () => {
  for (const row of CASES) it(row.rule, () => checkCase(row));

  it("gives the same output for any order of the input", () => {
    const one = manifest([
      context(
        "a",
        [ax()],
        [
          subscription("a", "S.on", "saga", {
            source: { context: "b", aggregates: ["y"], events: ["Went"] },
            derives: ["b.y.Go"],
          }),
        ],
      ),
    ]);
    const two = manifest(
      [
        context("b", [
          aggregate("y", [command("Go", { produces: ["Went"] })], ["Went"]),
        ]),
      ],
      { name: "svc-b" },
    );
    const unread: TopologyReads["unread"] = [
      { context: "d", status: "unavailable", reason: "down" },
      { context: "c", status: "not-listed" },
    ];
    const forward = topologyOf({ manifests: [one, two], unread });
    const backward = topologyOf({
      manifests: [two, one],
      unread: [...unread].reverse(),
    });
    expect(JSON.stringify(backward)).toBe(JSON.stringify(forward));
    expect(forward.contexts.map((it) => it.context)).toEqual([
      "a",
      "b",
      "c",
      "d",
    ]);
  });
});
