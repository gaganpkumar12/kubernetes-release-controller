package io.releasecontroller.control;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static io.releasecontroller.control.PolicyEvaluator.*;
import static org.assertj.core.api.Assertions.assertThat;

class ReleaseSignalsTest {
    @Test void labelsStayBoundedAndOlderEvidenceCannotReplaceNewerResults() {
        var registry = new SimpleMeterRegistry();
        var signals = new ReleaseSignals(registry);
        for (int n : List.of(1, 3, 2, 4)) {
            Instant end = Instant.ofEpochSecond(30L * n);
            var window = new WindowEvidence(end.minusSeconds(30), end, end, 5, true, true, null, null,
                    new Business(130, n, 0, n == 4 ? 1 : 0), new Business(130, 130, 0), "test");
            signals.record("lab", "orders", "kind", new Decision(Status.FAIL, List.of(), end, 0, Map.of(), false), window);
        }
        assertThat(registry.get("release.probe.window.completed").tag("cohort", "canary").gauge().value()).isEqualTo(3);
        assertThat(registry.get("release.probe.window.completed").tag("cohort", "stable").gauge().value()).isEqualTo(130);
        assertThat(registry.get("release.probe.window.end.seconds").tag("cohort", "canary").gauge().value()).isEqualTo(90);
        assertThat(registry.getMeters()).hasSize(7);
    }
}
