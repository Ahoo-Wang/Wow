---
title: "Writing: Admission to Append"
description: The life of a command, from admission through routing and execution to the append, and what makes each step correct.
---

# Writing: Admission to Append

A command enters a service, is decided against the latest state, and either commits events or is rejected. This page follows a command through each step and explains which part of the system is responsible for which guarantee.

```mermaid
sequenceDiagram
    autonumber
    participant Caller
    participant Edge as Receiving node
    participant Owner as Owning node
    participant Log
    Caller->>Edge: command (request id, wait plan)
    Edge->>Edge: admission: type, identity, authorization, decoding, validation
    Edge->>Owner: forward over the cluster channel (or run locally)
    Owner->>Owner: duplicate? → answer with the first result
    Owner->>Owner: load state, decide, evolve
    Owner->>Log: append (version and request id are unique)
    Log-->>Owner: committed at a position
    Owner-->>Edge: result and signals
    Edge-->>Caller: result once the wait is satisfied
```

## Admission

Admission turns a request into a command the kernel can trust. In order, it:

1. finds the command type the request names;
2. establishes the identity: which aggregate, in which tenant, for which owner and space. Each fact has one rule, and conflicting sources reject the request;
3. checks that the caller may perform this action;
4. decodes the body;
5. lets a configured transformer rewrite the command: its type, its aggregate and its body, never its scope, request id, expected version or wait plan. The result is admitted as a request of its type is, its tenant decided and refused alike (a tenant its type does not take, the platform's tenant from a caller of another), and a changed type or aggregate is authorized again;
6. validates the result;
7. builds the command, which nothing changes afterwards.

Every entry point a caller uses admits the same way: HTTP, an in-process command client, a synchronous call from another service. A caller's request relayed through a Kafka command topic is admitted where it is sent and again where it is read ([Between Contexts](./cross-context#commands-to-another-context)). A command a saga derives has its tenant and constraints checked, and is not authorized again: its root command was. Admission also records the wait plan on the command. The default plan waits until the snapshot holds the commit, so a caller can read its own write as soon as the command returns ([Waiting for outcomes](./waits)).

A command that has no aggregate id yet, a creation, gets one at admission. If the same caller already committed a creation with the same request id, admission reuses that id, so a retried creation does not create a second aggregate.

## Routing

The router decides which node executes the command.

Correctness does not depend on the choice. Two nodes that execute commands for the same aggregate at the same time cannot both commit the same version: one of them gets a conflict, reloads the state and decides again. A single writer per aggregate is not what makes writing correct.

It is what makes writing fast. If any node could execute any command, each node would hold the state of only a fraction of the aggregates in its cache, each command would read the state from storage, and busy aggregates would conflict often. One hop over the cluster channel costs less than those reads. So by default commands are **partitioned**: each node owns a share of the log's partitions, and a command for an aggregate in a partition the receiving node does not own is forwarded to its owner.

| Router | What it does | Use it for |
| --- | --- | --- |
| Partitioned (default) | Runs the command on the owner of the aggregate's partition, forwarding it if needed | Several nodes |
| Local | Runs the command where it arrived | One node; the memory backend |
| Kafka (per aggregate type) | Writes the command to the context's command topic; the partition's owner consumes it | Asynchronous commands that must survive a crash once accepted; absorbing bursts |

When the owner cannot take a forwarded command, the receiving node runs it locally rather than wait: when the connection fails, when the peer answers that it does not own the partition, or when no owner is known, for example during a hand-over. Before running a command for want of a known owner, the node reads its lease group's routes once more (one read at a time, at most one each 100 ms, each within 200 ms, and after one failed none until the routes are read again), and sends the command to an owner that acquired the partition a moment ago: its commit would otherwise land past that owner's block of sequences, which the owner's tail reaches only at its next read of the store. That costs at most a few conflict retries. When that read ends after the command's wait has run out, the command is run nowhere: the caller gets `wow.wait.timeout` (504), and the command was not executed. A busy owner is different. When this node already has `wow.cluster.max-in-flight-per-node` (1,024) forwards in flight to it, the next command is refused at once with `wow.command.busy` (429) and run nowhere: run here, without the partition's lease, it would make the owner reload the aggregate's state and stall its subscriptions, adding to the load of the node that is already slow. When all the internal streams to it are taken, a forward waits its turn, and when its deadline (`wow.cluster.forward-timeout`, capped by the command's wait timeout) comes before it was sent, it is run nowhere. The caller gets `wow.wait.timeout` (504) when its wait has run out, and `wow.command.busy` (429) when it has not; either way the command was not executed. And once a forwarded request has been sent, a timeout is **not** a reason to run it locally. The owner may still be deciding, and a second decision on another node would repeat whatever I/O decide does. The receiving node waits up to 2 seconds past the forward's deadline for the owner's answer: an owner withdraws a command still queued when its wait runs out and says so, and that answer is the outcome. Only when no answer has come by then does the caller get `wow.command.unknown` (503), and retry with the same request id. So a forwarded command is answered at most 2 seconds after its forward timeout, and a waiting caller never later than its wait's timeout.

## Execution

On the executing node, each aggregate with commands in flight has one lane. Its commands run one at a time, in the order they arrived. Lanes do not block each other: a command waiting on I/O holds up only its own aggregate. Its decision is bounded (`wow.executor.decide-timeout`, 2 minutes, each attempt), when what it waits on answers a cancellation or an interrupt. A lane has a bounded queue, and the node has a bound on all commands in flight. When either is full, the command is refused at once as busy (429) instead of waiting. When the node shuts down, it refuses new commands and finishes the ones in flight.

## Duplicates are found before deciding

Decide may do I/O, so a duplicate request must not run it again. Before deciding, the kernel checks whether the request id has already committed for this tenant and aggregate type. If it has, the command is answered with the first commit's result, marked as a duplicate, and nothing is decided.

The kernel keeps, with each cached aggregate state, the requests that aggregate committed most recently, derived from the log (32 by default). A request it finds there needs no extra read. When the set cannot answer for certain, the kernel asks storage. The unique key on the request id is still the guarantee: whatever the set says, a request commits at most once.

The log also records the command type each request id was used for. The same request id with a different command type is refused (`wow.command.request-id-reused`), and so is the same request id on another aggregate of the type, wherever the log's request key meets it (on MongoDB, within the partition). The same request id with the same type is treated as a retry and answered with the first outcome whatever its body: the command body is not compared, and no digest of it is stored. A command a `CommandTransformer` takes is compared by what its request names, not by what the transformer makes of it: the same command type naming the same aggregate, or none, is a retry, though the transformer now finds another aggregate or makes another command, and though the body names another target ([Reject in a transformer](../guide/rejections#reject-in-a-transformer)). So a request id identifies one business request, and a client sends a changed command under a new id.

## The kernel

For each command, the kernel:

1. takes the state: from the cache, or from the snapshot plus the log entries after it, or the initial state for a new aggregate;
2. checks the guards: the aggregate exists or not as the command's creation rule needs, is not deleted, is in the caller's scope;
3. runs decide: the command function, then the after hooks;
4. evolves the state with the new events;
5. appends the events.

If the append reports a version conflict, the kernel drops the cached state, loads it again and decides again. If the append's outcome is unknown, for example because the connection broke during the commit, the kernel looks at the version to find out whether it committed.

**After a successful append, nothing can undo the commit.** A caller that cancels, an HTTP connection that drops, a timeout: none of them stops what follows the append, which is putting the state back in the cache, recording the state view for subscriptions, and sending the signals that complete waits.

## Signals

When the commit succeeds, the executing node signals the node the command came from: in-process when they are the same node, over the cluster channel when the command was forwarded. Later stages, such as the snapshot being written or a saga handling the commit, signal the originating node directly. [Waiting for outcomes](./waits) describes it.

## The cluster channel

The nodes of one service talk to each other over one channel on their internal port. It carries forwarded commands and the owner's reply to each. The signals that complete waits arrive on the same internal port.

Membership and partition ownership come from leases in storage, not from ZooKeeper, a Kafka consumer group or a registry. Every node computes the same assignment of partitions to members, by highest random weight, and takes or gives up partitions to match it. When a node joins or leaves, only about one partition in N moves.

A planned hand-over, during scaling, a rolling upgrade or a graceful shutdown, is orderly: the old owner stops taking new commands for the partition, finishes the ones in flight within a time limit, saves the checkpoints of its subscriptions and releases the lease. The new owner starts with an empty cache and loads states from snapshots as commands arrive.

A partition's owner might pause, lose its lease and wake up still believing it owns the partition. That is safe without fencing: its commands are held by the version key, and its subscriptions' effects are idempotent ([Subscriptions, failures and replay](./subscriptions)).

The channel stays within one service. A request on it names its service (`Wow-Service`), and a node takes a forward only from a node of its own service. The internal port is never exposed outside the platform ([Identity, tenancy and access](./identity#the-internal-port)).
