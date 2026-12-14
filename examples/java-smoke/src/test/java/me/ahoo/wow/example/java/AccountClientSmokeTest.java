/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.example.java;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import me.ahoo.wow.api.aggregate.AggregateType;
import me.ahoo.wow.api.caller.Caller;
import me.ahoo.wow.api.client.CommandRejectedException;
import me.ahoo.wow.api.query.ListQuery;
import me.ahoo.wow.api.query.MatchAllFilter;
import me.ahoo.wow.api.read.Snapshot;
import me.ahoo.wow.api.result.CommandResult;
import me.ahoo.wow.client.EndpointResolver;
import me.ahoo.wow.client.RetryPolicy;
import me.ahoo.wow.client.WowClient;
import me.ahoo.wow.client.WowClientOptions;
import me.ahoo.wow.client.java.JavaCommandClient;
import me.ahoo.wow.client.java.JavaQueryApi;
import me.ahoo.wow.client.java.JavaTenantSnapshotQueries;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pure Java smoke test calling {@link WowClient}, {@link JavaCommandClient}, and {@link JavaQueryApi} against the
 * KSP-generated {@code META-INF/wow/manifest/java-smoke.json} of this Java domain.
 */
class AccountClientSmokeTest {
    private static final String CONTRACT_RESOURCE = "META-INF/wow/contract.json";
    private static final String FRAGMENT_RESOURCE = "META-INF/wow/manifest/java-smoke.json";

    private record StubReply(int status, String contentType, String body) {
    }

    private record RecordedRequest(String method, String path, String body) {
    }

    private HttpServer server;
    private WowClient client;
    private JavaCommandClient commands;
    private JavaTenantSnapshotQueries<WalletState> wallets;
    private final Queue<StubReply> replies = new ConcurrentLinkedQueue<>();
    private final List<RecordedRequest> requests = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();

        URI base = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        ClassLoader fragmentAsContract = new ClassLoader(getClass().getClassLoader()) {
            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                if (CONTRACT_RESOURCE.equals(name)) {
                    return getParent().getResources(FRAGMENT_RESOURCE);
                }
                return super.getResources(name);
            }
        };
        EndpointResolver endpoints = EndpointResolver.of(Map.of("smoke", base), Map.of("smoke", base));
        WowClientOptions options = WowClientOptions.DEFAULT
            .withTimeout(Duration.ofSeconds(5))
            .withConnectTimeout(Duration.ofSeconds(1))
            .withRetry(RetryPolicy.NONE)
            .withClassLoader(fragmentAsContract);

        client = WowClient.service("java-smoke-caller", endpoints, options);
        Caller caller = Caller.of("t1");
        commands = JavaCommandClient.of(client.getCommands()).of(caller);
        wallets = JavaQueryApi.of(client.getQueries()).of(caller).snapshots(WalletState.class);
    }

    @AfterEach
    void stop() {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        requests.add(new RecordedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), requestBody));
        StubReply reply = replies.poll();
        if (reply == null) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
            return;
        }
        byte[] bytes = reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", reply.contentType());
        exchange.sendResponseHeaders(reply.status(), bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String succeededResult(String aggregate, String id, String commandName, int version) {
        return """
            {
              "format": 1,
              "commandId": "cmd-1",
              "requestId": "req-1",
              "correlationId": "corr-1",
              "ref": {"type": {"context": "smoke", "name": "%s"}, "tenantId": "t1", "id": "%s"},
              "hop": {"stage": "committed", "context": "smoke"},
              "function": {"kind": "command", "context": "smoke", "processor": "%s", "name": "%s"},
              "status": "succeeded",
              "version": %d,
              "signalTime": 1000
            }
            """.formatted(aggregate, id, aggregate, commandName, version);
    }

    @Test
    void javaClientShouldSendGeneratedJavaCommandsAndReadJavaSnapshots() {
        replies.add(new StubReply(200, "application/json", succeededResult("account", "alice", "OpenAccount", 1)));
        replies.add(new StubReply(200, "application/json", succeededResult("account", "alice", "Deposit", 2)));
        replies.add(new StubReply(200, "application/json", succeededResult("account", "alice", "RenameAccount", 3)));

        CommandResult opened = commands.sendAndWait(new OpenAccount("Alice"), "alice");
        assertEquals(CommandResult.Status.SUCCEEDED, opened.getStatus());
        assertEquals("/smoke/account/alice/open-account", requests.get(0).path());
        assertTrue(requests.get(0).body().contains("\"owner\":\"Alice\""));

        CommandResult deposited = commands.sendAndWaitAsync(new Deposit(50L), "alice").join();
        assertEquals(CommandResult.Status.SUCCEEDED, deposited.getStatus());
        assertEquals("/smoke/account/alice/deposit", requests.get(1).path());

        CommandResult renamed = commands.sendAndWait(new RenameAccount("alice", "Alicia"));
        assertEquals(CommandResult.Status.SUCCEEDED, renamed.getStatus());
        assertEquals("/smoke/account/rename-account", requests.get(2).path());
        assertTrue(requests.get(2).body().contains("\"id\":\"alice\""));

        String walletSnapshot = """
            {
              "tenantId": "t1",
              "aggregateId": "w-1",
              "version": 2,
              "deleted": false,
              "firstEventTime": 1000,
              "lastEventTime": 2000,
              "state": {"owner": "Alice", "openedAt": 1000, "balance": 100, "bonusTotal": 15}
            }
            """;
        replies.add(new StubReply(200, "application/json", walletSnapshot));
        replies.add(new StubReply(200, "application/json", "{\"list\":[" + walletSnapshot + "],\"limited\":false}"));

        Snapshot<WalletState> single = wallets.state("w-1");
        assertEquals("Alice", single.getState().getOwner());
        assertEquals(100L, single.getState().getBalance());
        assertEquals(15L, single.getState().getBonusTotal());

        List<Snapshot<WalletState>> listed = wallets.list(ListQuery.of(MatchAllFilter.INSTANCE));
        assertEquals(1, listed.size());
        assertEquals("w-1", listed.get(0).getRef().getId());
        assertEquals(new AggregateType("smoke", "wallet"), wallets.getType());
    }

    @Test
    void javaClientShouldSurfaceJavaRejectionCodeAsCommandRejectedException() {
        String rejectedBody = """
            {
              "type": "about:blank",
              "title": "Rejected",
              "status": 409,
              "code": "%s",
              "detail": "The balance is 0.",
              "result": {
                "format": 1,
                "commandId": "cmd-2",
                "requestId": "req-2",
                "correlationId": "corr-2",
                "ref": {"type": {"context": "smoke", "name": "account"}, "tenantId": "t1", "id": "alice"},
                "hop": {"stage": "committed", "context": "smoke"},
                "function": {"kind": "command", "context": "smoke", "processor": "account", "name": "Withdraw"},
                "status": "rejected",
                "error": {"code": "%s", "message": "The balance is 0."},
                "signalTime": 2000
              }
            }
            """.formatted(AccountRejections.INSUFFICIENT_BALANCE, AccountRejections.INSUFFICIENT_BALANCE);
        replies.add(new StubReply(409, "application/problem+json", rejectedBody));

        CommandRejectedException rejected = assertThrows(
            CommandRejectedException.class,
            () -> commands.sendAndWait(new Withdraw(150L), "alice")
        );
        assertEquals(AccountRejections.INSUFFICIENT_BALANCE, rejected.getCode());
    }
}
