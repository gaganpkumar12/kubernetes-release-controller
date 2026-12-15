{{- define "release.image" -}}
{{- $repository := required "image.repository is required" .image.repository -}}
{{- if .image.digest -}}
{{- if not (regexMatch "^sha256:[a-f0-9]{64}$" .image.digest) -}}
{{- fail "image.digest must be sha256 followed by 64 lowercase hexadecimal digits" -}}
{{- end -}}
{{- printf "%s@%s" $repository .image.digest -}}
{{- else if and .allowLocalImages .image.tag -}}
{{- printf "%s:%s" $repository .image.tag -}}
{{- else -}}
{{- fail "image.digest is required; tags require allowLocalImages in the kind environment" -}}
{{- end -}}
{{- end -}}

{{- define "release.labels" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/part-of: release-controller
release-controller.io/cell: {{ .root.Values.cell | quote }}
{{- end -}}

{{- define "release.podSecurityContext" -}}
runAsNonRoot: true
runAsUser: 10001
runAsGroup: 10001
seccompProfile:
  type: RuntimeDefault
{{- end -}}

{{- define "release.containerSecurityContext" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities:
  drop: [ALL]
{{- end -}}

{{- define "release.appPod" -}}
{{- $v := .root.Values -}}
{{- $local := and $v.allowLocalImages (eq $v.environment "kind") -}}
{{- $image := include "release.image" (dict "image" $v.image "allowLocalImages" $local) -}}
{{- $revision := $v.image.digest -}}
{{- if $local -}}
{{- $revision = default $revision $v.image.revision -}}
{{- end -}}
{{- if not (regexMatch "^sha256:[a-f0-9]{64}$" $revision) -}}
{{- fail "a revision expressed as a SHA-256 digest is required (set image.revision for kind tags)" -}}
{{- end }}
metadata:
  labels:
    {{- include "release.labels" . | nindent 4 }}
  annotations:
    prometheus.io/scrape: "true"
    prometheus.io/path: /actuator/prometheus
    prometheus.io/port: "8080"
spec:
  automountServiceAccountToken: {{ eq .name "control-plane" }}
  {{- if eq .name "control-plane" }}
  serviceAccountName: control-plane
  {{- end }}
  terminationGracePeriodSeconds: 45
  securityContext:
    {{- include "release.podSecurityContext" . | nindent 4 }}
  {{- if $v.topologySpread.enabled }}
  topologySpreadConstraints:
    - maxSkew: 1
      topologyKey: {{ $v.topologySpread.key }}
      whenUnsatisfiable: ScheduleAnyway
      labelSelector:
        matchLabels:
          app.kubernetes.io/name: {{ .name }}
  {{- end }}
  containers:
    - name: {{ .name }}
      image: {{ $image | quote }}
      imagePullPolicy: {{ $v.image.pullPolicy }}
      securityContext:
        {{- include "release.containerSecurityContext" . | nindent 8 }}
      ports:
        - {name: http, containerPort: 8080, protocol: TCP}
      env:
        - {name: APP_REVISION, value: {{ $revision | quote }}}
        - {name: CELL_ID, value: {{ $v.cell | quote }}}
        - {name: RELEASE_ENVIRONMENT, value: {{ $v.environment | quote }}}
        {{- if and $local $v.javaToolOptions }}
        - {name: JAVA_TOOL_OPTIONS, value: {{ $v.javaToolOptions | quote }}}
        {{- end }}
        - {name: MANAGEMENT_ENDPOINT_HEALTH_PROBES_ENABLED, value: "true"}
        - {name: MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE, value: "readinessState,db"}
        - {name: SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE, value: {{ $v.jdbcPoolSize | quote }}}
        {{- range $key, $var := dict "url" "SPRING_DATASOURCE_URL" "username" "SPRING_DATASOURCE_USERNAME" "password" "SPRING_DATASOURCE_PASSWORD" }}
        - name: {{ $var }}
          valueFrom:
            secretKeyRef: {name: {{ $v.databaseSecret }}, key: {{ $key }}}
        {{- end }}
        - name: PROBE_TOKEN
          valueFrom:
            secretKeyRef: {name: {{ $v.authSecret }}, key: probe-token}
        {{- if eq .name "orders" }}
        - {name: SPRING_FLYWAY_ENABLED, value: {{ $v.runtimeFlyway | quote }}}
        {{- if $v.repairAuthSecret }}
        - name: REPAIR_TOKEN
          valueFrom:
            secretKeyRef: {name: {{ $v.repairAuthSecret }}, key: repair-token}
        {{- end }}
        {{- end }}
        {{- if eq .name "control-plane" }}
        {{- include "release.controlEnv" . | nindent 8 }}
        {{- end }}
      readinessProbe:
        httpGet: {path: /actuator/health/readiness, port: http}
        periodSeconds: 3
        timeoutSeconds: 5
        failureThreshold: 3
      startupProbe:
        httpGet: {path: /actuator/health/readiness, port: http}
        periodSeconds: 3
        timeoutSeconds: 5
        failureThreshold: 80
      livenessProbe:
        httpGet: {path: /actuator/health/liveness, port: http}
        periodSeconds: 10
        timeoutSeconds: 5
        failureThreshold: 3
      volumeMounts:
        - {name: temp, mountPath: /tmp}
      resources:
        {{- toYaml $v.resources | nindent 8 }}
  volumes:
    - name: temp
      emptyDir:
        sizeLimit: 128Mi
{{- end -}}

{{- define "release.controlEnv" -}}
{{- $v := .root.Values -}}
{{- range $key, $var := dict "release-token" "RELEASE_TOKEN" "gate-token" "GATE_TOKEN" "operator-token" "OPERATOR_TOKEN" }}
- name: {{ $var }}
  valueFrom:
    secretKeyRef: {name: {{ $v.authSecret }}, key: {{ $key }}}
{{- end }}
{{- if eq $v.environment "kind" }}
- name: OBSERVER_TOKEN
  valueFrom:
    secretKeyRef: {name: {{ $v.authSecret }}, key: observer-token, optional: true}
{{- end }}
- name: RELEASE_NAMESPACE
  valueFrom:
    fieldRef: {fieldPath: metadata.namespace}
- {name: KUBERNETES_ENABLED, value: "true"}
- {name: ROUTER_MODE, value: {{ $v.routing.mode | quote }}}
- {name: TRAEFIK_URL, value: {{ $v.routing.traefikUrl | quote }}}
- {name: PROMETHEUS_URL, value: {{ $v.prometheusUrl | quote }}}
- {name: ARGO_APPLICATION, value: {{ $v.argo.applicationPrefix | quote }}}
- {name: ARGO_NAMESPACE, value: {{ $v.argo.namespace | quote }}}
{{- end -}}
