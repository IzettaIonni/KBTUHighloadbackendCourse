-- Tables of the blog platform: one table per repository of SIS #2 (posts, comments, likes, idempotency keys).
-- Only primary keys and foreign keys here: secondary indexes are in indexes.sql, so the "before" stage
-- can be measured without them.

CREATE EXTENSION IF NOT EXISTS pg_stat_statements;

CREATE TABLE posts (
    id            BIGSERIAL PRIMARY KEY,
    author_id     TEXT        NOT NULL,          -- X-User-Id is a free string in the API
    text          TEXT        NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL,          -- always whole milliseconds: the API cursor carries millis
    -- counters are kept in the row (denormalized), so getPost does not count likes and comments;
    -- they are increased in the same transaction as the like / comment insert
    like_count    BIGINT      NOT NULL DEFAULT 0,
    comment_count BIGINT      NOT NULL DEFAULT 0
);

CREATE TABLE comments (
    id         BIGSERIAL PRIMARY KEY,
    post_id    BIGINT      NOT NULL REFERENCES posts (id),
    author_id  TEXT        NOT NULL,
    text       TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE likes (
    post_id    BIGINT      NOT NULL REFERENCES posts (id),
    user_id    TEXT        NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- one like per user and post; INSERT ... ON CONFLICT DO NOTHING relies on this key
    PRIMARY KEY (post_id, user_id)
);

CREATE TABLE idempotency_keys (
    user_id      TEXT        NOT NULL,
    key          TEXT        NOT NULL,
    request_hash TEXT        NOT NULL,           -- sha256 of the request, another body with the same key is 422
    response     JSONB,                          -- written in the same transaction as the post / comment
    expires_at   TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (user_id, key)
);
