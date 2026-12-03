# Node log digest: 3-N-mongo

The warnings and errors of node-1.log, node-2.log, node-3.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | node-2 | node-3 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 1 | 1 | 05:25:42 | 05:25:46 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 1 | 1 | 05:26:02 | 05:26:02 |
| M3 | WARN | `reactor.netty.channel.FluxReceive` | [<channel>, L:/<n>.<n>.<n>.<n>:<n> - R:/<n>.<n>.<n>.<n>:<n>] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset |  | 0 | 0 | 35 | 05:30:47 | 05:35:32 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 6696 | 1467 | 1126 | 05:35:33 | 05:36:12 |
| M5 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 7502 | 1821 | 1033 | 05:35:33 | 05:36:13 |
| M6 | WARN | `m.a.wow.http.internal.HttpSignalSender` | Dropped the signal of wait <id> to <n>.<n>.<n>.<n>:<n> (its wait was over before it was sent); <n> dropped so far. |  | 1 | 1 | 0 | 05:35:42 | 05:35:48 |
| M7 | WARN | `me.ahoo.wow.kernel.KernelSnapshots` | Loading the snapshot of transfer.account/(<n>)/acc-<n> gave no answer within 2s; replaying its log. Later failures are counted (wow.store.fallbacks), and logged at debug level until a load succeeds. |  | 2 | 0 | 0 | 05:35:46 | 05:35:47 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e1-sweep 1024 | 6 | M3 × 6 |
| e3-sweep 1024 | 29 | M3 × 29 |
| e3-sweep 4096 | 19649 | M4 × 9289, M5 × 10356, M6 × 2, M7 × 2 |
| outside the measurements | 6 | M1 × 3, M2 × 3 |

## First line of each

- M1 (node-1): `2026-12-03T05:25:42.393-08:00  WARN 37029 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-03T05:26:02.222-08:00  WARN 37029 --- [transfer-service] [tor-http-nio-18] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-3): `2026-12-03T05:30:47.716-08:00  WARN 37133 --- [transfer-service] [ctor-http-nio-3] reactor.netty.channel.FluxReceive        : [a28873de-1, L:/127.0.0.1:18082 - R:/127.0.0.1:58459] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset`
- M4 (node-1): `2026-12-03T05:35:33.240-08:00  WARN 37029 --- [transfer-service] [tcher-worker-18] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 63 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0051681 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-1): `2026-12-03T05:35:33.241-08:00  WARN 37029 --- [transfer-service] [atcher-worker-4] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 34 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0064721 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M6 (node-1): `2026-12-03T05:35:48.821-08:00  WARN 37029 --- [transfer-service] [tcher-worker-18] m.a.wow.http.internal.HttpSignalSender   : Dropped the signal of wait 01a23c1e-26e1-752b-bb14-f3a139692630 to 127.0.0.1:19092 (its wait was over before it was sent); 1 dropped so far.`
- M7 (node-1): `2026-12-03T05:35:46.077-08:00  WARN 37029 --- [transfer-service] [tcher-worker-10] me.ahoo.wow.kernel.KernelSnapshots       : Loading the snapshot of transfer.account/(0)/acc-0065812 gave no answer within 2s; replaying its log. Later failures are counted (wow.store.fallbacks), and logged at debug level until a load succeeds.`
