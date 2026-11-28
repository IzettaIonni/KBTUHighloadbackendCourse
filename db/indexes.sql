-- Secondary indexes for the queries of the workload (stage S1).
-- Each index matches one query of the Pg repositories exactly: the same columns in the same order
-- as WHERE + ORDER BY, so Postgres reads LIMIT rows from the index instead of scanning and sorting the table.

-- Feed, PgPostRepository.findPage:
--   WHERE (created_at, id) < (?, ?) ORDER BY created_at DESC, id DESC LIMIT ?
CREATE INDEX IF NOT EXISTS posts_feed_idx ON posts (created_at DESC, id DESC);

-- Comments of a post, PgCommentRepository.findPage:
--   WHERE post_id = ? AND (created_at, id) > (?, ?) ORDER BY created_at, id LIMIT ?
CREATE INDEX IF NOT EXISTS comments_post_idx ON comments (post_id, created_at, id);

-- Not needed:
--   likes (post_id)            - covered by the primary key (post_id, user_id), post_id is its first column;
--   idempotency_keys (user_id) - same, covered by the primary key (user_id, key);
--   posts (id), comments (id)  - primary keys.
-- Every index makes inserts slower and takes disk and memory, so there are no indexes "just in case".

ANALYZE posts;
ANALYZE comments;
