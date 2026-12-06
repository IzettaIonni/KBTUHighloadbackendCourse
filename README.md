# Blog Platform — SIS #4: Scale-out and resilience

> **Task (syllabus):** Scale-out and resilience. Extend the service with caching, asynchronous processing (Kafka)
> and resilience patterns, deploy it to Kubernetes with horizontal pod autoscaling, run a load test and submit a
> bottleneck analysis.

The blog service of SIS #3 (REST/JSON: posts, comments, likes, idempotency keys; PostgreSQL 17 with indexes and a
HikariCP pool) now runs in a one-node Kubernetes cluster (kind) behind an L7 ingress, and gets the three extensions
of the task, each switched on by settings, so every one is measured on its own:

| Stage | What is added | Settings ([k8s/stages](k8s/stages)) |
|---|---|---|
| **K0** | the SIS #3 service in Kubernetes: 2 API pods behind ingress-nginx, Postgres, probes, limits | `K0.env` |
| **K1** | cache-aside: Caffeine (1 s) in every pod + Redis shared by the pods | `BLOG_CACHE_*` |
| **K2** | Kafka: likes as events (202 Accepted), comment counters through a transactional outbox, a worker pod applies them in batches | `BLOG_KAFKA_*` |
| **K3** | horizontal pod autoscaling of the API, 2–3 pods by CPU | [k8s/hpa.yaml](k8s/hpa.yaml) |
| **K4** | resilience: circuit breakers on Redis and Kafka, rate limiter and bulkhead on writes | `BLOG_RESILIENCE_*` |

Every stage gets the same load: an open-model ramp of the SIS #3 mixed workload, 250 → 3000 requests/s in 60 s
steps; the fault experiments stop Redis and Kafka for 60 s under constant load, with and without the resilience
patterns. The analysis is in [REPORT.md](REPORT.md), all numbers in [results/sis4/results.md](results/sis4/results.md).

## Results

1 000 000 posts, 5 000 000 comments, 2 000 000 likes; the whole cluster in a 6-CPU / 5.5 GB Docker VM of a
MacBook Air (8 GB). Capacity = the highest offered load served completely (ok = offered, no errors):

| | K0 | K1 cache | K2 Kafka | K3 HPA | K4 resilience |
|---|---:|---:|---:|---:|---:|
| capacity, req/s | **1000** | 500 | 500 | < 250 | < 250 |
| p99 at 250 req/s, ms | 32 | 43 | 61 | 9767 | 9906 |
| p99 at 500 req/s, ms | 25 | 51 | 328 | 9721 | 9782 |
| p99 at 1000 req/s, ms | **69** | 3264 | 6812 | 9903 | 9132 |
| ok req/s at 1500–3000 offered | ~1020 | ~800 | ~350 | ~200 | ~210 |
| CPU of the API pods at 500 req/s, cores | 0.73 | 0.93 | 1.25 | – | – |

The bottleneck analysis in short ([REPORT.md](REPORT.md)):

- **K0, the database:** at ~1000 req/s the 2 × 10 pool connections are all busy and up to 350 requests wait for one
  (Hikari, Prometheus); Postgres has CPU left (1.1 of 6 cores) but the comment pages (25% of the requests) read
  13 ms on average, partly from disk: 1.35 GB of tables against 192 MB of shared buffers. The API pods use 1.1 of
  their 4 cores. Over the capacity requests wait 2 s for a connection and get **503 + Retry-After** instead of
  queueing without end.
- **K1, the cache does not pay off for this workload:** the 1 000 000 posts are read with a long tail (the most
  popular 1% get 21% of the requests), so only 24% of the lookups hit Caffeine and 19% Redis. Every miss costs two
  more network round trips (GET, then SET) on top of the database query it did not save: the API pods need 27%
  more CPU at 500 req/s, and the capacity falls to ~800 req/s.
- **K2, Kafka helps the writes, not the capacity:** writes are 5% of the workload; a like is answered after the
  broker acknowledgement and applied in batches (2 statements per batch instead of 2 per like). But the API pods use 2× the CPU of K1 at 250 req/s once the worker runs, and the capacity falls to ~500.
  The reason is only partly isolated (REPORT.md, K2).
- **K3, autoscaling adds pods, not CPUs:** the HPA scales out within 15 s (60% of the 400m request is passed already
  at 250 req/s), but on one node whose CPUs are already in use the new JVM (30–60 s of startup at up to 2 cores)
  takes CPU from the pods that serve; they miss their probes, leave the Service, and the load on the rest grows.
- **K4, resilience patterns limit the damage of a failing dependency** (fault experiments below) but cannot create
  capacity: in the ramp they open the Redis breaker (the pods are too slow to get Redis answers within 25 ms) and
  serve from Postgres.
- **Defects the load test found, all fixed** (REPORT.md, "What the load test found"): probes on the request port
  (liveness kills under load), the Redis connection made on the request thread under a lock, Redis calls while a
  database connection was held, the Serial GC on < 2 CPUs, an OOM-kill budget, the port forwarder of Docker
  Desktop as the bottleneck, and the exhausted pool answered as a 500 with an ERROR stack trace whose logging
  slowed the pods further.

Fault experiments, 200 req/s, 2 API pods, dependency stopped from 40 s to 100 s
([REPORT.md](REPORT.md#fault-experiments)):

| Run | Before (0–40 s) | Dependency down (40–100 s) | First 30 s after | Errors in total |
|---|---|---|---|---|
| Redis down, K3 settings (no breakers) | 200 ok/s, p50 104 ms | 143 ok/s, p50 2.4 s, p99 9.9 s | 181 ok/s, p50 1.4 s | 4 018 (503, timeouts, not sent) |
| Redis down, K4 settings (breakers) | 200 ok/s, p50 31 ms | 200 ok/s, p50 4 ms, p99 346 ms | 200 ok/s, p50 3 ms | 0 |
| Kafka down, K3 settings | 200 ok/s, p50 9 ms | 200 ok/s, p50 5 ms, p99 1.5 s | 200 ok/s | 0 |
| Kafka down, K4 settings | 200 ok/s, p50 4 ms | 200 ok/s, p50 3 ms, p99 509 ms | 200 ok/s | 0 |

Kafka down: the likes fall back to a synchronous insert (`blog_likes_total{path=sync_fallback}`), comment counts wait in the outbox (up to ~300
rows) and are sent within 10 s after Kafka is back, in both settings. Redis down: without the breaker the two pods,
already near their limit at 200 req/s in the K3 settings, fell over; with it the requests did not notice.

## Where each part of the task is

| Part of the task | Files | Explained in |
|---|---|---|
| Caching | [cache/](src/main/java/kz/insar/blogplatform/cache) `TwoLevelCache`, `RedisRemoteCache`, `CacheReads`, `Caching*Repository` | [Caching](#caching), [REPORT.md](REPORT.md#k1-cache) |
| Asynchronous processing (Kafka) | [async/](src/main/java/kz/insar/blogplatform/async) `LikePublisher`, `OutboxCommentCounter`, `OutboxRelay`, `BatchConsumer`, `*BatchHandler`, [db/async.sql](db/async.sql) | [Kafka](#asynchronous-processing-kafka), [REPORT.md](REPORT.md#k2-kafka) |
| Resilience patterns | [resilience/](src/main/java/kz/insar/blogplatform/resilience) `Resilience`, `GuardedPostService`; breakers in `RedisRemoteCache`, `LikePublisher` | [Resilience](#resilience-patterns), [REPORT.md](REPORT.md#fault-experiments) |
| Kubernetes deployment | [k8s/](k8s) manifests, [Dockerfile](Dockerfile), [scripts/k8s-up.sh](scripts/k8s-up.sh) | [Kubernetes](#kubernetes) |
| Horizontal pod autoscaling | [k8s/hpa.yaml](k8s/hpa.yaml), metrics-server | [Kubernetes](#kubernetes), [REPORT.md](REPORT.md#k3-autoscaling) |
| Load test | [LoadRamp](src/main/java/kz/insar/blogplatform/bench/LoadRamp.java), [scripts/k8s-stage.sh](scripts/k8s-stage.sh), [scripts/k8s-faults.sh](scripts/k8s-faults.sh) | [Load test](#load-test) |
| Bottleneck analysis | Prometheus series `results/sis4/K*_metrics/`, `pg_stat_statements` `results/sis4/K*_db.txt` | [REPORT.md](REPORT.md) |

## Architecture

```
 LoadRamp (in the kind network)
     │ HTTP/1.1
     ▼
 ingress-nginx ── balances every request over the ready API pods (L7)
     │
     ▼
 blog-api × 2 (K3/K4: HPA 2–3) ───────────────┬────────────────┐
     │ Caffeine L1 (1 s)                       │ likes,         │ reads miss
     │                                         │ outbox rows    │
     ├──── Redis (L2, shared) ◄────────────────┼── evictions ───┤
     │                                         ▼                │
     ├──── PostgreSQL 17 ◄── outbox relay ── blog-worker ◄── Kafka (likes, comment-counts, DLQs)
     │       (pool: 10 per pod)                  (batches: 2 statements per batch)
     ▼
 Prometheus (5 s): request latency per pod, CPU + throttling (cAdvisor), Hikari, cache, Kafka, breakers, GC
```

The API and the worker are the same jar: the worker is an API instance with `BLOG_KAFKA_CONSUMERS=true` that gets no
HTTP traffic (its own Deployment, not behind the Service).

## Caching

`TwoLevelCache` (cache-aside): L1 Caffeine in every pod (1 s TTL, so a change is visible everywhere within a
second), L2 Redis shared by all pods.

- **What is cached:** a post by id (60 s, evicted after the commit of every change of it), feed pages (the first
  page 1 s, deeper pages 30 s, no eviction: a new post only changes the first page), comment pages (5 s), and
  "this post does not exist" (5 s).
- **Stampede protection:** misses of one key in one pod wait for a single database load (single flight); the TTL
  gets ±10% jitter so keys loaded together do not expire together.
- **Invalidation after the commit:** evicting before it lets a concurrent reader put the old row back.
- **Degradation:** Redis slower than 50 ms or down = a miss, the request reads Postgres; Redis connects in the
  background, never on a request thread.
- **No database connection during Redis I/O:** `CacheReads` runs the database query of a miss in its own short
  read-only transaction, so a pool connection is never held while the request waits for Redis (found in the load
  test: it exhausted the pool).
- Metrics: `blog_cache_requests_total{level, result}`, `blog_cache_loads_total`.

## Asynchronous processing (Kafka)

Kafka 4.2 (KRaft, one broker). Topics `likes` and `comment-counts`, 6 partitions each, plus a dead letter topic each.

- **Likes:** `likePost` checks that the post exists (a cache hit, usually), sends a `LikeEvent` and answers
  **202 Accepted** after the broker acknowledged it (`acks=all`, idempotent producer, at most 500 ms). If Kafka does
  not answer in time, the like is written synchronously as before: slower, not lost, not an error.
- **Comment counters, transactional outbox:** the comment and its event row are inserted in one transaction; the
  relay in the worker sends the rows (`FOR UPDATE SKIP LOCKED`, 500 at a time) and deletes them after the
  acknowledgement. No dual write: a comment is never counted without existing, or exists without being counted.
- **Consumers:** at least once (apply the batch in one transaction, then commit the offsets) and idempotent: a like
  delivered twice conflicts on the primary key and is not counted twice; comment events are deduplicated through
  `processed_events`. A failing batch is retried event by event with backoff; an event that still fails goes to
  the dead letter topic, so one bad event does not stop its partition.
- **Batches:** a batch of likes is 2 statements (`INSERT … SELECT FROM unnest(…) ON CONFLICT DO NOTHING RETURNING`,
  then one `UPDATE` per post with the number of new likes), instead of 2 per like; the row of a popular post is
  locked once per batch instead of once per like.
- Metrics: `blog_likes_total{path=kafka|sync_fallback}`, `blog_outbox_backlog`, consumer lag.

## Resilience patterns

Resilience4j, all switched on by `BLOG_RESILIENCE_ENABLED` (stage K4):

| Pattern | Where | Setting | When it acts |
|---|---|---|---|
| Circuit breaker | Redis calls | of the last 20 calls 50% failed or 80% slower than 25 ms → open 5 s | Redis down or slow: misses at once instead of waiting 50 ms per call |
| Circuit breaker | Kafka sends | 50% failed or 80% slower than 250 ms → open 5 s | Kafka down: likes written synchronously at once instead of after 500 ms |
| Rate limiter | writes, outermost | 1000 writes/s per pod, no waiting | above: **429** + `Retry-After` |
| Bulkhead | writes, next to the database | 8 concurrent writes per pod (pool: 10), 20 ms wait | slow writes (the row lock of a hot post) can never take all connections from the reads: **503** |
| Timeouts | Redis 50 ms, Kafka 500 ms, pool 2 s, ingress 30 s | | every wait is bounded |
| Fallbacks | Redis → Postgres, Kafka → synchronous write | | the service degrades instead of failing |

The order of the service chain (`ServiceChainConfig`): rate limiter → async likes → bulkhead → transactional
service → caching repositories → Postgres; a rejected request costs nothing, an async like takes no bulkhead slot.

## Kubernetes

One-node [kind](https://kind.sigs.k8s.io) cluster ([k8s/kind-config.yaml](k8s/kind-config.yaml)), namespace `blog`,
everything in [k8s/](k8s) (`kubectl apply -k k8s`):

| Manifest | What | Resources (request / limit) |
|---|---|---|
| `api.yaml` | Deployment `blog-api` (2 replicas, rolling update without lowering capacity), Service | 400m / 2 CPU, 384Mi / 512Mi |
| `worker.yaml` | Deployment `blog-worker` (Kafka consumers, outbox relay; 0 replicas in K0/K1) | 200m / 1 CPU, 320Mi / 448Mi |
| `postgres.yaml` | StatefulSet, schema and indexes from `db/` (ConfigMap), `pg_stat_statements` | 500m / –, 512Mi / 768Mi |
| `redis.yaml` | Deployment, no persistence, 256 MB LRU | 100m / –, 64Mi / 256Mi |
| `kafka.yaml` | StatefulSet, KRaft, one broker, topic auto-creation off | 250m / –, 448Mi / 512Mi |
| `ingress.yaml` | ingress-nginx, `/posts` → `blog-api` (L7: every request balanced, not every connection) | |
| `hpa.yaml` | HPA autoscaling/v2: 2–3 pods, 60% of the CPU request; scale up at once, down after 2 min | |
| `prometheus.yaml` | Prometheus, scrapes the pods (annotations) and cAdvisor every 5 s | 100m / –, 128Mi / 256Mi |
| `secret.yaml`, `stages/*.env` | database credentials (Secret), application settings (ConfigMap `blog-config`) | |

Probes and limits, each from a failure in the load test:

- probes on the management port 8081 (its own Tomcat connector): with them on 8080, an overloaded pod missed its
  liveness probe and was restarted, which moved its load onto the other pod (cascade);
- startup probe (up to 120 s) before liveness and readiness: a JVM on a busy node takes 30–60 s to start;
- readiness fails after 2 missed probes (6 s): a stuck pod leaves the Service quickly; liveness only after 6
  (60 s): a slow pod is not a dead one;
- readiness does not include Redis or Kafka: without them the service degrades but still serves;
- CPU limit 2: with 1 CPU, 40% of the 100 ms CFS periods were throttled at 200 req/s; `-XX:ActiveProcessorCount=2`
  keeps the JVM on G1 (it chooses the Serial GC when it sees fewer than 2 CPUs: pauses of up to 2.8 s);
- heap = 50% of the memory limit: thread stacks, metaspace, the code cache and the socket buffers of up to 1000 open
  connections need the other half (with 75% the pods were OOM-killed).

## Load test

[LoadRamp](src/main/java/kz/insar/blogplatform/bench/LoadRamp.java), run by
[scripts/k8s-stage.sh](scripts/k8s-stage.sh) as a container inside the kind network (1.5 CPUs of the VM):

- **open model:** requests are sent on a schedule whatever the server does, like independent users; latency is
  measured from the planned send time, so a server that falls behind cannot hide it (no coordinated omission);
- the mixed workload of SIS #1/#3: 40% getPost, 30% listPosts, 25% listComments, 3% likePost, 2% createComment;
  posts chosen as `N · r³` (the most popular 1% of the posts get 21% of the requests);
- per stage: settings applied, pods restarted, Redis emptied; 60 s warm-up at 200 req/s (thrown away); then 250,
  500, 1000, 1500, 2000, 2500, 3000 req/s for 60 s each; at most 1000 requests in flight (beyond, the request is
  counted as "not sent"), 10 s timeout;
- next to it, every 5 s: ready pods, HPA replicas, CPU per pod, the pages the node swapped (`K*_pods.csv`); the
  Prometheus series of the run (`K*_metrics/`); `pg_stat_statements` (`K*_db.txt`);
- numbers in [results/sis4/results.md](results/sis4/results.md): the second half of every step (the first half is
  the transition), latency = median of the 5 s windows.

## How to run

Needed: Docker (6 CPUs and 5.5 GB for its VM; on an 8 GB laptop close other applications, see REPORT.md),
[kind](https://kind.sigs.k8s.io), kubectl, Java 21. Port 8088 (ingress) and 9090 (Prometheus) free.

```bash
scripts/k8s-up.sh        # cluster, ingress-nginx, metrics-server, image build, all manifests
scripts/k8s-load.sh      # 1M posts, 5M comments, 2M likes (~5 min)
scripts/k8s-all.sh       # K0..K4, fault experiments, results/sis4/results.md (~1.5 h)
```

One stage or one fault experiment:

```bash
scripts/k8s-stage.sh K1
scripts/k8s-faults.sh
RAMP_OPTS="-Dramp.steps=200,400 -Dramp.stepSeconds=20" scripts/k8s-stage.sh K0
```

The API through the ingress: `curl 'http://localhost:8088/posts?limit=2'`; Prometheus: http://localhost:9090.
`python3 scripts/k8s-report.py` rebuilds `results/sis4/results.md`; `scripts/k8s-down.sh` deletes the cluster.

The application alone, without Kubernetes, still runs as in SIS #3 (`scripts/env.sh up`, `scripts/load.sh`,
`java -jar target/blogplatform-0.0.1-SNAPSHOT.jar --spring.profiles.active=pg`); the SIS #4 parts are off by
default and switched on with `--blog.cache.enabled=true --blog.cache.redis-url=…` etc.

## Tests

```bash
./mvnw verify
```

115 tests, all passing (60 unit tests in 9 classes, 55 integration tests in 10 classes); Testcontainers start Postgres, Redis and Kafka (Docker needed).

| Test | What it checks |
|---|---|
| `TwoLevelCacheTest` | load once then serve from Redis; L1 before Redis; negative caching; 16 concurrent misses → 1 load; Redis down → database; eviction waits for the commit; TTL jitter; hit/miss metrics |
| `RedisRemoteCacheTest` | Redis unreachable: 320 concurrent gets all miss within 1 s, no request waits for the connection |
| `CachedPostsIT` | the API with Redis: reads served from the cache; a like or a comment visible at once; no pool connection held while Redis is asked |
| `KafkaPipelineIT` | Kafka + Postgres: likes applied by the consumer once; comment counts through the outbox, a duplicate event counted once |
| `AsyncLikesPostServiceTest`, `LikeBatchHandlerTest` | 202 path, fallback on timeout and on an open breaker, 404 for a missing post; batch counting |
| `GuardedPostServiceTest` | rate limiter rejects writes above the limit but not reads; bulkhead rejects a write when all slots are busy; patterns off = nothing created |
| `PoolExhaustedIT` | no free pool connection → 503 + `Retry-After` |
| `PgPostControllerIT`, `PgStorageIT`, `PgReplicaRoutingIT`, … | everything of SIS #2/#3 unchanged |

## Code

| Path | What is inside |
|---|---|
| `cache/` | `TwoLevelCache`, `RedisRemoteCache` (Lettuce, background connect, breaker), `CacheReads`, caching repositories, `CacheConfig` |
| `async/` | `KafkaConfig`, `LikePublisher`, `AsyncLikesPostService`, `OutboxCommentCounter`, `OutboxRelay`, `BatchConsumer`, `LikeBatchHandler`, `CommentCountBatchHandler`, `TopicCreator` |
| `resilience/` | `Resilience` (breakers, rate limiter, bulkhead + metrics), `GuardedPostService` |
| `config/ServiceChainConfig` | the order of the wrappers around `PostServiceImpl` |
| `bench/LoadRamp` | the open-model load generator |
| `k8s/` | manifests, stage settings, kind config |
| `scripts/k8s-*.sh`, `k8s-report.py` | cluster, data, stages, faults, Prometheus export, results table |
| `db/async.sql` | `outbox`, `processed_events` |
