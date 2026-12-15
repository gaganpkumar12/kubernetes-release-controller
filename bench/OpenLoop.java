import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

class OpenLoop {
    record Target(String cell, URI url, LongAdder acknowledged, LongAdder posted) {}
    record Config(List<Target> targets, int rate, int seconds, int maxInflight, int workers, Path output, Path stopFile, Instant startAt) {}

    public static void main(String[] arguments) throws Exception {
        Config config = parse(arguments);
        List<Target> targets = config.targets();
        String run = "bench-" + UUID.randomUUID() + "-";
        var codes = new ConcurrentSkipListMap<Integer, LongAdder>();
        var histogram = new LongAdder[10002];
        for (int i = 0; i < histogram.length; i++) histogram[i] = new LongAdder();
        var dropped = new LongAdder();
        var inflight = new Semaphore(config.maxInflight());
        var clients = new ArrayList<HttpClient>();
        for (int i = 0; i < config.workers(); i++) {
            clients.add(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                    .version(HttpClient.Version.HTTP_1_1).build());
        }
        Instant start = config.startAt() == null ? Instant.now() : config.startAt();
        long wait = Duration.between(Instant.now(), start).toNanos();
        if (config.startAt() != null && wait < 0) {
            throw new IllegalArgumentException("The scheduled start already passed. Allow time for the JVM to start.");
        }
        long first = System.nanoTime() + Math.max(0, wait);
        long planned = (long) config.rate() * config.seconds();
        long offered = planned;
        int seconds = config.seconds();
        if (config.stopFile() != null && Files.exists(config.stopFile())) {
            throw new IllegalArgumentException("The stop file already exists");
        }
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (long seq = 0; seq < planned; seq++) {
                if (seq > 0 && seq % config.rate() == 0 && config.stopFile() != null && Files.exists(config.stopFile())) {
                    offered = seq;
                    seconds = (int) (seq / config.rate());
                    break;
                }
                long due = first + seq / config.rate() * 1_000_000_000
                        + seq % config.rate() * 1_000_000_000 / config.rate();
                while (System.nanoTime() < due) {
                    LockSupport.parkNanos(due - System.nanoTime());
                }
                if (System.nanoTime() - due > 100_000_000 || !inflight.tryAcquire()) {
                    dropped.increment();
                    continue;
                }
                long orderSequence = seq;
                String key = run + seq;
                int targetIndex = Math.floorMod(key.hashCode(), targets.size());
                Target target = targets.get(targetIndex);
                String id = run + target.cell() + ":" + seq;
                HttpClient client = clients.get((int) (seq % clients.size()));
                executor.submit(() -> {
                    try {
                        target.posted().increment();
                        int status = send(client, target.url(), id, orderSequence);
                        codes.computeIfAbsent(status, ignored -> new LongAdder()).increment();
                        if (status == 200) target.acknowledged().increment();
                        long milliseconds = (System.nanoTime() - due) / 1_000_000;
                        histogram[(int) Math.min(histogram.length - 1, milliseconds)].increment();
                    } finally {
                        inflight.release();
                    }
                });
            }
        }
        long observed = codes.values().stream().mapToLong(LongAdder::sum).sum();
        int p95 = percentile(histogram, observed * .95);
        var statusJson = new ArrayList<String>();
        codes.forEach((key, value) -> statusJson.add("\"" + key + "\":" + value.sum()));
        var cellJson = targets.stream().map(target -> String.format(Locale.ROOT,
                "{\"cell\":\"%s\",\"posted\":%d,\"acknowledged\":%d}", target.cell(),
                target.posted().sum(), target.acknowledged().sum())).toList();
        String result = """
                {"version":2,"prefix":"%s","start":"%s","end":"%s","rate":%d,"seconds":%d,"offered":%d,
                "dropped_before_dispatch":%d,"p95_client_millis":%d,"http_codes":{%s},"cells":[%s]}
                """.formatted(run, start, start.plusSeconds(seconds), config.rate(), seconds,
                offered, dropped.sum(), p95, String.join(",", statusJson), String.join(",", cellJson));
        if (config.output() != null) {
            Path parent = config.output().toAbsolutePath().getParent();
            Files.createDirectories(parent);
            Files.writeString(config.output(), result);
        }
        System.out.print(result);
    }

    private static int percentile(LongAdder[] histogram, double needed) {
        if (needed == 0) return -1;
        long seen = 0;
        for (int i = 0; i < histogram.length; i++) {
            seen += histogram[i].sum();
            if (seen >= needed) return i;
        }
        return histogram.length - 1;
    }

    private static int send(HttpClient client, URI target, String id, long sequence) {
        String body = "{\"order_id\":\"" + id + "\",\"contract_version\":" + (sequence % 10 == 0 ? 1 : 2)
                + ",\"items\":[{\"sku\":\"bench-" + (sequence % 100) + "\",\"quantity\":" + (1 + sequence % 4)
                + "}]" + (sequence % 10 == 0 ? "" : ",\"shipping_method\":\"STANDARD\"") + "}";
        try {
            var request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (IOException ex) {
            return 0;
        }
    }

    private static Config parse(String[] arguments) {
        var targets = new ArrayList<Target>();
        int rate = 100;
        int seconds = 30;
        int inflight = 500;
        int workers = 4;
        Path output = null;
        Path stopFile = null;
        Instant startAt = null;
        if (arguments.length % 2 != 0) throw new IllegalArgumentException("Options require values");
        for (int i = 0; i < arguments.length; i += 2) {
            String value = arguments[i + 1];
            switch (arguments[i]) {
                case "--target" -> {
                    int eq = value.indexOf('=');
                    boolean named = eq >= 0 && eq < value.indexOf("://");
                    String cell = named ? value.substring(0, eq) : "cell-" + (targets.size() + 1);
                    URI url = URI.create(named ? value.substring(eq + 1) : value);
                    if (!cell.matches("[a-z0-9-]{1,63}") || url.getHost() == null
                            || !List.of("http", "https").contains(url.getScheme())
                            || url.getUserInfo() != null || url.getQuery() != null
                            || targets.stream().anyMatch(target -> target.cell().equals(cell))) {
                        throw new IllegalArgumentException("Give each target a unique cell and an HTTP(S) address");
                    }
                    targets.add(new Target(cell, url.resolve("/orders"), new LongAdder(), new LongAdder()));
                }
                case "--rate" -> rate = Integer.parseInt(value);
                case "--seconds" -> seconds = Integer.parseInt(value);
                case "--max-inflight" -> inflight = Integer.parseInt(value);
                case "--workers" -> workers = Integer.parseInt(value);
                case "--output" -> output = Path.of(value);
                case "--stop-file" -> stopFile = Path.of(value);
                case "--start-at" -> startAt = Instant.parse(value);
                default -> throw new IllegalArgumentException("Unknown option " + arguments[i]);
            }
        }
        if (targets.isEmpty() || rate < 1 || rate > 5_000_000 || seconds < 1 || inflight < 1 || workers < 1 || workers > 128) {
            throw new IllegalArgumentException("Usage: --target [cell=]URL [--rate 100 --seconds 30 --max-inflight 500 --workers 4]");
        }
        targets.sort(java.util.Comparator.comparing(Target::cell));
        return new Config(List.copyOf(targets), rate, seconds, inflight, workers, output, stopFile, startAt);
    }
}
