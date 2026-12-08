---
title: Between Contexts
description: How bounded contexts exchange events, commands, results and reads in Wow, and which way to choose for each job.
---

# Between Contexts

A bounded context's log is private to it. Other contexts never read it and never write to it. They learn what happened from the streams it publishes, and they ask it to do something by sending it commands. This page explains each way contexts talk and when to use which.

## Choosing a way

| You want to | Use | The sender is done when |
| --- | --- | --- |
| React to what happened in another context | its **published stream** | — (you are the reader) |
| Ask another context to do something, and carry on | a **command** on its command topic, with receipts | the command is durably accepted |
| Ask another context to do something and get its answer now | a **synchronous call** to its internal port | the target has committed or rejected the command |
| Read another context's data | the **typed query client** | the query has answered |

Asynchronous messages between services go only through Kafka. Synchronous calls, reads and wait signals go to the other service's internal port, each naming the service it comes from in `Wow-Service` ([Identity, tenancy and access](./identity#the-internal-port)).

## Published streams

Each aggregate's commits are published, by default, as a stream on its own Kafka topic, `wow.<context>.<aggregate>.state`. A record on it is a **state event**: the commit's event stream plus the aggregate's state after it. A consumer gets the state with the change and does not have to ask the upstream service for it. An aggregate whose state is too large to send can publish its events without the state; one that should not be seen outside can stay unpublished.

Events are upgraded to their current revision before they are published, and the stream's schema is in the Manifest. The stream is the context's public language, and the Manifest compatibility check guards it ([One contract](./contract#compatibility)).

A subscription to another context's stream works exactly like a subscription to the service's own log: a handler, a checkpoint, at-least-once delivery, parking, signals. The handler cannot tell the source apart.

- Partitions of the topic are leased, in a lease group of the topic's own spread by the same ownership as the log's partitions, not by a Kafka consumer group, and offsets are kept in the service's own checkpoint store. One consumer per node and topic feeds every subscription on that topic.
- Parking works per aggregate here too. A topic cannot be read per aggregate, so the ledger records the offset where the aggregate stopped, and resuming rescans that partition from it for the aggregate's records. An entry whose offset Kafka no longer retains cannot be resumed, only skipped.
- If the upstream publishes without state, the handler declares a nullable state. A service that expects state from a stream that has none does not start.

When the upstream context's API jar is on the classpath, the handler can take the upstream's own event classes.

## Commands to another context

A command for another context is written to that context's command topic, `wow.<context>.commands`, keyed and partitioned like its log. The sender, typically a saga, is done once Kafka has durably accepted the command. It does not wait for the target, and it is not in the target's cluster channel.

The target's intake executes the command from its topic on the owner of the aggregate's partition: deduplication by request id, decide, append. A caller's request another service relayed through the topic is admitted again, as the target's port admits that caller: held to its platform roles, admitted by its own tenant policy and reserved targets, and authorized by its authorizer, before its body is read ([Where CoSec decides](../operate/security#where-cosec-decides)). A saga's command carries no caller and meets none of it. Because a saga's command has a request id derived from the commit that triggered it, a command sent twice commits once.

**A rejection comes back.** A rejection is a business outcome the sender needs to know about: the stock ran out, the payment was declined. The command carries where to reply, and the target writes a rejection receipt to the sending context's receipts topic, `wow.<context>.receipts`, before it acknowledges the command. The sending saga handles it in its rejection handler and can compensate; with no handler for it, the receipt parks the saga's aggregate, as a rejection within its own context does. If the target crashes in between, the command is delivered again, rejected again, and the receipt sent again; the saga ignores the duplicate by command id. A rejection writes nothing to the log, so the aggregate's next command on the command topic waits until the target's checkpoint has passed the rejection: no command of the topic commits before the rejected one could be read again, and read again it is decided on the state it was rejected on. A commit that reaches the aggregate another way meanwhile is not held: a request at the target's port for a type not routed through the topic, a command a saga or a timer of the target derives in process, a forward from another node. A command read again after one is decided on the state it finds, as a command sent again is. A saga can ask for a receipt on success too. A receipt is the target's word, written where the command's record says and for the execution it names: whoever may write the target's command topic can make it write one, so the command topics' and receipts topics' ACLs decide whom a context trusts with its sagas' receipts ([Restrict the command topics](../operate/security#restrict-the-command-topics)).

Only a technical failure while executing, not a rejection, goes to the target's failure ledger.

The same topic serves a context's own asynchronous commands when an aggregate type is routed through Kafka, so that a command is durable once accepted.

## Synchronous calls

Sometimes the sender needs the target's answer before it can go on: the number the target assigned, its version, its rejection. A saga then calls the target's command gateway synchronously, through the framework's client rather than hand-written HTTP:

- the call goes to the target service's internal port, naming the calling service in `Wow-Service`, which the target takes as its caller;
- it carries a request id derived from the root command, so a retried or replayed call does not commit twice;
- it carries the root command's scope, operator and request facts, which the target takes only on its internal port, from a service that names itself;
- it can carry the wait, so a caller still waiting on the chain sees the target's stages;
- a rejection is returned as a rejection and is not retried; a call that gets no answer fails the handler, which is retried within its budget and then parks the aggregate.

A saga declares the commands it calls, and the Manifest lists them. The default between contexts remains the command topic with receipts. Use a call only where the target being up is a precondition anyway.

## Typed clients

Code that is not a saga, such as a service endpoint or a scheduled job, sends commands and runs queries through typed clients: a command client and a query API. For a context the service hosts, they run in-process, without encoding the command. For another context, a command goes to its command topic or over HTTP to its service, and a query goes over HTTP. The calling code is the same either way.

The remote side comes from the other context's contract, published with its api module. A consumer depends only on that api module; it writes no paths and no HTTP client code. Errors arrive as typed codes that say whether a retry is safe: a query is sent again only when its problem says a retry may get past it (busy, 429; a store, node or peer unavailable, 503) or no connection could be made, a timeout (504) is never retried as it is, and a streamed query resumes where it stopped.

## Contracts

All of this needs only the other context's api module. Its contract, which the service finds on its classpath, is read to check a command before sending it, to check a wait plan that reaches into the other context, and to check a published stream it subscribes to. [One contract](./contract#contracts-between-services) explains where the contract comes from.

## Waiting across contexts

A wait can follow a chain into other contexts: an order committed, then the payment saga handled it, then the command it sent committed in inventory. Each hop resolves the node the first command came from by its service and node id and signals it directly. A wait that goes on through a published stream travels in the stream's record, naming only that service and node id — never an internal address; [Published topics](../operate/security#published-topics) says which records carry one. [Waiting for outcomes](./waits) explains the rules.
