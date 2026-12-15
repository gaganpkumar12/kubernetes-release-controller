package io.releasecontroller.control;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static io.releasecontroller.control.JsonHttp.encode;
import static io.releasecontroller.control.ReleaseModels.*;

@Component
class KubernetesObserver {
    private static final String ROLLOUT = "/apis/argoproj.io/v1alpha1/namespaces/";
    private static final String HASH = "rollouts-pod-template-hash";
    private static final String RELEASE_ANNOTATION = "release-controller.io/release-id";
    private static final String SHA_ANNOTATION = "release-controller.io/gitops-sha";
    private static final Path ACCOUNT = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
    private final ControlConfig config;
    private final JsonHttp http;
    private final Clock clock;
    private final HttpClient kube;

    KubernetesObserver(ControlConfig config, JsonHttp http, Clock clock) {
        this.config = config;
        this.http = http;
        this.clock = clock;
        this.kube = config.kubernetes ? kubeTransport() : null;
    }

    Optional<Snapshot> scan(Intent intent) {
        if (!config.kubernetes) {
            return Optional.empty();
        }
        Instant observedAt = clock.instant();
        String prefix = ROLLOUT + config.namespace;
        return get(prefix + "/rollouts/" + intent.application())
                .map(rollout -> scan(intent, rollout, observedAt));
    }

    private Snapshot scan(Intent intent, JsonNode rollout, Instant observedAt) {
        var meta = rollout.path("metadata");
        var status = rollout.path("status");
        String uid = meta.path("uid").asText("");
        String resourceVersion = meta.path("resourceVersion").asText("");
        String stableHash = status.path("stableRS").asText("");
        String candidateHash = status.path("currentPodHash").asText("");
        String stableDigest = replicaDigest(intent.application(), stableHash, uid);
        String git = gitCommit(intent.application(), meta);
        boolean observed = status.path("observedGeneration").asLong(-1) == meta.path("generation").asLong(-2);
        String stableName = intent.application() + "-stable";
        boolean stableReady = observed && readyService(stableName, stableHash);
        boolean stableTraffic = observed && weightVerified(intent.application(), status, 0);
        boolean healthy = observed && "Healthy".equals(status.path("phase").asText());
        var runtime = new RuntimeState(uid, resourceVersion, git, stableDigest, stableTraffic,
                stableReady, healthy, observed && status.path("abort").asBoolean(false), observedAt);

        String runName = status.path("canary").path("currentStepAnalysisRunStatus").path("name").asText("");
        if (!observed || runName.isEmpty() || stableHash.isEmpty() || stableHash.equals(candidateHash)
                || !intent.releaseId().toString().equals(meta.path("annotations").path(RELEASE_ANNOTATION).asText())
                || !intent.gitopsSha().equals(git)) {
            return new Snapshot(runtime, null);
        }
        Observation stage = get(ROLLOUT + config.namespace + "/analysisruns/" + encode(runName))
                .filter(run -> owns(run.path("metadata"), "Rollout", uid))
                .flatMap(run -> bind(intent, rollout, run, runName, stableHash, candidateHash, stableDigest,
                        stableReady, observedAt, git)).orElse(null);
        return new Snapshot(runtime, stage);
    }

    private Optional<Observation> bind(Intent intent, JsonNode rollout, JsonNode run, String runName,
                                       String stableHash, String candidateHash, String stableDigest,
                                       boolean stableReady, Instant observedAt, String git) {
        var meta = rollout.path("metadata");
        long generation = meta.path("generation").asLong();
        String uid = meta.path("uid").asText();
        var args = new HashMap<String, String>();
        run.path("spec").path("args").forEach(arg -> args.put(arg.path("name").asText(), arg.path("value").asText()));
        String stage = args.getOrDefault("stage", "");
        int stepIndex = rollout.path("status").path("currentStepIndex").asInt(-1);
        JsonNode liveStep = rollout.path("spec").path("strategy").path("canary").path("steps").path(stepIndex);
        if (!Map.of("5", 5, "25", 25, "100", 100).containsKey(stage)
                || !liveStep.has("analysis") || !stage.equals(currentWeight(rollout, stepIndex))
                || !stableHash.equals(args.get("stable-hash")) || !candidateHash.equals(args.get("candidate-hash"))
                || !intent.releaseId().toString().equals(args.get("release-id"))
                || !uid.equals(args.get("rollout-uid"))
                || !Long.toString(generation).equals(args.get("rollout-generation"))) {
            return Optional.empty();
        }
        int weight = Integer.parseInt(stage);
        String application = intent.application();
        String counterpart = "orders".equals(application) ? "fulfillment" : "orders";
        String otherDigest = get(ROLLOUT + config.namespace + "/rollouts/" + counterpart)
                .filter(other -> !other.path("status").path("abort").asBoolean()
                        && "Healthy".equals(other.path("status").path("phase").asText()))
                .map(other -> replicaDigest(counterpart, other.path("status").path("stableRS").asText(),
                        other.path("metadata").path("uid").asText())).orElse("");
        String candidateDigest = replicaDigest(application, candidateHash, uid);
        String canaryOrders = config.ordersUrl("orders".equals(application) ? "canary" : "stable");
        var binding = new Binding(config.namespace, uid, generation, run.path("metadata").path("uid").asText(),
                runName, stableHash, candidateHash, stableDigest, candidateDigest, otherDigest,
                config.ordersUrl("stable"), canaryOrders);
        if (binding.runUid().isBlank() || stableDigest.isBlank() || candidateDigest.isBlank() || otherDigest.isBlank()) {
            return Optional.empty();
        }
        boolean ready = stableReady && readyService(application + "-canary", candidateHash)
                && weightVerified(application, rollout.path("status"), weight);
        String version = meta.path("resourceVersion").asText() + "/" + run.path("metadata").path("resourceVersion").asText();
        return Optional.of(new Observation(weight, binding, version, git, observedAt, ready));
    }

    private String currentWeight(JsonNode rollout, int index) {
        JsonNode steps = rollout.path("spec").path("strategy").path("canary").path("steps");
        for (int i = index - 1; i >= 0; i--) {
            if (steps.path(i).has("setWeight")) {
                return steps.path(i).path("setWeight").asText();
            }
        }
        return "";
    }

    Optional<Boolean> currentJob(Intent intent, Stage stage, String jobName, String namespace) {
        if (!config.kubernetes || !config.namespace.equals(namespace)
                || jobName == null || !jobName.matches("[a-z0-9][a-z0-9.-]{0,252}")) {
            return Optional.empty();
        }
        Binding binding = stage.binding();
        var job = get("/apis/batch/v1/namespaces/" + config.namespace + "/jobs/" + encode(jobName));
        if (job.filter(value -> owns(value.path("metadata"), "AnalysisRun", binding.runUid())).isEmpty()) {
            return Optional.empty();
        }
        return get(ROLLOUT + config.namespace + "/rollouts/" + intent.application())
                .filter(rollout -> {
                    JsonNode metadata = rollout.path("metadata");
                    JsonNode status = rollout.path("status");
                    return binding.rolloutUid().equals(metadata.path("uid").asText())
                            && binding.generation() == metadata.path("generation").asLong()
                            && binding.generation() == status.path("observedGeneration").asLong()
                            && binding.stableHash().equals(status.path("stableRS").asText())
                            && binding.candidateHash().equals(status.path("currentPodHash").asText())
                            && binding.runName().equals(status.path("canary")
                                    .path("currentStepAnalysisRunStatus").path("name").asText())
                            && intent.releaseId().toString().equals(metadata.path("annotations")
                                    .path(RELEASE_ANNOTATION).asText())
                            && intent.gitopsSha().equals(gitCommit(intent.application(), metadata));
                })
                .map(rollout -> weightVerified(intent.application(), rollout.path("status"), stage.weight()));
    }

    private boolean owns(JsonNode metadata, String kind, String uid) {
        for (JsonNode owner : metadata.path("ownerReferences")) {
            if (kind.equals(owner.path("kind").asText()) && !uid.isBlank() && uid.equals(owner.path("uid").asText())) {
                return true;
            }
        }
        return false;
    }

    private String replicaDigest(String application, String hash, String rolloutUid) {
        if (hash == null || !hash.matches("[a-z0-9]+")) {
            return "";
        }
        return get("/apis/apps/v1/namespaces/" + config.namespace + "/replicasets/" + application + "-" + hash)
                .filter(rs -> owns(rs.path("metadata"), "Rollout", rolloutUid))
                .map(rs -> {
                    for (JsonNode container : rs.path("spec").path("template").path("spec").path("containers")) {
                        if (application.equals(container.path("name").asText())) {
                            String image = container.path("image").asText();
                            int marker = image.lastIndexOf('@');
                            if (marker > 0 && image.substring(marker + 1).matches("sha256:[0-9a-f]{64}")) {
                                return image.substring(marker + 1);
                            }
                            if ("kind".equals(config.environment)) {
                                for (JsonNode variable : container.path("env")) {
                                    if ("APP_REVISION".equals(variable.path("name").asText())
                                            && variable.path("value").asText().matches("sha256:[0-9a-f]{64}")) {
                                        return variable.path("value").asText();
                                    }
                                }
                            }
                        }
                    }
                    return "";
                }).orElse("");
    }

    private boolean readyService(String service, String hash) {
        if (hash == null || hash.isBlank()
                || !hash.equals(get("/api/v1/namespaces/" + config.namespace + "/services/" + service)
                .map(s -> s.path("spec").path("selector").path(HASH).asText()).orElse(""))) {
            return false;
        }
        return get("/apis/discovery.k8s.io/v1/namespaces/" + config.namespace
                + "/endpointslices?labelSelector=" + encode("kubernetes.io/service-name=" + service))
                .map(result -> {
                    for (JsonNode slice : result.path("items")) {
                        for (JsonNode endpoint : slice.path("endpoints")) {
                            if (endpoint.path("conditions").path("ready").asBoolean()
                                    && !endpoint.path("conditions").path("terminating").asBoolean()) {
                                return true;
                            }
                        }
                    }
                    return false;
                }).orElse(false);
    }

    private boolean weightVerified(String application, JsonNode status, int expected) {
        var weights = status.path("canary").path("weights");
        if ("alb".equals(config.routerMode)) {
            return weights.path("verified").asBoolean(false) && weights.path("canary").path("weight").asInt(-1) == expected
                    && weights.path("stable").path("weight").asInt(-1) == 100 - expected;
        }
        return traefikWeight(application, expected);
    }

    private boolean traefikWeight(String application, int expected) {
        var reply = http.send(http.request(config.traefik.resolve("/api/http/services")).GET().build());
        return reply.success().map(services -> {
            String name = config.namespace + "-" + application + "-traffic@kubernetescrd";
            for (JsonNode service : services) {
                if (!name.equals(service.path("name").asText()) || !"enabled".equals(service.path("status").asText())) {
                    continue;
                }
                int stable = -1;
                int canary = -1;
                for (JsonNode backend : service.path("weighted").path("services")) {
                    String backendName = backend.path("name").asText();
                    if (backendName.contains("-" + application + "-stable")) {
                        stable = backend.path("weight").asInt(-1);
                    } else if (backendName.contains("-" + application + "-canary")) {
                        canary = backend.path("weight").asInt(-1);
                    }
                }
                return stable == 100 - expected && canary == expected;
            }
            return false;
        }).orElse(false);
    }

    private String gitCommit(String application, JsonNode rolloutMetadata) {
        if (config.argoApplication.isBlank()) {
            return rolloutMetadata.path("annotations").path(SHA_ANNOTATION).asText("");
        }
        return get(ROLLOUT + config.argoNamespace + "/applications/" + encode(config.argoApplication + "-" + application))
                .map(app -> app.path("status").path("sync"))
                .filter(sync -> "Synced".equals(sync.path("status").asText()))
                .map(sync -> sync.path("revision").asText("")).orElse("");
    }

    private Optional<JsonNode> get(String path) {
        try {
            String token = Files.readString(ACCOUNT.resolve("token")).strip();
            var request = http.request(URI.create("https://kubernetes.default.svc" + path))
                    .header("Authorization", "Bearer " + token).GET().build();
            return http.send(kube, request).success();
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    private HttpClient kubeTransport() {
        try (var certs = Files.newInputStream(ACCOUNT.resolve("ca.crt"))) {
            var ca = CertificateFactory.getInstance("X.509").generateCertificate(certs);
            var store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            store.setCertificateEntry("kube-ca", ca);
            var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(store);
            var ssl = SSLContext.getInstance("TLS");
            ssl.init(null, factory.getTrustManagers(), null);
            return HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(2)).build();
        } catch (IOException | GeneralSecurityException ex) {
            throw new IllegalStateException("Cannot initialize Kubernetes trust", ex);
        }
    }

    record Snapshot(RuntimeState runtime, Observation stage) {}
}
