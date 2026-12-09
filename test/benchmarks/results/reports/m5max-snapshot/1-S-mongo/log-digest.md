# Node log digest: 1-S-mongo

The warnings and errors of node-1.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 10:24:19 | 10:24:19 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 10:24:21 | 10:24:21 |
| M3 | WARN | `r.netty.transport.TransportConnector` | [<channel>, L:/[<n>:<n>:<n>:<n>:<n>:<n>:7f00:<n>]:<n> - R:/<n>.<n>.<n>.<n>:<n>] Failed to set channel option 'TCP_NODELAY' with value 'true' for channel '[id: 0x8a3c4ebd, L:/[<n>:<n>:<n>:<n>:<n>:<n>:7f00:<n>]:<n> - R:/<n… | java.net.SocketException: Invalid argument | 1 | 10:28:17 | 10:28:17 |
| M4 | WARN | `r.netty.transport.TransportConnector` | [<channel>, L:/[<n>:<n>:<n>:<n>:<n>:<n>:7f00:<n>]:<n> - R:/<n>.<n>.<n>.<n>:<n>] Failed to set channel option 'TCP_NODELAY' with value 'true' for channel '[id: 0xdcf0a4b9, L:/[<n>:<n>:<n>:<n>:<n>:<n>:7f00:<n>]:<n> - R:/<n… | java.net.SocketException: Invalid argument | 1 | 10:28:17 | 10:28:17 |
| M5 | WARN | `reactor.netty.channel.FluxReceive` | [<channel>, L:/[<n>:<n>:<n>:<n>:<n>:<n>:7f00:<n>]:<n> - R:/<n>.<n>.<n>.<n>:<n>] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset |  | 2 | 10:28:17 | 10:28:17 |
| M6 | WARN | `reactor.netty.channel.FluxReceive` | [<channel>, L:/<n>.<n>.<n>.<n>:<n> - R:/<n>.<n>.<n>.<n>:<n>] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset |  | 69 | 10:28:57 | 10:47:51 |
| M7 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onPrepared throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings succeed… |  | 2943 | 10:35:12 | 10:35:52 |
| M8 | WARN | `m.a.w.r.subscription.PartitionThrottle` | Subscription TransferSaga.onAmountEntered throttles partition <n> of group transfer-service/transfer: the downstream of transfer.account/(<n>)/acc-<n> pushed back; it runs at most <n> handlings at once until handlings su… |  | 3097 | 10:35:12 | 10:35:52 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e1-sweep 256 | 4 | M3 × 1, M4 × 1, M5 × 2 |
| e1-sweep 1024 | 37 | M6 × 37 |
| e3-sweep 1024 | 86 | M7 × 57, M8 × 29 |
| e3-sweep 4096 | 5954 | M7 × 2886, M8 × 3068 |
| e1-zipf-sweep 1024 | 12 | M6 × 12 |
| e1-hot-sweep 1024 | 20 | M6 × 20 |
| outside the measurements | 2 | M1 × 1, M2 × 1 |

## First line of each

- M1 (node-1): `2026-12-09T10:24:19.382-08:00  WARN 49667 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-09T10:24:21.738-08:00  WARN 49667 --- [transfer-service] [tor-http-nio-12] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-09T10:28:17.352-08:00  WARN 49667 --- [transfer-service] [ctor-http-nio-2] r.netty.transport.TransportConnector     : [8a3c4ebd, L:/[0:0:0:0:0:0:7f00:1]:18080 - R:/112.0.0.0:19202] Failed to set channel option 'TCP_NODELAY' with value 'true' for channel '[id: 0x8a3c4ebd, L:/[0:0:0:0:0:0:7f00:1]:18080 - R:/112.0.0.0:19202]'`; cause `java.net.SocketException: Invalid argument`
- M4 (node-1): `2026-12-09T10:28:17.354-08:00  WARN 49667 --- [transfer-service] [ctor-http-nio-2] r.netty.transport.TransportConnector     : [dcf0a4b9, L:/[0:0:0:0:0:0:7f00:1]:18080 - R:/1.0.0.0:50232] Failed to set channel option 'TCP_NODELAY' with value 'true' for channel '[id: 0xdcf0a4b9, L:/[0:0:0:0:0:0:7f00:1]:18080 - R:/1.0.0.0:50232]'`; cause `java.net.SocketException: Invalid argument`
- M5 (node-1): `2026-12-09T10:28:17.354-08:00  WARN 49667 --- [transfer-service] [ctor-http-nio-2] reactor.netty.channel.FluxReceive        : [8a3c4ebd-1, L:/[0:0:0:0:0:0:7f00:1]:18080 - R:/112.0.0.0:19202] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset`
- M6 (node-1): `2026-12-09T10:28:57.466-08:00  WARN 49667 --- [transfer-service] [tor-http-nio-13] reactor.netty.channel.FluxReceive        : [a956bf36-1, L:/127.0.0.1:18080 - R:/127.0.0.1:63977] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset`
- M7 (node-1): `2026-12-09T10:35:12.724-08:00  WARN 49667 --- [transfer-service] [tcher-worker-19] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onPrepared throttles partition 54 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0024244 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
- M8 (node-1): `2026-12-09T10:35:12.731-08:00  WARN 49667 --- [transfer-service] [tcher-worker-19] m.a.w.r.subscription.PartitionThrottle   : Subscription TransferSaga.onAmountEntered throttles partition 6 of group transfer-service/transfer: the downstream of transfer.account/(0)/acc-0004336 pushed back; it runs at most 512 handlings at once until handlings succeed again.`
