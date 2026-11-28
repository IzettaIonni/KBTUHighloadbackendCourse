# Blog Platform — SIS #3: Database tuning

> **Task (syllabus):** Database tuning. Design the schema and indexes for the workload, analyse query plans with
> EXPLAIN ANALYZE, apply partitioning, read replicas and connection pooling; submit a before/after benchmark
> with p95/p99 and an explanation of every gain.

The blog service of SIS #2 (REST/JSON over HTTP/2: posts, comments, likes, idempotency keys) now keeps its data
in PostgreSQL 17. Every tuning step is a separate benchmark stage that adds one change to the previous stage,
so the gain of each change is measured on its own.

| Stage | What is added | How it is applied |
|---|---|---|
| **S0** | baseline: tables with primary keys only, a new database connection per transaction | `scripts/load.sh` |
| **S1** | indexes for the feed and for the comments of a post | `scripts/sql.sh db/indexes.sql` |
| **S2** | HikariCP connection pool, 10 connections | application setting `blog.db.pool=hikari` |
| **S3** | comments partitioned by `HASH (post_id)`, 8 partitions | `scripts/sql.sh db/partition.sql` |
| **S4** | read-only transactions on a streaming replica | `scripts/env.sh replica`, setting `blog.db.replica-url` |

## Results

1 000 000 posts, 5 000 000 comments, 2 000 000 likes; 16 clients; p95 / p99 in ms, median of 3 runs
([results/results.md](results/results.md), analysis in [REPORT.md](REPORT.md)):

| Scenario | S0 | S1 indexes | S2 pool | S3 partitioning | S4 replica |
|---|---:|---:|---:|---:|---:|
| getPost | 95.9 / 122.0 | 94.9 / 124.8 | 4.65 / 6.87 | 5.44 / 8.08 | 7.42 / 13.2 |
| listPosts | 1944 / 2031 | 96.0 / 112.5 | 4.82 / 6.52 | 5.07 / 7.24 | 6.12 / 9.85 |
| listComments | 3873 / 4232 | 108.3 / 124.5 | 11.2 / 15.5 | 12.3 / 16.5 | 22.3 / 33.4 |
| likePost | 109.2 / 130.4 | 108.1 / 123.9 | 10.7 / 15.5 | 10.2 / 14.2 | 23.2 / 37.4 |
| createComment | 114.4 / 132.1 | 120.9 / 138.0 | 17.0 / 22.5 | 21.5 / 30.9 | 52.0 / 101.8 |
| **mixed** | **3392 / 4211** | **100.3 / 118.6** | **10.6 / 17.2** | **11.2 / 17.3** | **29.3 / 90.4** |
| mixed, requests/s | 13 | 250 | 2878 | 2739 | 1357 |

- **S1, indexes, −97% p99:** the feed and the comment page stop scanning and sorting whole tables
  (71 519 pages → 24 for a comment page, 494 → 0.4 ms in `EXPLAIN ANALYZE`).
- **S2, pool, −86% p99, 11.5× throughput:** a new connection per transaction cost ~59 ms under load (TCP, a
  new backend process, SCRAM login), almost all of the latency left after S1; the database opened 113 326
  connections in S1 and 1 in S2.
- **S3, partitioning, no gain:** pruning reads one partition, but its index is as deep as the whole one;
  comment inserts are slower (two indexes with random inserts instead of one).
- **S4, replica, slower here:** the replica shares the 4 CPUs and 3.8 GB of one Docker VM with the primary; two
  copies of the database no longer fit in its memory and a page read became 8× slower. Routing itself works:
  704 003 read transactions on the replica, replication lag p99 213 ms.

The configuration to keep is S2 (indexes + pool): mixed p99 17 ms against the 120 ms target of SIS #1.

## Where each part of the task is

| Part of the task | Files | Explained in |
|---|---|---|
| Schema for the workload | [db/schema.sql](db/schema.sql) | [Schema](#schema) |
| Indexes for the workload | [db/indexes.sql](db/indexes.sql) | [Indexes](#indexes), [REPORT.md](REPORT.md#s1-indexes) |
| EXPLAIN ANALYZE | [db/explain.sql](db/explain.sql) → `results/explain/S0.txt` … `S4.txt` | [REPORT.md](REPORT.md) |
| Partitioning | [db/partition.sql](db/partition.sql) | [Partitioning](#partitioning), [REPORT.md](REPORT.md#s3-partitioning) |
| Read replica | [docker-compose.yml](docker-compose.yml), [PgConfig](src/main/java/kz/insar/blogplatform/config/PgConfig.java) | [Read replica](#read-replica), [REPORT.md](REPORT.md#s4-read-replica) |
| Connection pooling | [PgConfig](src/main/java/kz/insar/blogplatform/config/PgConfig.java) | [Connection pool](#connection-pool), [REPORT.md](REPORT.md#s2-connection-pool) |
| Before/after benchmark, p95/p99 | [Bench](src/main/java/kz/insar/blogplatform/bench/Bench.java), [scripts/stage.sh](scripts/stage.sh) → [results/results.md](results/results.md) | [Benchmark](#benchmark) |
| Explanation of every gain | `results/S*_db.txt`, `results/explain/` | [REPORT.md](REPORT.md) |

## Workload

The workload of SIS #1: a blog where reading is far more frequent than writing. Every API call is one
transaction; the SQL below is exactly what the Pg repositories send.

| Operation | HTTP | SQL in the transaction | Share in `mixed` |
|---|---|---|---:|
| getPost | `GET /posts/{id}` | `SELECT … FROM posts WHERE id = ?` | 40% |
| listPosts | `GET /posts?cursor=&limit=` | `SELECT … FROM posts WHERE (created_at, id) < (?, ?) ORDER BY created_at DESC, id DESC LIMIT ?` | 30% |
| listComments | `GET /posts/{id}/comments?cursor=&limit=` | post exists? + `SELECT … FROM comments WHERE post_id = ? AND (created_at, id) > (?, ?) ORDER BY created_at, id LIMIT ?` | 25% |
| likePost | `PUT /posts/{id}/like` | post exists? + `INSERT INTO likes … ON CONFLICT DO NOTHING` + `UPDATE posts SET like_count = like_count + 1` | 3% |
| createComment | `POST /posts/{id}/comments` + `Idempotency-Key` | `INSERT INTO idempotency_keys … ON CONFLICT DO NOTHING` + post exists? + `INSERT INTO comments` + `UPDATE posts SET comment_count = comment_count + 1` + `UPDATE idempotency_keys SET response` | 2% |

`createPost` works like `createComment`. Pages are 20 rows; the repositories ask for 21 to know whether a next page
exists. Pagination is keyset (cursor = `created_at` + `id` of the last row), never `OFFSET`.

Test data ([db/load.sql](db/load.sql)), generated inside Postgres: 1 000 000 posts over one year, 5 000 000
comments and 2 000 000 likes (1 997 459 after dropping repeated user–post pairs), 1.3 GB. Comments and likes are
skewed like on a real blog: `post_id = 1 + floor(posts · random()³)` gives a few posts with tens of thousands of
comments (the most commented one has 49 865) and a long tail with one or two (the median is 3).

## Schema

[db/schema.sql](db/schema.sql), one table per repository of SIS #2:

```
posts (id BIGSERIAL PK, author_id TEXT, text TEXT, created_at TIMESTAMPTZ, like_count BIGINT, comment_count BIGINT)
comments (id BIGSERIAL PK, post_id BIGINT → posts, author_id TEXT, text TEXT, created_at TIMESTAMPTZ)
likes (post_id BIGINT → posts, user_id TEXT, created_at TIMESTAMPTZ, PK (post_id, user_id))
idempotency_keys (user_id TEXT, key TEXT, request_hash TEXT, response JSONB, expires_at TIMESTAMPTZ, PK (user_id, key))
```

Decisions and the reason for each:

- **Counters in the post row** (`like_count`, `comment_count`). Every post the API returns carries both counters;
  counting them would be two `count(*)` per post, 40 per feed page. They are changed with
  `UPDATE … SET like_count = like_count + 1` in the same transaction as the like or comment insert: the database
  adds, so concurrent likes are not lost (`PgStorageIT`: 20 simultaneous likes → 20).
- **One like per user = the primary key `(post_id, user_id)`.** `INSERT … ON CONFLICT DO NOTHING` returns 0 rows for
  a repeated like, then the counter is not increased. The same key serves "likes of a post": `post_id` is its first column.
- **Idempotency keys in a table**, key `(user_id, key)`. A second request with the same key blocks on the primary
  key until the first transaction ends, then reads the response the first one stored as JSONB in the same
  transaction; if the first one rolls back, the key is free again (`PgStorageIT`: 20 simultaneous `createPost`
  with one key → one post). Expired keys are deleted every hour by `expires_at`.
- **`TEXT` for user ids**: `X-User-Id` is a free string in the API of SIS #2.
- **`TIMESTAMPTZ` cut to whole milliseconds**: the API cursor carries milliseconds; with microseconds in the table
  a cursor would fall between two rows and pages would skip or repeat rows.
- **Only primary and foreign keys** in the schema: secondary indexes are added in S1, so S0 measures without them.

## Indexes

[db/indexes.sql](db/indexes.sql). Each index has the columns of one query, in the order of its `WHERE` + `ORDER BY`,
so Postgres reads the 21 rows of a page from the index in order and stops; without it, it reads the whole table
and sorts it to return 21 rows.

| Index | Query |
|---|---|
| `posts (created_at DESC, id DESC)` | feed: `WHERE (created_at, id) < (?, ?) ORDER BY created_at DESC, id DESC LIMIT 21` |
| `comments (post_id, created_at, id)` | comments of a post: `WHERE post_id = ? AND (created_at, id) > (?, ?) ORDER BY created_at, id LIMIT 21` |

Not added on purpose: `likes (post_id)` and `idempotency_keys (user_id)` are the first columns of the primary keys;
`posts (id)`, `comments (id)` are primary keys. Every extra index slows down every insert and takes memory.

## Partitioning

[db/partition.sql](db/partition.sql) turns `comments`, the biggest table, into 8 partitions by `HASH (post_id)`, in
one transaction that blocks writes to `comments` while it copies (64 s for 5M rows), keeping every row and the id
sequence (`PgPartitionIT` checks both). The application does not change.

- **Why `post_id`**: every query on comments has `post_id = ?`, so Postgres prunes 7 of 8 partitions
  (`results/explain/S3.txt`: the plan names one partition only).
- **Why hash, not range by date**: queries never filter comments by date; with a range by date the comments of one
  post would be spread over every partition.
- **Why not posts**: `getPost` has only the id; partitioning posts by date would make it look into every partition.
- **Primary key `(post_id, id)`**: a unique key of a partitioned table must contain the partition key.

## Connection pool

[PgConfig](src/main/java/kz/insar/blogplatform/config/PgConfig.java), setting `blog.db.pool`:

- `none` (S0, S1): `SimpleDriverDataSource`, every transaction opens a new connection: a TCP connection, a new
  Postgres backend process and a SCRAM-SHA-256 login, then closes it.
- `hikari` (S2–S4): HikariCP with a fixed size of 10 (`minimumIdle = maximumPoolSize`): all connections are open
  before the load starts. 10 = about 2 × the 4 CPUs of the database; more connections than CPUs only make queries
  wait for each other inside Postgres. 16 clients share 10 connections, a connection is held only during
  one transaction (well under a millisecond with the indexes).

## Read replica

[docker-compose.yml](docker-compose.yml) runs a second Postgres 17 (`replica`, port 15433), created with
`pg_basebackup -R` from the primary and following its WAL stream (streaming replication, hot standby,
`hot_standby_feedback=on`).

Routing ([PgConfig](src/main/java/kz/insar/blogplatform/config/PgConfig.java)): `LazyConnectionDataSourceProxy`
takes the real connection only at the first statement, when it already knows whether the transaction is read-only,
and with `blog.db.replica-url` set sends `@Transactional(readOnly = true)` (getPost, listPosts, listComments) to the
replica. Writes, and the reads inside write transactions (the "post exists?" of likePost), stay on the primary.
`PgReplicaRoutingIT` checks this with two separate databases.

The price is replication lag: right after a write the replica may not have it yet, so a client that adds a comment
and immediately reloads the list may not see it at once. Measured in S4 (`results/S4_lag.csv`): median 1 ms,
p99 213 ms, max 842 ms.

## Benchmark

[Bench](src/main/java/kz/insar/blogplatform/bench/Bench.java), started by [scripts/stage.sh](scripts/stage.sh)
against the application running as a separate process:

- closed model: 16 clients, each sends the next request only after the full response; REST over HTTP/2 (h2c)
  like in SIS #2, one multiplexed connection;
- per stage the server is started fresh with the settings of the stage and first gets 30 s of the mixed load
  (thrown away); per scenario 5 s warm-up (thrown away) + 20 s measured; 3 runs, every number is the median;
- no retries and a 30 s timeout, so every slow request is counted with its real latency;
- scenarios: each operation alone (the gain of a change on its query) and `mixed` (the whole workload);
- next to the latencies every stage records what the database saw: `EXPLAIN (ANALYZE, BUFFERS)` of every query
  (`results/explain/S<n>.txt`), `pg_stat_statements`, connections opened and transactions (`results/S<n>_db.txt`).

## How to run

Needed: Docker with Compose v2, Java 21 (the Maven wrapper downloads Maven). Free ports: 15432 and 15433 (the
databases, not 5432, which a Postgres installed on the host often holds) and 8080 (the application).

The whole benchmark from scratch (about an hour), results in `results/`:

```bash
scripts/all.sh
```

The same step by step:

```bash
scripts/env.sh up                                   # primary on localhost:15432
scripts/load.sh                                     # schema + 1M posts, 5M comments, 2M likes
scripts/stage.sh 0                                  # S0
scripts/sql.sh db/indexes.sql && scripts/stage.sh 1
scripts/stage.sh 2
scripts/sql.sh db/partition.sql && scripts/stage.sh 3
scripts/env.sh replica && scripts/stage.sh 4        # replica on localhost:15433
```

A quick try on small data (a few minutes):

```bash
scripts/load.sh 20000 100000 40000
BENCH_OPTS="-Dbench.runs=1 -Dbench.appWarmup=5 -Dbench.duration=5" scripts/stage.sh 0
```

Other commands: `scripts/env.sh status` (data size, indexes, partitioning, replica), `scripts/explain.sh <label>`
(query plans of the current state), `scripts/connections.sh` (what one connection costs, pgbench),
`scripts/env.sh down` (stop and delete the databases).

What a run writes to `results/`:

| File | Content |
|---|---|
| `S<n>.csv` | every run and the median: requests, errors, RPS, p50 / p95 / p99 / max per scenario |
| `results.md` | the before/after tables of all stages, regenerated after every stage |
| `explain/S<n>.txt` | `EXPLAIN (ANALYZE, BUFFERS)` of every repository query, taken before the stage |
| `S<n>_db.txt` | `pg_stat_statements` (time, rows, pages per query), connections opened, transactions |
| `S4_lag.csv` | replication lag once per second during S4 |
| `setup.txt` | data loading, index build and partitioning times |
| `connections.txt` | cost of a new vs a reused connection |

The application alone, on the database of `scripts/env.sh up` + `scripts/load.sh`:

```bash
./mvnw -DskipTests package
java -jar target/blogplatform-0.0.1-SNAPSHOT.jar --spring.profiles.active=pg
curl 'http://localhost:8080/posts?limit=2'
```

Without `--spring.profiles.active=pg` the service runs on the in-memory storage of SIS #2.

## Tests

```bash
./mvnw verify
```

40 unit tests and 49 integration tests; the PostgreSQL tests start `postgres:17.12` with Testcontainers (Docker
needed) and apply the same `db/schema.sql` and `db/indexes.sql` as the benchmark.

| Test | What it checks |
|---|---|
| `PgPostControllerIT` | every HTTP test of the API again on PostgreSQL: the storage changed, the API did not |
| `PgStorageIT` | 20 concurrent `createPost` with one idempotency key → one row; the stored JSONB response is replayed; rollback frees the key; 20 concurrent likes are all counted |
| `PgPartitionIT` | `db/partition.sql` on a table with data: no comment lost, ids continue, pagination the same, the plan reads one partition |
| `PgReplicaRoutingIT` | read-only transactions go to the replica, writes and reads inside writes to the primary |
| `PostControllerRESTAssuredIT`, `BlogClientIT`, `Http2IT`, unit tests | the API, client, HTTP/2 and services on the in-memory storage |

## Code

| Path | What is inside |
|---|---|
| `config/PgConfig` | data source of the `pg` profile: pool or no pool, primary / replica routing, transactions |
| `repositories/impl/Pg*Repository` | the SQL of the workload with `JdbcClient` |
| `repositories/impl/InMemory*Repository` | the storage of SIS #2, default profile |
| `services/impl/PostServiceImpl` | transactions: read-only for reads, one read-write transaction per write |
| `services/impl/IdempotencyServiceImpl` | idempotency keys on top of `IdempotencyRepository` |
| `bench/Bench`, `bench/BenchReport` | the benchmark and the report `results/results.md` |
| `db/` | schema, test data, indexes, partitioning, query plans, replication user |
| `scripts/` | `all.sh` (the whole benchmark), `env.sh`, `load.sh`, `sql.sh`, `stage.sh`, `explain.sh`, `connections.sh` |
