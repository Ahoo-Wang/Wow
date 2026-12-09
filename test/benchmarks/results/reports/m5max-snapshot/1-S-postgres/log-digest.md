# Node log digest: 1-S-postgres

The warnings and errors of node-1.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 09:59:39 | 09:59:39 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 09:59:41 | 09:59:41 |
| M3 | WARN | `reactor.netty.channel.FluxReceive` | [<channel>, L:/<n>.<n>.<n>.<n>:<n> - R:/<n>.<n>.<n>.<n>:<n>] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset |  | 7 | 10:10:40 | 10:10:40 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 2870 | 10:10:40 | 10:11:19 |
| M5 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 2897 | 10:10:40 | 10:11:19 |
| M6 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription wow.transport-sink.account throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succ… |  | 1472 | 10:15:32 | 10:16:13 |
| M7 | WARN | `m.a.wow.query.observe.QueryLogObserver` | Query store [default] runs as many queries as it allows at once (<n>): it refuses queries (<n> wow.query.busy). Later refusals are counted, and logged at debug level until it admits a query at once <n> seconds after the … |  | 1 | 10:15:32 | 10:15:32 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e3-sweep 1024 | 304 | M3 × 7, M4 × 128, M5 × 169 |
| e3-sweep 4096 | 5470 | M4 × 2742, M5 × 2728 |
| e1-zipf-sweep 4096 | 1471 | M6 × 1470, M7 × 1 |
| outside the measurements | 4 | M1 × 1, M2 × 1, M6 × 2 |

## First line of each

- M1 (node-1): `2026-12-09T09:59:39.221-08:00  WARN 40929 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-09T09:59:41.636-08:00  WARN 40929 --- [transfer-service] [tor-http-nio-13] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-09T10:10:40.454-08:00  WARN 40929 --- [transfer-service] [ctor-http-nio-8] reactor.netty.channel.FluxReceive        : [f219a58a-1, L:/127.0.0.1:18080 - R:/127.0.0.1:50909] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset`
- M4 (node-1): `2026-12-09T10:10:40.583-08:00  WARN 40929 --- [transfer-service] [atcher-worker-6] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 2 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0025092 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-1): `2026-12-09T10:10:40.585-08:00  WARN 40929 --- [transfer-service] [tcher-worker-16] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 2 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0068343 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M6 (node-1): `2026-12-09T10:15:32.000-08:00  WARN 40929 --- [transfer-service] [tcher-worker-16] m.a.w.r.subscription.PartitionThrottle   : Subscription wow.transport-sink.account throttles partition 8 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0000013 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M7 (node-1): `2026-12-09T10:15:32.001-08:00  WARN 40929 --- [transfer-service] [tcher-worker-13] m.a.wow.query.observe.QueryLogObserver   : Query store [default] runs as many queries as it allows at once (5): it refuses queries (429 wow.query.busy). Later refusals are counted, and logged at debug level until it admits a query at once 10 seconds after the last one.`
