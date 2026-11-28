package kz.insar.blogplatform.repositories.impl;

import kz.insar.blogplatform.repositories.LikeRepository;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Table likes, primary key (post_id, user_id).
 */
@Repository
@Profile("pg")
public class PgLikeRepository implements LikeRepository {

    private final JdbcClient jdbc;

    public PgLikeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * ON CONFLICT DO NOTHING: a repeated like inserts 0 rows instead of failing, so "is it new"
     * is decided by the primary key in one statement, without a SELECT before the INSERT.
     */
    @Override
    public boolean save(Long postId, String userId) {
        return jdbc.sql("INSERT INTO likes (post_id, user_id) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .params(postId, userId)
                .update() == 1;
    }

    @Override
    public void deleteAll() {
        jdbc.sql("TRUNCATE likes").update();
    }
}
