package kz.insar.blogplatform.bench;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;

/**
 * Load test of SIS #4: an <b>open model</b> with a rising arrival rate, for the autoscaling and the bottleneck
 * analysis. Unlike {@link Bench} (closed model: N clients, each waits for its answer) requests are sent on a schedule,
 * {@code rate} per second, whether the previous ones have answered or not, like independent users do. Two
 * consequences matter here:
 * <ul>
 *     <li>the offered load grows step by step (ramp.steps), so the HPA has CPU load to react to, and the step at
 *     which latency breaks shows the capacity;</li>
 *     <li>latency is measured from the <b>planned</b> send time, not the actual one: if the generator or the server
 *     falls behind, the waiting is counted (no coordinated omission, which would hide exactly the overload we look
 *     for).</li>
 * </ul>
 * Every request runs in its own virtual thread; at most {@code ramp.maxInFlight} at once, the rest is counted as
 * "dropped" (the generator itself is the limit then, not the server).
 * <p>
 * Output, one row per {@code ramp.window} seconds: results/&lt;stage&gt;_ramp.csv (epoch time, target and achieved
 * rate, p50/p95/p99, statuses). scripts/k8s-stage.sh records the number of pods per second next to it.
 * <p>
 * Run: ./mvnw -q compile exec:java -Dexec.mainClass=kz.insar.blogplatform.bench.LoadRamp -Dramp.stage=K0
 */
public class LoadRamp {

    static final String URL = System.getProperty("ramp.url", "http://localhost:8080");
    static final String STAGE = System.getProperty("ramp.stage", "K?");
    static final long POSTS = Long.parseLong(System.getProperty("ramp.posts", "1000000"));
    static final int[] STEPS = Arrays.stream(System.getProperty("ramp.steps", "250,500,1000,1500,2000,3000,4000")
            .split(",")).mapToInt(v -> Integer.parseInt(v.trim())).toArray();
    static final int STEP_SECONDS = Integer.parseInt(System.getProperty("ramp.stepSeconds", "60"));
    static final int WINDOW_SECONDS = Integer.parseInt(System.getProperty("ramp.window", "5"));
    static final int MAX_IN_FLIGHT = Integer.parseInt(System.getProperty("ramp.maxInFlight", "4000"));
    static final Duration TIMEOUT = Duration.ofSeconds(Long.parseLong(System.getProperty("ramp.timeoutSeconds", "10")));
    static final boolean HTTP2 = System.getProperty("ramp.http", "1.1").equals("2");
    static final Path RESULTS_DIR = Path.of(System.getProperty("ramp.dir", "results/sis4"));

    enum Status { ok, rate_limited, unavailable, server_error, client_error, timeout, io_error, dropped }

    /**
     * Statistics of one window. Latencies in microseconds; a window has at most a few tens of thousands.
     */
    static final class Window {
        final List<Long> latencies = Collections.synchronizedList(new ArrayList<>());
        final AtomicLongArray statuses = new AtomicLongArray(Status.values().length);
        volatile int targetRate;
    }

    private final HttpClient http = HttpClient.newBuilder()
            .version(HTTP2 ? HttpClient.Version.HTTP_2 : HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();

    private final JsonMapper json = JsonMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final Map<Integer, Window> windows = new ConcurrentHashMap<>();

    private final AtomicInteger inFlight = new AtomicInteger();

    /**
     * Cursors seen in recent answers: a request for a deeper page takes one of them (an open model has no
     * per-user session to remember its position in).
     */
    private final AtomicReferenceArray<String> feedCursors = new AtomicReferenceArray<>(256);
    private final AtomicReferenceArray<String> commentCursors = new AtomicReferenceArray<>(256);

    private long startNanos;
    private long startEpochMillis;

    public static void main(String[] args) throws Exception {
        System.out.printf("ramp %s: %s, steps %s req/s x %d s, window %d s, HTTP/%s, max in flight %d%n", STAGE, URL,
                Arrays.toString(STEPS), STEP_SECONDS, WINDOW_SECONDS, HTTP2 ? "2" : "1.1", MAX_IN_FLIGHT);
        new LoadRamp().run();
    }

    void run() throws Exception {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            startNanos = System.nanoTime();
            startEpochMillis = System.currentTimeMillis();
            long planned = startNanos;
            for (int rate : STEPS) {
                long interval = 1_000_000_000L / rate;
                long stepEnd = planned + STEP_SECONDS * 1_000_000_000L;
                while (planned < stepEnd) {
                    long wait = planned - System.nanoTime();
                    if (wait > 0) {
                        LockSupport.parkNanos(wait);
                    }
                    var window = window(planned);
                    window.targetRate = rate;
                    long sendAt = planned;
                    if (inFlight.get() >= MAX_IN_FLIGHT) {
                        window.statuses.incrementAndGet(Status.dropped.ordinal());
                    } else {
                        inFlight.incrementAndGet();
                        executor.execute(() -> {
                            try {
                                request(sendAt);
                            } finally {
                                inFlight.decrementAndGet();
                            }
                        });
                    }
                    planned += interval;
                }
                printStep(rate);
            }
            executor.shutdown();
            executor.awaitTermination(TIMEOUT.toSeconds() + 5, TimeUnit.SECONDS);
        }
        writeCsv();
    }

    private Window window(long plannedNanos) {
        int index = (int) ((plannedNanos - startNanos) / (WINDOW_SECONDS * 1_000_000_000L));
        return windows.computeIfAbsent(index, i -> new Window());
    }

    /**
     * The mixed workload of SIS #1/#3: 40% getPost, 30% listPosts, 25% listComments, 3% likePost, 2% createComment;
     * posts chosen with the skew of the popular posts.
     */
    private void request(long plannedNanos) {
        var random = ThreadLocalRandom.current();
        int r = random.nextInt(100);
        HttpRequest request;
        int kind;
        if (r < 40) {
            kind = 0;
            request = get("/posts/" + popularPost());
        } else if (r < 70) {
            kind = 1;
            var cursor = random.nextInt(10) < 4 ? null : feedCursors.get(random.nextInt(feedCursors.length()));
            request = get("/posts?limit=20" + (cursor == null ? "" : "&cursor=" + encode(cursor)));
        } else if (r < 95) {
            kind = 2;
            var saved = random.nextInt(10) < 6 ? null : commentCursors.get(random.nextInt(commentCursors.length()));
            if (saved == null) {
                request = get("/posts/" + popularPost() + "/comments?limit=20");
            } else {
                int split = saved.indexOf(' ');
                request = get("/posts/" + saved.substring(0, split) + "/comments?limit=20&cursor="
                        + encode(saved.substring(split + 1)));
            }
        } else if (r < 98) {
            kind = 3;
            request = builder("/posts/" + popularPost() + "/like")
                    .header("X-User-Id", "ramp-" + random.nextInt(10_000_000))
                    .PUT(HttpRequest.BodyPublishers.noBody()).build();
        } else {
            kind = 4;
            request = builder("/posts/" + popularPost() + "/comments")
                    .header("X-User-Id", "ramp-" + random.nextInt(1_000_000))
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"text\":\"Load test comment\"}")).build();
        }
        Status status;
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            status = classify(response.statusCode());
            if (status == Status.ok && (kind == 1 || kind == 2)) {
                rememberCursor(kind, request.uri(), response.body());
            }
        } catch (HttpTimeoutException e) {
            status = Status.timeout;
        } catch (Exception e) {
            status = Status.io_error;
        }
        var window = window(plannedNanos);
        window.statuses.incrementAndGet(status.ordinal());
        if (status == Status.ok) {
            window.latencies.add((System.nanoTime() - plannedNanos) / 1000);
        }
    }

    private void rememberCursor(int kind, URI uri, String body) {
        JsonNode next = json.readTree(body).get("next_cursor");
        if (next == null || next.isNull()) {
            return;
        }
        int slot = ThreadLocalRandom.current().nextInt(256);
        if (kind == 1) {
            feedCursors.set(slot, next.asString());
        } else {
            var path = uri.getPath();                       // /posts/{id}/comments
            var postId = path.substring("/posts/".length(), path.lastIndexOf('/'));
            commentCursors.set(slot, postId + " " + next.asString());
        }
    }

    private static Status classify(int code) {
        if (code >= 200 && code < 300) {
            return Status.ok;
        }
        if (code == 429) {
            return Status.rate_limited;
        }
        if (code == 503) {
            return Status.unavailable;
        }
        return code >= 500 ? Status.server_error : Status.client_error;
    }

    private HttpRequest get(String path) {
        return builder(path).GET().build();
    }

    private HttpRequest.Builder builder(String path) {
        return HttpRequest.newBuilder(URI.create(URL + path)).timeout(TIMEOUT);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    static long popularPost() {
        double r = ThreadLocalRandom.current().nextDouble();
        return 1 + (long) Math.floor(POSTS * r * r * r);
    }

    private void printStep(int rate) {
        long now = System.nanoTime();
        var last = windows.get((int) ((now - startNanos) / (WINDOW_SECONDS * 1_000_000_000L)) - 1);
        if (last == null) {
            return;
        }
        var stats = stats(last);
        System.out.printf(Locale.ROOT, "  step %5d req/s: last window ok %6.0f/s p95 %8.1f ms p99 %8.1f ms, in flight %d%n",
                rate, stats[0], stats[2], stats[3], inFlight.get());
    }

    /**
     * ok/s, p50, p95, p99, max in ms.
     */
    private static double[] stats(Window window) {
        long[] sorted;
        synchronized (window.latencies) {
            sorted = window.latencies.stream().mapToLong(Long::longValue).sorted().toArray();
        }
        if (sorted.length == 0) {
            return new double[]{0, 0, 0, 0, 0};
        }
        return new double[]{(double) sorted.length / WINDOW_SECONDS, percentile(sorted, 0.50) / 1000.0,
                percentile(sorted, 0.95) / 1000.0, percentile(sorted, 0.99) / 1000.0,
                sorted[sorted.length - 1] / 1000.0};
    }

    private static long percentile(long[] sorted, double q) {
        int index = (int) Math.ceil(q * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, index))];
    }

    private void writeCsv() throws Exception {
        var sb = new StringBuilder("stage,epoch_s,t_s,target_rps,ok_rps,p50_ms,p95_ms,p99_ms,max_ms");
        for (var status : Status.values()) {
            sb.append(',').append(status);
        }
        sb.append('\n');
        var indexes = new TreeSet<>(windows.keySet());
        for (int index : indexes) {
            var window = windows.get(index);
            var stats = stats(window);
            long t = (long) index * WINDOW_SECONDS;
            sb.append(String.format(Locale.ROOT, "%s,%d,%d,%d,%.1f,%.2f,%.2f,%.2f,%.2f", STAGE,
                    startEpochMillis / 1000 + t, t, window.targetRate, stats[0], stats[1], stats[2], stats[3], stats[4]));
            for (int i = 0; i < Status.values().length; i++) {
                sb.append(',').append(window.statuses.get(i));
            }
            sb.append('\n');
        }
        Files.createDirectories(RESULTS_DIR);
        var file = RESULTS_DIR.resolve(STAGE + "_ramp.csv");
        Files.writeString(file, sb.toString());
        System.out.println("written to " + file.toAbsolutePath());
    }
}
