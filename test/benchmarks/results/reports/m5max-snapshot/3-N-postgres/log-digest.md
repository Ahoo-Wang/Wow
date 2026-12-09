# Node log digest: 3-N-postgres

The warnings and errors of node-1.log, node-2.log, node-3.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | node-2 | node-3 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 1 | 1 | 10:48:51 | 10:48:55 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 1 | 1 | 10:49:11 | 10:49:11 |
| M3 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 11738 | 3335 | 12194 | 10:58:40 | 10:59:20 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 12839 | 4129 | 11730 | 10:58:40 | 10:59:20 |
| M5 | WARN | `m.a.wow.http.internal.HttpSignalSender` | Dropped the signal of the wait <id> of node node-<n> of service transfer-service (its wait was over before it was sent); <n> dropped so far. |  | 0 | 0 | 1 | 10:59:12 | 10:59:12 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e3-sweep 1024 | 28 | M3 × 19, M4 × 9 |
| e3-sweep 4096 | 55938 | M3 × 27248, M4 × 28689, M5 × 1 |
| outside the measurements | 6 | M1 × 3, M2 × 3 |

## First line of each

- M1 (node-1): `2026-12-09T10:48:51.403-08:00  WARN 58388 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-09T10:49:11.223-08:00  WARN 58388 --- [transfer-service] [ctor-http-nio-8] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-09T10:58:40.979-08:00  WARN 58388 --- [transfer-service] [atcher-worker-9] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 2 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0091087 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M4 (node-1): `2026-12-09T10:58:40.985-08:00  WARN 58388 --- [transfer-service] [tcher-worker-10] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 32 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0000937 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-3): `2026-12-09T10:59:12.179-08:00  WARN 58498 --- [transfer-service] [tcher-worker-10] m.a.wow.http.internal.HttpSignalSender   : Dropped the signal of the wait 01a25c2c-617a-7af6-a495-3af1db22b480 of node node-2 of service transfer-service (its wait was over before it was sent); 1 dropped so far.`
