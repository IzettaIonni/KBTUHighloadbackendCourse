-- SIS #4: tables of the asynchronous processing. Created next to the tables of schema.sql; they do not change them.

-- Transactional outbox: createComment inserts the comment and its event here in ONE transaction, so the event
-- exists if and only if the comment exists. OutboxRelay sends the rows to Kafka and deletes them.
CREATE TABLE IF NOT EXISTS outbox (
    id         BIGSERIAL PRIMARY KEY,
    topic      TEXT        NOT NULL,
    key        TEXT        NOT NULL,             -- Kafka key = post id: events of one post stay in order
    payload    JSONB       NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Idempotent consumer: an event is applied only if its id is inserted here in the same transaction as its effect.
-- Kafka delivers at least once (and the relay may send a row twice), so a repeated event finds its id and is skipped.
CREATE TABLE IF NOT EXISTS processed_events (
    event_id     UUID        PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS processed_events_time_idx ON processed_events (processed_at);
