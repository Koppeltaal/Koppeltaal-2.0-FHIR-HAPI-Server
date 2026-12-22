#!/usr/bin/env bash
# Run inside Auto Deploy, before Helm changes the Deployment or replaces its application secret.
set -euo pipefail
fail() { echo "$*" >&2; exit 1; }

release=$CI_ENVIRONMENT_NAME
case "$CI_JOB_NAME/$release" in
  staging/staging) database=hapi_fhir_server_staging; profile=staging ;;
  production_manual/production) database=hapi_fhir_server; profile=prd ;;
  *) fail 'Only the manual staging and production jobs can run this upgrade' ;;
esac
[[ $CI_COMMIT_BRANCH == "$CI_DEFAULT_BRANCH" && ${HELM_RELEASE_NAME:-$CI_ENVIRONMENT_SLUG} == "$release" ]] ||
  fail 'Unexpected branch or Helm release'
[[ ${K8S_SECRET_SPRING_PROFILES_ACTIVE:-} == "$profile" && -z ${DB_MIGRATE:-} ]] ||
  fail 'Check the Spring profile and remove conflicting DB_MIGRATE hooks'
[[ $HAPI_CLI_IMAGE == "$CI_REGISTRY_IMAGE/hapi-migration:$CI_COMMIT_SHA@"* && ${HAPI_CLI_IMAGE##*@} =~ ^sha256:[a-f0-9]{64}$ ]] ||
  fail 'Missing migration image digest for this commit'

auto-deploy use_kube_context
namespace=${KUBE_NAMESPACE:-$(kubectl config view --minify -o jsonpath='{..namespace}')}
[[ $namespace == "$CI_PROJECT_PATH_SLUG-$release" ]] || fail 'Unexpected Kubernetes namespace'
kube() { kubectl -n "$namespace" "$@"; }
secret=$(kube get deployment "$release" -o jsonpath='{.spec.template.spec.containers[0].envFrom[0].secretRef.name}')
[[ $secret == "$release-secret" ]] || fail 'Unexpected application secret'
url_hash=$(printf %s "${K8S_SECRET_SPRING_DATASOURCE_URL:?}" | sha256sum | cut -d' ' -f1)
auto-deploy create_secret

run_job() {
  local job state
  job=$(kube create -o name -f - <<YAML
apiVersion: batch/v1
kind: Job
metadata:
  generateName: hapi-migration-
spec:
  backoffLimit: 0
  activeDeadlineSeconds: 2700
  ttlSecondsAfterFinished: 3600
  template:
    spec:
      restartPolicy: Never
      automountServiceAccountToken: false
      imagePullSecrets:
        - name: gitlab-registry-$CI_PROJECT_PATH_SLUG
      containers:
        - name: hapi-cli
          image: $HAPI_CLI_IMAGE
          args: ["$1", "$database"]
          securityContext:
            runAsNonRoot: true
            allowPrivilegeEscalation: false
            capabilities: {drop: ["ALL"]}
          resources:
            requests: {cpu: 250m, memory: 512Mi}
            limits: {memory: 2Gi}
          env:
            - name: EXPECTED_URL_SHA256
              value: "$url_hash"
            - name: SPRING_DATASOURCE_URL
              valueFrom: {secretKeyRef: {name: $secret, key: SPRING_DATASOURCE_URL}}
            - name: SPRING_DATASOURCE_USERNAME
              valueFrom: {secretKeyRef: {name: $secret, key: SPRING_DATASOURCE_USERNAME}}
            - name: SPRING_DATASOURCE_PASSWORD
              valueFrom: {secretKeyRef: {name: $secret, key: SPRING_DATASOURCE_PASSWORD}}
YAML
) || fail 'Could not create migration job'
  echo "Waiting for $job ($1)" >&2
  while true; do
    state=$(kube get "$job" -o jsonpath='{.status.conditions[?(@.status=="True")].type}') ||
      fail "Could not determine the status of $job"
    case "$state" in
      *Complete*) kube logs "$job"; return ;;
      *Failed*) fail "$job failed. Inspect the pod logs in $namespace and the schema before retrying." ;;
    esac
    sleep 4
  done
}

version=$(run_job --check)
case "$version" in
  9.0) echo 'HAPI 9 schema verified. Continuing with Auto Deploy.' ;;
  8.2)
    echo "Stopping $release before the offline migration"
    kube scale "deployment/$release" --replicas=0
    kube wait --for=delete pod -l "release=$release,tier=web" --timeout=5m
    run_job --apply
    ;;
  *) fail 'Unexpected migration check result' ;;
esac
