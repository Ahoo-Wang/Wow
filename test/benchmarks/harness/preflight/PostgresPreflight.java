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

/**
 * bench.sh's store preflight for PostgreSQL (store_preflight in preflight.sh): whether the address the nodes are given
 * answers as this session's own PostgreSQL, through the same resolution of `localhost` a node makes, before any node
 * starts. Another tool can hold the store's port on the host (kubefwd forwarding a cluster's MongoDB on
 * 127.0.0.1:27017, say) while Docker still publishes the container and reports it healthy; a node then meets that
 * other server and fails only at its selection timeout.
 *
 *   java -cp '<server install>/lib/*' PostgresPreflight.java <jdbc url> <system identifier>
 *
 * Exit 0 when it answers as expected, 3 when something else answers (printing what), 4 when nothing answers in
 * 5 s, 5 when the install lacks the store's client (nothing checked). One store a file: Java compiles a
 * source file whole, so a check names only its own store's driver, and an install that carries one store's driver
 * (axon-server: PostgreSQL's alone) is checked for that store without the others' drivers on its class path.
 */
public class PostgresPreflight {
    public static void main(String[] args) {
        try {
            postgres(args[0], args[1]);
        } catch (NoClassDefFoundError e) {
            System.out.println("not checked: the install has no postgres client (" + e.getMessage() + ")");
            System.exit(5);
        }
    }

    private static void fail(int code, String what) {
        System.out.println(what);
        System.exit(code);
    }

    private static void postgres(String url, String systemIdentifier) {
        java.sql.DriverManager.setLoginTimeout(5);
        try (var c = java.sql.DriverManager.getConnection(url, "postgres", "postgres");
             var rs = c.createStatement().executeQuery("select system_identifier::text from pg_control_system()")) {
            rs.next();
            String id = rs.getString(1);
            if (!systemIdentifier.equals(id)) {
                fail(3, "not this session's PostgreSQL: " + url + " answers with system identifier " + id
                    + ", where the session's is " + systemIdentifier);
            }
        } catch (java.sql.SQLException e) {
            fail(3, "not this session's PostgreSQL: " + url + " refused the session's login: " + e.getMessage());
        }
    }
}
