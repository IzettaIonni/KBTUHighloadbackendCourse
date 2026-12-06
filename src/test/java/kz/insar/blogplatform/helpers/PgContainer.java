package kz.insar.blogplatform.helpers;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

/**
 * PostgreSQL 17 in Docker for the tests of the "pg" profile, with the same schema and indexes as the benchmark
 * (db/schema.sql, db/indexes.sql, db/async.sql run by the image on first start).
 */
public final class PgContainer {

    public static final String IMAGE = "postgres:17.12";

    /**
     * One container for all test classes that do not change the schema: started once, stopped by Testcontainers
     * when the JVM exits.
     */
    public static final PostgreSQLContainer SHARED = start();

    private PgContainer() {
    }

    public static PostgreSQLContainer start() {
        var container = new PostgreSQLContainer(IMAGE)
                .withDatabaseName("blog")
                .withCopyFileToContainer(MountableFile.forHostPath("db/schema.sql"),
                        "/docker-entrypoint-initdb.d/1-schema.sql")
                .withCopyFileToContainer(MountableFile.forHostPath("db/indexes.sql"),
                        "/docker-entrypoint-initdb.d/2-indexes.sql")
                .withCopyFileToContainer(MountableFile.forHostPath("db/async.sql"),
                        "/docker-entrypoint-initdb.d/3-async.sql");
        container.start();
        return container;
    }

    public static void register(DynamicPropertyRegistry registry, PostgreSQLContainer container) {
        registry.add("blog.db.url", container::getJdbcUrl);
        registry.add("blog.db.user", container::getUsername);
        registry.add("blog.db.password", container::getPassword);
    }
}
