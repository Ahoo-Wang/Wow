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

import type { Topology, TopologyEdge, TopologyNode } from "./topologyOf.ts";

/**
 * The levels a page draws from one topology: L0 the contexts, L1 one
 * context's aggregates and processors, and a focus around one node. L2 is the
 * full topology itself.
 */

/** The edges between two contexts, merged: how many commands and events they stand for. */
export interface ContextLink {
  from: string;
  to: string;
  commands: number;
  events: number;
}

export interface ContextLevel {
  nodes: TopologyNode[];
  links: ContextLink[];
}

const compare = (a: string, b: string): number => (a < b ? -1 : a > b ? 1 : 0);

const byEdge = (a: TopologyEdge, b: TopologyEdge): number =>
  compare(a.from, b.from) || compare(a.to, b.to) || compare(a.kind, b.kind);

const edgeKey = (edge: TopologyEdge): string =>
  `${edge.from}\u0000${edge.to}\u0000${edge.kind}`;

/**
 * L0: every context node, and one link for each ordered pair of contexts that
 * an edge crosses, counting the distinct commands and events at the ends of
 * the edges it merges. An edge to a system or an unresolved node crosses into
 * no context and is left out.
 */
export function contextLevel(topology: Topology): ContextLevel {
  const contexts = new Set(
    topology.nodes.filter((it) => it.kind === "context").map((it) => it.id),
  );
  const nodes = new Map(topology.nodes.map((it) => [it.id, it]));
  const links = new Map<
    string,
    { from: string; to: string; commands: Set<string>; events: Set<string> }
  >();
  for (const edge of topology.edges) {
    const from = nodes.get(edge.from)!;
    const to = nodes.get(edge.to)!;
    if (from.context === to.context) continue;
    if (!contexts.has(from.context) || !contexts.has(to.context)) continue;
    const key = `${from.context}\u0000${to.context}`;
    let link = links.get(key);
    if (!link) {
      link = {
        from: from.context,
        to: to.context,
        commands: new Set(),
        events: new Set(),
      };
      links.set(key, link);
    }
    for (const end of [from, to]) {
      if (end.kind === "command") link.commands.add(end.id);
      if (end.kind === "event") link.events.add(end.id);
    }
  }
  return {
    nodes: topology.nodes.filter((it) => it.kind === "context"),
    links: [...links.values()]
      .map((it) => ({
        from: it.from,
        to: it.to,
        commands: it.commands.size,
        events: it.events.size,
      }))
      .sort((a, b) => compare(a.from, b.from) || compare(a.to, b.to)),
  };
}

/** The id of the node a processor's handlers fold into. */
export const processorId = (context: string, processor: string): string =>
  `${context}/${processor}`;

/**
 * L1 of one context: its aggregates, its processors (each folding its
 * handlers into one `handler` node whose id is `<context>/<Processor>`) and
 * its jobs. A command or an event stands for its aggregate, a handler for its
 * processor, a node of another context for that context, and an unresolved
 * node for itself; edges keep their kind, merge when equal, and those that
 * fold into a loop, touch a system node (whose context `wow` has no node) or
 * touch nothing of the context are left out.
 */
export function contextDetail(topology: Topology, context: string): Topology {
  const nodes = new Map(topology.nodes.map((it) => [it.id, it]));
  const kept = new Map<string, TopologyNode>();
  const standIn = (node: TopologyNode): TopologyNode | undefined => {
    if (node.kind === "unresolved") return node;
    if (node.context !== context) return nodes.get(node.context);
    if (node.kind === "command" || node.kind === "event") {
      return nodes.get(node.parent!);
    }
    if (node.kind === "handler") {
      return {
        id: processorId(context, node.processor!),
        kind: "handler",
        context,
        parent: context,
        label: node.processor!,
        ...(node.handler && { handler: node.handler }),
        processor: node.processor,
      };
    }
    return node;
  };
  for (const node of topology.nodes) {
    if (node.context !== context || node.kind === "context") continue;
    const stand = standIn(node);
    if (stand && !kept.has(stand.id)) kept.set(stand.id, stand);
  }
  const edges = new Map<string, TopologyEdge>();
  for (const edge of topology.edges) {
    const from = standIn(nodes.get(edge.from)!);
    const to = standIn(nodes.get(edge.to)!);
    if (!from || !to || from.id === to.id) continue;
    if (from.context !== context && to.context !== context) continue;
    for (const end of [from, to]) if (!kept.has(end.id)) kept.set(end.id, end);
    const folded = { from: from.id, to: to.id, kind: edge.kind };
    edges.set(edgeKey(folded), folded);
  }
  const ids = new Set(kept.keys());
  return {
    nodes: [...kept.values()].sort((a, b) => compare(a.id, b.id)),
    edges: [...edges.values()].sort(byEdge),
    contexts: topology.contexts.filter(
      (it) => it.context === context || ids.has(it.context),
    ),
  };
}

/**
 * The nodes within `hops` edges of `nodeId` downstream (along edges) and
 * upstream (against them), and the edges between them. Empty when the node is
 * not in the topology.
 */
export function focus(topology: Topology, nodeId: string, hops = 2): Topology {
  const reach = (
    next: (edge: TopologyEdge, id: string) => string | undefined,
  ) => {
    const seen = new Set([nodeId]);
    let frontier = [nodeId];
    for (let hop = 0; hop < hops && frontier.length > 0; hop++) {
      const following: string[] = [];
      for (const id of frontier) {
        for (const edge of topology.edges) {
          const other = next(edge, id);
          if (other !== undefined && !seen.has(other)) {
            seen.add(other);
            following.push(other);
          }
        }
      }
      frontier = following;
    }
    return seen;
  };
  const ids = new Set([
    ...reach((edge, id) => (edge.from === id ? edge.to : undefined)),
    ...reach((edge, id) => (edge.to === id ? edge.from : undefined)),
  ]);
  const nodes = topology.nodes.filter((it) => ids.has(it.id));
  const contexts = new Set(nodes.map((it) => it.context));
  return {
    nodes,
    edges: topology.edges.filter((it) => ids.has(it.from) && ids.has(it.to)),
    contexts: topology.contexts.filter((it) => contexts.has(it.context)),
  };
}
