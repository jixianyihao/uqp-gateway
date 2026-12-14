{{/* Runtime validation also protects installations that skip JSON schema validation. */}}
{{- define "uqp.image" -}}
{{- if not (regexMatch `^([a-z0-9-]+(\.[a-z0-9-]+)+(:[0-9]+)?|[a-z0-9-]+:[0-9]+)/[a-z0-9]+([._/-][a-z0-9]+)*@sha256:[0-9a-f]{64}$` .) -}}
  {{- fail "an explicit registry/repository@sha256 digest is required for every enabled image" -}}
{{- end -}}
{{- . -}}
{{- end -}}

{{/* Validate a specific IPv4 or IPv6 network. Host bits in a prefix would widen
     forwarding-header trust beyond the address the operator entered. */}}
{{- define "uqp.checkProxyNetwork" -}}
{{- $parts := splitList "/" . -}}
{{- $addr := first $parts -}}
{{- $error := printf "invalid or overly broad trusted proxy CIDR %q" . -}}
{{- $bits := "" -}}
{{- if contains ":" $addr -}}
  {{- $v6 := splitList "::" $addr -}}
  {{- if gt (len $v6) 2 -}}{{ fail $error }}{{- end -}}
  {{- $left := compact (splitList ":" (first $v6)) -}}
  {{- $right := list -}}
  {{- if eq (len $v6) 2 -}}{{- $right = compact (splitList ":" (last $v6)) -}}{{- end -}}
  {{- $groups := concat $left $right -}}
  {{- $zeros := int (sub 8 (len $groups)) -}}
  {{- if or (contains ":::" $addr) (and (hasPrefix ":" $addr) (not (hasPrefix "::" $addr))) (and (hasSuffix ":" $addr) (not (hasSuffix "::" $addr))) (and (eq (len $v6) 1) (ne $zeros 0)) (and (eq (len $v6) 2) (le $zeros 0)) -}}
    {{- fail $error -}}
  {{- end -}}
  {{- range $halfIndex, $half := list $left $right -}}
    {{- if eq $halfIndex 1 -}}{{- $bits = printf "%s%s" $bits (repeat (int (mul 16 $zeros)) "0") -}}{{- end -}}
    {{- range $half -}}
      {{- if not (regexMatch "^[0-9a-fA-F]{1,4}$" .) -}}{{ fail $error }}{{- end -}}
      {{- $bits = printf "%s%016b" $bits (int64 (printf "0x%s" .)) -}}
    {{- end -}}
  {{- end -}}
  {{- if hasPrefix (printf "%s%s" (repeat 80 "0") (repeat 16 "1")) $bits -}}{{ fail $error }}{{- end -}}
{{- else -}}
  {{- $v4 := splitList "." $addr -}}
  {{- if ne (len $v4) 4 -}}{{ fail $error }}{{- end -}}
  {{- range $v4 -}}
    {{- if or (not (regexMatch "^(0|[1-9][0-9]{0,2})$" .)) (gt (atoi .) 255) -}}{{ fail $error }}{{- end -}}
    {{- $bits = printf "%s%08b" $bits (atoi .) -}}
  {{- end -}}
{{- end -}}
{{- if gt (len $parts) 2 -}}{{ fail $error }}{{- end -}}
{{- if eq (len $parts) 2 -}}
  {{- $prefix := last $parts -}}
  {{- if or (not (regexMatch "^[1-9][0-9]{0,2}$" $prefix)) (gt (atoi $prefix) (len $bits)) -}}{{ fail $error }}{{- end -}}
  {{- if contains "1" (substr (atoi $prefix) -1 $bits) -}}{{ fail $error }}{{- end -}}
{{- end -}}
{{- end -}}

{{/* Apply shared Redis settings and the workload JVM override to the Pod in place. */}}
{{- define "uqp.configurePodEnvironment" -}}
{{- $pod := .pod -}}
{{- $container := first $pod.containers -}}
{{- $sentinel := .values.redisSentinel -}}
{{- $jvmOverride := .jvmOptions -}}
{{- $env := list -}}
{{- $redisClient := false -}}
{{- $jvmWritten := false -}}
{{- range $item := $container.env -}}
  {{- if eq $item.name "UQP_REDIS_URI" -}}{{- $redisClient = true -}}{{- end -}}
  {{- if hasPrefix "UQP_REDIS_SENTINEL_" $item.name -}}
    {{- if $sentinel -}}
      {{- if eq $item.name "UQP_REDIS_SENTINEL_NODES" -}}{{- $_ := set $item "value" (join "," $sentinel.nodes) -}}{{- end -}}
      {{- if eq $item.name "UQP_REDIS_SENTINEL_MASTER" -}}{{- $_ := set $item "value" $sentinel.masterName -}}{{- end -}}
      {{- $env = append $env $item -}}
    {{- end -}}
  {{- else if and $jvmOverride (eq $item.name "JAVA_TOOL_OPTIONS") -}}
    {{- $_ := set $item "value" $jvmOverride -}}
    {{- $jvmWritten = true -}}
    {{- $env = append $env $item -}}
  {{- else if or (ne $item.name "UQP_REDIS_REQUIRE_REPLICA_ACK") $.values.redisRequireReplicaAck -}}
    {{- $env = append $env $item -}}
  {{- end -}}
{{- end -}}
{{- if and $jvmOverride (not $jvmWritten) -}}
  {{- $env = append $env (dict "name" "JAVA_TOOL_OPTIONS" "value" $jvmOverride) -}}
{{- end -}}
{{- if and $redisClient $sentinel.caConfigMap -}}
  {{- $ca := deepCopy $.redisCa -}}
  {{- $_ := set $ca.volume.configMap "name" $sentinel.caConfigMap -}}
  {{- $_ := set $pod "volumes" (append $pod.volumes $ca.volume) -}}
  {{- $_ := set $container "volumeMounts" (append $container.volumeMounts $ca.mount) -}}
  {{- $env = append $env $ca.env -}}
{{- end -}}
{{- $consoleOidc := .values.consoleOidc | default dict -}}
{{- if and (eq (.name | default "") "uqp-console") $consoleOidc.enabled -}}
  {{- if $consoleOidc.issuerUrl -}}{{- $env = append $env (dict "name" "UQP_OIDC_ISSUER_URL" "value" $consoleOidc.issuerUrl) -}}{{- end -}}
  {{- if $consoleOidc.authorizeUrl -}}{{- $env = append $env (dict "name" "UQP_OIDC_AUTHORIZE_URL" "value" $consoleOidc.authorizeUrl) -}}{{- end -}}
  {{- if $consoleOidc.tokenUrl -}}{{- $env = append $env (dict "name" "UQP_OIDC_TOKEN_URL" "value" $consoleOidc.tokenUrl) -}}{{- end -}}
  {{- if $consoleOidc.userinfoUrl -}}{{- $env = append $env (dict "name" "UQP_OIDC_USERINFO_URL" "value" $consoleOidc.userinfoUrl) -}}{{- end -}}
  {{- if $consoleOidc.scopes -}}{{- $env = append $env (dict "name" "UQP_OIDC_SCOPES" "value" $consoleOidc.scopes) -}}{{- end -}}
  {{- $env = append $env (dict "name" "UQP_OIDC_CLIENT_ID" "value" $consoleOidc.clientId) -}}
  {{- if $consoleOidc.redirectUri -}}{{- $env = append $env (dict "name" "UQP_OIDC_REDIRECT_URI" "value" $consoleOidc.redirectUri) -}}{{- end -}}
  {{- if hasKey $consoleOidc "allowTokenLogin" -}}
    {{- $env = append $env (dict "name" "UQP_ALLOW_TOKEN_LOGIN" "value" (ternary "true" "false" $consoleOidc.allowTokenLogin)) -}}
  {{- end -}}
  {{- if $consoleOidc.clientSecretName -}}
    {{- $env = append $env (dict "name" "UQP_OIDC_CLIENT_SECRET" "valueFrom" (dict "secretKeyRef" (dict "name" $consoleOidc.clientSecretName "key" "client-secret"))) -}}
  {{- end -}}
{{- end -}}
{{- if $env -}}{{- $_ := set $container "env" $env -}}{{- end -}}
{{- end -}}
