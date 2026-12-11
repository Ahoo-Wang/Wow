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

import type {
  AggregateManifest,
  CommandManifest,
  ContextManifest,
  Manifest,
  SubscriptionManifest,
} from "@ahoo-wang/wow-client";

/**
 * The context topology: every context's aggregates (the commands they accept,
 * the events those produce) and processors' handlers (the events they
 * subscribe to, the commands they derive, call or schedule, the receipts they
 * handle), merged from the Manifests of the contexts that were read. Each edge
 * is one a Manifest field states; none is inferred.
 */

export type NodeKind =
  | "context"
  | "aggregate"
  | "command"
  | "event"
  | "handler"
  | "job"
  | "unresolved";

export type HandlerKind = "saga" | "reactor" | "projection";

export type EdgeKind =
  | "produces"
  | "subscribes"
  | "derives"
  | "calls"
  | "schedules"
  | "rejected"
  | "committed"
  | "transforms"
  | "ticks";

/**
 * A node, identified by the Manifest's own full name: `<context>`,
 * `<context>.<aggregate>`, `<context>.<aggregate>.<Command|Event>` (a system
 * one by its system name, `wow.lifecycle.DeleteAggregate`),
 * `<context>/<Processor.function>` for a handler (the parked entry's
 * subscription), `<context>/job/<name>`, and `?<reference>` for a reference no
 * read Manifest declares.
 */
export interface TopologyNode {
  id: string;
  kind: NodeKind;
  /** The context it belongs to: `wow` for a system one, `""` for an unresolved one. */
  context: string;
  /** The node it nests in: an aggregate's context, a command's or an event's aggregate, a handler's or a job's context. */
  parent?: string;
  label: string;
  handler?: HandlerKind;
  /** A handler's processor (`OrderProcessSaga`). */
  processor?: string;
  /** The framework's (`wow.*`): hidden by default. */
  system?: boolean;
  /** A command whose events the Manifest does not state (`produces` null). */
  undeclared?: boolean;
}

export interface TopologyEdge {
  from: string;
  to: string;
  kind: EdgeKind;
}

/** How a context was read: from a service's Manifest, or not at all. */
export interface ContextRead {
  context: string;
  status: "read" | "unavailable" | "not-listed";
  service?: string;
  version?: string;
  reason?: string;
}

export interface Topology {
  nodes: TopologyNode[];
  edges: TopologyEdge[];
  contexts: ContextRead[];
}

/** A context whose Manifest could not be read, and why. */
export interface UnreadContext {
  context: string;
  status: "unavailable" | "not-listed";
  reason?: string;
}

/** What `topologyOf` merges: the Manifests read, and the contexts that were not. */
export interface TopologyReads {
  manifests: readonly Manifest[];
  unread?: readonly UnreadContext[];
}

const SCHEMA_REF = "#/$defs/";
const SYSTEM = "wow";
const HANDLER_KINDS: readonly string[] = ["saga", "reactor", "projection"];

const compare = (a: string, b: string): number => (a < b ? -1 : a > b ? 1 : 0);

const isSystem = (name: string): boolean => name.startsWith(`${SYSTEM}.`);

const lastSegment = (name: string): string => {
  const segments = name.split(/[.$/]/);
  return segments[segments.length - 1];
};

interface ReadContext {
  manifest: ContextManifest;
  aggregates: Map<string, AggregateManifest>;
}

/** Builds one topology; `topologyOf` is its only caller. */
class TopologyBuilder {
  private readonly nodes = new Map<string, TopologyNode>();
  private readonly edges = new Map<string, TopologyEdge>();
  private readonly contexts = new Map<string, ContextRead>();
  private readonly read = new Map<string, ReadContext>();
  private readonly unread: Map<string, UnreadContext>;

  constructor(
    manifests: readonly Manifest[],
    unread: readonly UnreadContext[],
  ) {
    this.unread = new Map(unread.map((it) => [it.context, it]));
    for (const manifest of manifests) {
      for (const context of manifest.contexts) {
        if (this.read.has(context.name)) continue;
        this.read.set(context.name, {
          manifest: context,
          aggregates: new Map(context.aggregates.map((it) => [it.name, it])),
        });
        this.contexts.set(context.name, {
          context: context.name,
          status: "read",
          ...(manifest.service && { service: manifest.service.name }),
          ...(manifest.service?.version !== undefined && {
            version: manifest.service.version,
          }),
        });
      }
    }
  }

  build(): Topology {
    for (const { manifest } of this.read.values())
      this.declareContext(manifest);
    for (const it of this.unread.values()) this.ghostContext(it.context);
    for (const { manifest } of this.read.values()) this.connect(manifest);
    return {
      nodes: [...this.nodes.values()].sort((a, b) => compare(a.id, b.id)),
      edges: [...this.edges.values()].sort(
        (a, b) =>
          compare(a.from, b.from) ||
          compare(a.to, b.to) ||
          compare(a.kind, b.kind),
      ),
      contexts: [...this.contexts.values()].sort((a, b) =>
        compare(a.context, b.context),
      ),
    };
  }

  /** The nodes a read context declares: itself, its aggregates, their commands and events. */
  private declareContext(context: ContextManifest): void {
    this.node({
      id: context.name,
      kind: "context",
      context: context.name,
      label: context.name,
    });
    for (const aggregate of context.aggregates) {
      const id = `${context.name}.${aggregate.name}`;
      this.node({
        id,
        kind: "aggregate",
        context: context.name,
        parent: context.name,
        label: aggregate.name,
      });
      for (const command of aggregate.commands)
        this.command(command, id, context.name);
      for (const event of aggregate.events) {
        this.node({
          id: `${id}.${event.name}`,
          kind: "event",
          context: context.name,
          parent: id,
          label: event.name,
        });
      }
    }
    for (const command of context.commands ?? [])
      this.command(command, context.name, context.name);
  }

  private command(
    command: CommandManifest,
    parent: string,
    context: string,
  ): void {
    if (isSystem(command.name)) {
      this.system("command", command.name);
      return;
    }
    const undeclared =
      command.produces == null && !command.mounted && !command.system;
    this.node({
      id: `${parent}.${command.name}`,
      kind: "command",
      context,
      parent,
      label: command.name,
      ...(undeclared && { undeclared: true }),
    });
  }

  /** The edges a read context's fields state. */
  private connect(context: ContextManifest): void {
    for (const aggregate of context.aggregates) {
      const id = `${context.name}.${aggregate.name}`;
      for (const command of aggregate.commands) {
        const from = isSystem(command.name)
          ? command.name
          : `${id}.${command.name}`;
        for (const event of command.produces ?? []) {
          for (const to of this.event(event, context.name, [aggregate.name]))
            this.edge(from, to, "produces");
        }
        for (const target of command.transformsTo ?? [])
          this.edge(from, this.commandRef(target), "transforms");
      }
      for (const target of aggregate.schedules ?? [])
        this.edge(id, this.commandRef(target), "schedules");
    }
    for (const subscription of context.subscriptions)
      this.subscription(context, subscription);
  }

  private subscription(
    context: ContextManifest,
    subscription: SubscriptionManifest,
  ): void {
    const id = `${context.name}/${subscription.name}`;
    const processor = subscription.function.processor;
    this.node({
      id,
      kind: "handler",
      context: context.name,
      parent: context.name,
      label: subscription.name,
      ...(HANDLER_KINDS.includes(subscription.kind) && {
        handler: subscription.kind as HandlerKind,
      }),
      processor,
    });
    const sends = (field: readonly string[] | undefined, kind: EdgeKind) => {
      for (const target of field ?? [])
        this.edge(id, this.commandRef(target), kind);
    };
    sends(subscription.derives, "derives");
    sends(subscription.calls, "calls");
    sends(subscription.schedules, "schedules");
    const receipts = (field: readonly string[] | undefined, kind: EdgeKind) => {
      if (field == null) return;
      const commands =
        field.length > 0 ? field : this.processorSends(context, processor);
      for (const command of commands)
        this.edge(this.commandRef(command), id, kind);
    };
    receipts(subscription.rejected, "rejected");
    receipts(subscription.committed, "committed");
    if (subscription.job) {
      const job = subscription.job;
      const jobId = `${context.name}/job/${job.name}`;
      this.node({
        id: jobId,
        kind: "job",
        context: context.name,
        parent: context.name,
        label: `${job.name} (${job.cron} ${job.timeZone})`,
      });
      this.edge(jobId, id, "ticks");
    } else if (
      subscription.rejected == null &&
      subscription.committed == null
    ) {
      this.subscribes(context.name, subscription, id);
    }
  }

  /** What an empty `rejected` or `committed` means: every command the saga sends. */
  private processorSends(
    context: ContextManifest,
    processor: string,
  ): string[] {
    const sent = new Set<string>();
    for (const it of context.subscriptions) {
      if (it.function.processor !== processor) continue;
      for (const command of [...(it.derives ?? []), ...(it.calls ?? [])])
        sent.add(command);
    }
    return [...sent];
  }

  /** The `subscribes` edges of an event handler's source, expanded. */
  private subscribes(
    own: string,
    subscription: SubscriptionManifest,
    handler: string,
  ): void {
    const source = subscription.source;
    const contextName = source.context ?? own;
    const read = this.read.get(contextName);
    if (!read) {
      this.ghostContext(contextName);
      if (source.aggregates.length === 1 && source.events.length > 0) {
        for (const event of source.events) {
          for (const from of this.event(event, contextName, source.aggregates))
            this.edge(from, handler, "subscribes");
        }
      } else if (source.aggregates.length > 0) {
        for (const aggregate of source.aggregates)
          this.edge(
            this.ghostAggregate(contextName, aggregate),
            handler,
            "subscribes",
          );
      } else {
        this.edge(contextName, handler, "subscribes");
      }
      return;
    }
    const aggregates =
      source.aggregates.length > 0
        ? source.aggregates
        : [...read.aggregates.keys()];
    const known = aggregates.filter((it) => read.aggregates.has(it));
    for (const aggregate of aggregates) {
      if (!read.aggregates.has(aggregate))
        this.edge(
          this.unresolved(`${contextName}.${aggregate}`),
          handler,
          "subscribes",
        );
    }
    if (source.events.length === 0) {
      for (const aggregate of known) {
        for (const event of read.aggregates.get(aggregate)!.events) {
          this.edge(
            `${contextName}.${aggregate}.${event.name}`,
            handler,
            "subscribes",
          );
        }
      }
      return;
    }
    for (const event of source.events) {
      for (const from of this.event(event, contextName, known))
        this.edge(from, handler, "subscribes");
    }
  }

  /**
   * The nodes of an event named in `produces` or `source.events`: a dotted
   * name as written, a bare one in each of `aggregates` that declares it. None
   * for a retired event, which is not drawn.
   */
  private event(
    name: string,
    context: string,
    aggregates: readonly string[],
  ): string[] {
    if (name.includes(".")) return [this.fullRef(name, "event")];
    const read = this.read.get(context);
    if (!read) {
      const aggregate = this.ghostAggregate(context, aggregates[0]);
      return [
        this.node({
          id: `${aggregate}.${name}`,
          kind: "event",
          context,
          parent: aggregate,
          label: name,
        }),
      ];
    }
    const declared = aggregates.map((it) => read.aggregates.get(it)!);
    const declaring = declared.filter((it) =>
      it.events.some((event) => event.name === name),
    );
    if (declaring.length > 0)
      return declaring.map((it) => `${context}.${it.name}.${name}`);
    if (declared.some((it) => it.retired?.includes(name))) return [];
    return [
      this.unresolved(
        `${context}.${aggregates.length === 1 ? aggregates[0] : "*"}.${name}`,
      ),
    ];
  }

  /** The node of a command reference (`derives`, `calls`, `schedules`, receipts, `transformsTo`). */
  private commandRef(reference: string): string {
    if (reference.startsWith(SCHEMA_REF)) return this.unresolved(reference);
    return this.fullRef(reference, "command");
  }

  /** The node a full name refers to: a system one, one of a read context, or one under a ghost context. */
  private fullRef(name: string, kind: "command" | "event"): string {
    if (isSystem(name)) return this.system(kind, name);
    const parts = name.split(".");
    if (parts.length !== 3) return this.unresolved(name);
    const [context, aggregate, local] = parts;
    const read = this.read.get(context);
    if (read) {
      const declared = read.aggregates.get(aggregate);
      const found =
        kind === "command"
          ? declared?.commands.some((it) => it.name === local)
          : declared?.events.some((it) => it.name === local);
      return found ? name : this.unresolved(name);
    }
    const parent = this.ghostAggregate(context, aggregate);
    return this.node({ id: name, kind, context, parent, label: local });
  }

  private system(kind: "command" | "event", name: string): string {
    return this.node({
      id: name,
      kind,
      context: SYSTEM,
      label: lastSegment(name),
      system: true,
    });
  }

  private unresolved(reference: string): string {
    return this.node({
      id: `?${reference}`,
      kind: "unresolved",
      context: "",
      label: lastSegment(reference),
    });
  }

  private ghostContext(context: string): string {
    if (!this.contexts.has(context)) {
      const unread = this.unread.get(context);
      this.contexts.set(context, {
        context,
        status: unread?.status ?? "not-listed",
        ...(unread?.reason !== undefined && { reason: unread.reason }),
      });
    }
    return this.node({ id: context, kind: "context", context, label: context });
  }

  private ghostAggregate(context: string, aggregate: string): string {
    this.ghostContext(context);
    return this.node({
      id: `${context}.${aggregate}`,
      kind: "aggregate",
      context,
      parent: context,
      label: aggregate,
    });
  }

  private node(node: TopologyNode): string {
    if (!this.nodes.has(node.id)) this.nodes.set(node.id, node);
    return node.id;
  }

  private edge(from: string, to: string, kind: EdgeKind): void {
    this.edges.set(`${from}\u0000${to}\u0000${kind}`, { from, to, kind });
  }
}

/**
 * The topology of the given Manifests: nodes sorted by id, edges by from, to
 * and kind, contexts by name, the same for any order of the input. A context
 * that several Manifests declare is taken from the first in the Manifests'
 * own order (service, version, content), never from the input's order.
 */
export function topologyOf(reads: TopologyReads): Topology {
  const keyed = reads.manifests.map((manifest) => ({
    manifest,
    key: `${manifest.service?.name ?? ""}\u0000${manifest.service?.version ?? ""}\u0000${JSON.stringify(manifest)}`,
  }));
  keyed.sort((a, b) => compare(a.key, b.key));
  const unread = [...(reads.unread ?? [])].sort((a, b) =>
    compare(a.context, b.context),
  );
  return new TopologyBuilder(
    keyed.map((it) => it.manifest),
    unread,
  ).build();
}
