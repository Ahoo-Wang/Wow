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
 * How `topologyOf` resolves what a Manifest refers to: schema references,
 * names no read context declares, contexts that were not read, and contexts
 * declared twice. One row each, as in `topologyOf.cases.test.ts`.
 */

import { describe, it } from "vitest";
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

const CASES: Case[] = [
  {
    rule: "a schema reference becomes an unresolved node labelled with the class's last segment, even of three segments",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [],
            [
              subscription("a", "S.on", "saga", {
                derives: ["#/$defs/com.peer.ReserveStock"],
                calls: ["#/$defs/com.example.peer.Outer$Inner"],
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "calls a/S.on -> ?#/$defs/com.example.peer.Outer$Inner",
      "derives a/S.on -> ?#/$defs/com.peer.ReserveStock",
    ],
    nodes: [
      {
        id: "?#/$defs/com.peer.ReserveStock",
        kind: "unresolved",
        context: "",
        label: "ReserveStock",
      },
      {
        id: "?#/$defs/com.example.peer.Outer$Inner",
        kind: "unresolved",
        context: "",
        label: "Inner",
      },
    ],
  },
  {
    rule: "a full name no read context declares, or not of three parts, is unresolved",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [ax()],
            [
              subscription("a", "S.on", "saga", {
                derives: ["a.x.Missing", "a.nowhere.Make", "odd.name"],
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "subscribes a.x.Made -> a/S.on",
      "subscribes a.x.Undone -> a/S.on",
      "derives a/S.on -> ?a.nowhere.Make",
      "derives a/S.on -> ?a.x.Missing",
      "derives a/S.on -> ?odd.name",
      "produces a.x.Make -> a.x.Made",
      "produces a.x.Undo -> a.x.Undone",
    ],
  },
  {
    rule: "a source naming an aggregate or an event its context does not declare is unresolved",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [aggregate("x", [], ["Made"]), aggregate("y", [], ["Made"])],
            [
              subscription("a", "R.one", "reactor", {
                source: { aggregates: ["x", "ghost"], events: ["Lost"] },
              }),
              subscription("a", "R.all", "reactor", {
                source: { aggregates: [], events: ["Made", "Lost"] },
              }),
            ],
          ),
        ]),
      ],
    },
    edges: [
      "subscribes ?a.*.Lost -> a/R.all",
      "subscribes ?a.ghost -> a/R.one",
      "subscribes ?a.x.Lost -> a/R.one",
      "subscribes a.x.Made -> a/R.all",
      "subscribes a.y.Made -> a/R.all",
    ],
  },
  {
    rule: "a command or an event of a context not read goes under a ghost context",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [],
            [
              subscription("a", "S.on", "saga", {
                source: { context: "b", aggregates: ["y"], events: ["Went"] },
                derives: ["b.y.Go"],
                calls: ["c.z.Call"],
              }),
            ],
          ),
        ]),
      ],
      unread: [{ context: "c", status: "unavailable", reason: "timed out" }],
    },
    edges: [
      "derives a/S.on -> b.y.Go",
      "calls a/S.on -> c.z.Call",
      "subscribes b.y.Went -> a/S.on",
    ],
    nodes: [
      { id: "b", kind: "context", context: "b", label: "b" },
      { id: "b.y", kind: "aggregate", context: "b", parent: "b", label: "y" },
      {
        id: "b.y.Go",
        kind: "command",
        context: "b",
        parent: "b.y",
        label: "Go",
      },
      {
        id: "b.y.Went",
        kind: "event",
        context: "b",
        parent: "b.y",
        label: "Went",
      },
      {
        id: "c.z.Call",
        kind: "command",
        context: "c",
        parent: "c.z",
        label: "Call",
      },
    ],
    contexts: [
      { context: "a", status: "read", service: "svc" },
      { context: "b", status: "not-listed" },
      { context: "c", status: "unavailable", reason: "timed out" },
    ],
  },
  {
    rule: "a source in a context not read, whose events cannot be listed, subscribes from its ghost aggregates or context",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [],
            [
              subscription("a", "R.one", "reactor", {
                source: { context: "b", aggregates: ["y"], events: [] },
              }),
              subscription("a", "R.two", "reactor", {
                source: { context: "b", aggregates: ["y", "z"], events: ["E"] },
              }),
              subscription("a", "R.all", "reactor", {
                source: { context: "c", aggregates: [], events: [] },
              }),
            ],
          ),
        ]),
      ],
      unread: [{ context: "d", status: "not-listed" }],
    },
    edges: [
      "subscribes b.y -> a/R.one",
      "subscribes b.y -> a/R.two",
      "subscribes b.z -> a/R.two",
      "subscribes c -> a/R.all",
    ],
    contexts: [
      { context: "a", status: "read", service: "svc" },
      { context: "b", status: "not-listed" },
      { context: "c", status: "not-listed" },
      { context: "d", status: "not-listed" },
    ],
  },
  {
    rule: "a context declared twice is taken from the first Manifest in their own order",
    reads: {
      manifests: [
        manifest([context("a", [aggregate("late", [], [])])], {
          name: "svc-b",
        }),
        manifest([context("a", [aggregate("early", [], [])])], {
          name: "svc-a",
        }),
      ],
    },
    edges: [],
    nodes: [
      {
        id: "a.early",
        kind: "aggregate",
        context: "a",
        parent: "a",
        label: "early",
      },
    ],
    absent: ["a.late"],
    contexts: [{ context: "a", status: "read", service: "svc-a" }],
  },
  {
    rule: "a subscription kind outside saga, reactor and projection names no handler kind",
    reads: {
      manifests: [
        manifest([context("a", [], [subscription("a", "Q.on", "query")])]),
      ],
    },
    edges: [],
    nodes: [
      {
        id: "a/Q.on",
        kind: "handler",
        context: "a",
        parent: "a",
        label: "Q.on",
        processor: "Q",
      },
    ],
  },
  {
    rule: "a context's own non-system command nests in the context",
    reads: {
      manifests: [
        manifest([
          context("a", [], [], {
            commands: [command("Tick", { produces: [] })],
          }),
        ]),
      ],
    },
    edges: [],
    nodes: [
      {
        id: "a.Tick",
        kind: "command",
        context: "a",
        parent: "a",
        label: "Tick",
      },
    ],
  },
  {
    rule: "a full event name of another read context resolves there, or is unresolved",
    reads: {
      manifests: [
        manifest([
          context(
            "a",
            [],
            [
              subscription("a", "R.on", "reactor", {
                source: {
                  context: "b",
                  aggregates: ["y"],
                  events: ["b.y.Went", "b.y.Lost"],
                },
              }),
            ],
          ),
          context("b", [aggregate("y", [], ["Went"])]),
        ]),
      ],
    },
    edges: ["subscribes ?b.y.Lost -> a/R.on", "subscribes b.y.Went -> a/R.on"],
  },
];

describe("topologyOf references", () => {
  for (const row of CASES) it(row.rule, () => checkCase(row));
});
