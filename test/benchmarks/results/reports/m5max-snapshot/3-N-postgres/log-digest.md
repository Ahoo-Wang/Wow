# Node log digest: 3-N-postgres

The warnings and errors of node-1.log, node-2.log, node-3.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | node-2 | node-3 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 1 | 1 | 21:33:28 | 21:33:32 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 1 | 1 | 21:33:48 | 21:33:48 |
| M3 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 10999 | 2773 | 8193 | 21:43:13 | 21:43:53 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 11800 | 3410 | 7863 | 21:43:13 | 21:43:52 |
| M5 | WARN | `m.a.wow.http.internal.HttpSignalSender` | Dropped the signal of the wait <id> of node node-<n> of service transfer-service (its wait was over before it was sent); <n> dropped so far. |  | 1 | 0 | 0 | 21:43:53 | 21:43:53 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e3-sweep 4096 | 45039 | M3 × 21965, M4 × 23073, M5 × 1 |
| outside the measurements | 6 | M1 × 3, M2 × 3 |

## First line of each

- M1 (node-1): `2026-12-09T21:33:28.377-08:00  WARN 29707 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-09T21:33:48.074-08:00  WARN 29707 --- [transfer-service] [tor-http-nio-13] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-09T21:43:13.071-08:00  WARN 29707 --- [transfer-service] [tcher-worker-16] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 19 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0072182 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M4 (node-1): `2026-12-09T21:43:13.072-08:00  WARN 29707 --- [transfer-service] [tcher-worker-18] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 13 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0090697 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-1): `2026-12-09T21:43:53.663-08:00  WARN 29707 --- [transfer-service] [atcher-worker-3] m.a.wow.http.internal.HttpSignalSender   : Dropped the signal of the wait 01a25e7a-9d26-7faf-946e-e1edf4d0a5c2 of node node-2 of service transfer-service (its wait was over before it was sent); 1 dropped so far.`
