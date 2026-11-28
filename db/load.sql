-- Test data generated inside Postgres with generate_series (fast, no round trips through the application).
-- Run by scripts/load.sh with psql variables :posts, :comments, :likes.
-- Comments and likes are skewed: post_id = 1 + floor(posts * random()^3) gives a few "popular" posts
-- with tens of thousands of comments and a long tail with few, like a real blog.

\timing on

-- posts: random time within the last year, whole milliseconds (the API cursor carries millis)
INSERT INTO posts (author_id, text, created_at)
SELECT 'user-' || (1 + floor(random() * 100000))::int,
       'Post #' || g || ': a short blog post text of about one hundred characters, like a tweet or a note.',
       date_trunc('milliseconds', now() - random() * interval '365 days')
FROM generate_series(1, :posts) AS g;

-- comments: not earlier than their post
INSERT INTO comments (post_id, author_id, text, created_at)
SELECT p.id,
       'user-' || (1 + floor(random() * 100000))::int,
       'Comment: thanks for the post, very interesting!',
       date_trunc('milliseconds', p.created_at + random() * (now() - p.created_at))
FROM (SELECT 1 + floor(:posts * random() ^ 3)::bigint AS post_id
      FROM generate_series(1, :comments)) AS c
JOIN posts p ON p.id = c.post_id;

-- likes: repeated (post_id, user_id) pairs are dropped by the primary key
INSERT INTO likes (post_id, user_id)
SELECT 1 + floor(:posts * random() ^ 3)::bigint,
       'user-' || (1 + floor(random() * 100000))::int
FROM generate_series(1, :likes)
ON CONFLICT DO NOTHING;

-- counters in posts, one UPDATE per counter
UPDATE posts p SET like_count = l.cnt
FROM (SELECT post_id, count(*) AS cnt FROM likes GROUP BY post_id) AS l
WHERE p.id = l.post_id;

UPDATE posts p SET comment_count = c.cnt
FROM (SELECT post_id, count(*) AS cnt FROM comments GROUP BY post_id) AS c
WHERE p.id = c.post_id;

-- fresh statistics for the planner and the visibility map for index-only scans
VACUUM ANALYZE;
