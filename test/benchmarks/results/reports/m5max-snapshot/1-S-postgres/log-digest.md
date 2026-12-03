# Node log digest: 1-S-postgres

The warnings and errors of node-1.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 04:24:42 | 04:24:42 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 04:24:44 | 04:24:44 |
| M3 | WARN | `reactor.netty.channel.FluxReceive` | [<channel>, L:/<n>.<n>.<n>.<n>:<n> - R:/<n>.<n>.<n>.<n>:<n>] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset |  | 75 | 04:35:34 | 04:48:03 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 2569 | 04:35:34 | 04:36:14 |
| M5 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 2687 | 04:35:34 | 04:36:14 |
| M6 | WARN | `m.a.wow.query.observe.QueryLogObserver` | Query store [default] runs as many queries as it allows at once (<n>): it refuses queries (<n> wow.query.busy). Later refusals are counted, and logged at debug level until it admits a query at once <n> seconds after the … |  | 2 | 04:40:19 | 04:40:33 |
| M7 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription wow.transport-sink.account throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succ… |  | 542 | 04:40:19 | 04:40:59 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e3-sweep 1024 | 173 | M3 × 54, M4 × 58, M5 × 61 |
| e3-sweep 4096 | 5137 | M4 × 2511, M5 × 2626 |
| e1-zipf-sweep 1024 | 3 | M6 × 1, M7 × 2 |
| e1-zipf-sweep 4096 | 541 | M6 × 1, M7 × 540 |
| e1-hot-sweep 1024 | 21 | M3 × 21 |
| outside the measurements | 2 | M1 × 1, M2 × 1 |

## First line of each

- M1 (node-1): `2026-12-03T04:24:42.328-08:00  WARN 15943 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-03T04:24:44.524-08:00  WARN 15943 --- [transfer-service] [ctor-http-nio-4] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-03T04:35:34.488-08:00  WARN 15943 --- [transfer-service] [tor-http-nio-12] reactor.netty.channel.FluxReceive        : [af0c2c26-1, L:/127.0.0.1:18080 - R:/127.0.0.1:55768] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset`
- M4 (node-1): `2026-12-03T04:35:34.626-08:00  WARN 15943 --- [transfer-service] [tcher-worker-19] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 24 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0091150 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-1): `2026-12-03T04:35:34.626-08:00  WARN 15943 --- [transfer-service] [atcher-worker-2] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 24 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0080831 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M6 (node-1): `2026-12-03T04:40:19.990-08:00  WARN 15943 --- [transfer-service] [atcher-worker-7] m.a.wow.query.observe.QueryLogObserver   : Query store [default] runs as many queries as it allows at once (5): it refuses queries (429 wow.query.busy). Later refusals are counted, and logged at debug level until it admits a query at once 10 seconds after the last one.`
- M7 (node-1): `2026-12-03T04:40:19.991-08:00  WARN 15943 --- [transfer-service] [atcher-worker-7] m.a.w.r.subscription.PartitionThrottle   : Subscription wow.transport-sink.account throttles partition 21 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0000021 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
