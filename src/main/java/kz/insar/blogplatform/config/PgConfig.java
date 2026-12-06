package kz.insar.blogplatform.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.LazyConnectionDataSourceProxy;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.time.Duration;

/**
 * PostgreSQL storage (profile "pg"). The settings that the stages of the benchmark change:
 * <ul>
 *     <li>{@code blog.db.pool}: {@code none} opens a new connection for every transaction,
 *     {@code hikari} takes it from a pool of {@code blog.db.pool-size} open connections;</li>
 *     <li>{@code blog.db.replica-url}: empty sends everything to the primary, otherwise read-only
 *     transactions ({@code @Transactional(readOnly = true)}) go to the replica.</li>
 * </ul>
 */
@Configuration
@Profile("pg")
@EnableTransactionManagement
public class PgConfig {

    @Bean
    public DataSource dataSource(@Value("${blog.db.url}") String url,
                                 @Value("${blog.db.replica-url:}") String replicaUrl,
                                 @Value("${blog.db.user}") String user,
                                 @Value("${blog.db.password}") String password,
                                 @Value("${blog.db.pool:hikari}") String pool,
                                 @Value("${blog.db.pool-size:10}") int poolSize,
                                 @Value("${blog.db.connection-timeout:30s}") Duration connectionTimeout,
                                 ObjectProvider<MeterRegistry> registry) {
        var metrics = registry.getIfAvailable();
        // the proxy takes a real connection only on the first statement; at that moment it already knows
        // whether the transaction is read-only and picks the primary or the replica
        var proxy = new LazyConnectionDataSourceProxy(create(url, user, password, pool, poolSize, connectionTimeout, metrics, "primary"));
        boolean withReplica = !replicaUrl.isBlank();
        if (withReplica) {
            proxy.setReadOnlyDataSource(create(replicaUrl, user, password, pool, poolSize, connectionTimeout, metrics, "replica"));
        }
        // one line in the log, so it is visible in which mode a run was made
        System.out.println("DB mode: pool=" + pool + (pool.equals("hikari") ? "(" + poolSize + ")" : "")
                + ", primary=" + url + ", reads=" + (withReplica ? "replica " + replicaUrl : "primary"));
        return proxy;
    }

    private static DataSource create(String url, String user, String password, String pool, int poolSize,
                                     Duration connectionTimeout, MeterRegistry metrics, String name) {
        return switch (pool) {
            // no pool: every getConnection() is a new TCP connection, a new Postgres backend process and a login
            case "none" -> new SimpleDriverDataSource(new org.postgresql.Driver(), url, user, password);
            case "hikari" -> {
                var config = new HikariConfig();
                config.setPoolName(name);
                config.setJdbcUrl(url);
                config.setUsername(user);
                config.setPassword(password);
                config.setMaximumPoolSize(poolSize);
                config.setMinimumIdle(poolSize);   // fixed size: all connections are open before the load starts
                config.setConnectionTimeout(connectionTimeout.toMillis());
                if (metrics != null) {
                    // SIS #4: hikaricp_connections_pending / _acquire_seconds show when the pool is the bottleneck
                    config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(metrics));
                }
                yield new HikariDataSource(config);
            }
            default -> throw new IllegalArgumentException("blog.db.pool must be none or hikari, got " + pool);
        };
    }

    @Bean
    public PlatformTransactionManager transactionManager(DataSource dataSource) {
        return new DataSourceTransactionManager(dataSource);
    }

    /**
     * JdbcClient takes the connection of the current transaction, so all repositories called inside
     * one {@code @Transactional} method share one connection and one transaction.
     */
    @Bean
    public JdbcClient jdbcClient(DataSource dataSource) {
        return JdbcClient.create(dataSource);
    }
}
