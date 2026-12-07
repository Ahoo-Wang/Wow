# Node log digest: 1-S-mongo

The warnings and errors of node-1.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 11:33:01 | 11:33:01 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 11:33:03 | 11:33:03 |
| M3 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 2073 | 11:44:25 | 11:45:05 |
| M4 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 2026 | 11:44:25 | 11:45:05 |
| M5 | WARN | `reactor.netty.channel.FluxReceive` | [<channel>, L:/<n>.<n>.<n>.<n>:<n> - R:/<n>.<n>.<n>.<n>:<n>] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset |  | 71 | 11:49:17 | 11:56:56 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e3-sweep 1024 | 93 | M3 × 67, M4 × 26 |
| e3-sweep 4096 | 4006 | M3 × 2006, M4 × 2000 |
| e1-zipf-sweep 1024 | 16 | M5 × 16 |
| e1-hot-sweep 1024 | 55 | M5 × 55 |
| outside the measurements | 2 | M1 × 1, M2 × 1 |

## First line of each

- M1 (node-1): `2026-12-07T11:33:01.241-08:00  WARN 71900 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-07T11:33:03.571-08:00  WARN 71900 --- [transfer-service] [tor-http-nio-16] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-07T11:44:25.416-08:00  WARN 71900 --- [transfer-service] [atcher-worker-5] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 15 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0042663 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M4 (node-1): `2026-12-07T11:44:25.416-08:00  WARN 71900 --- [transfer-service] [atcher-worker-1] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 14 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0030430 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M5 (node-1): `2026-12-07T11:49:17.433-08:00  WARN 71900 --- [transfer-service] [ctor-http-nio-8] reactor.netty.channel.FluxReceive        : [eba9f429-1, L:/127.0.0.1:18080 - R:/127.0.0.1:60318] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset`
