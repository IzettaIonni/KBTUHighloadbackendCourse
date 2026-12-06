# SIS #4 report: scale-out, resilience and the bottleneck analysis

Every number below comes from the files in [`results/sis4/`](results/sis4/) of one run of `scripts/k8s-all.sh`
(2026-12-06): client latencies from `K<n>_ramp.csv`, pods / HPA / node swap from `K<n>_pods.csv`, the Prometheus
series of each run from `K<n>_metrics/`, what Postgres did from `K<n>_db.txt`; the tables are in
[results/sis4/results.md](results/sis4/results.md) (`scripts/k8s-report.py`).

## Summary

Capacity = the highest offered load served completely (ok = offered, no errors); p99 in ms:

| | K0 | K1 + cache | K2 + Kafka | K3 + HPA | K4 + resilience |
|---|---:|---:|---:|---:|---:|
| capacity, req/s | **1000** | 500 | 500 | < 250 | < 250 |
| p99 at 250 / 500 / 1000 req/s | 32 / 25 / **69** | 43 / 51 / 3264 | 61 / 328 / 6812 | 9767 / 9721 / 9903 | 9906 / 9782 / 9132 |
| ok req/s when overloaded (1500–3000 offered) | ~1020 | ~800 | ~350 | ~200 | ~210 |
| CPU of the API pods at 250 / 500 req/s | 0.35 / 0.73 | 0.43 / 0.93 | 1.03 / 1.25 | – | – |

- **The bottleneck of the service is the database** (K0): at 1000 req/s the pool connections of both pods are all
  busy, up to 350 requests wait for one, while Postgres uses 1.1 of 6 CPUs and the API pods 1.1 of their 4. The
  comment pages are the expensive reads (13 ms mean, 25% of the requests).
- **Each SIS #4 addition costs CPU on the same 6 CPUs and, for this workload, does not pay it back:** the cache hits
  only 24% (L1) + 19% (L2) of the lookups (K1, capacity −20%); Kafka moves 5% of the requests (the writes) off the
  request path but doubles the CPU of the API pods (K2, capacity −50%); the HPA adds a JVM that needs up to 2 CPUs for
  a minute on a node that has none left (K3, collapse already at 250 req/s); resilience patterns cannot add
  capacity (K4).
- **The resilience patterns do what they are for** in the fault experiments: a 60 s Redis outage under 200 req/s cost 4 018 failed
  requests without the breakers (K3 settings) and none with them (K4); a 60 s Kafka outage cost none in either
  (likes fall back to a synchronous insert, comment counts wait in the outbox and follow within 10 s).
- **The load test found 8 defects** in the service and its deployment, all fixed before this run (below).
- What to keep on this hardware is K0 + the resilience patterns; the cache and Kafka are worth it only with
  [the conditions below](#what-to-keep-and-what-next).

## Setup

| | |
|---|---|
| Machine | MacBook Air M1 (2020), 8 cores (4 performance + 4 efficiency), 8 GB RAM, on AC power, other applications closed |
| Cluster | kind v0.33, one node = a Docker container in the Docker Desktop VM: 6 CPUs, 5.5 GB, 1 GB swap |
| Images | `blogplatform:sis4` (eclipse-temurin 21 JRE, Spring Boot 4.1.2), postgres 17.12, redis 8.6, apache/kafka 4.2.2, ingress-nginx, Prometheus |
| Data | 1 000 000 posts, 5 000 000 comments, ~2 000 000 likes: 1.57 GB (comments 926 MB, posts 419 MB); `shared_buffers` 192 MB |
| Load | LoadRamp in a container in the kind network, 1.5 CPUs; the SIS #3 mix (40% getPost, 30% listPosts, 25% listComments, 3% likePost, 2% createComment), posts chosen as `N · r³` |

Method: per stage the settings are applied (ConfigMap), the pods restarted, Redis emptied; 60 s at 200 req/s
(thrown away: JIT, pools, caches); then an open-model ramp 250 → 3000 req/s, 60 s per step, at most 1000 requests in
flight, 10 s timeout. Numbers are the second half of each step; latency is measured from the planned send time.

How to read the numbers:

- **One run per stage.** Earlier runs of K0 (in 4 GB and 5 GB VMs) put the knee between 500 and 1100 req/s; at the
  knee one step decides between "keeps up" and "falls behind", so a capacity is ±1 step. The differences between stages
  below are 2× and more and are checked against the server-side series, not only the client latency.
- **Once a pod falls behind it does not recover within the ramp:** an open model keeps sending; 1000 requests in
  flight, each waiting up to 2 s for a connection, keep the pool busy. "ok req/s when overloaded" is what the stage
  still delivers then.
- **Validity of the machine.** The first runs measured the laptop, not the service (see
  [Environment](#environment-what-made-earlier-runs-invalid)). This run records the pages the node swapped:
  15–169 MB per 7-minute ramp (K3 the most), against 470 MB in the invalid 5 GB run, and macOS was not swapping
  the VM.

## K0: the service in Kubernetes

| offered | ok | p99 ms | API CPU | Postgres CPU | waiting for a connection | pool wait ms |
|---:|---:|---:|---:|---:|---:|---:|
| 500 | 500 | 25 | 0.73 | 0.41 | 0 | ~1 |
| 1000 | 1000 | 69 | 1.08 | 0.71 | 0 | ~1 |
| 1500 | 1037 | 2513 | 1.58 | 1.09 | 351 | 280–300 |
| 3000 | 1019 | 2518 | 1.14 | 1.15 | 358 | 290–330 |

- **Where it stops:** above 1000 req/s the throughput stays at ~1020–1080 (server side) whatever is offered, the
  pools of both pods are exhausted (`hikaricp_connections_pending` 300+), and a request waits 0.3 s on average for a
  connection; the ones that wait the full 2 s get 503 (~10/s).
- **Not the CPU:** the API pods use 1.1–1.6 of the 4 cores they may use (no CFS throttling), Postgres 1.1 of 6.
  The CPU of the node is not exhausted either: the load generator has 1.5, the rest of the cluster ~1.
- **The database time is in the comment pages:** `pg_stat_statements` over the ramp — first comment page 53 387
  calls, 13.4 ms mean (max 322 ms), 713 s in total; next pages 8.6 ms; a post by id 1.4 ms (250 k calls); the feed
  0.3 ms. A comment page reads ~24 pages (SIS #3, `EXPLAIN (ANALYZE, BUFFERS)`): its 20 rows lie on different heap
  pages, inserted over time; and the 1.35 GB of posts and comments do not fit the 192 MB of shared buffers: 13% of
  the comment heap pages read so far came from outside them (`pg_statio_user_tables`).
- So the pool is the visible limit and the comment query behind it the cause: 20 connections × (13 ms for a comment
  page, ~2 ms for the rest) saturate at ~1000 requests/s of this mix.

What would raise it, in order of effect: a covering index or clustering of `comments` by `(post_id, created_at)` so
a page reads 1–2 heap pages instead of 20; more memory for Postgres (shared buffers / page cache) so the pages come
from memory; a larger pool only helps once the queries are short (with 13 ms queries it moves the queue into
Postgres).

## K1: cache

| offered | ok | p99 ms | API CPU | cache hit L1 / L2 | reads reaching Postgres |
|---:|---:|---:|---:|---:|---:|
| 250 | 250 | 43 | 0.43 | 0.24 / 0.19 | 186/s of 238 |
| 500 | 500 | 51 | 0.93 | 0.27 / 0.20 | 344/s of 475 (72%) |
| 1000 | 739 | 3264 | 1.99 | 0.26 / 0.12 | 607/s |

- **The hit ratio is low because of the workload, not the cache:** posts are chosen as `N · r³`, so the most popular
  1% (10 000 posts) get 21% of the requests and the most popular 10% get 46%; the other half of the requests is
  spread over 900 000 posts. With a 60 s TTL for a post and 5 s for a comment page, most keys are read once before
  they expire. L1 (1 s) catches the same key read twice within a second (24%), Redis another 19% of the rest.
- **A miss costs more than no cache:** a miss is a Redis GET, the database query, and a Redis SET — two network
  round trips more, each a hand-over between the request thread and the Lettuce event loop. At 500 req/s the API
  pods use 0.93 cores against 0.73 in K0 (+27%) while Postgres still answers 72% of the reads.
- **The capacity falls** from 1000 to between 500 and 1000 req/s (739 ok at 1000 offered, ~800 when overloaded):
  the database saves 28% of its reads, but each pod spends more time per request, the pool is held longer per
  request (the Redis SET after the load) and under overload Redis answers come late, time out after 50 ms (L2 hit
  12%) and send even more reads to Postgres.
- The cache is still correct and safe: invalidation after the commit (`CachedPostsIT`: a like is visible at once),
  single-flight loads, negative caching, and no database connection held during Redis calls (`CacheReads`; without
  it the pool ran out in the first K1 run).

The cache pays off when the hit ratio is high: with a hotter key set (e.g. the feed: one key per page for all
users, or the SIS #1 assumption that 20% of posts get 80% of the reads) or a more expensive query behind it (the
comment page: 13 ms in Postgres). Caching only the comment pages of the most popular posts
would keep the gain and drop most of the misses.

## K2: Kafka

| offered | ok | p99 ms | API CPU | worker CPU | Kafka CPU | likes via Kafka / sync fallback |
|---:|---:|---:|---:|---:|---:|---:|
| 250 | 250 | 61 | 1.03 | 0.26 | 0.16 | 8.1 / 0 per s |
| 500 | 500 | 328 | 1.25 | 0.28 | 0.28 | 13.7 / 0.1 per s |
| 1000 | 434 | 6812 | 1.50 | 0.24 | 0.25 | 5.0 / 5.4 per s |

- **What works:** likes return 202 after the broker acknowledgement; the worker applies them in batches (2 984
  batches for 3 692 new likes in the ramp) and the comment counts through the outbox (backlog 0–5 rows: the relay
  polls every 50 ms); the consumer lag reported by the worker stays 0; no event lost or counted twice
  (`KafkaPipelineIT`).
  When the broker answers late (from 1000 req/s), likes fall back to the synchronous write (5.4/s) instead of
  failing.
- **What it cannot do here:** the writes are 5% of the requests, so taking them off the request path cannot raise
  the capacity of a read-bound service. The row lock of a hot post, which batching removes, was not the bottleneck
  in K0 either (likes 3.4 ms mean).
- **What it costs:** the API pods use 1.03 cores at 250 req/s against 0.43 in K1, i.e. more than twice the CPU per
  request, and the capacity falls to ~500 req/s. The Kafka client itself (8 likes/s) cannot explain that, and an
  A/B test isolates the trigger: the same K2 settings with the worker scaled to 0 held 800 req/s at p99 278 ms,
  with the worker running the same pods fell behind at 500. Checked and excluded: swapping of the node (62 MB in the
  ramp), Postgres (connections mostly idle in `ClientRead`, no lock waits seen in `pg_stat_activity`), the size of the Prometheus scrape (~1000
  series), the topic creator. Not isolated: the worker shares the node's CPUs (0.26 + Kafka 0.16–0.28) and is one
  more JVM with GC and JIT next to the two API pods; per-thread CPU shows the time in the request threads, i.e.
  slower requests, not a background job. This is the open point of the analysis; the next step would be a CPU
  profile with async-profiler (native frames, which JFR does not sample) with and without the worker.

## K3: autoscaling

| offered | ok | p99 ms | API pods ready (HPA desired 3) | API CPU | GC ms/s per pod |
|---:|---:|---:|---:|---:|---:|
| 250 | 134 | 9767 | 2 | 2.01 | 170 |
| 1000 | 155 | 9903 | 1–2 | 2.31 | 111 |
| 3000 | 193 | 9471 | 3 | 2.43 | 194 |

- The HPA computes the utilization against the CPU request (400m, target 60% = 240m per pod). After the warm-up
  the two pods used 2.7 cores together (1.4 per pod, the JIT still compiling), so the first HPA evaluation asked
  for 3 pods (`K3_pods.csv`: desired 3 at the start of the ramp, current 3 after 20 s) — scale-out works and is
  fast.
- **But a new pod is a new JVM:** it starts for 30–60 s at up to its 2-CPU limit, on a node whose CPUs the two
  serving pods, Postgres, Kafka, the worker and the load generator already use. The serving pods get less CPU, GC
  takes 100–200 ms per second, the readiness probes time out (6 s), pods leave the Service, the remaining pod gets
  all the traffic and falls behind; ready pods swing between 1 and 3 for the whole ramp, and the ramp never gets
  back to the 250 req/s that K2 served with 2 pods.
- **Autoscaling adds pods, not CPUs.** It raises capacity when the new pod gets hardware of its own (more nodes, or
  a node with idle CPUs); on one saturated node it costs a JVM start and gives nothing. In a real cluster the HPA
  would be paired with the cluster autoscaler (new nodes) and with a CPU request that reflects what a pod really
  needs (here ~0.5 core per 250 req/s, not 400m), so the HPA does not scale on the JIT of a fresh pod.

## K4: resilience in the ramp

Same picture as K3 (116 ok/s at 250 offered, 1–2 of 3 pods ready). What the patterns did: the Redis breaker was open
most of the time and skipped 265–500 Redis calls per second (the slow pods could not get Redis answers within 25 ms:
a miss at once instead of waiting 50 ms, the read from Postgres); the Kafka breaker opened and closed (3–5 likes/s
written synchronously meanwhile); the rate limiter never came close (≥ 995 of 1000 permits free); the bulkhead had on
average 4–7 of its 8 slots free and was full only for moments. The
patterns protect against a failing dependency and against a burst of writes; they do not add capacity, and an
overloaded node is not a dependency that fails.

## Fault experiments

`scripts/k8s-faults.sh`: for the settings of K3 (no resilience patterns) and then K4, 2 fixed API pods, no HPA,
pods restarted, Redis flushed, a warm-up at 200 req/s; then `scripts/k8s-fault.sh redis` and `kafka`: 200 req/s for
180 s, the dependency scaled to 0 at 40 s and back to 1 at 100 s. 2 fixed pods so that the only difference between
the two settings is the patterns (with the HPA, a new pod starting on the saturated node disturbed the runs more than
the fault). Per 10 s window in [results.md](results/sis4/results.md); per phase:

| Run | Before (0–40 s) | Down (40–100 s) | 100–130 s | 130–180 s | Errors |
|---|---|---|---|---|---:|
| Redis, K3 | 200 ok/s, p50 104 ms, p99 ≤ 1.4 s | 143 ok/s, p50 2.4 s, p99 9.9 s | 181 ok/s, p50 1.4 s | 199 ok/s, p50 91 ms | 4 018 |
| Redis, K4 | 200 ok/s, p50 31 ms, p99 ≤ 0.9 s | 200 ok/s, p50 4 ms, p99 ≤ 346 ms | 200 ok/s, p50 3 ms | 200 ok/s, p50 3 ms | 0 |
| Kafka, K3 | 200 ok/s, p50 9 ms, p99 ≤ 0.8 s | 200 ok/s, p50 5 ms, p99 ≤ 1.5 s | 200 ok/s, p50 6 ms | 200 ok/s, p50 4 ms | 0 |
| Kafka, K4 | 200 ok/s, p50 4 ms, p99 ≤ 0.5 s | 200 ok/s, p50 3 ms, p99 ≤ 0.5 s | 200 ok/s, p50 3 ms | 200 ok/s, p50 3 ms | 0 |

(p50: median of the 5 s windows; p99: the highest window; errors: 503 + client timeouts (10 s) + requests not sent
because 1000 were waiting.)

**Redis down.** K3: from the outage on, the pods answered slower and slower, the requests piled up (up to 163 waiting
for a pool connection on one pod), 1 411 answers were 503 (pool exhausted), 1 580 timed out at the client and 1 005
were not sent; 22 were 500. It took ~40 s after Redis was back to drain. K4: the Redis breaker was already open
before the outage (it skipped 300–390 Redis calls/s: the pods, near their limit, did not get Redis answers within
the 25 ms slow-call threshold) and stayed open while Redis was down, so the outage did not reach the requests; it
closed ~50 s after Redis was back. The breaker turned "every request also tries Redis" into "no request tries Redis"
for the whole outage.

What this run does not show cleanly: the K3 settings run 2 pods near their limit at 200 req/s (the 180 s warm-up
before this run fell behind too: 124 ok/s, 746 in flight at its end; K3 and K2 in the ramp collapsed at 250–500
req/s). A first K3 run after a 60 s warm-up was already overloaded before the outage, and there stopping Redis made
it *better* (no Redis calls on overloaded pods); it is kept in
[results/sis4/K3_fault_redis_cold/](results/sis4/K3_fault_redis_cold) and not used above. So in K3 the outage tips
pods that are on the edge; with more headroom the cost of the missing breaker would be smaller, and the exact
mechanism on the K3 pods (connection timeouts vs. Lettuce rejecting commands at once) was not isolated.

**Kafka down.** In both settings no request failed: likes fell back to a synchronous insert (5–6 likes/s on
`path=sync_fallback` while Kafka was down, back to `path=kafka` within 10 s after), comment counts stayed in the
outbox (backlog up to 301 rows in K4, 319 in K3) and were sent within 10 s after Kafka was back; no comment count
lost (`KafkaPipelineIT` covers the same with a broker restart). The difference between the settings is small here:
in K3 a like waits for the send to fail before the fallback (p99 up to 1.5 s in the window of the outage); in K4 the
Kafka breaker opens after the first failures (2–5 calls/s not permitted) and the fallback is immediate (p99 ≤ 0.5 s).

Node swap during the fault runs: 47–215 pages (≤ 1 MB).

## What the load test found

Defects found by the load test, each fixed before the run above, the fix explained in the code and, where it is
code, covered by a test:

| # | What happened under load | Cause | Fix |
|---|---|---|---|
| 1 | an overloaded pod was restarted, its load moved to the other, which was restarted too | liveness and readiness probes on port 8080, in the same Tomcat queue as the requests | probes on the management port 8081 (own connector), liveness lenient (60 s) |
| 2 | with the cache on, every request waited ~1 s, Redis was never connected | the Redis connection was made on the request thread under a lock, its handshake limited by the 50 ms command timeout | connect in the background, separate connect timeout; `RedisRemoteCacheTest` |
| 3 | 500s with the pool exhausted at low load | on a cache miss the request kept its pool connection while it waited for Redis | `CacheReads`: the query of a miss in its own short transaction; `CachedPostsIT` |
| 4 | GC pauses of up to 2.8 s, 40% of the CPU periods throttled | the JVM saw < 2 CPUs and chose the Serial GC; CPU limit 1 | G1, `-XX:ActiveProcessorCount=2`, CPU limit 2 |
| 5 | pods OOM-killed | heap 75% of the limit; thread stacks, metaspace and the socket buffers of 1000 connections did not fit | heap 50% of the limit |
| 6 | 1000 connections stuck in SYN_SENT, pods idle | the load generator on the Mac went through the user-space port forwarder of Docker Desktop | the generator runs inside the kind network |
| 7 | an overload never recovered: threads blocked in logging | an exhausted pool surfaced as a 500, logged at ERROR with the full stack trace (logback packaging data, built under a class loader lock) by every request | 503 + `Retry-After`, logged at debug; `PoolExhaustedIT` |
| 8 | the ramp itself killed pods | steps up to 4000 req/s with 4000 open connections | ramp up to 3000, at most 1000 in flight |

## Environment: what made earlier runs invalid

Three runs before this one measured the laptop instead of the service; the symptoms looked like defects of the
service, so they are recorded here:

- **macOS swapped the Docker VM** (VM 5.5 GB with Chrome, Discord and other applications open): host swap 6.4 GB,
  `kernel_task` 145% CPU. In the pods: G1 young pauses of 0.8–2.3 s for 25 MB of heap, JFR saw the JVM at 17% CPU
  while the machine was at 86%, the API server of Kubernetes timed out. K0 and K1 still worked (2 pods), K2 (+ worker
  and Kafka) did not.
- **The node swapped inside a 4 GB and a 5 GB VM** once the worker and 3 API pods ran: 10–24 MB/s swap in/out,
  470 MB per ramp in K3.
- What this run does about it: other applications closed, VM 5.5 GB / 6 CPUs, limits reduced to fit (API 512Mi,
  worker 448Mi, Kafka 512Mi with a 256 MB heap, Postgres 768Mi, Prometheus 256Mi, HPA max 3), and the swapped pages
  recorded next to every ramp (`node_swapped_pages` in `K<n>_pods.csv`).

## What to keep and what next

For this workload and this hardware:

- **Keep K0 as the base** (2 pods, pool 10 per pod): ~1000 req/s at p99 69 ms, and over capacity it answers
  503 + `Retry-After` within 2 s instead of queueing.
- **Keep the resilience patterns:** they cost nothing measurable when nothing fails and bound the damage when Redis
  or Kafka do (fault experiments).
- **Keep Kafka for the writes only if the writes matter:** it decouples likes and counters from the request and
  makes them survive a slow database, but on one node it costs more CPU than it saves.
- **Cache selectively:** only the comment pages of popular posts and the feed, where the hit ratio is high and the
  query behind is expensive.
- **The next bottleneck work is in Postgres:** the comment-page query (clustering / covering index), memory for its
  pages, then the pool size.
- **Autoscaling needs hardware to scale onto:** a multi-node cluster with the cluster autoscaler, the database on
  its own node, CPU requests from measurements, and a readiness gate that keeps a fresh pod out of the Service until
  its JIT is warm.

## Reproduce

```bash
scripts/k8s-up.sh && scripts/k8s-load.sh
scripts/k8s-all.sh                      # K0..K4 + faults + results/sis4/results.md, ~1.5 h
```

See [README.md](README.md#how-to-run) for single stages.
