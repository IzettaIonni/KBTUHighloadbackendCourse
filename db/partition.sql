-- Turns comments into a table partitioned by HASH (post_id) with 8 partitions (stage S3).
-- The application does not change: it still reads and writes "comments", Postgres routes each row
-- to its partition and prunes the other partitions when the query has post_id = ?.
--
-- Why comments and why by post_id: comments is the biggest table and every comment query has post_id = ?,
-- so a query touches one partition. Posts are not partitioned by date: getPost has only the id,
-- without the date it would have to look into every partition.
--
-- Why the primary key is (post_id, id): in Postgres a unique key of a partitioned table must contain
-- the partition key, otherwise uniqueness could not be checked inside one partition.

BEGIN;

-- Writes to comments wait until COMMIT (reads go on until DROP TABLE): without the lock a comment inserted
-- during the copy would stay in the old table and be dropped with it. With 5M rows the copy takes about a minute.
LOCK TABLE comments IN EXCLUSIVE MODE;

CREATE TABLE comments_new (
    id         BIGINT      NOT NULL DEFAULT nextval('comments_id_seq'),   -- keeps the old id sequence
    post_id    BIGINT      NOT NULL REFERENCES posts (id),
    author_id  TEXT        NOT NULL,
    text       TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (post_id, id)
) PARTITION BY HASH (post_id);

CREATE TABLE comments_p0 PARTITION OF comments_new FOR VALUES WITH (MODULUS 8, REMAINDER 0);
CREATE TABLE comments_p1 PARTITION OF comments_new FOR VALUES WITH (MODULUS 8, REMAINDER 1);
CREATE TABLE comments_p2 PARTITION OF comments_new FOR VALUES WITH (MODULUS 8, REMAINDER 2);
CREATE TABLE comments_p3 PARTITION OF comments_new FOR VALUES WITH (MODULUS 8, REMAINDER 3);
CREATE TABLE comments_p4 PARTITION OF comments_new FOR VALUES WITH (MODULUS 8, REMAINDER 4);
CREATE TABLE comments_p5 PARTITION OF comments_new FOR VALUES WITH (MODULUS 8, REMAINDER 5);
CREATE TABLE comments_p6 PARTITION OF comments_new FOR VALUES WITH (MODULUS 8, REMAINDER 6);
CREATE TABLE comments_p7 PARTITION OF comments_new FOR VALUES WITH (MODULUS 8, REMAINDER 7);

INSERT INTO comments_new (id, post_id, author_id, text, created_at)
SELECT id, post_id, author_id, text, created_at FROM comments;

-- the sequence belongs to the old table and would be dropped with it
ALTER SEQUENCE comments_id_seq OWNED BY comments_new.id;
DROP TABLE comments;
ALTER TABLE comments_new RENAME TO comments;
ALTER TABLE comments RENAME CONSTRAINT comments_new_pkey TO comments_pkey;
ALTER TABLE comments RENAME CONSTRAINT comments_new_post_id_fkey TO comments_post_id_fkey;

-- the index of S1, now created on the parent: Postgres creates one index per partition
CREATE INDEX comments_post_idx ON comments (post_id, created_at, id);

COMMIT;

ANALYZE comments;
