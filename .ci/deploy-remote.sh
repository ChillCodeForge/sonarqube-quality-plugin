#!/bin/sh
# The file steps of .ci/deploy.sh, run on the host that holds SonarQube's plugin
# directory: prepare <sha> | install <sha> | restore | finish <sha>
#
# SonarQube does not start with two JARs of one plugin key, so no step ever
# leaves the directory with anything but exactly one JAR of this plugin. The
# plugin lives under the stable name sonarqube-quality-plugin.jar. Deploys up to
# plugin 1.2.0 installed it as sonarqube-quality-plugin-1.0.0-SNAPSHOT.jar; the
# first deploy renames that file (one atomic rename) before it installs the new
# JAR, and a restore renames it back. The backup keeps the previous JAR's name.
set -eu

action="$1"
expected_sha="${2:-}"
plugins="/mnt/docker/volume/sonarqube/plugins"
target="${plugins}/sonarqube-quality-plugin.jar"
legacy="${plugins}/sonarqube-quality-plugin-1.0.0-SNAPSHOT.jar"
candidate="/home/omarchy/.cache/sonarqube-plugin-deploy/candidate.jar"

sha_of() {
  sudo -n sha256sum "$1" | awk '{print $1}'
}

# Written next to the destination and renamed, so the destination is never half
# a JAR; the temporary name does not end in .jar, so SonarQube never loads it.
put() {
  sudo -n install -o ansible -g ansible -m 0644 "$1" "$2.new"
  sudo -n mv -f "$2.new" "$2"
}

# Whether a path under the plugins directory exists. Asked as root: the deploy user
# cannot even traverse the directory. An answer other than yes or no (sudo failed)
# stops the deploy instead of reading as "absent".
present() {
  # shellcheck disable=SC2016 # $1 expands in the root shell
  answer=$(sudo -n sh -c 'if [ -e "$1" ]; then echo yes; else echo no; fi' sh "$1") || answer=
  case "${answer}" in
    yes) return 0 ;;
    no) return 1 ;;
  esac
  echo "Cannot check ${1##*/} as root; stopping" >&2
  exit 1
}

# The one installed JAR. Both names at once (left by hand or by an older deploy)
# would keep SonarQube from starting; which one is right is not guessed.
installed() {
  if present "${target}" && present "${legacy}"; then
    echo "Refusing to deploy: both ${target##*/} and ${legacy##*/} are installed; remove the wrong one by hand" >&2
    return 1
  fi
  if present "${target}"; then
    echo "${target}"
  elif present "${legacy}"; then
    echo "${legacy}"
  else
    echo "Refusing to deploy: no installed plugin JAR; install it once by hand" >&2
    return 1
  fi
}

# The backup prepare made, named after the JAR it copies.
backup_of_previous() {
  if present "${target}.previous" && present "${legacy}.previous"; then
    echo "Two backups exist; restore by hand" >&2
    return 1
  fi
  if present "${target}.previous"; then
    echo "${target}.previous"
  elif present "${legacy}.previous"; then
    echo "${legacy}.previous"
  else
    echo "No backup to restore" >&2
    return 1
  fi
}

case "${action}" in
  prepare)
    test "$(sha_of "${candidate}")" = "${expected_sha}"
    current=$(installed)
    for name in "${target}" "${legacy}"; do
      if [ "${name}" != "${current}" ] && present "${name}.previous"; then
        echo "Refusing to deploy: ${name##*/}.previous is left from an earlier deploy; restore or remove it by hand" >&2
        exit 1
      fi
    done
    sudo -n cp "${current}" "${current}.previous"
    test "$(sha_of "${current}.previous")" = "$(sha_of "${current}")"
    ;;
  install)
    if present "${legacy}"; then
      sudo -n mv "${legacy}" "${target}"
    fi
    put "${candidate}" "${target}"
    rm -f "${candidate}"
    ;;
  restore)
    backup=$(backup_of_previous)
    previous="${backup%.previous}"
    if [ "${previous}" = "${legacy}" ] && present "${target}"; then
      put "${backup}" "${target}"
      sudo -n mv "${target}" "${legacy}"
    else
      put "${backup}" "${previous}"
    fi
    test "$(installed)" = "${previous}"
    test "$(sha_of "${previous}")" = "$(sha_of "${backup}")"
    ;;
  finish)
    test "$(installed)" = "${target}"
    test "$(sha_of "${target}")" = "${expected_sha}"
    sudo -n rm -f "${target}.previous" "${legacy}.previous"
    ;;
  *)
    echo "Unknown action: ${action}" >&2
    exit 2
    ;;
esac
