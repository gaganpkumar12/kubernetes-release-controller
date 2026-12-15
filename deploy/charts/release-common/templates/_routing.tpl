{{- define "release.routing" -}}
{{- $v := .root.Values -}}
{{- if eq $v.routing.mode "alb" -}}
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: {{ .name }}-public
  annotations:
    alb.ingress.kubernetes.io/scheme: {{ if eq .name "fulfillment" }}internal{{ else }}{{ $v.routing.albScheme }}{{ end }}
    alb.ingress.kubernetes.io/target-type: ip
    alb.ingress.kubernetes.io/healthcheck-path: /actuator/health/readiness
    alb.ingress.kubernetes.io/healthcheck-interval-seconds: "10"
    alb.ingress.kubernetes.io/healthy-threshold-count: "2"
    alb.ingress.kubernetes.io/target-group-attributes: "deregistration_delay.timeout_seconds=35,stickiness.enabled=false"
    alb.ingress.kubernetes.io/listen-ports: '[{"HTTPS":443}]'
    alb.ingress.kubernetes.io/certificate-arn: {{ required "routing.certificateArn is required for ALB" $v.routing.certificateArn | quote }}
    {{- if $v.routing.albSubnets }}
    alb.ingress.kubernetes.io/subnets: {{ $v.routing.albSubnets | quote }}
    {{- end }}
    {{- if $v.routing.accessLogsBucket }}
    alb.ingress.kubernetes.io/load-balancer-attributes: {{ printf "access_logs.s3.enabled=true,access_logs.s3.bucket=%s,access_logs.s3.prefix=%s" $v.routing.accessLogsBucket $v.routing.accessLogsPrefix | quote }}
    {{- end }}
    alb.ingress.kubernetes.io/actions.{{ .name }}-root: {{ dict "type" "forward" "forwardConfig" (dict "targetGroups" (list (dict "serviceName" (printf "%s-stable" .name) "servicePort" "8080" "weight" 100) (dict "serviceName" (printf "%s-canary" .name) "servicePort" "8080" "weight" 0))) | toJson | quote }}
spec:
  ingressClassName: alb
  rules:
    {{- if $v.routing.host }}
    - host: {{ $v.routing.host | quote }}
      http:
    {{- else }}
    - http:
    {{- end }}
        paths:
          - path: {{ if eq .name "orders" }}/orders{{ else }}/actuator/health/readiness{{ end }}
            pathType: {{ if eq .name "orders" }}Prefix{{ else }}Exact{{ end }}
            backend:
              service:
                name: {{ .name }}-root
                port:
                  name: use-annotation
{{- else -}}
apiVersion: traefik.io/v1alpha1
kind: IngressRoute
metadata:
  name: {{ .name }}-public
spec:
  entryPoints: [web]
  routes:
    - kind: Rule
      match: {{ if eq .name "orders" }}'Path(`/orders`) || PathPrefix(`/orders/`)'{{ else }}'Path(`/actuator/health/readiness`)'{{ end }}
      services:
        - kind: TraefikService
          name: {{ .name }}-traffic
{{- end -}}
{{- end -}}
