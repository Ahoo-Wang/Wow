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

package me.ahoo.wow.spring.boot.store

import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoClients
import com.zaxxer.hikari.HikariDataSource
import io.github.oshai.kotlinlogging.KotlinLogging
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.mongo.MongoPoolGauge
import me.ahoo.wow.spring.boot.WowAutoConfiguration
import me.ahoo.wow.spring.boot.transport.PortProviders
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.core.env.Environment
import javax.sql.DataSource

/**
 * The application's database connection pool, from its properties alone: when `spring.datasource.url`
 * is set, HikariCP is on the class path, the application has no [DataSource] bean and no Spring Boot JDBC
 * (`spring-boot-jdbc`, whose own auto-configuration then makes it), the host makes a [HikariDataSource] of
 * `spring.datasource.url`, `.username`, `.password` and `.driver-class-name`, with HikariCP's settings under
 * `spring.datasource.hikari.*` as Boot reads them; closed with the context. Its pool opens at the first connection.
 * The backend then follows the [DataSource] bean as it follows the application's (`wow.backend`); without the
 * URL the host connects to no database.
 */
@AutoConfiguration(before = [WowAutoConfiguration::class])
@ConditionalOnClass(name = [HIKARI_DATA_SOURCE])
@ConditionalOnMissingClass(BOOT_JDBC_AUTO_CONFIGURATION)
@ConditionalOnProperty(prefix = DataSourceAutoConfiguration.PREFIX, name = ["url"])
class DataSourceAutoConfiguration {
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(DataSource::class)
    @InternalWowApi
    fun wowDataSource(environment: Environment): HikariDataSource {
        val binder = Binder.get(environment)
        val jdbcUrl = environment.getRequiredProperty("$PREFIX.url")
        val dataSource = HikariDataSource()
        binder.bind("$PREFIX.hikari", Bindable.ofInstance(dataSource))
        dataSource.jdbcUrl = jdbcUrl
        defaultPostgresTcpKeepAlive(dataSource, jdbcUrl)
        environment.getProperty("$PREFIX.username")?.let { dataSource.username = it }
        environment.getProperty("$PREFIX.password")?.let { dataSource.password = it }
        environment.getProperty("$PREFIX.driver-class-name")?.let { dataSource.driverClassName = it }
        logger.info { "The host's DataSource connects to ${withoutCredentials(dataSource.jdbcUrl)} ($PREFIX.url)." }
        return dataSource
    }

    companion object {
        /** Spring Boot's prefix of a DataSource's properties. */
        const val PREFIX: String = "spring.datasource"

        private val logger = KotlinLogging.logger {}

        /**
         * [url], a JDBC URL, as a log line may show it: a part of it only where that part cannot hold a credential,
         * else less, since no reading of every driver's syntax finds every credential (#6848).
         *
         * - A URL with an `@` anywhere, or not of the form `jdbc:<driver>://`, is its driver alone (`jdbc:mysql`,
         *   `jdbc:oracle`, `jdbc:h2`): user info needs an `@`, and the other forms put properties anywhere, a `//`
         *   among them (H2's `jdbc:h2:mem:shop?password=a//b`). The host of a MySQL URL with user info, or of one
         *   whose parameter holds an `@`, is not shown: the price of never showing a password.
         * - Otherwise, after that `//`, its hosts, the longest run of letters, digits and `.`, `_`, `-`, `[`,
         *   `]`, `:` and `,`, and after one `/` its database, the longest run of letters, digits and `.`, `_`, `-`;
         *   whatever comes next ends it. So no `=`, `?`, `;`, `#`, `&`, `%` or `@` is shown, and no parameter or
         *   property: PostgreSQL's `?password=…`, SQL Server's `;password=…`, DB2's and Informix's `:password=…`
         *   after the database.
         */
        internal fun withoutCredentials(url: String): String {
            val driver = "jdbc:" + url.removePrefix("jdbc:").takeIf { url.startsWith("jdbc:") }.orEmpty()
                .takeWhile { it in NAME }
            if ('@' in url || !url.startsWith("$driver://")) {
                return driver
            }
            val rest = url.removePrefix("$driver://")
            val hosts = rest.takeWhile { it in HOSTS }
            val after = rest.substring(hosts.length)
            val database = if (after.startsWith('/')) after.drop(1).takeWhile { it in NAME } else ""
            return "$driver://$hosts" + if (database.isEmpty()) "" else "/$database"
        }

        /** What a driver's or a database's name shows: letters, digits, `.`, `_` and `-`. */
        private val NAME: Set<Char> = (('a'..'z') + ('A'..'Z') + ('0'..'9') + listOf('.', '_', '-')).toSet()

        /** What hosts show: a name's characters, and the brackets, colons and commas of their addresses and ports. */
        private val HOSTS: Set<Char> = NAME + setOf('[', ']', ':', ',')

        private const val POSTGRES_JDBC_PREFIX = "jdbc:postgresql:"
        private const val TCP_KEEP_ALIVE = "tcpKeepAlive"

        /**
         * Defaults pgjdbc's `tcpKeepAlive` to `true` on `jdbc:postgresql:` URLs unless the caller already configured
         * it in `spring.datasource.hikari.data-source-properties` or the URL query string, so half-open connections
         * dropped by a NAT, load balancer or crashed server are detected instead of hanging until `operation-timeout`.
         */
        internal fun defaultPostgresTcpKeepAlive(dataSource: HikariDataSource, jdbcUrl: String) {
            if (!jdbcUrl.startsWith(POSTGRES_JDBC_PREFIX, ignoreCase = true)) {
                return
            }
            if (hasQueryParam(jdbcUrl, TCP_KEEP_ALIVE)) {
                return
            }
            val configured = dataSource.dataSourceProperties.stringPropertyNames().any {
                it.equals(TCP_KEEP_ALIVE, ignoreCase = true)
            }
            if (!configured) {
                dataSource.addDataSourceProperty(TCP_KEEP_ALIVE, "true")
            }
        }

        private fun hasQueryParam(jdbcUrl: String, name: String): Boolean {
            val queryStart = jdbcUrl.indexOf('?')
            if (queryStart < 0) {
                return false
            }
            val query = jdbcUrl.substring(queryStart + 1).substringBefore('#')
            return query.split('&').any { param ->
                val eq = param.indexOf('=')
                eq > 0 && param.substring(0, eq).equals(name, ignoreCase = true)
            }
        }
    }
}

/**
 * The application's MongoDB client, from its properties alone: when wow-mongo is on the class path,
 * `spring.mongodb.uri` is set, the application has no [MongoClient] bean and no Spring Boot MongoDB
 * (`spring-boot-mongodb`, whose own auto-configuration then makes it), the host makes a [MongoClient] of the URI;
 * closed with the context. The MongoDB stores then open over it, in the database their `database` option names.
 */
@AutoConfiguration(before = [WowAutoConfiguration::class])
@ConditionalOnClass(name = [MONGO_MODULE])
@ConditionalOnMissingClass(BOOT_MONGO_AUTO_CONFIGURATION)
@ConditionalOnProperty(MongoClientAutoConfiguration.URI)
class MongoClientAutoConfiguration {
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(MongoClient::class)
    @InternalWowApi
    fun wowMongoClient(environment: Environment, gauges: ObjectProvider<MongoPoolGauge>): MongoClient {
        // The driver's refusal names no key: the analysis names it, never the value, which may hold a password.
        val uri = PortProviders.configured(URI) { ConnectionString(environment.getRequiredProperty(URI)) }
        logger.info { "The host's MongoClient connects to ${uri.hosts} ($URI)." }
        val settings = MongoClientSettings.builder().applyConnectionString(uri)
        gauges.ifAvailable?.let { gauge -> settings.applyToConnectionPoolSettings(gauge::applyTo) }
        return MongoClients.create(settings.build())
    }

    companion object {
        /** Spring Boot's key of a MongoDB connection string. */
        const val URI: String = "spring.mongodb.uri"

        private val logger = KotlinLogging.logger {}
    }
}

/**
 * The pool gauge of the MongoDB stores ([MongoPoolGauge]), when the application has wow-mongo: added to the
 * [MongoClient] the host makes ([MongoClientAutoConfiguration]) or Spring Boot makes (through its settings
 * customizer), so the stores bound their queries by the client's pool and read their write pressure from it. An
 * application that builds its own client adds the gauge itself ([MongoPoolGauge.applyTo]).
 */
@AutoConfiguration(before = [MongoClientAutoConfiguration::class, WowAutoConfiguration::class])
@ConditionalOnClass(name = [MONGO_MODULE])
@Import(BootMongoPoolGauge::class)
class MongoPoolAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean
    @InternalWowApi
    fun wowMongoPoolGauge(): MongoPoolGauge = MongoPoolGauge()
}

/**
 * Spring Boot's MongoClient, built with the pool gauge, when the application has Spring Boot MongoDB: a class apart,
 * imported, so that nothing loads the customizer's type without it.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(name = [BOOT_MONGO_SETTINGS_CUSTOMIZER])
internal class BootMongoPoolGauge {
    // Last, after Boot's connection-string customizer: the gauge reads the pool size the settings end with.
    @Bean
    @Order(Ordered.LOWEST_PRECEDENCE)
    fun wowMongoPoolGaugeCustomizer(gauge: MongoPoolGauge): MongoClientSettingsBuilderCustomizer =
        MongoClientSettingsBuilderCustomizer { settings -> settings.applyToConnectionPoolSettings(gauge::applyTo) }
}

/** HikariCP's pool, present only when the application has HikariCP. */
internal const val HIKARI_DATA_SOURCE = "com.zaxxer.hikari.HikariDataSource"

/** Spring Boot's JDBC auto-configuration: with it, the application's DataSource is Boot's to make. */
internal const val BOOT_JDBC_AUTO_CONFIGURATION = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration"

/** A class of wow-mongo, present only when the application has the module. */
internal const val MONGO_MODULE = "me.ahoo.wow.mongo.MongoStoreProvider"

/** Spring Boot's customizer of the MongoClient it makes. */
internal const val BOOT_MONGO_SETTINGS_CUSTOMIZER =
    "org.springframework.boot.mongodb.autoconfigure.MongoClientSettingsBuilderCustomizer"

/** Spring Boot's MongoDB auto-configuration: with it, the application's MongoClient is Boot's to make. */
internal const val BOOT_MONGO_AUTO_CONFIGURATION = "org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration"
