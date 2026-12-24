"""Runs .ci/deploy.sh against stand-ins for both hosts: a directory for the plugin
host and a small fake of the Swarm service for the manager."""

import hashlib
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
JAR = "sonarqube-quality-plugin-1.0.0-SNAPSHOT.jar"

SERVICE = "sonarqube_sonarqube-app"
SWARM_COMMANDS = {
    f"sudo -n docker service {command} {SERVICE}"
    for command in (
        "ps --filter desired-state=running --format '{{.ID}}|{{.CurrentState}}'",
        "inspect --format '{{if .UpdateStatus}}{{.UpdateStatus.State}}{{end}}'",
        "update --force",
    )
}

# FAIL_FILES fails a file step before it runs, LOSE_FILES after it ran. The
# *_RESTART variables name the restart (1 is the deploy, 2 the restore) that
# goes wrong.
SSH = r"""#!/bin/sh
stdin=open
while :; do case "$1" in -n) stdin=closed; shift ;; -o|-i) shift 2 ;; *) break ;; esac; done
host="$1"; shift
echo "$host $*" >> "$FAKE/calls"
restarts=$(cat "$FAKE/restarts")
case "$host" in
  *.30)
    step=$(printf '%s' "$*" | sed -n 's/^sh -s -- \([a-z]*\).*/\1/p')
    [ -z "$step" ] || [ "$step" != "$FAIL_FILES" ] || exit 1
    cmd=$(printf '%s' "$*" | sed "s#/home/omarchy#$FAKE/home#g")
    if [ -n "$step" ]; then
      sed "s#/mnt/docker/volume#$FAKE/volume#; s#/home/omarchy#$FAKE/home#" | sh -c "$cmd" || exit 1
    else
      sh -c "$cmd" || exit 1
    fi
    [ -z "$step" ] || [ "$step" != "$LOSE_FILES" ] ;;
  *.32)
    [ "$stdin" = closed ] || exit 8
    [ -z "$REFUSE" ] || case "$*" in *"$REFUSE"*) exit 7 ;; esac
    case "$*" in
      *" update --force "*)
        restarts=$((restarts + 1)); echo "$restarts" > "$FAKE/restarts"
        cat "$PLUGIN" >> "$FAKE/loaded"
        [ "$restarts" != "$TAMPER_RESTART" ] || echo changed > "$PLUGIN"
        [ "$restarts" != "$FAIL_RESTART" ] ;;
      *UpdateStatus*)
        [ "$restarts" != "$ROLLBACK_RESTART" ] || { echo rollback_completed; exit 0; }
        echo completed ;;
      *.File.Name*) echo "$TOKEN_FILE" ;;
      *.SecretName*) echo some_secret ;;
      *" ps "*)
        [ "$restarts" != "$STUCK_RESTART" ] || echo "task0|Running 1 hour ago"
        [ -n "$STOPPED" ] && [ "$restarts" = 0 ] || echo "task$restarts|Running 1 second ago" ;;
      *) exit 9 ;;
    esac ;;
esac
"""

SCP = r"""#!/bin/sh
while :; do case "$1" in -o|-i) shift 2 ;; *) break ;; esac; done
to=$(printf '%s' "${2#*:}" | sed "s#/home/omarchy#$FAKE/home#")
cp "$1" "$to"
[ -z "$TAMPER_UPLOAD" ] || echo changed > "$to"
"""

# Drops the owner, which only exists on the real host, and refuses to write
# straight into the live JAR.
SUDO = r"""#!/bin/sh
shift
case "$1" in
  install)
    shift 5
    [ "$4" != "$PLUGIN" ] || exit 6
    set -- install "$@" ;;
  cp) [ -z "$TAMPER_BACKUP" ] || { echo changed > "$3"; exit 0; } ;;
esac
exec "$@"
"""

# SonarQube answers STARTING once after each restart, and for good at DOWN_RESTART.
CURL = r"""#!/bin/sh
restarts=$(cat "$FAKE/restarts")
if [ "$restarts" = "$DOWN_RESTART" ] || [ ! -e "$FAKE/asked$restarts" ]; then
  touch "$FAKE/asked$restarts"; echo '{"status":"STARTING"}'
else
  echo '{"status":"UP"}'
fi
"""

# Every look at the clock is 100 seconds later than the last.
DATE = r"""#!/bin/sh
now=$(($(cat "$FAKE/clock") + 100)); echo "$now" > "$FAKE/clock"; echo "$now"
"""

STUBS = {
    "ssh": SSH,
    "scp": SCP,
    "sudo": SUDO,
    "curl": CURL,
    "date": DATE,
    "apk": "#!/bin/sh\n",
    "sleep": "#!/bin/sh\n",
}
SWITCHES = (
    "FAIL_FILES LOSE_FILES REFUSE FAIL_RESTART ROLLBACK_RESTART STUCK_RESTART DOWN_RESTART "
    "TAMPER_RESTART TAMPER_UPLOAD TAMPER_BACKUP STOPPED"
).split()


class DeployTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp)
        self.plugins = self.tmp / "volume/sonarqube/plugins"
        for directory in ("bin", "home", "userhome", "work/backend/target"):
            (self.tmp / directory).mkdir(parents=True)
        self.plugins.mkdir(parents=True)
        shutil.copytree(ROOT / ".ci", self.tmp / "work/.ci")
        artifact = self.tmp / "work/backend/target/sonarqube-quality-plugin-1.2.0.jar"
        artifact.write_text("new\n")
        (self.plugins / JAR).write_text("old\n")
        (self.tmp / "restarts").write_text("0\n")
        (self.tmp / "clock").write_text("0\n")
        for name, body in STUBS.items():
            stub = self.tmp / "bin" / name
            stub.write_text(body)
            stub.chmod(0o755)

    def deploy(self, **overrides):
        env = {
            "PATH": f"{self.tmp / 'bin'}:{os.environ['PATH']}",
            "HOME": str(self.tmp / "userhome"),
            "FAKE": str(self.tmp),
            "PLUGIN": str(self.plugins / JAR),
            "DEPLOY_KEY_B64": "a2V5",
            "SWARM_KEY_B64": "a2V5",
            # The secret file the service mounts; the deploy must not care.
            "TOKEN_FILE": "chillcode_mutation_upload_token",
            **dict.fromkeys(SWITCHES, ""),
            **overrides,
        }
        return subprocess.run(
            ["sh", ".ci/deploy.sh"],
            cwd=self.tmp / "work",
            env=env,
            capture_output=True,
            text=True,
            timeout=60,
            check=False,
        )

    def loaded(self):
        """The plugin SonarQube found at each restart."""
        path = self.tmp / "loaded"
        return path.read_text().split() if path.exists() else []

    def files(self):
        return {path.name: path.read_text() for path in self.plugins.iterdir()}

    def test_installs_the_plugin_and_restarts_once(self):
        result = self.deploy()

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.loaded(), ["new"])
        self.assertEqual(self.files(), {JAR: "new\n"})
        self.assertIn(hashlib.sha256(b"new\n").hexdigest(), result.stdout)

    def test_starts_a_stopped_sonarqube(self):
        result = self.deploy(STOPPED="1")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.loaded(), ["new"])

    def test_sends_exactly_the_commands_the_key_allows(self):
        """core-swarm compares them as text, so any change here needs one there."""
        self.deploy()

        calls = [line.split(" ", 1) for line in (self.tmp / "calls").read_text().splitlines()]
        sent = {command for host, command in calls if host == "omarchy@192.168.178.32"}
        self.assertEqual(sent, SWARM_COMMANDS)
        self.assertFalse([c for host, c in calls if host.endswith(".30") and "docker service" in c])

    def test_restores_the_previous_plugin_after_any_failure(self):
        failures = {
            "install fails": {"FAIL_FILES": "install"},
            "connection lost after install": {"LOSE_FILES": "install"},
            "update fails": {"FAIL_RESTART": "1"},
            "Swarm rolls back": {"ROLLBACK_RESTART": "1"},
            "old task keeps running": {"STUCK_RESTART": "1"},
            "SonarQube never gets up": {"DOWN_RESTART": "1"},
            "installed JAR differs": {"TAMPER_RESTART": "1"},
        }
        for name, switches in failures.items():
            with self.subTest(name):
                self.doCleanups()
                self.setUp()
                result = self.deploy(**switches)

                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(self.loaded()[-1], "old")
                self.assertEqual(self.files()[JAR], "old\n")
                self.assertIn("Previous plugin restored", result.stderr)

    def test_says_so_when_the_restore_fails(self):
        for switches in ({"FAIL_FILES": "restore"}, {"DOWN_RESTART": "2"}):
            with self.subTest(switches):
                self.doCleanups()
                self.setUp()
                result = self.deploy(FAIL_RESTART="1", **switches)

                self.assertNotEqual(result.returncode, 0)
                self.assertIn("RESTORE FAILED", result.stderr)

    def test_touches_nothing_when_a_check_fails(self):
        failures = {
            "no swarm key": {"SWARM_KEY_B64": ""},
            "manager refuses ps": {"REFUSE": " ps "},
            "manager refuses the update state": {"REFUSE": "UpdateStatus"},
            "upload damaged": {"TAMPER_UPLOAD": "1"},
            "backup damaged": {"TAMPER_BACKUP": "1"},
        }
        for name, switches in failures.items():
            with self.subTest(name):
                self.doCleanups()
                self.setUp()
                result = self.deploy(**switches)

                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(self.loaded(), [])
                self.assertEqual(self.files()[JAR], "old\n")

    def test_deploys_with_and_without_the_former_upload_token_mount(self):
        """The plugin no longer reads the upload token, so its Swarm secret may stay or go."""
        for mounted in ("chillcode_mutation_upload_token", "other", ""):
            with self.subTest(mounted=mounted):
                self.doCleanups()
                self.setUp()
                result = self.deploy(TOKEN_FILE=mounted)

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(self.loaded(), ["new"])
                self.assertEqual(self.files(), {JAR: "new\n"})

    def test_never_reads_or_changes_the_service_secrets(self):
        result = self.deploy(REFUSE="Secrets")

        self.assertEqual(result.returncode, 0, result.stderr)
        calls = (self.tmp / "calls").read_text()
        self.assertNotIn("Secrets", calls)
        self.assertNotIn("secret", calls)


if __name__ == "__main__":
    unittest.main()
