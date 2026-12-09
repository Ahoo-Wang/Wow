# Node log digest: 3-N-mongo

The warnings and errors of node-1.log, node-2.log, node-3.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | node-2 | node-3 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 1 | 1 | 11:02:31 | 11:02:35 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 1 | 1 | 11:02:51 | 11:02:51 |
| M3 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 9002 | 2446 | 3466 | 11:12:23 | 11:13:03 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 9883 | 3215 | 3289 | 11:12:23 | 11:13:03 |
| M5 | WARN | `me.ahoo.wow.kernel.KernelSnapshots` | Loading the snapshot of transfer.account/(<n>)/acc-<n> gave no answer within 2s; replaying its log. Later failures are counted (wow.store.fallbacks), and logged at debug level until a load succeeds. |  | 0 | 1 | 0 | 11:12:35 | 11:12:35 |
| M6 | WARN | `m.a.wow.http.internal.HttpSignalSender` | Dropped the signal of the wait <id> of node node-<n> of service transfer-service (its wait was over before it was sent); <n> dropped so far. |  | 1 | 0 | 0 | 11:12:40 | 11:12:40 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e3-sweep 1024 | 13 | M3 × 8, M4 × 5 |
| e3-sweep 4096 | 31290 | M3 × 14906, M4 × 16382, M5 × 1, M6 × 1 |
| outside the measurements | 6 | M1 × 3, M2 × 3 |

## First line of each

- M1 (node-1): `2026-12-09T11:02:31.402-08:00  WARN 63358 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-09T11:02:51.018-08:00  WARN 63358 --- [transfer-service] [tor-http-nio-14] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-09T11:12:23.974-08:00  WARN 63358 --- [transfer-service] [atcher-worker-1] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 27 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0022573 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M4 (node-1): `2026-12-09T11:12:23.975-08:00  WARN 63358 --- [transfer-service] [tcher-worker-18] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 19 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0052045 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-2): `2026-12-09T11:12:35.827-08:00  WARN 63421 --- [transfer-service] [tcher-worker-17] me.ahoo.wow.kernel.KernelSnapshots       : Loading the snapshot of transfer.account/(0)/acc-0085496 gave no answer within 2s; replaying its log. Later failures are counted (wow.store.fallbacks), and logged at debug level until a load succeeds.`
- M6 (node-1): `2026-12-09T11:12:40.929-08:00  WARN 63358 --- [transfer-service] [tcher-worker-15] m.a.wow.http.internal.HttpSignalSender   : Dropped the signal of the wait 01a25c38-b8b9-70e7-8720-66aa3c785da9 of node node-3 of service transfer-service (its wait was over before it was sent); 1 dropped so far.`
