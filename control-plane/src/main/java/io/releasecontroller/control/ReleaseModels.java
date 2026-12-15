package io.releasecontroller.control;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.UUID;

import static io.releasecontroller.control.PolicyEvaluator.Decision;

final class ReleaseModels {
    private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";
    private static final String DIGEST = "sha256:[0-9a-f]{64}";
    private static final String SHA = "[0-9a-f]{40}";
    private ReleaseModels() {}

    record Intent(@NotNull UUID releaseId,
                  @NotBlank @Pattern(regexp = LABEL) String environment,
                  @NotBlank @Pattern(regexp = LABEL) String cellId,
                  @NotBlank @Pattern(regexp = "orders|fulfillment") String application,
                  @NotBlank @Pattern(regexp = DIGEST) String candidateDigest,
                  @NotBlank @Pattern(regexp = DIGEST) String previousDigest,
                  @NotBlank @Pattern(regexp = DIGEST) String rollbackDigest,
                  @NotBlank @Pattern(regexp = SHA) String gitopsSha,
                  @NotBlank @Pattern(regexp = SHA) String previousGitopsSha,
                  @Min(1) int schemaMin, @Min(1) @Max(10000) int schemaMax,
                  @NotBlank @Pattern(regexp = "standard-v1|benchmark-v1") String policyVersion,
                  @NotBlank @Size(max = 200) String correlationId) {}

    record Release(Intent intent, String actor, String status, boolean active,
                   String expectedRevertSha, Instant createdAt, Instant changedAt) {}

    record Binding(String namespace, String rolloutUid, long generation, String runUid, String runName,
                   String stableHash, String candidateHash, String stableDigest, String candidateDigest,
                   String counterpartDigest, String stableOrdersUrl, String canaryOrdersUrl) {}

    record Observation(int weight, Binding binding, String resourceVersion, String gitopsSha,
                       Instant observedAt, boolean ready) {}

    record Stage(UUID releaseId, int weight, Binding binding, Instant startedAt, Instant observedAt,
                 Instant verifiedSince, Instant unavailableSince, Decision previous, Decision terminal) {}

    record RuntimeState(String rolloutUid, String resourceVersion, String gitopsSha, String stableDigest,
                        boolean stableTraffic, boolean stableReady, boolean healthy, boolean aborted,
                        Instant observedAt) {}

    record Reason(@NotBlank @Size(max = 1000) String reason) {}
    record Convergence(@NotBlank @Pattern(regexp = SHA) String gitopsSha, @NotBlank @Size(max = 1000) String reason) {}
    record Audit(long eventId, Instant occurredAt, String actor, String eventType, Object details) {}
}
