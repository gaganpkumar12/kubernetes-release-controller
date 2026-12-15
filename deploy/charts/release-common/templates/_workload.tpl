{{- define "release.workload" -}}
{{- $v := .root.Values -}}
{{- if not (has $v.routing.mode (list "alb" "traefik")) }}{{ fail "routing.mode must be alb or traefik" }}{{ end }}
apiVersion: argoproj.io/v1alpha1
kind: Rollout
metadata:
  name: {{ .name }}
  labels:
    {{- include "release.labels" . | nindent 4 }}
  annotations:
    release-controller.io/release-id: {{ $v.release.id | quote }}
    release-controller.io/gitops-sha: {{ $v.release.gitopsSha | quote }}
    release-controller.io/revision: {{ default $v.image.revision $v.image.digest | quote }}
spec:
  replicas: {{ $v.replicas }}
  revisionHistoryLimit: 4
  progressDeadlineSeconds: {{ if eq $v.release.policyMode "benchmark" }}21600{{ else }}2700{{ end }}
  progressDeadlineAbort: true
  rollbackWindow:
    revisions: 2
  selector:
    matchLabels:
      app.kubernetes.io/name: {{ .name }}
  template:
    {{- include "release.appPod" . | nindent 4 }}
  strategy:
    canary:
      stableService: {{ .name }}-stable
      canaryService: {{ .name }}-canary
      maxSurge: "100%"
      maxUnavailable: 0
      {{- /* Argo keeps stable capacity by default and omits the false value on write. */}}
      scaleDownDelaySeconds: 180
      abortScaleDownDelaySeconds: 65
      scaleDownDelayRevisionLimit: 2
      trafficRouting:
      {{- if eq $v.routing.mode "alb" }}
        alb:
          ingress: {{ .name }}-public
          servicePort: 8080
          rootService: {{ .name }}-root
      {{- else }}
        traefik:
          weightedTraefikServiceName: {{ .name }}-traffic
      {{- end }}
      steps:
        - setCanaryScale: {weight: 100}
        {{- range $stage := list 5 25 100 }}
        - setWeight: {{ $stage }}
        - analysis:
            templates:
              - templateName: {{ $.name }}-gate
            args:
              - name: stage
                value: {{ $stage | quote }}
              - name: release-id
                value: {{ $v.release.id | quote }}
              - name: application
                value: {{ $.name | quote }}
              - name: rollout-uid
                valueFrom:
                  fieldRef: {fieldPath: metadata.uid}
              - name: rollout-generation
                valueFrom:
                  fieldRef: {fieldPath: status.observedGeneration}
              - name: stable-hash
                valueFrom: {podTemplateHashValue: Stable}
              - name: candidate-hash
                valueFrom: {podTemplateHashValue: Latest}
        {{- end }}
---
{{ include "release.backendServices" . }}
---
{{ include "release.routing" . }}
---
{{ include "release.analysis" . }}
---
apiVersion: policy/v1
kind: PodDisruptionBudget
metadata:
  name: {{ .name }}
spec:
  maxUnavailable: 1
  selector:
    matchLabels:
      app.kubernetes.io/name: {{ .name }}
{{- if $v.autoscaling.enabled }}
---
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: {{ .name }}
spec:
  minReplicas: {{ $v.autoscaling.minimum }}
  maxReplicas: {{ $v.autoscaling.maximum }}
  scaleTargetRef:
    apiVersion: argoproj.io/v1alpha1
    kind: Rollout
    name: {{ .name }}
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: {{ $v.autoscaling.cpu }}
  behavior:
    scaleDown:
      stabilizationWindowSeconds: 300
{{- end }}
{{- end -}}

{{- define "release.backendServices" -}}
{{- range $slot := list "stable" "canary" }}
apiVersion: v1
kind: Service
metadata:
  name: {{ $.name }}-{{ $slot }}
  labels:
    {{- include "release.labels" $ | nindent 4 }}
spec:
  selector:
    app.kubernetes.io/name: {{ $.name }}
  ports:
    - {name: http, port: 8080, targetPort: http}
---
{{- end }}
{{- end -}}
