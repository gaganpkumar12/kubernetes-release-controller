package io.releasecontroller.control;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static io.releasecontroller.control.PolicyEvaluator.Http;

@Component
class PrometheusEvidence {
    private final JsonHttp http;
    private final ControlConfig config;

    PrometheusEvidence(JsonHttp http, ControlConfig config) {
        this.http = http;
        this.config = config;
    }

    Optional<Http> sample(String revision, Instant windowEnd) {
        var latestAge = query(freshness(revision), windowEnd);
        double age = latestAge.filter(series -> !series.isEmpty())
                .map(series -> series.get(0).path("value").path(1).asDouble(Double.NaN)).orElse(Double.NaN);
        if (!Double.isFinite(age) || age < 0 || age > 12) {
            return Optional.empty();
        }
        return query(histogram(revision), windowEnd).flatMap(PrometheusEvidence::summarize)
                .map(value -> new Http(value.attempts(), value.serverErrors(), value.p95Millis(),
                        value.histogram(), age));
    }

    private Optional<JsonNode> query(String expression, Instant at) {
        URI uri = config.prometheus.resolve("/api/v1/query?query=" + JsonHttp.encode(expression)
                + "&time=" + JsonHttp.encode(at.toString()));
        return http.send(http.request(uri).GET().build()).success()
                .filter(body -> "success".equals(body.path("status").asText()))
                .map(body -> body.path("data").path("result")).filter(JsonNode::isArray);
    }

    static Optional<Http> summarize(JsonNode series) {
        var grouped = new java.util.HashMap<String, TreeMap<Double, Double>>();
        for (JsonNode group : series) {
            String upper = group.path("metric").path("le").asText();
            String status = group.path("metric").path("status").asText();
            double count = group.path("value").path(1).asDouble(Double.NaN);
            if (!Double.isFinite(count) || count < 0 || !status.matches("[1-5][0-9]{2}")) {
                return Optional.empty();
            }
            double boundary;
            try {
                boundary = "+Inf".equals(upper) ? Double.POSITIVE_INFINITY : Double.parseDouble(upper);
            } catch (NumberFormatException ex) {
                return Optional.empty();
            }
            if (Double.isNaN(boundary) || boundary <= 0) {
                return Optional.empty();
            }
            if (grouped.computeIfAbsent(status, ignored -> new TreeMap<>()).putIfAbsent(boundary, count) != null) {
                return Optional.empty();
            }
        }
        var buckets = new TreeMap<Double, Double>();
        var expected = grouped.values().stream().findFirst().map(Map::keySet).orElse(java.util.Set.of());
        double errors = 0;
        for (var group : grouped.entrySet()) {
            var distribution = group.getValue();
            if (!distribution.keySet().equals(expected) || !distribution.containsKey(Double.POSITIVE_INFINITY)) {
                return Optional.empty();
            }
            double previous = 0;
            for (var bucket : distribution.entrySet()) {
                if (bucket.getValue() + 1e-8 < previous) {
                    return Optional.empty();
                }
                previous = bucket.getValue();
                buckets.merge(bucket.getKey(), bucket.getValue(), Double::sum);
            }
            if (group.getKey().startsWith("5")) {
                errors += distribution.lastEntry().getValue();
            }
        }
        double total = buckets.getOrDefault(Double.POSITIVE_INFINITY, 0.0);
        if (total <= 0 || buckets.size() < 2) {
            return Optional.empty();
        }
        double priorCount = 0;
        double priorBound = 0;
        var evidence = new LinkedHashMap<String, Double>();
        double quantile = Double.NaN;
        for (var bucket : buckets.entrySet()) {
            double bound = bucket.getKey();
            double count = bucket.getValue();
            if (count + 1e-8 < priorCount) {
                return Optional.empty();
            }
            evidence.put(Double.isFinite(bound) ? Double.toString(bound) : "+Inf", count);
            if (Double.isNaN(quantile) && count >= total * .95 && count > priorCount && Double.isFinite(bound)) {
                quantile = priorBound + (bound - priorBound) * (total * .95 - priorCount) / (count - priorCount);
            }
            priorCount = count;
            priorBound = Double.isFinite(bound) ? bound : priorBound;
        }
        // An overflow can never satisfy the latency gate. Preserve it as > largest finite bound.
        if (Double.isNaN(quantile)) {
            quantile = priorBound + 1;
        }
        return Optional.of(new Http(Math.round(total), Math.round(errors), quantile * 1000, Map.copyOf(evidence)));
    }

    String checksum(String canary, String stable, boolean storedBaseline) {
        String queries = histogram(canary) + "\n" + freshness(canary) + "\n" + histogram(stable) + "\n"
                + freshness(stable) + "\nstoredBaseline=" + storedBaseline;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(queries.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String histogram(String revision) {
        return "sum by (le,status) (increase(orders_http_request_duration_seconds_bucket" + selector(revision) + "[30s]))";
    }

    private String freshness(String revision) {
        return "max(time() - timestamp(orders_http_request_duration_seconds_count" + selector(revision) + "))";
    }

    private String selector(String revision) {
        return "{cell=\"" + config.cell + "\",revision=\"" + revision + "\",route=\"orders\"}";
    }
}
