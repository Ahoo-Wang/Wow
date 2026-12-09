# Node log digest: 1-S-postgres

The warnings and errors of node-1.log, by message (numbers and ids masked), then by the measurement step they fell in; a step's window runs from the end of the step before it, so it includes its warm-up. Times are the host's local time.

| Id | Level | Logger | Message | Cause | node-1 | First | Last |
| --- | --- | --- | --- | --- | --- | --- | --- |
| M1 | WARN | `m.a.w.s.b.t.TransportAutoConfiguration` | Command topic wow.transfer.commands has replication factor <n> and min.insync.replicas <n>: a command accepted on it is lost with one broker. A command topic needs both at least <n>. |  | 1 | 12:58:34 | 12:58:34 |
| M2 | WARN | `m.a.w.h.caller.AnonymousCallerResolver` | No CallerResolver is configured: every request is served as the anonymous caller (tenant (<n>), no scope). |  | 1 | 12:58:36 | 12:58:36 |
| M3 | WARN | `reactor.netty.channel.FluxReceive` | [<channel>, L:/<n>.<n>.<n>.<n>:<n> - R:/<n>.<n>.<n>.<n>:<n>] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset |  | 293 | 13:00:39 | 13:00:39 |

## By step

| Measurement and step | Lines | Messages |
| --- | ---: | --- |
| e1-sweep 1024 | 293 | M3 × 293 |
| outside the measurements | 2 | M1 × 1, M2 × 1 |

## First line of each

- M1 (node-1): `2026-12-09T12:58:34.468-08:00  WARN 18082 --- [transfer-service] [           main] m.a.w.s.b.t.TransportAutoConfiguration   : Command topic wow.transfer.commands has replication factor 1 and min.insync.replicas 1: a command accepted on it is lost with one broker. A command topic needs both at least 2.`
- M2 (node-1): `2026-12-09T12:58:36.769-08:00  WARN 18082 --- [transfer-service] [tor-http-nio-15] m.a.w.h.caller.AnonymousCallerResolver   : No CallerResolver is configured: every request is served as the anonymous caller (tenant (0), no scope).`
- M3 (node-1): `2026-12-09T13:00:39.563-08:00  WARN 18082 --- [transfer-service] [tor-http-nio-18] reactor.netty.channel.FluxReceive        : [a5af1aee-1, L:/127.0.0.1:18080 - R:/127.0.0.1:55983] An exception has been observed post termination, use DEBUG level to see the full stack: java.net.SocketException: Connection reset`
