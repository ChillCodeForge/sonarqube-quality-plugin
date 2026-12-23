#!/bin/sh
# The file steps of .ci/deploy.sh, run on the host that holds SonarQube's plugin
# directory: prepare <sha> | install <sha> | restore | finish <sha>
set -eu

action="$1"
expected_sha="${2:-}"
target="/mnt/docker/volume/sonarqube/plugins/sonarqube-quality-plugin-1.0.0-SNAPSHOT.jar"
backup="${target}.previous"
candidate="/home/omarchy/.cache/sonarqube-plugin-deploy/candidate.jar"

sha_of() {
  sudo -n sha256sum "$1" | awk '{print $1}'
}

# Written next to the target and renamed, so the target is never half a JAR.
put() {
  sudo -n install -o ansible -g ansible -m 0644 "$1" "${target}.new"
  sudo -n mv -f "${target}.new" "${target}"
}

case "${action}" in
  prepare)
    test "$(sha_of "${candidate}")" = "${expected_sha}"
    sudo -n cp "${target}" "${backup}"
    test "$(sha_of "${backup}")" = "$(sha_of "${target}")"
    ;;
  install)
    put "${candidate}"
    rm -f "${candidate}"
    ;;
  restore)
    put "${backup}"
    test "$(sha_of "${target}")" = "$(sha_of "${backup}")"
    ;;
  finish)
    test "$(sha_of "${target}")" = "${expected_sha}"
    sudo -n rm -f "${backup}"
    ;;
  *)
    echo "Unknown action: ${action}" >&2
    exit 2
    ;;
esac
