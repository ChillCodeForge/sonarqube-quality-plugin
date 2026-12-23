#!/bin/sh
# Installs the plugin JAR and restarts SonarQube with it. Two hosts take part:
# SonarQube and its plugin directory are on infra-swarm, a Swarm worker, and
# only the manager core-swarm accepts service commands. If anything fails after
# the JAR was replaced, the previous one is put back and SonarQube restarted.
set -eu

artifact="backend/target/sonarqube-quality-plugin-1.2.0.jar"
plugin_host="omarchy@192.168.178.30"
swarm_host="omarchy@192.168.178.32"
service="sonarqube_sonarqube-app"
upload_token_file="chillcode_mutation_upload_token"
stage_dir="/home/omarchy/.cache/sonarqube-plugin-deploy"
status_url="https://sonar.chillcode.de/api/system/status"
replacing=false

test -f "${artifact}"
test -n "${DEPLOY_KEY_B64}"
test -n "${SWARM_KEY_B64}"

apk add --no-cache curl openssh-client >/dev/null
mkdir -p ~/.ssh
umask 077
echo "${DEPLOY_KEY_B64}" | base64 -d > ~/.ssh/plugin_host
echo "${SWARM_KEY_B64}" | base64 -d > ~/.ssh/swarm_host
install -m 600 .ci/infra-swarm-known_hosts ~/.ssh/known_hosts

on_plugin_host() {
  ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o IdentitiesOnly=yes \
    -i ~/.ssh/plugin_host "${plugin_host}" "$@"
}

plugin_files() {
  on_plugin_host "sh -s -- $*" < .ci/deploy-remote.sh
}

# The key for the manager may be limited to exactly the commands sent here:
# keep them constant, and update that list on core-swarm when one changes.
# The limit covers an update that never converges.
on_swarm() {
  timeout 600 ssh -n -o BatchMode=yes -o StrictHostKeyChecking=yes -o IdentitiesOnly=yes \
    -i ~/.ssh/swarm_host "${swarm_host}" "sudo -n docker service $1 ${service}"
}

running_tasks() {
  tasks=$(on_swarm "ps --filter desired-state=running --format '{{.ID}}|{{.CurrentState}}'") || return 1
  printf '%s\n' "${tasks}" | awk -F'|' '$2 ~ /^Running/ {print $1}'
}

update_state() {
  on_swarm "inspect --format '{{if .UpdateStatus}}{{.UpdateStatus.State}}{{end}}'"
}

# A task that ran before the update must be gone and a new one must run.
replaced() {
  [ -n "$2" ] || return 1
  for task in $1; do
    if printf '%s\n' "$2" | grep -Fqx "${task}"; then
      return 1
    fi
  done
}

restart_sonarqube() {
  before=$(running_tasks) || return 1
  on_swarm "update --force" >/dev/null || return 1
  deadline=$(($(date +%s) + 300))
  while :; do
    state=$(update_state) || state=unknown
    case "${state}" in
      rollback_*) return 1 ;;
      completed)
        now=$(running_tasks) || now=
        if replaced "${before}" "${now}" \
          && curl -fsS -m 10 "${status_url}" 2>/dev/null | grep -Fq '"status":"UP"'; then
          return 0
        fi
        ;;
    esac
    [ "$(date +%s)" -lt "${deadline}" ] || return 1
    sleep 5
  done
}

leave() {
  code=$?
  trap - EXIT HUP INT TERM
  if [ "${replacing}" = true ]; then
    echo "Deploy failed, restoring the previous plugin" >&2
    if plugin_files restore && restart_sonarqube; then
      echo "Previous plugin restored" >&2
    else
      echo "RESTORE FAILED: check SonarQube and its plugin directory on ${plugin_host}" >&2
    fi
  fi
  exit "${code}"
}

# Before SonarQube is touched: the manager must accept the reading commands, and
# the service must mount the upload token. A stopped SonarQube is no obstacle.
running_tasks >/dev/null
update_state >/dev/null
mounted=$(on_swarm "inspect --format '{{range .Spec.TaskTemplate.ContainerSpec.Secrets}}{{println .File.Name}}{{end}}'")
if ! printf '%s\n' "${mounted}" | grep -Fxq "${upload_token_file}"; then
  echo "${service} does not mount /run/secrets/${upload_token_file}; see README, Deployment from Drone" >&2
  exit 1
fi

artifact_sha=$(sha256sum "${artifact}" | awk '{print $1}')
on_plugin_host "install -d -m 700 '${stage_dir}' && rm -f '${stage_dir}/candidate.jar'"
scp -o BatchMode=yes -o StrictHostKeyChecking=yes -o IdentitiesOnly=yes \
  -i ~/.ssh/plugin_host "${artifact}" "${plugin_host}:${stage_dir}/candidate.jar"

plugin_files prepare "${artifact_sha}"
trap leave EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM
replacing=true
plugin_files install "${artifact_sha}"
restart_sonarqube
plugin_files finish "${artifact_sha}"
replacing=false
echo "Plugin ${artifact_sha} is live"
