# Node log digest: 3-N-postgres

The warnings and errors of node-1.log, node-2.log, node-3.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | node-2 | node-3 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 1 | 1 | 20:59:37 | 20:59:41 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 1 | 1 | 20:59:57 | 20:59:57 |
| M3 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 11384 | 3479 | 12447 | 21:09:17 | 21:09:56 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 11153 | 3139 | 13065 | 21:09:17 | 21:09:56 |
| M5 | WARN | `m.a.wow.http.internal.HttpSignalSender` | Dropped the signal of the wait <id> of node node-<n> of service transfer-service (its wait was over before it was sent); <n> dropped so far. |  | 1 | 0 | 0 | 21:09:38 | 21:09:38 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e3-sweep 4096 | 54668 | M3 × 27310, M4 × 27357, M5 × 1 |
| outside the measurements | 6 | M1 × 3, M2 × 3 |

## First line of each

- M1 (node-1): `2026-12-08T20:59:37.342-08:00  WARN 3841 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-08T20:59:57.084-08:00  WARN 3841 --- [transfer-service] [tor-http-nio-17] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-08T21:09:17.000-08:00  WARN 3841 --- [transfer-service] [atcher-worker-5] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 27 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0071217 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M4 (node-1): `2026-12-08T21:09:17.000-08:00  WARN 3841 --- [transfer-service] [tcher-worker-13] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 12 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0074958 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-1): `2026-12-08T21:09:38.404-08:00  WARN 3841 --- [transfer-service] [tcher-worker-18] m.a.wow.http.internal.HttpSignalSender   : Dropped the signal of the wait 01a25934-e4bf-751b-8a5d-7c129124daf7 of node node-2 of service transfer-service (its wait was over before it was sent); 1 dropped so far.`
