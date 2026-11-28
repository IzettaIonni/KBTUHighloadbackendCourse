package kz.insar.blogplatform.repositories.impl;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * Instant to TIMESTAMPTZ and back. OffsetDateTime is the type the Postgres driver maps TIMESTAMPTZ to.
 */
final class PgTime {

    private PgTime() {
    }

    static OffsetDateTime toDb(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static Instant fromDb(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, OffsetDateTime.class).toInstant();
    }
}
