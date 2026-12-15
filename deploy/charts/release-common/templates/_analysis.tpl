{{- define "release.analysis" -}}
{{- $v := .root.Values -}}
{{- $local := and $v.allowLocalImages (eq $v.environment "kind") -}}
apiVersion: argoproj.io/v1alpha1
kind: AnalysisTemplate
metadata:
  name: {{ .name }}-gate
spec:
  args:
    {{- range list "release-id" "stage" "application" "rollout-uid" "rollout-generation" "stable-hash" "candidate-hash" }}
    - name: {{ . }}
    {{- end }}
  metrics:
    - name: release-policy
      count: 1
      failureLimit: 0
      consecutiveErrorLimit: 0
      provider:
        job:
          spec:
            backoffLimit: 0
            activeDeadlineSeconds: {{ if eq $v.release.policyMode "benchmark" }}{{ $v.gate.benchmarkDeadlineSeconds }}{{ else }}{{ $v.gate.deadlineSeconds }}{{ end }}
            template:
              metadata:
                labels:
                  app.kubernetes.io/name: release-analysis
                  app.kubernetes.io/part-of: release-controller
              spec:
                restartPolicy: Never
                automountServiceAccountToken: false
                securityContext:
                  {{- include "release.podSecurityContext" . | nindent 18 }}
                containers:
                  - name: gate
                    image: {{ include "release.image" (dict "image" $v.gate.image "allowLocalImages" $local) | quote }}
                    imagePullPolicy: IfNotPresent
                    securityContext:
                      {{- include "release.containerSecurityContext" . | nindent 22 }}
                    resources:
                      requests: {cpu: 25m, memory: 24Mi}
                      limits: {cpu: 200m, memory: 64Mi}
                    env:
                      - {name: RELEASE_ID, value: "{{ "{{args.release-id}}" }}"}
                      - {name: STAGE, value: "{{ "{{args.stage}}" }}"}
                      - {name: APPLICATION, value: "{{ "{{args.application}}" }}"}
                      - {name: ROLLOUT_UID, value: "{{ "{{args.rollout-uid}}" }}"}
                      - {name: ROLLOUT_GENERATION, value: "{{ "{{args.rollout-generation}}" }}"}
                      - {name: STABLE_HASH, value: "{{ "{{args.stable-hash}}" }}"}
                      - {name: CANDIDATE_HASH, value: "{{ "{{args.candidate-hash}}" }}"}
                      - {name: GATE_URL, value: "http://{{ $v.gate.service }}.{{ .root.Release.Namespace }}.svc:8080"}
                      - name: JOB_NAME
                        valueFrom:
                          fieldRef: {fieldPath: "metadata.labels['batch.kubernetes.io/job-name']"}
                      - name: RUN_NAMESPACE
                        valueFrom:
                          fieldRef: {fieldPath: metadata.namespace}
                      - name: GATE_TOKEN
                        valueFrom:
                          secretKeyRef: {name: {{ $v.authSecret }}, key: gate-token}
                    command:
                      - /bin/sh
                      - -ec
                      - |
                        : "${JOB_NAME:?missing job label}" "${RUN_NAMESPACE:?missing namespace}"
                        echo "Checking ${APPLICATION} stage=${STAGE} rollout=${ROLLOUT_UID} generation=${ROLLOUT_GENERATION} cohort=${STABLE_HASH}/${CANDIDATE_HASH}"
                        endpoint="${GATE_URL}/internal/releases/${RELEASE_ID}/stages/${STAGE}/decision"
                        while :; do
                          response="$(curl -fsS --max-time 4 --get \
                            --data-urlencode "jobName=${JOB_NAME}" \
                            --data-urlencode "namespace=${RUN_NAMESPACE}" \
                            -H "Authorization: Bearer ${GATE_TOKEN}" "${endpoint}" 2>/dev/null)" || response=""
                          status="$(printf '%s' "${response}" | sed -n 's/.*"status"[[:space:]]*:[[:space:]]*"\([A-Z]*\)".*/\1/p')"
                          case "${status}" in
                            PASS) printf '%s\n' "${response}"; exit 0 ;;
                            FAIL) printf '%s\n' "${response}"; exit 1 ;;
                          esac
                          sleep 3
                        done
{{- end -}}
