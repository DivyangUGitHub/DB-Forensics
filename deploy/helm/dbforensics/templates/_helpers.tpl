{{- define "dbf.fullname" -}}
{{- if contains .Chart.Name .Release.Name -}}{{ .Release.Name | trunc 50 | trimSuffix "-" }}{{- else -}}{{ printf "%s-%s" .Release.Name .Chart.Name | trunc 50 | trimSuffix "-" }}{{- end -}}
{{- end -}}

{{- define "dbf.labels" -}}
app.kubernetes.io/name: {{ .Chart.Name }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- end -}}

{{- define "dbf.selector" -}}
app.kubernetes.io/name: {{ .root.Chart.Name }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/component: {{ .component }}
{{- end -}}

{{- define "dbf.secret" -}}
{{- required "existingSecret is required: create a Secret with DB_PASSWORD, DB_APP_PASSWORD, DBF_JWT_SECRET and DBF_ENCRYPTION_KEY (docs/deployment.md)" .Values.existingSecret -}}
{{- end -}}

{{- define "dbf.dbUrl" -}}
{{- if .Values.database.url -}}{{ .Values.database.url }}
{{- else if .Values.postgresql.enabled -}}jdbc:postgresql://{{ include "dbf.fullname" . }}-postgresql:5432/dbforensics
{{- else -}}{{ fail "set database.url, or postgresql.enabled=true" }}
{{- end -}}
{{- end -}}

{{- define "dbf.podSecurity" -}}
runAsNonRoot: true
seccompProfile: { type: RuntimeDefault }
{{- end -}}

{{- define "dbf.containerSecurity" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: true
capabilities: { drop: [ALL] }
{{- end -}}
