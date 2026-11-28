package kz.insar.blogplatform.repositories.impl;

import kz.insar.blogplatform.domain.PostCursor;
import kz.insar.blogplatform.repositories.PostRepository;
import kz.insar.blogplatform.repositories.entities.PostEntity;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static kz.insar.blogplatform.repositories.impl.PgTime.fromDb;
import static kz.insar.blogplatform.repositories.impl.PgTime.toDb;

/**
 * Table posts. The queries here are the ones the indexes of db/indexes.sql are made for
 * and the ones db/explain.sql analyses.
 */
@Repository
@Profile("pg")
public class PgPostRepository implements PostRepository {

    private static final String COLUMNS = "id, author_id, text, created_at, like_count, comment_count";

    private static final RowMapper<PostEntity> MAPPER = (rs, rowNum) -> PostEntity.builder()
            .postId(rs.getLong("id"))
            .authorId(rs.getString("author_id"))
            .text(rs.getString("text"))
            .createdAt(fromDb(rs, "created_at"))
            .likeCount(new AtomicLong(rs.getLong("like_count")))
            .commentCount(new AtomicLong(rs.getLong("comment_count")))
            .build();

    private final JdbcClient jdbc;

    public PgPostRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public PostEntity save(PostEntity entity) {
        long id = jdbc.sql("INSERT INTO posts (author_id, text, created_at) VALUES (?, ?, ?) RETURNING id")
                .params(entity.getAuthorId(), entity.getText(), toDb(entity.getCreatedAt()))
                .query(Long.class)
                .single();
        entity.setPostId(id);
        return entity;
    }

    @Override
    public Optional<PostEntity> findById(Long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM posts WHERE id = ?")
                .params(id)
                .query(MAPPER)
                .optional();
    }

    /**
     * Keyset pagination: the next page starts right after the (created_at, id) of the cursor, so the cost
     * does not depend on the page number (OFFSET would read and throw away all previous rows).
     * With index posts_feed_idx it reads exactly {@code limit} index entries.
     */
    @Override
    public List<PostEntity> findPage(@Nullable PostCursor after, int limit) {
        if (after == null) {
            return jdbc.sql("SELECT " + COLUMNS + " FROM posts ORDER BY created_at DESC, id DESC LIMIT ?")
                    .params(limit)
                    .query(MAPPER)
                    .list();
        }
        return jdbc.sql("SELECT " + COLUMNS + " FROM posts WHERE (created_at, id) < (?, ?)"
                        + " ORDER BY created_at DESC, id DESC LIMIT ?")
                .params(toDb(after.getCreatedAt()), after.getId().getId(), limit)
                .query(MAPPER)
                .list();
    }

    /**
     * The increment is done by the database (like_count + 1), not read-modify-write in Java,
     * so two concurrent likes cannot lose an update: the second UPDATE waits for the row lock of the first.
     */
    @Override
    public Optional<PostEntity> incrementLikeCount(Long id) {
        return jdbc.sql("UPDATE posts SET like_count = like_count + 1 WHERE id = ? RETURNING " + COLUMNS)
                .params(id)
                .query(MAPPER)
                .optional();
    }

    @Override
    public Optional<PostEntity> incrementCommentCount(Long id) {
        return jdbc.sql("UPDATE posts SET comment_count = comment_count + 1 WHERE id = ? RETURNING " + COLUMNS)
                .params(id)
                .query(MAPPER)
                .optional();
    }

    @Override
    public long count() {
        return jdbc.sql("SELECT count(*) FROM posts").query(Long.class).single();
    }

    /**
     * CASCADE: comments and likes reference posts, Postgres does not truncate a referenced table alone.
     */
    @Override
    public void deleteAll() {
        jdbc.sql("TRUNCATE posts CASCADE").update();
    }
}
