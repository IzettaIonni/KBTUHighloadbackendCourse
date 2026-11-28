# SIS #3 report: database tuning, before and after

Every number below comes from the files in [`results/`](results/) of one full run of `scripts/all.sh`
(2026-11-28): latencies from `results/S<n>.csv` (summarised in [results/results.md](results/results.md)), query
plans from `results/explain/S<n>.txt`, database counters from `results/S<n>_db.txt`, replication lag from
`results/S4_lag.csv`, the cost of a connection from `results/connections.txt`.

## Summary

p95 / p99 in ms, median of 3 runs, 16 clients:

| Scenario | S0 baseline | S1 + indexes | S2 + pool | S3 + partitioning | S4 + replica |
|---|---:|---:|---:|---:|---:|
| getPost | 95.9 / 122.0 | 94.9 / 124.8 | **4.65 / 6.87** | 5.44 / 8.08 | 7.42 / 13.2 |
| listPosts | 1944 / 2031 | **96.0 / 112.5** | **4.82 / 6.52** | 5.07 / 7.24 | 6.12 / 9.85 |
| listComments | 3873 / 4232 | **108.3 / 124.5** | **11.2 / 15.5** | 12.3 / 16.5 | 22.3 / 33.4 |
| likePost | 109.2 / 130.4 | 108.1 / 123.9 | **10.7 / 15.5** | 10.2 / 14.2 | 23.2 / 37.4 |
| createComment | 114.4 / 132.1 | 120.9 / 138.0 | **17.0 / 22.5** | 21.5 / 30.9 | 52.0 / 101.8 |
| **mixed** | 3392 / 4211 | **100.3 / 118.6** | **10.6 / 17.2** | 11.2 / 17.3 | 29.3 / 90.4 |
| mixed, requests/s | 13 | 250 | 2878 | 2739 | 1357 |

- **S1, indexes: mixed p99 4211 → 119 ms (−97%).** The feed and the comments stop reading and sorting whole
  tables: a comment page goes from 71 519 pages read to 24.
- **S2, connection pool: mixed p99 119 → 17 ms (−86%), 11.5× the throughput.** With indexes the queries take
  well under a millisecond, and opening a connection (~59 ms under this load) was almost all of the latency.
- **S3, partitioning: no gain** (mixed p99 17.2 → 17.3 ms), **writes slower** (createComment p99 +37%).
  Pruning works, but an index lookup on one partition reads as many pages as on the whole table.
- **S4, read replica: slower** on this machine (mixed p99 17 → 90 ms). The replica runs in the same 4-CPU,
  4 GB Docker VM as the primary, so it adds no hardware: it splits the memory and the CPUs of the primary.
- The configuration to keep for this workload and hardware is **S2: indexes + pool**, p99 17 ms for the mixed
  load against the 120 ms target of SIS #1. S0 misses it 35-fold, S1 only just meets it.

## Setup

| | |
|---|---|
| Machine | MacBook Air M1 (2020), 8 cores, 8 GB RAM, macOS 26.6.2, on AC power; `pmset` recorded no thermal or performance warnings |
| Database | PostgreSQL 17.12 in Docker (Engine 24.0.5); the Docker VM has 4 vCPU and 3.8 GB; `shared_buffers=512MB`, `max_connections=200`, `track_io_timing=on`, `pg_stat_statements` |
| Application | Spring Boot 4.1.2, Java 21.0.12.1, `java -Xmx512m -jar …`, profile `pg`, restarted for every stage |
| Benchmark | `Bench` in a third JVM; REST over HTTP/2 (h2c) on localhost |
| Data | 1 000 000 posts, 5 000 000 comments, 1 997 459 likes, 1317 MB after loading; skewed: the most commented post has 49 865 comments, the median post with comments has 3 |

Method: closed model, 16 clients, each sends the next request after the full response. Per stage the server first
gets 30 s of the mixed load (thrown away: JIT, connection pool, Postgres cache), then each scenario runs 5 s warm-up
(thrown away) + 20 s measured; 3 runs, every number is the median. No retries, 30 s timeout. Stages run in order
S0 → S4 on the same database, each adding one change; the writes of the benchmark stay (at the end:
5 290 168 comments, 2 476 828 likes, 1867 MB).

How to read the numbers:

- Everything runs on one laptop: the application, the benchmark and the Docker VM share its CPUs. The absolute
  numbers belong to this machine; the changes between stages are what the report explains.
- S0 is so slow that a 20 s run has only 145 listComments and 237 listPosts requests: its p99 is about the
  second slowest request. The gap to S1 (4232 vs 124 ms) is still 30-fold, far beyond that noise.
- From S2 on, p99 of one scenario moves by up to ±30% between the 3 runs (S2 createComment: 19.7, 22.5,
  34.5 ms). A change between stages smaller than that is not a result; every gain below is checked against the
  database counters.

## S0: baseline

Tables with primary keys only ([db/schema.sql](db/schema.sql)), `blog.db.pool=none`: every transaction opens a
new connection.

Two problems, each visible in its own data:

1. **The feed and the comments read whole tables.** The plans ([results/explain/S0.txt](results/explain/S0.txt)):

   | Query | Plan | Pages | Time alone |
   |---|---|---:|---:|
   | feed, first page | Parallel Seq Scan of `posts` (1M rows) + top-N heapsort | 49 514 | 155 ms |
   | comments of the most commented post | Parallel Seq Scan of `comments` (5M rows) + sort | 71 519 | 494 ms |
   | comments of a typical post (3 comments) | Parallel Seq Scan, `Rows Removed by Filter: 1666666` per process | 71 519 | 105 ms |

   Under load it gets much worse: each of these queries uses 3 processes (leader + 2 workers), 16 clients
   would need 48 CPUs and the database has 4. In `pg_stat_statements` a feed query takes 1276–1318 ms on average
   and a comment page 1894–2751 ms; the mixed load reaches only 13 requests/s.

2. **Every request opens a connection.** getPost runs in the database for 0.96 ms on average, but its p50 is
   60 ms. The database opened 55 993 connections during the stage: one per transaction (`SET application_name`,
   which the driver sends once per connection, was called 55 992 times).

## S1: indexes

[db/indexes.sql](db/indexes.sql): `posts (created_at DESC, id DESC)` and `comments (post_id, created_at, id)`,
the columns of `WHERE` + `ORDER BY` of the feed and of the comment page, in that order. Built in 1.1 s and 5.8 s.

Postgres now reads the page straight from the index, in order, and stops after 21 rows
([results/explain/S1.txt](results/explain/S1.txt)):

| Query | S0: pages, time | S1: pages, time | Plan in S1 |
|---|---:|---:|---|
| feed, first page | 49 514, 155 ms | 24, 0.099 ms | Index Scan using `posts_feed_idx` |
| feed, page 1000 posts deep (cursor) | 49 456, 242 ms | 24, 0.097 ms | Index Scan, `Index Cond: ROW(created_at, id) < ROW(…)` |
| comments, most commented post | 71 519, 494 ms | 24, 0.425 ms | Index Scan using `comments_post_idx`, `Index Cond: post_id = 1` |
| comments, next page of that post | 71 461, 212 ms | 24, 0.295 ms | Index Scan |
| comments, typical post | 71 519, 105 ms | 6, 0.137 ms | Index Scan |

Why the cursor (keyset) and not `OFFSET`: with the index, the same page 1000 posts deep via `OFFSET 1000` reads
1027 pages and takes 2.1 ms, because Postgres walks over the 1000 skipped rows; the cursor condition jumps straight
to the right place in the index: 24 pages, 0.097 ms, at any depth.

**Gain:** listComments p99 4232 → 124.5 ms (−97%), listPosts 2031 → 112.5 ms (−94%), mixed 4211 → 118.6 ms
(−97%), mixed throughput 13 → 250 requests/s.

**No gain where there was nothing to fix:** getPost, likePost and createComment use only primary keys and stay at
~60–77 ms p50. All five operations now take about the same time, which shows what is left: the connection.

## S2: connection pool

[PgConfig](src/main/java/kz/insar/blogplatform/config/PgConfig.java), `blog.db.pool=hikari`: HikariCP with 10
connections, all opened at start (`minimumIdle = maximumPoolSize`).

What a connection costs, measured apart from the application with pgbench and `SELECT 1`
([scripts/connections.sh](scripts/connections.sh) → [results/connections.txt](results/connections.txt)):

| Path | Reused connection | New connection per transaction |
|---|---:|---:|
| inside the container, 1 client | 0.061 ms | 4.8 ms |
| inside the container, 16 clients | 0.096 ms | 33.2 ms |
| host → Docker port 15432, 1 client | 0.330 ms | 11.1 ms |
| host → Docker port 15432, 16 clients (the application's path) | 0.692 ms | **58.9 ms** |

A new connection is a TCP connection through Docker's port forwarding, a new Postgres backend process and a
SCRAM-SHA-256 login (password hashing on both sides); 16 at a time compete for 4 CPUs. The 58.9 ms matches the
60 ms p50 of every operation in S1.

There is a second, smaller effect inside the database. A fresh backend starts with empty catalog caches and the
driver never reuses a prepared statement on a connection that lives for one transaction. With long-lived
connections the same queries take far less time in Postgres (`pg_stat_statements`, mean per call):

| Query | S1, no pool | S2, pool |
|---|---:|---:|
| getPost | 1.125 ms | 0.086 ms |
| feed page (cursor) | 3.492 ms | 0.081 ms |
| comment page | 2.763 ms | 0.518 ms |
| insert comment | 2.275 ms | 0.182 ms |

The database opened 1 connection during the whole stage (the counter query itself), against 113 326 in S1.

**Gain:** getPost p99 124.8 → 6.87 ms (−94%), listPosts 112.5 → 6.52 ms, listComments 124.5 → 15.5 ms,
likePost 123.9 → 15.5 ms, createComment 138.0 → 22.5 ms, mixed 118.6 → 17.2 ms (−86%). Mixed throughput
250 → 2878 requests/s; 1 492 204 transactions in the stage against 340 002 in S1.

Why 10 connections: the database has 4 CPUs; about 2× the cores keeps them busy while some connections wait on
I/O or the network, and more only makes queries wait for each other inside Postgres. 16 clients share 10
connections; a connection is held for one transaction only.

What is left: p50 is now 3–10 ms while the queries take 0.1–0.7 ms. A request is several round trips (`BEGIN`,
the statements, `COMMIT`) through Docker's port forwarding at ~0.7 ms each under load, plus HTTP, JSON and the
application, with the application, the benchmark and the database sharing one laptop.
listComments is now the slowest read: the 21 comments of a page sit on ~21 different table pages (they were
written at different times), and the 5M-row table does not fit in `shared_buffers`, so it reads 4.2 pages per call
from the OS cache.

## S3: partitioning

[db/partition.sql](db/partition.sql): `comments` becomes 8 partitions by `HASH (post_id)`, primary key
`(post_id, id)`, the same index on every partition. The migration of 5 148 952 rows took 64 s for the copy,
5.5 s for the indexes and 2 s for `ANALYZE`, in one transaction that blocks writes to `comments` the whole time.

**Partition pruning works:** every plan in [results/explain/S3.txt](results/explain/S3.txt) names one
partition, e.g. `Index Scan using comments_p0_post_id_created_at_id_idx on comments_p0`.

**But reads did not get faster:** a comment page reads 24 pages in S1 and 24 pages in S3. A B-tree lookup
costs the depth of the tree, which grows with the logarithm of its size: one partition holds 1/8 of the rows, but
its index has the same number of levels as the index of the whole table (checked with `pageinspect`: the
`(post_id, created_at, id)` index over all 5.3M comments is 205 MB and 3 levels, over one partition 27 MB and
3 levels). And the 21 comments of a page are on the
same scattered table pages either way. In `pg_stat_statements` a comment page reads 4.17 pages per call in S2 and
4.34 in S3, and takes 0.518 vs 0.706 ms (plus planning over a partitioned table). In the benchmark: listComments
p99 15.5 → 16.5 ms, mixed 17.2 → 17.3 ms: within the run-to-run spread, no gain.

**Writes got slower:** createComment p99 22.5 → 30.9 ms (+37%). An `INSERT INTO comments` takes 0.182 ms in S2
and 0.432 ms in S3 and reads 0.43 vs 1.10 index pages per insert. In S2 the primary key `(id)` only grows at its
right end, the page there is always in memory; in S3 the primary key `(post_id, id)` inserts at a random place,
like the `(post_id, created_at, id)` index. Two indexes with random inserts instead of one, plus routing every row
to its partition.

When this partitioning would pay off, which this workload does not have yet:

- maintenance per partition: `VACUUM`, reindexing or moving one eighth of the table at a time;
- a table far bigger than memory, where a partition's index fits in memory and the whole index does not;
- partitioning by time with dropping old partitions (`DROP TABLE` instead of a big `DELETE`): it does not fit
  comments, which are always read by post, but would fit `idempotency_keys` (see the last section).

## S4: read replica

[docker-compose.yml](docker-compose.yml) starts `replica`, created with `pg_basebackup -R` from the primary
(23.8 s including catching up), a hot standby that applies the primary's WAL stream. With `blog.db.replica-url`
set, [PgConfig](src/main/java/kz/insar/blogplatform/config/PgConfig.java) sends
`@Transactional(readOnly = true)` to the replica.

**Routing works** ([results/S4_db.txt](results/S4_db.txt)): the replica ran 704 003 transactions, all
`SELECT`s of the feed, posts and comments; the primary ran 137 021 transactions: the writes, and the
"post exists?" `SELECT` inside them.

**Replication lag** (`results/S4_lag.csv`, 303 samples): median 1 ms, p95 92 ms, p99 213 ms, max 842 ms
(1.8 MB of WAL behind). A client that adds a comment and reloads the list at once may not see it for that long.
Reads that must see their own write would have to go to the primary.

**Slower on this machine:** mixed p99 17.3 → 90.4 ms, createComment 30.9 → 101.8 ms, listComments 16.5 →
33.4 ms, and it got worse run after run (mixed p99 75.8, 90.4, 124.1 ms). The counters show why:

| | S3, everything on the primary | S4, reads on the replica |
|---|---:|---:|
| comment page: pages read per call | 4.34 | 4.69 |
| comment page: time per page read | 0.094 ms | 0.746 ms |
| comment page: mean time | 0.706 ms | 4.635 ms |
| insert comment: time per page read (primary) | 0.187 ms | 1.383 ms |

The queries read the same number of pages, but each read became 8× slower: from the OS page cache it became a
read from the VM's disk. The primary and the replica are two copies of the same 1.87 GB database in one VM with
3.8 GB of memory, and the OS cache can no longer hold the data twice (during S4: 76 MB free, 3.4 GB cache).
They also share the 4 vCPUs (replica 106%, primary 88% CPU, load average 8–10), and the replica spends CPU
replaying the WAL of the writes. A replica adds read capacity when it brings its own CPUs and memory; started next
to the primary it only divides them.

What it gives on its own machine: reads, 95% of this workload, leave the primary, so writes no longer queue behind
them; read capacity grows with the number of replicas; a replica is also a warm standby for failover. The price is
the lag above and a second server.

## What to keep, and what next

- **Keep S2: the two indexes and the pool.** Together they turn mixed p99 from 4211 ms into 17.2 ms.
- **Partitioning and the replica** are applied and measured, and both cost more than they give here: keep
  partitioning for when `comments` outgrows memory or needs maintenance in parts, and put a replica on its own
  hardware when reads outgrow one server.
- **Found along the way:** the hourly cleanup of idempotency keys, `DELETE FROM idempotency_keys WHERE
  expires_at <= ?`, has no index and scans the table: 627 ms at the start of S3 for ~150 000 keys, none of them
expired yet. It runs in the background,
  but grows with the table; partitioning `idempotency_keys` by day and dropping old partitions would turn it into
  a `DROP TABLE`.
- **listComments**, now the slowest read: an index with the page's columns
  (`INCLUDE (author_id, text)`) would allow an index-only scan without the scattered table pages, at the price of
  a bigger index and slower comment inserts.

## Reproduce

```bash
scripts/all.sh               # everything above, about an hour
scripts/connections.sh       # results/connections.txt
```

[README.md](README.md) has the step-by-step commands.
