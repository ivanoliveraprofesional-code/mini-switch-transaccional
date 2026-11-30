{{/* Etiquetas comunes y de red (las redes del Compose: una NetworkPolicy por red, ver networkpolicies.yaml). */}}
{{- define "ms.labels" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/part-of: mini-switch
app.kubernetes.io/managed-by: Helm
{{- range .c.networks }}
net.mini-switch.dev/{{ . }}: "true"
{{- end }}
{{- end }}

{{- define "ms.selector" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/part-of: mini-switch
{{- end }}

{{/* Pod Security "restricted": no root, sin escalar privilegios, sin capacidades, seccomp del runtime. */}}
{{- define "ms.podSecurity" -}}
runAsNonRoot: true
runAsUser: {{ .c.uid }}
runAsGroup: {{ .c.gid | default .c.uid }}
fsGroup: {{ .c.fsGroup | default (.c.gid | default .c.uid) }}
seccompProfile:
  type: RuntimeDefault
{{- end }}

{{- define "ms.containerSecurity" -}}
allowPrivilegeEscalation: false
readOnlyRootFilesystem: {{ .c.readOnlyRoot | default false }}
capabilities:
  drop: ["ALL"]
{{- end }}

{{- define "ms.image" -}}
{{- $img := .c.image -}}
{{- if hasPrefix "mini-switch/" $img -}}{{ $.root.Values.registry }}{{ trimPrefix "mini-switch" $img }}:{{ $.root.Values.tag }}{{- else -}}{{ $img }}{{- end -}}
{{- end }}

{{/* Material mTLS de la identidad (scripts/dev-pki.sh): el directorio raiz + db/<rol>/ por cada rol de base. */}}
{{- define "ms.pkiVolume" -}}
- name: pki
  projected:
    defaultMode: 0440
    sources:
      - secret:
          name: pki-{{ .c.pki.identity }}
{{- range .c.pki.dbRoles }}
      - secret:
          name: pki-{{ $.c.pki.identity }}-db-{{ . | replace "_" "-" }}
          items:
            - { key: cert.pem, path: db/{{ . }}/cert.pem }
            - { key: key.pem, path: db/{{ . }}/key.pem }
            - { key: key.pk8, path: db/{{ . }}/key.pk8 }
{{- end }}
{{- end }}
