# Node log digest: 3-N-mongo

The warnings and errors of node-1.log, node-2.log, node-3.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | node-2 | node-3 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 1 | 1 | 21:12:59 | 21:13:04 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 1 | 1 | 21:13:19 | 21:13:19 |
| M3 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 7136 | 1583 | 2117 | 21:22:52 | 21:23:32 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 6605 | 1212 | 2436 | 21:22:52 | 21:23:32 |
| M5 | WARN | `m.a.wow.http.internal.HttpSignalSender` | Dropped the signal of the wait <id> of node node-<n> of service transfer-service (its wait was over before it was sent); <n> dropped so far. |  | 1 | 0 | 0 | 21:23:09 | 21:23:09 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e3-sweep 1024 | 34 | M3 × 14, M4 × 20 |
| e3-sweep 4096 | 21056 | M3 × 10822, M4 × 10233, M5 × 1 |
| outside the measurements | 6 | M1 × 3, M2 × 3 |

## First line of each

- M1 (node-1): `2026-12-08T21:12:59.921-08:00  WARN 9431 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-08T21:13:19.481-08:00  WARN 9431 --- [transfer-service] [ctor-http-nio-6] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-08T21:22:52.932-08:00  WARN 9431 --- [transfer-service] [atcher-worker-7] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 28 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0010939 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M4 (node-1): `2026-12-08T21:22:52.932-08:00  WARN 9431 --- [transfer-service] [atcher-worker-4] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 28 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0087181 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-1): `2026-12-08T21:23:09.862-08:00  WARN 9431 --- [transfer-service] [atcher-worker-4] m.a.wow.http.internal.HttpSignalSender   : Dropped the signal of the wait 01a25941-4677-7c1a-b987-56c40a1696af of node node-3 of service transfer-service (its wait was over before it was sent); 1 dropped so far.`
