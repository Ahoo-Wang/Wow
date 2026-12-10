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

import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * bench.sh's store preflight for Kafka (store_preflight in preflight.sh): whether the address the nodes are given
 * answers as this session's own Kafka, through the same resolution of `localhost` a node makes, before any node
 * starts. Another tool can hold the store's port on the host (kubefwd forwarding a cluster's MongoDB on
 * 127.0.0.1:27017, say) while Docker still publishes the container and reports it healthy; a node then meets that
 * other server and fails only at its selection timeout.
 *
 *   java -cp '<server install>/lib/*' KafkaPreflight.java <bootstrap servers> <cluster id>
 *
 * Exit 0 when it answers as expected, 3 when something else answers (printing what), 4 when nothing answers in
 * 5 s, 5 when the install lacks the store's client (nothing checked). One store a file: Java compiles a
 * source file whole, so a check names only its own store's driver, and an install that carries one store's driver
 * (axon-server: PostgreSQL's alone) is checked for that store without the others' drivers on its class path.
 */
public class KafkaPreflight {
    public static void main(String[] args) throws Exception {
        try {
            kafka(args[0], args[1]);
        } catch (NoClassDefFoundError e) {
            System.out.println("not checked: the install has no kafka client (" + e.getMessage() + ")");
            System.exit(5);
        }
    }

    private static void fail(int code, String what) {
        System.out.println(what);
        System.exit(code);
    }

    private static void kafka(String bootstrap, String clusterId) throws Exception {
        Map<String, Object> config = Map.of(
            "bootstrap.servers", bootstrap,
            "request.timeout.ms", 5000,
            "default.api.timeout.ms", 5000);
        try (var admin = org.apache.kafka.clients.admin.Admin.create(config)) {
            String id;
            try {
                id = admin.describeCluster().clusterId().get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException e) {
                fail(4, "nothing answers as Kafka at " + bootstrap + " within 5 s");
                return;
            }
            if (!clusterId.equals(id)) {
                fail(3, "not this session's Kafka: " + bootstrap + " answers as cluster " + id
                    + ", where the session's is " + clusterId);
            }
        }
    }
}
