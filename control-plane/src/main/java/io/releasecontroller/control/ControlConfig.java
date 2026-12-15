package io.releasecontroller.control;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Map;

@Component
class ControlConfig {
    final String environment;
    final String cell;
    final String namespace;
    final String argoNamespace;
    final String argoApplication;
    final String routerMode;
    final String releaseActor;
    final String operatorActor;
    final URI prometheus;
    final URI traefik;
    final boolean kubernetes;
    final boolean observerEnabled;
    final String probeToken;
    final int probeIntervalMillis;
    private final Environment env;

    ControlConfig(Environment env) {
        this.env = env;
        environment = setting("RELEASE_ENVIRONMENT", "local");
        cell = setting("CELL_ID", "cell-1");
        namespace = setting("RELEASE_NAMESPACE", "default");
        argoNamespace = setting("ARGO_NAMESPACE", "argocd");
        argoApplication = setting("ARGO_APPLICATION", "");
        routerMode = setting("ROUTER_MODE", "traefik");
        releaseActor = setting("RELEASE_ACTOR", "ci");
        operatorActor = setting("OPERATOR_ACTOR", "operator");
        prometheus = URI.create(setting("PROMETHEUS_URL", "http://localhost:9090"));
        traefik = URI.create(setting("TRAEFIK_URL", "http://traefik.traefik.svc.cluster.local:9000"));
        kubernetes = Boolean.parseBoolean(setting("KUBERNETES_ENABLED", "false"));
        observerEnabled = !kubernetes && Boolean.parseBoolean(setting("LOCAL_OBSERVER_ENABLED", "false"));
        probeToken = setting("PROBE_TOKEN", "");
        probeIntervalMillis = Integer.parseInt(setting("PROBE_INTERVAL_MS", "200"));
        if (probeIntervalMillis < 50 || probeIntervalMillis > 30_000) {
            throw new IllegalArgumentException("PROBE_INTERVAL_MS outside accepted range");
        }
        if (kubernetes && !Map.of("alb", true, "traefik", true).containsKey(routerMode)) {
            throw new IllegalArgumentException("ROUTER_MODE requires alb or traefik");
        }
    }

    String setting(String name, String fallback) {
        return env.getProperty(name, fallback);
    }

    String token(String role) {
        return setting(role + "_TOKEN", "");
    }

    String ordersUrl(String cohort) {
        return "http://orders-" + cohort + "." + namespace + ".svc.cluster.local:8080";
    }
}
