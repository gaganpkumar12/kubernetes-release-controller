package io.releasecontroller.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.releasecontroller.control.PolicyEvaluator.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Read-only comparison. The stricter rule is never installed on the controller. */
class PolicyReplayTest {
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final PolicyEvaluator policy = new PolicyEvaluator();

    private boolean veto(Decision actual, WindowEvidence window) {
        Business b = window == null ? null : window.canaryBusiness();
        return actual.status() != Status.FAIL && actual.passStreak() > 0
                && b != null && b.wrongRevision() > 0;
    }

    private Status replay(Path file) throws Exception {
        Decision previous = null;
        Instant unavailable = null;
        int weight = -1, count = 0, inferred = 0;
        boolean diverged = false;
        for (JsonNode event : json.readTree(file.toFile())) {
            JsonNode d = event.path("details");
            if (!d.hasNonNull("decision")) continue;
            if (weight != d.path("stage").asInt()) {
                weight = d.path("stage").asInt();
                previous = null;
                unavailable = null;
            }
            WindowEvidence w = d.path("evidence").hasNonNull("start")
                    ? json.treeToValue(d.get("evidence"), WindowEvidence.class) : null;
            StageContext context;
            if (d.hasNonNull("context")) {
                context = json.treeToValue(d.get("context"), StageContext.class);
            } else {
                // Historical exports lack the exact verification clock. Replay ready windows only.
                inferred++;
                Instant now = Instant.parse(event.has("occurredAt") ? event.get("occurredAt").asText()
                        : event.path("occurred_at").asText());
                context = new StageContext(weight, w == null ? now : w.start(), unavailable, now,
                        "benchmark-v1".equals(d.path("policyVersion").asText()), previous);
            }
            Decision decision = policy.evaluate(context, w);
            assertThat(decision).as("%s, decision %d", file, ++count)
                    .isEqualTo(json.treeToValue(d.get("decision"), Decision.class));
            if (!diverged && veto(decision, w)) {
                diverged = true;
                System.out.printf("First identity veto at %s: %s -> FAIL, input=%s%n",
                        w.end(), decision.status(), d.get("evidence"));
            }
            previous = decision;
            unavailable = decision.unavailable() ? (unavailable == null ? context.now() : unavailable) : null;
        }
        assertThat(count).as("policy events in %s", file).isPositive();
        System.out.printf("%s: %d matched, %d with inferred context, identity veto=%s%n",
                file.getFileName(), count, inferred, diverged);
        return previous.status();
    }

    @Test void savedDecisions() throws Exception {
        String file = System.getProperty("replayAudit");
        if (file != null) {
            replay(Path.of(file));
            return;
        }
        Path root = Path.of("../evidence");
        assertThat(replay(root.resolve("local/kind/fault/post-fault-audit.json"))).isEqualTo(Status.FAIL);
        for (String attempt : List.of("kind", "k3s", "vm-database")) {
            assertThat(replay(root.resolve("local/kind/healthy-standard/" + attempt + "-attempt/held-audit.json")))
                    .isEqualTo(Status.WAIT);
        }
        assertThat(replay(root.resolve("diagnostics/kind/audit.json"))).isEqualTo(Status.WAIT);
        assertThat(replay(root.resolve("diagnostics/identity-fixture.json"))).isEqualTo(Status.PASS);
    }

    @Test void latenessAndIdentityHaveDifferentCounterfactuals() {
        for (int wrong : List.of(0, 1, 2)) {
            Decision previous = null;
            Instant start = Instant.parse("2026-01-01T00:00:00Z");
            for (int i = 0; i < 3; i++) {
                Instant end = start.plusSeconds((i + 1) * 30L);
                WindowEvidence w = new WindowEvidence(end.minusSeconds(30), end, end, 5, true, true,
                        new Http(10000, 0, 160, Map.of()), new Http(620, 1, 180, Map.of()),
                        new Business(100, wrong == 2 ? 98 : 99, wrong), new Business(150, 150, 0), "fixture");
                previous = policy.evaluate(new StageContext(5, start, null, end, false, previous), w);
                assertThat(veto(previous, w)).isEqualTo(wrong == 1);
                if (wrong == 2 && i == 1) {
                    assertThat(previous.status()).isEqualTo(Status.FAIL);
                    break;
                }
                assertThat(previous.status()).isEqualTo(i == 2 ? Status.PASS : Status.WAIT);
            }
        }
    }
}
