package kz.insar.blogplatform.bench;

import kz.insar.blogplatform.client.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.ToDoubleFunction;

/**
 * Database benchmark (SIS #3): latency percentiles and throughput of every operation against a server that runs
 * separately with the settings of one stage (scripts/stage.sh starts it, runs this class and stops it).
 * <p>
 * Closed model like in SIS #2: {@code clients} threads, each sends a request, waits for the full response, sends
 * the next one. The server was just started, so first {@code appWarmup} seconds of the mixed load are thrown away
 * (JIT of the server, Postgres cache); then per scenario a short warm-up (thrown away) and the measured phase.
 * Every metric is the median of {@code runs} runs. No retries and a long timeout: we measure raw latency,
 * a retry or a 100 ms timeout would hide exactly the slow queries we are looking for.
 * <p>
 * Output: results/&lt;stage&gt;.csv (every run plus the median), then results/results.md is regenerated
 * from all stages (BenchReport).
 * <p>
 * Run: ./mvnw -q compile exec:java -Dexec.mainClass=kz.insar.blogplatform.bench.Bench -Dbench.stage=S0 -Dbench.posts=1000000
 */
public class Bench {

    static final String URL = System.getProperty("bench.url", "http://localhost:8080");
    static final String STAGE = System.getProperty("bench.stage", "S?");
    static final String DESCRIPTION = System.getProperty("bench.description", "");
    static final long POSTS = Long.parseLong(System.getProperty("bench.posts", "1000000"));
    static final int CLIENTS = Integer.parseInt(System.getProperty("bench.clients", "16"));
    static final int RUNS = Integer.parseInt(System.getProperty("bench.runs", "3"));
    static final int APP_WARMUP_SECONDS = Integer.parseInt(System.getProperty("bench.appWarmup", "30"));
    static final int WARMUP_SECONDS = Integer.parseInt(System.getProperty("bench.warmup", "5"));
    static final int MEASURE_SECONDS = Integer.parseInt(System.getProperty("bench.duration", "20"));
    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final int PAGE_SIZE = 20;
    static final Path RESULTS_DIR = Path.of("results");
    /**
     * SIS #4: which posts are read and written. uniform (SIS #3): every post equally often, a cache hardly ever hits.
     * skewed: popular posts more often, the same random()^3 skew db/load.sql gives the comments, like on a real blog.
     */
    static final String DISTRIBUTION = System.getProperty("bench.distribution", "uniform");
    /**
     * SIS #3 talks h2c to the app directly; through the ingress of SIS #4 the connection is HTTP/1.1.
     */
    static final boolean REQUIRE_HTTP2 = Boolean.parseBoolean(System.getProperty("bench.requireHttp2", "true"));

    /**
     * One scenario per operation, so every stage can be explained per query; "mixed" is the SIS #1 workload
     * (~95% reads, ~5% writes) that tells whether the service as a whole meets p99 < 120 ms.
     */
    enum Scenario { getPost, listPosts, listComments, likePost, createComment, mixed }

    record Measurement(Scenario scenario, long requests, long errors, double rps,
                       double p50, double p95, double p99, double max) {
    }

    /**
     * Paging state of one client: a "session" reads a random number of pages of the feed or of the comments
     * of one post by following next_cursor, then starts again from the first page.
     */
    static final class ClientState {
        String feedCursor;
        int feedPagesLeft;
        long commentsPostId;
        String commentsCursor;
        int commentsPagesLeft;
    }

    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .connectTimeout(TIMEOUT)
            .build();

    public static void main(String[] args) throws Exception {
        System.out.printf("stage %s (%s): %s, %d posts (%s), %d clients, %d runs x (%d s warm-up + %d s), timeout %d s%n",
                STAGE, DESCRIPTION, URL, POSTS, DISTRIBUTION, CLIENTS, RUNS, WARMUP_SECONDS, MEASURE_SECONDS,
                TIMEOUT.toSeconds());
        var bench = new Bench();
        bench.checkServer();
        if (APP_WARMUP_SECONDS > 0) {
            System.out.println("warm-up of the server: " + APP_WARMUP_SECONDS + " s of the mixed load, not measured");
            bench.load(bench.newClients(), Scenario.mixed, APP_WARMUP_SECONDS, new ArrayList<>(), new AtomicLong());
        }
        List<List<Measurement>> runs = new ArrayList<>();
        for (int run = 1; run <= RUNS; run++) {
            System.out.println("run " + run + " of " + RUNS);
            List<Measurement> measurements = new ArrayList<>();
            for (Scenario scenario : Scenario.values()) {
                var m = bench.measure(scenario);
                System.out.printf(Locale.ROOT, "  %-13s p50 %8.2f ms  p95 %8.2f ms  p99 %8.2f ms  %8.0f rps  %d errors%n",
                        scenario, m.p50(), m.p95(), m.p99(), m.rps(), m.errors());
                measurements.add(m);
            }
            runs.add(measurements);
        }
        Files.createDirectories(RESULTS_DIR);
        var csv = RESULTS_DIR.resolve(STAGE + ".csv");
        Files.writeString(csv, renderCsv(runs));
        System.out.println("written to " + csv.toAbsolutePath());
        BenchReport.write(RESULTS_DIR);
    }

    /**
     * Fails fast if the server is not up, has no data or did not upgrade the connection to HTTP/2.
     */
    void checkServer() throws Exception {
        var response = httpClient.send(HttpRequest.newBuilder(URI.create(URL + "/posts/" + POSTS)).GET().timeout(TIMEOUT).build(),
                HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("GET /posts/" + POSTS + " returned " + response.statusCode()
                    + ": is the data loaded and bench.posts right?");
        }
        if (REQUIRE_HTTP2 && response.version() != HttpClient.Version.HTTP_2) {
            throw new IllegalStateException("server answered with " + response.version() + ", expected HTTP_2");
        }
    }

    /**
     * Every client has its own paging state; all of them share one HTTP/2 connection, like in SIS #2.
     */
    record Client(BlogClient api, ClientState state) {
    }

    List<Client> newClients() {
        List<Client> clients = new ArrayList<>();
        for (int i = 0; i < CLIENTS; i++) {
            clients.add(new Client(new RestBlogClient(URL, httpClient, new RetryExecutor(1), TIMEOUT, TIMEOUT),
                    new ClientState()));
        }
        return clients;
    }

    Measurement measure(Scenario scenario) throws Exception {
        var clients = newClients();
        load(clients, scenario, WARMUP_SECONDS, new ArrayList<>(), new AtomicLong());

        List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
        var errors = new AtomicLong();
        long started = System.nanoTime();
        load(clients, scenario, MEASURE_SECONDS, latencies, errors);
        double seconds = (System.nanoTime() - started) / 1e9;

        long[] sorted = latencies.stream().mapToLong(Long::longValue).sorted().toArray();
        if (sorted.length == 0) {
            return new Measurement(scenario, 0, errors.get(), 0, 0, 0, 0, 0);
        }
        return new Measurement(scenario, sorted.length, errors.get(), sorted.length / seconds,
                millis(percentile(sorted, 0.50)), millis(percentile(sorted, 0.95)),
                millis(percentile(sorted, 0.99)), millis(sorted[sorted.length - 1]));
    }

    /**
     * Every client sends requests until the end of the phase; a request that is still running then finishes
     * and is counted (its latency is real).
     */
    private void load(List<Client> clients, Scenario scenario, int seconds,
                      List<Long> latencies, AtomicLong errors) throws InterruptedException {
        ExecutorService executor = Executors.newFixedThreadPool(clients.size());
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(clients.size());
        long[] end = new long[1];
        for (var client : clients) {
            executor.execute(() -> {
                try {
                    start.await();
                    List<Long> own = new ArrayList<>();
                    while (System.nanoTime() < end[0]) {
                        long t0 = System.nanoTime();
                        try {
                            call(client.api(), client.state(), scenario);
                        } catch (BlogClientException e) {
                            errors.incrementAndGet();
                        }
                        own.add(System.nanoTime() - t0);
                    }
                    latencies.addAll(own);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        end[0] = System.nanoTime() + seconds * 1_000_000_000L;
        start.countDown();
        done.await();
        executor.shutdown();
    }

    private void call(BlogClient client, ClientState state, Scenario scenario) {
        var operation = scenario == Scenario.mixed ? pickMixed() : scenario;
        var random = ThreadLocalRandom.current();
        switch (operation) {
            case getPost -> client.getPost(targetPost());
            case listPosts -> {
                if (state.feedPagesLeft == 0) {
                    state.feedCursor = null;
                    state.feedPagesLeft = 1 + random.nextInt(10);
                }
                var page = client.listPosts(state.feedCursor, PAGE_SIZE);
                state.feedCursor = page.getNextCursor();
                state.feedPagesLeft = state.feedCursor == null ? 0 : state.feedPagesLeft - 1;
            }
            case listComments -> {
                if (state.commentsPagesLeft == 0) {
                    state.commentsPostId = popularPost();
                    state.commentsCursor = null;
                    state.commentsPagesLeft = 1 + random.nextInt(5);
                }
                var page = client.listComments(state.commentsPostId, state.commentsCursor, PAGE_SIZE);
                state.commentsCursor = page.getNextCursor();
                state.commentsPagesLeft = state.commentsCursor == null ? 0 : state.commentsPagesLeft - 1;
            }
            // a new user almost every time: a new like is an INSERT + UPDATE, a repeated one only the INSERT attempt
            case likePost -> client.likePost("bench-" + random.nextInt(1_000_000), targetPost());
            case createComment -> client.createComment("bench-" + random.nextInt(1_000_000),
                    UUID.randomUUID().toString(), targetPost(), "Benchmark comment: thanks for the post!");
            case mixed -> throw new IllegalStateException();
        }
    }

    /**
     * 40% getPost, 30% listPosts, 25% listComments, 3% likePost, 2% createComment.
     */
    private static Scenario pickMixed() {
        int r = ThreadLocalRandom.current().nextInt(100);
        if (r < 40) {
            return Scenario.getPost;
        }
        if (r < 70) {
            return Scenario.listPosts;
        }
        if (r < 95) {
            return Scenario.listComments;
        }
        return r < 98 ? Scenario.likePost : Scenario.createComment;
    }

    /**
     * The post of getPost / likePost / createComment, by {@link #DISTRIBUTION}.
     */
    private static long targetPost() {
        return DISTRIBUTION.equals("skewed") ? popularPost() : uniformPost();
    }

    /**
     * Ids of db/load.sql are 1..posts.
     */
    private static long uniformPost() {
        return 1 + ThreadLocalRandom.current().nextLong(POSTS);
    }

    /**
     * Same skew as the comments in db/load.sql: people read the comments of popular posts more often.
     */
    static long popularPost() {
        double r = ThreadLocalRandom.current().nextDouble();
        return 1 + (long) Math.floor(POSTS * r * r * r);
    }

    private static long percentile(long[] sorted, double q) {
        int index = (int) Math.ceil(q * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
    }

    private static double millis(long nanos) {
        return nanos / 1e6;
    }

    /**
     * Each metric is the median of its values over the runs.
     */
    static List<Measurement> median(List<List<Measurement>> runs) {
        List<Measurement> result = new ArrayList<>();
        for (int i = 0; i < runs.get(0).size(); i++) {
            int index = i;
            var same = runs.stream().map(run -> run.get(index)).toList();
            result.add(new Measurement(same.get(0).scenario(),
                    (long) median(same, Measurement::requests), (long) median(same, Measurement::errors),
                    median(same, Measurement::rps), median(same, Measurement::p50), median(same, Measurement::p95),
                    median(same, Measurement::p99), median(same, Measurement::max)));
        }
        return result;
    }

    private static double median(List<Measurement> values, ToDoubleFunction<Measurement> metric) {
        double[] sorted = values.stream().mapToDouble(metric).sorted().toArray();
        return sorted[sorted.length / 2];
    }

    static final String CSV_HEADER = "stage,description,run,scenario,clients,requests,errors,rps,p50_ms,p95_ms,p99_ms,max_ms,"
            + "posts,warmup_s,duration_s,app_warmup_s";

    private static String renderCsv(List<List<Measurement>> runs) throws IOException {
        var sb = new StringBuilder(CSV_HEADER).append('\n');
        for (int run = 0; run < runs.size(); run++) {
            appendRows(sb, String.valueOf(run + 1), runs.get(run));
        }
        appendRows(sb, "median", median(runs));
        return sb.toString();
    }

    private static void appendRows(StringBuilder sb, String run, List<Measurement> measurements) {
        for (var m : measurements) {
            sb.append(String.format(Locale.ROOT, "%s,%s,%s,%s,%d,%d,%d,%.1f,%.3f,%.3f,%.3f,%.3f,%d,%d,%d,%d%n",
                    STAGE, DESCRIPTION.replace(',', ';'), run, m.scenario(), CLIENTS, m.requests(), m.errors(), m.rps(),
                    m.p50(), m.p95(), m.p99(), m.max(), POSTS, WARMUP_SECONDS, MEASURE_SECONDS, APP_WARMUP_SECONDS));
        }
    }
}
