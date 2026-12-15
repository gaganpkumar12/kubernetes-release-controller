package io.releasecontroller.control;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static io.releasecontroller.control.PolicyEvaluator.*;
import static org.assertj.core.api.Assertions.assertThat;

class PolicyEvaluatorTest {
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private static final Http STABLE = new Http(10000, 0, 160, Map.of());
    private static final Http CANARY = new Http(620, 1, 180, Map.of());
    private final PolicyEvaluator evaluator = new PolicyEvaluator();

    private WindowEvidence evidence(int window, int completed, int attempted, Http candidate) {
        Instant end = START.plusSeconds(window * 30L);
        return new WindowEvidence(end.minusSeconds(30), end, end, 5, true, true,
                STABLE, candidate, new Business(attempted, completed, 0), new Business(150, 150, 0), "fixture");
    }

    private Decision evaluate(WindowEvidence window, Decision previous) {
        return evaluator.evaluate(new StageContext(5, START, START, window.end().plusSeconds(2), false, previous), window);
    }

    @Test void enoughHttpButBrokenCompletion_abortsAtFivePercent() {
        assertThat(evaluate(evidence(1, 8, 140, CANARY), null).reasons()).contains("BUSINESS_COMPLETION_BREACH");
    }

    @Test void severeBusinessFailureTakesPrecedenceOverMissingHttp() {
        assertThat(evaluate(evidence(1, 94, 100, null), null).status()).isEqualTo(Status.FAIL);
    }

    @Test void sparseSamplesCannotPromote() {
        assertThat(evaluate(evidence(1, 72, 72, CANARY), null).reasons()).contains("INSUFFICIENT_SAMPLES");
    }

    @Test void sustainedBusinessBreachFailsAndMissingResetsIt() {
        Decision first = evaluate(evidence(1, 97, 100, CANARY), null);
        assertThat(first.status()).isEqualTo(Status.WAIT);
        assertThat(evaluate(evidence(2, 97, 100, CANARY), first).status()).isEqualTo(Status.FAIL);
        Decision gap = evaluate(evidence(2, 72, 72, CANARY), first);
        assertThat(evaluate(evidence(3, 97, 100, CANARY), gap).status()).isEqualTo(Status.WAIT);
    }

    @Test void passRequiresThreeDistinctConsecutiveWindows() {
        Decision first = evaluate(evidence(1, 149, 150, CANARY), null);
        Decision second = evaluate(evidence(2, 149, 150, CANARY), first);
        assertThat(second.status()).isEqualTo(Status.WAIT);
        assertThat(evaluate(evidence(3, 149, 150, CANARY), second).status()).isEqualTo(Status.PASS);
        assertThat(evaluate(evidence(4, 149, 150, CANARY), second).passStreak()).isEqualTo(1);
    }

    @Test void missingTelemetryTimesOutAfterTenContinuousMinutes() {
        assertThat(evaluator.evaluate(new StageContext(5, START, START, START.plusSeconds(599), false, null), null)
                .status()).isEqualTo(Status.WAIT);
        assertThat(evaluator.evaluate(new StageContext(5, START, START, START.plusSeconds(600), false, null), null)
                .status()).isEqualTo(Status.FAIL);
    }

    @Test void staleOrPreVerificationMeasurementsCannotPromote() {
        WindowEvidence window = evidence(1, 150, 150, CANARY);
        assertThat(evaluator.evaluate(new StageContext(5, START.plusSeconds(1), START, START.plusSeconds(32), false, null), window)
                .reasons()).contains("TARGET_NOT_READY");
        assertThat(evaluator.evaluate(new StageContext(5, START, START, START.plusSeconds(65), false, null), window)
                .reasons()).contains("STALE_EVIDENCE");
    }

    @Test void benchmarkDwellKeepsEvaluatingSafety() {
        WindowEvidence window = evidence(3, 150, 150, CANARY);
        Decision second = evaluate(evidence(2, 149, 150, CANARY),
                evaluate(evidence(1, 149, 150, CANARY), null));
        StageContext context = new StageContext(5, START, START, window.end(), true, second);
        assertThat(evaluator.evaluate(context, window).status()).isEqualTo(Status.WAIT);
        assertThat(evaluator.evaluate(context, evidence(3, 8, 140, CANARY)).status()).isEqualTo(Status.FAIL);
    }
}
