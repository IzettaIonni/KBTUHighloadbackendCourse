-- EXPLAIN (ANALYZE, BUFFERS) of the exact SQL the Pg repositories send, with real values from the data.
-- Run by scripts/explain.sh <label> (scripts/stage.sh runs it before every stage).
-- Writes are inside BEGIN ... ROLLBACK, so the data does not change (only sequence values are used up).
-- In the plans: "Buffers: shared hit" = pages from Postgres memory, "read" = pages from the OS / disk.

\pset pager off

\echo '==================== state'
SELECT clock_timestamp()::timestamp(0) AS at,
       (SELECT count(*) FROM posts) AS posts,
       (SELECT count(*) FROM comments) AS comments,
       (SELECT count(*) FROM likes) AS likes;
SELECT tablename, indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename NOT LIKE 'comments_p%'
ORDER BY 1, 2;
SELECT relkind AS comments_relkind,
       (SELECT count(*) FROM pg_inherits WHERE inhparent = 'comments'::regclass) AS partitions
FROM pg_class WHERE relname = 'comments' AND relnamespace = 'public'::regnamespace;

-- parameters: a post in the middle, the most commented post, a typical post (median number of comments),
-- a feed cursor 1000 posts deep, a comment cursor 100 comments deep in the most commented post
SELECT max(id) / 2 AS some_post FROM posts \gset
SELECT id AS hot_post, comment_count AS hot_comments FROM posts ORDER BY comment_count DESC, id LIMIT 1 \gset
SELECT percentile_disc(0.5) WITHIN GROUP (ORDER BY comment_count) AS median_comments FROM posts WHERE comment_count > 0 \gset
SELECT id AS typical_post FROM posts WHERE comment_count = :median_comments ORDER BY id LIMIT 1 \gset
SELECT created_at AS feed_at, id AS feed_id FROM posts ORDER BY created_at DESC, id DESC OFFSET 1000 LIMIT 1 \gset
SELECT created_at AS comment_at, id AS comment_id FROM comments WHERE post_id = :hot_post
ORDER BY created_at, id OFFSET LEAST(100, :hot_comments - 1) LIMIT 1 \gset

\echo
\echo '==================== getPost: PgPostRepository.findById, post' :some_post
EXPLAIN (ANALYZE, BUFFERS)
SELECT id, author_id, text, created_at, like_count, comment_count FROM posts WHERE id = :some_post;

\echo
\echo '==================== listPosts, first page: PgPostRepository.findPage without cursor, LIMIT 20 + 1'
EXPLAIN (ANALYZE, BUFFERS)
SELECT id, author_id, text, created_at, like_count, comment_count FROM posts
ORDER BY created_at DESC, id DESC LIMIT 21;

\echo
\echo '==================== listPosts, next page: PgPostRepository.findPage with a cursor 1000 posts deep'
EXPLAIN (ANALYZE, BUFFERS)
SELECT id, author_id, text, created_at, like_count, comment_count FROM posts
WHERE (created_at, id) < (:'feed_at'::timestamptz, :feed_id)
ORDER BY created_at DESC, id DESC LIMIT 21;

\echo
\echo '==================== for comparison, not used by the application: the same page with OFFSET 1000'
EXPLAIN (ANALYZE, BUFFERS)
SELECT id, author_id, text, created_at, like_count, comment_count FROM posts
ORDER BY created_at DESC, id DESC OFFSET 1000 LIMIT 21;

\echo
\echo '==================== listComments, first page of the most commented post' :hot_post '(' :hot_comments 'comments)'
EXPLAIN (ANALYZE, BUFFERS)
SELECT id, post_id, author_id, text, created_at FROM comments WHERE post_id = :hot_post
ORDER BY created_at, id LIMIT 21;

\echo
\echo '==================== listComments, next page of the most commented post, cursor 100 comments deep'
EXPLAIN (ANALYZE, BUFFERS)
SELECT id, post_id, author_id, text, created_at FROM comments
WHERE post_id = :hot_post AND (created_at, id) > (:'comment_at'::timestamptz, :comment_id)
ORDER BY created_at, id LIMIT 21;

\echo
\echo '==================== listComments, first page of a typical post' :typical_post '(' :median_comments 'comments)'
EXPLAIN (ANALYZE, BUFFERS)
SELECT id, post_id, author_id, text, created_at FROM comments WHERE post_id = :typical_post
ORDER BY created_at, id LIMIT 21;

\echo
\echo '==================== likePost: PgLikeRepository.save + PgPostRepository.incrementLikeCount (rolled back)'
BEGIN;
EXPLAIN (ANALYZE, BUFFERS)
INSERT INTO likes (post_id, user_id) VALUES (:some_post, 'explain-user') ON CONFLICT DO NOTHING;
EXPLAIN (ANALYZE, BUFFERS)
UPDATE posts SET like_count = like_count + 1 WHERE id = :some_post
RETURNING id, author_id, text, created_at, like_count, comment_count;
ROLLBACK;

\echo
\echo '==================== createComment: idempotency key, comment, counter, saved response (rolled back)'
BEGIN;
EXPLAIN (ANALYZE, BUFFERS)
INSERT INTO idempotency_keys (user_id, key, request_hash, expires_at)
VALUES ('explain-user', 'explain-key', 'hash', now() + interval '24 hours') ON CONFLICT DO NOTHING;
EXPLAIN (ANALYZE, BUFFERS)
INSERT INTO comments (post_id, author_id, text, created_at)
VALUES (:some_post, 'explain-user', 'explain', date_trunc('milliseconds', now())) RETURNING id;
EXPLAIN (ANALYZE, BUFFERS)
UPDATE posts SET comment_count = comment_count + 1 WHERE id = :some_post
RETURNING id, author_id, text, created_at, like_count, comment_count;
EXPLAIN (ANALYZE, BUFFERS)
UPDATE idempotency_keys SET response = '{"id": 1}'::jsonb WHERE user_id = 'explain-user' AND key = 'explain-key';
ROLLBACK;
