{{/* Strict image digest guard (defense-in-depth even when JSON schema validation is skipped). */}}
{{- define "uqp-workspace.image" -}}
{{- if not (regexMatch `^([a-z0-9-]+(\.[a-z0-9-]+)+(:[0-9]+)?|[a-z0-9-]+:[0-9]+)/[a-z0-9]+([._/-][a-z0-9]+)*@sha256:[0-9a-f]{64}$` .) -}}
  {{- fail "uqp-workspace requires an immutable registry/repository@sha256 image digest" -}}
{{- end -}}
{{- . -}}
{{- end -}}

{{/* Hard runtime guard: uqp-workspace MUST NEVER mount uqp-console or uqp_gateway Secrets. */}}
{{- define "uqp-workspace.assertIsolatedSecret" -}}
{{- $forbidden := list "uqp-postgres-secret" "uqp-console-master-key" "uqp-console-sign-private" "uqp-console-sign-public" "uqp-console-trino-rg" "uqp-internal-tokens" "uqp-forward-sign-private" "uqp-redis-secret" "redis-sentinel-auth" "uqp-session-secret" "uqp-gateway-tls" "uqp-console-tls" "uqp-kafka-gateway" "uqp-kafka-meter" "uqp-trino-secret" "uqp-usage-archive-config" "uqp-usage-archive-s3" -}}
{{- if has . $forbidden -}}
  {{- fail (printf "uqp-workspace MUST NOT mount core control-plane/gateway Secret %q; provision a dedicated workspace Secret for strict database & secret isolation" .) -}}
{{- end -}}
{{- . -}}
{{- end -}}

{{/* Keep the Airflow Secret checks when schema validation is disabled. */}}
{{- define "uqp-workspace.airflowSecret" -}}
{{- if or (gt (len .) 253) (not (regexMatch `^[a-z0-9]([-a-z0-9]*[a-z0-9])?(\.[a-z0-9]([-a-z0-9]*[a-z0-9])?)*$` .)) -}}
  {{- fail "Invalid Airflow Secret name" -}}
{{- end -}}
{{- include "uqp-workspace.assertIsolatedSecret" . -}}
{{- end -}}

{{/* Validate release namespace matches values.namespace when set. */}}
{{- define "uqp-workspace.validateNamespace" -}}
{{- if or (gt (len .Release.Namespace) 63) (not (regexMatch "^[a-z0-9]([-a-z0-9]*[a-z0-9])?$" .Release.Namespace)) -}}
  {{- fail "the Helm release namespace must be a valid Kubernetes DNS label" -}}
{{- end -}}
{{- if and .Values.namespace (ne .Values.namespace .Release.Namespace) -}}
  {{- fail "values.namespace must match the Helm release namespace (--namespace)" -}}
{{- end -}}
{{- end -}}
