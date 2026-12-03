# Node log digest: 3-N-postgres

The warnings and errors of node-1.log, node-2.log, node-3.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | node-2 | node-3 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 1 | 1 | 05:12:17 | 05:12:22 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 1 | 1 | 05:12:37 | 05:12:37 |
| M3 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 10895 | 2662 | 8462 | 05:22:00 | 05:22:39 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 11376 | 3190 | 9074 | 05:22:00 | 05:22:39 |
| M5 | WARN | `m.a.wow.http.internal.HttpSignalSender` | Dropped the signal of wait <id> to <n>.<n>.<n>.<n>:<n> (java.net.http.HttpTimeoutException: request timed out); <n> dropped so far. |  | 0 | 0 | 1 | 05:22:19 | 05:22:19 |
| M6 | WARN | `m.a.wow.http.internal.HttpSignalSender` | Dropped the signal of wait <id> to <n>.<n>.<n>.<n>:<n> (its wait was over before it was sent); <n> dropped so far. |  | 1 | 0 | 0 | 05:22:20 | 05:22:20 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e3-sweep 1024 | 516 | M3 × 240, M4 × 276 |
| e3-sweep 4096 | 45145 | M3 × 21779, M4 × 23364, M5 × 1, M6 × 1 |
| outside the measurements | 6 | M1 × 3, M2 × 3 |

## First line of each

- M1 (node-1): `2026-12-03T05:12:17.660-08:00  WARN 32296 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-03T05:12:37.396-08:00  WARN 32296 --- [transfer-service] [ctor-http-nio-8] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-03T05:22:00.675-08:00  WARN 32296 --- [transfer-service] [atcher-worker-5] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 2 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0063166 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M4 (node-1): `2026-12-03T05:22:00.676-08:00  WARN 32296 --- [transfer-service] [atcher-worker-1] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 2 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0066932 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-3): `2026-12-03T05:22:19.418-08:00  WARN 32402 --- [transfer-service] [atcher-worker-7] m.a.wow.http.internal.HttpSignalSender   : Dropped the signal of wait 01a23c11-cd85-7327-851c-8110b10de0f5 to 127.0.0.1:19091 (java.net.http.HttpTimeoutException: request timed out); 1 dropped so far.`
- M6 (node-1): `2026-12-03T05:22:20.990-08:00  WARN 32296 --- [transfer-service] [tcher-worker-13] m.a.wow.http.internal.HttpSignalSender   : Dropped the signal of wait 01a23c11-d39a-781c-aca5-d4809dfc77e6 to 127.0.0.1:19092 (its wait was over before it was sent); 1 dropped so far.`
