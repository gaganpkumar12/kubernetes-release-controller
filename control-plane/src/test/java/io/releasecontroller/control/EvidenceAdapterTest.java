package io.releasecontroller.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class EvidenceAdapterTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void combinesHistogramCountsBeforeEstimatingPercentile() throws Exception {
        var input = json.readTree("""
                [
                  {"metric":{"le":"0.1","status":"200"},"value":[0,"400"]},
                  {"metric":{"le":"0.2","status":"200"},"value":[0,"595"]},
                  {"metric":{"le":"0.3","status":"200"},"value":[0,"619"]},
                  {"metric":{"le":"+Inf","status":"200"},"value":[0,"619"]},
                  {"metric":{"le":"0.1","status":"500"},"value":[0,"0"]},
                  {"metric":{"le":"0.2","status":"500"},"value":[0,"0"]},
                  {"metric":{"le":"0.3","status":"500"},"value":[0,"1"]},
                  {"metric":{"le":"+Inf","status":"500"},"value":[0,"1"]}
                ]
                """);
        var result = PrometheusEvidence.summarize(input).orElseThrow();
        assertThat(result.attempts()).isEqualTo(620);
        assertThat(result.serverErrors()).isEqualTo(1);
        assertThat(result.p95Millis()).isBetween(196.0, 198.0);
        assertThat(PrometheusEvidence.summarize(json.readTree("[]"))).isEmpty();
        ((com.fasterxml.jackson.databind.node.ArrayNode) input).remove(4);
        assertThat(PrometheusEvidence.summarize(input)).isEmpty();
    }

    @Test void staleWrongRevisionAndMissingOutcomesAreDistinct() throws Exception {
        Instant deadline = Instant.parse("2026-01-01T00:00:15Z");
        var observed = json.readTree("""
                {"status":"COMPLETED","acceptance_revision":"orders-canary","worker_revision":"worker-stable",
                 "completed_at":"2026-01-01T00:00:15Z"}
                """);
        var reply = new JsonHttp.Reply(200, observed);
        assertThat(ProbeRunner.classify(reply, "orders-canary", "worker-canary", deadline)).isEqualTo("WRONG_REVISION");
        assertThat(ProbeRunner.classify(reply, "orders-canary", "worker-stable", deadline.minusMillis(1))).isEqualTo("TIMED_OUT");
        assertThat(ProbeRunner.classify(reply, "orders-canary", "worker-stable", deadline)).isEqualTo("COMPLETED");
        assertThat(ProbeRunner.classify(new JsonHttp.Reply(404, null), "a", "b", deadline)).isEqualTo("TIMED_OUT");
        assertThat(ProbeRunner.classify(new JsonHttp.Reply(503, null), "a", "b", deadline)).isEqualTo("UNAVAILABLE");
        assertThat(ProbeRunner.classify(new JsonHttp.Reply(200, json.readTree("{\"status\":\"COMPLETED\"}")),
                "a", "b", deadline)).isEqualTo("UNAVAILABLE");
    }
}
