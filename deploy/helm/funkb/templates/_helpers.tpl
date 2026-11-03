{{- define "funkb.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "funkb.postgresHost" -}}
{{- if .Values.postgres.enabled }}{{ include "funkb.name" . }}-postgres{{ else }}{{ .Values.external.postgresHost }}{{ end -}}
{{- end -}}

{{- define "funkb.redisHost" -}}
{{- if .Values.redis.enabled }}{{ include "funkb.name" . }}-redis{{ else }}{{ .Values.external.redisHost }}{{ end -}}
{{- end -}}

{{- define "funkb.qdrantUrl" -}}
{{- if .Values.qdrant.enabled }}http://{{ include "funkb.name" . }}-qdrant:6333{{ else }}{{ .Values.external.qdrantUrl }}{{ end -}}
{{- end -}}

{{- define "funkb.aiEnv" -}}
- name: POSTGRES_PASSWORD
  valueFrom:
    secretKeyRef:
      name: {{ include "funkb.name" . }}-auth
      key: postgres-password
- name: DATABASE_URL
  value: postgresql://{{ .Values.postgres.user }}:$(POSTGRES_PASSWORD)@{{ include "funkb.postgresHost" . }}:{{ .Values.external.postgresPort }}/{{ .Values.postgres.database }}
- name: REDIS_HOST
  value: {{ include "funkb.redisHost" . | quote }}
- name: REDIS_PORT
  value: {{ .Values.external.redisPort | quote }}
- name: REDIS_PASSWORD
  valueFrom:
    secretKeyRef:
      name: {{ include "funkb.name" . }}-auth
      key: redis-password
- name: QDRANT_URL
  value: {{ include "funkb.qdrantUrl" . | quote }}
- name: FUNKB_STORAGE_LOCAL_DIR
  value: /data/files
- name: FUNKB_AUTH_JWT_SECRET
  valueFrom:
    secretKeyRef:
      name: {{ include "funkb.name" . }}-auth
      key: jwt-secret
{{- end -}}
