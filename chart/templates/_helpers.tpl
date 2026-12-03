{{/* Container environment: only the pointer to the mounted config (portal-lib). Settings are in configmap.yaml, secrets are files. */}}
{{- define "auth-server.env" -}}
{{ include "portal-lib.springEnv" . }}
{{- range .Values.extraPorts }}
{{- if eq .name "management" }}
- name: MANAGEMENT_SERVER_PORT
  value: {{ .port | quote }}
{{- end }}
{{- end }}
{{- end }}

{{/* Secrets are projected as files named after the Spring property (portal-lib.springVolumes). */}}
{{- define "auth-server.volumes" -}}
{{- $secrets := list
      (dict "name" .Values.database.existingSecret
            "files" (list (list "username" "spring.datasource.username") (list "password" "spring.datasource.password")))
      (dict "name" .Values.github.existingSecret
            "files" (list (list "client-id" "spring.security.oauth2.client.registration.github.client-id")
                          (list "client-secret" "spring.security.oauth2.client.registration.github.client-secret"))) -}}
{{- $files := list }}
{{- range $name, $client := .Values.clients }}{{- if $client.secretKey }}
{{- $files = append $files (list $client.secretKey (printf "spring.security.oauth2.authorizationserver.client.%s.registration.client-secret" $name)) }}
{{- end }}{{- end }}
{{- if $files }}{{- $secrets = append $secrets (dict "name" .Values.clientSecrets.existingSecret "files" $files) }}{{- end }}
{{- include "portal-lib.springVolumes" (dict "context" . "secrets" $secrets) }}
{{- end }}
