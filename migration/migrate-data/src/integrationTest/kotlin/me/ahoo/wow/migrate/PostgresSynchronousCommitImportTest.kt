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

package me.ahoo.wow.migrate

import me.ahoo.test.asserts.assert
import me.ahoo.wow.migrate.example.NineXExample
import me.ahoo.wow.tck.containers.WowContainers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID

/**
 * `migrate-data` routes its PostgreSQL connections through the same `synchronous_commit` guard as the stores, without
 * a development exemption: `import` into a target whose role has `synchronous_commit = off` ends as `FAILED` naming
 * the setting (#10377).
 */
class PostgresSynchronousCommitImportTest {
    @TempDir
    lateinit var directory: Path

    private val nineX = NineXMongoStore.example()
    private val output = ByteArrayOutputStream()

    private fun run(vararg args: String): Int = MigrateData(PrintStream(output, true)).run(args.toList())

    private fun failed(): String = output.toString().lines().single { it.startsWith("FAILED") }

    @Test
    fun `import into a PostgreSQL target whose role has synchronous_commit off ends as FAILED naming the setting`() {
        val postgres = WowContainers.postgres
        val suffix = UUID.randomUUID().toString().replace("-", "").take(10)
        val role = "mig_sync_off_$suffix"
        val db = "mig_sync_off_db_$suffix"
        execAdmin(
            "CREATE ROLE $role LOGIN PASSWORD 'secret'",
            "ALTER ROLE $role SET synchronous_commit = off",
            "CREATE DATABASE $db OWNER $role",
        )
        try {
            val dbUrl = postgres.jdbcUrl.replace("/${postgres.databaseName}", "/$db")

            // 1. Default file checkpoint mode: opening the target log refuses synchronous_commit = off.
            val fileConfig = config(dbUrl, role, "secret", checkpoint = null)
            run("import", "--config", fileConfig.toString()).assert().isEqualTo(MigrateData.FAILED)
            failed().assert().contains("synchronous_commit", "role")

            // 2. Target checkpoint table mode: migrate-data's own checkpoint/lease connections refuse too.
            output.reset()
            val targetConfig = config(dbUrl, role, "secret", checkpoint = "target:sync-off")
            run("import", "--config", targetConfig.toString()).assert().isEqualTo(MigrateData.FAILED)
            failed().assert().contains("synchronous_commit", "role")

            // 3. Resuming an old checkpoint file without "stores" must NOT treat the refusal as a missing table.
            val oldCheckpoint = directory.resolve("old.checkpoint.json")
            Files.writeString(
                oldCheckpoint,
                """{"format":1,"aggregates":{"example-service.order":{"startedAt":1}}}""",
            )
            output.reset()
            val resumeConfig = config(dbUrl, role, "secret", checkpoint = "old.checkpoint.json")
            run("import", "--config", resumeConfig.toString()).assert().isEqualTo(MigrateData.FAILED)
            failed().assert().contains("synchronous_commit", "role")
            output.toString().assert().doesNotContain("name no stores")

            // Nothing was created in the target database.
            DriverManager.getConnection(dbUrl, postgres.username, postgres.password).use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery(
                        "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public'",
                    ).use { rs ->
                        rs.next()
                        rs.getInt(1).assert().isEqualTo(0)
                    }
                }
            }
        } finally {
            execAdmin(
                "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '$db' AND pid <> pg_backend_pid()",
                "DROP DATABASE IF EXISTS $db",
                "DROP ROLE IF EXISTS $role",
            )
        }
    }

    private fun config(jdbcUrl: String, user: String, password: String, checkpoint: String?): Path {
        Files.writeString(directory.resolve("migration-map.json"), NineXExample.MAP_TEXT)
        Files.writeString(directory.resolve("manifest.json"), NineXExample.MANIFEST_TEXT)
        val checkpointLine = checkpoint?.let { """"checkpoint": "$it",""" } ?: ""
        return directory.resolve("migrate-data-${checkpoint?.replace(':', '-') ?: "file"}.json").also {
            Files.writeString(
                it,
                """
                {
                  "map": "migration-map.json",
                  "manifests": ["manifest.json"],
                  $checkpointLine
                  "source": { "uri": "${WowContainers.mongoUrl}", "database": "${nineX.name}" },
                  "target": {
                    "type": "postgres",
                    "jdbcUrl": "$jdbcUrl",
                    "username": "$user",
                    "password": "$password"
                  },
                  "partitions": { "${NineXExample.CONTEXT}": 4 },
                  "pageSize": 1,
                  "concurrency": 2
                }
                """.trimIndent(),
            )
        }
    }

    private fun execAdmin(vararg sqls: String) {
        val postgres = WowContainers.postgres
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { st ->
                sqls.forEach { st.execute(it) }
            }
        }
    }
}
