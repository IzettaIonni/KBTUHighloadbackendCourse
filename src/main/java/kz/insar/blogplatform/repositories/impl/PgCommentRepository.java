package kz.insar.blogplatform.repositories.impl;

import kz.insar.blogplatform.domain.CommentCursor;
import kz.insar.blogplatform.repositories.CommentRepository;
import kz.insar.blogplatform.repositories.entities.CommentEntity;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Repository;

import java.util.List;

import static kz.insar.blogplatform.repositories.impl.PgTime.fromDb;
import static kz.insar.blogplatform.repositories.impl.PgTime.toDb;

/**
 * Table comments. The same SQL works on the plain table and on the partitioned one (db/partition.sql):
 * every query has post_id = ?, so Postgres reads only the partition of that post.
 */
@Repository
@Profile("pg")
public class PgCommentRepository implements CommentRepository {

    private static final String COLUMNS = "id, post_id, author_id, text, created_at";

    private static final RowMapper<CommentEntity> MAPPER = (rs, rowNum) -> CommentEntity.builder()
            .commentId(rs.getLong("id"))
            .postId(rs.getLong("post_id"))
            .authorId(rs.getString("author_id"))
            .text(rs.getString("text"))
            .createdAt(fromDb(rs, "created_at"))
            .build();

    private final JdbcClient jdbc;

    public PgCommentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public CommentEntity save(CommentEntity entity) {
        long id = jdbc.sql("INSERT INTO comments (post_id, author_id, text, created_at) VALUES (?, ?, ?, ?) RETURNING id")
                .params(entity.getPostId(), entity.getAuthorId(), entity.getText(), toDb(entity.getCreatedAt()))
                .query(Long.class)
                .single();
        entity.setCommentId(id);
        return entity;
    }

    /**
     * Keyset pagination, oldest first. With index comments_post_idx (post_id, created_at, id)
     * it reads {@code limit} index entries of this post only.
     */
    @Override
    public List<CommentEntity> findPage(Long postId, @Nullable CommentCursor after, int limit) {
        if (after == null) {
            return jdbc.sql("SELECT " + COLUMNS + " FROM comments WHERE post_id = ?"
                            + " ORDER BY created_at, id LIMIT ?")
                    .params(postId, limit)
                    .query(MAPPER)
                    .list();
        }
        return jdbc.sql("SELECT " + COLUMNS + " FROM comments WHERE post_id = ? AND (created_at, id) > (?, ?)"
                        + " ORDER BY created_at, id LIMIT ?")
                .params(postId, toDb(after.getCreatedAt()), after.getId().getId(), limit)
                .query(MAPPER)
                .list();
    }

    @Override
    public long count() {
        return jdbc.sql("SELECT count(*) FROM comments").query(Long.class).single();
    }

    @Override
    public void deleteAll() {
        jdbc.sql("TRUNCATE comments").update();
    }
}
