"""Runs .ci/deploy.sh against stand-ins for both hosts: a directory for the plugin
host and a small fake of the Swarm service for the manager."""

import hashlib
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
# The stable name since plugin 1.3.0, and the fixed name every deploy before used.
JAR = "sonarqube-quality-plugin.jar"
LEGACY = "sonarqube-quality-plugin-1.0.0-SNAPSHOT.jar"
# What the plugin directory holds before the first deploy after the rename, and
# before every deploy after that.
FIRST = {LEGACY: "old\n"}
LATER = {JAR: "old\n"}
VERSION = re.search(
    r"<artifactId>sonarqube-quality-plugin</artifactId>\s*<version>([^<]+)</version>",
    (ROOT / "backend/pom.xml").read_text(),
).group(1)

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
# goes wrong. A restart records every JAR SonarQube would find, joined by "+".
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
      sed "s#/mnt/docker/volume#$FAKE/locked/volume#; s#/home/omarchy#$FAKE/home#" | sh -c "$cmd" || exit 1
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
        jars=
        for jar in "$FAKE"/volume/sonarqube/plugins/*.jar; do
          [ ! -e "$jar" ] || jars="$jars+$(cat "$jar")"
        done
        echo "${jars#+}" >> "$FAKE/loaded"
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

# The plugin host's deploy user cannot traverse the plugin directory: the script
# sees it as $FAKE/locked/volume/..., which does not exist, and only this fake sudo
# maps it to the real $FAKE/volume/... (works for a root test run too). It also
# drops the owner, which only exists on the real host, refuses to write straight
# into a JAR name, fails a command that matches FAIL_SUDO, and records after each
# command how many JARs the plugin directory holds.
SUDO = r"""#!/bin/sh
shift
# shellcheck disable=SC2254 # FAIL_SUDO is a pattern
[ -z "$FAIL_SUDO" ] || case "$*" in *$FAIL_SUDO*) exit 1 ;; esac
for arg do
  shift
  set -- "$@" "$(printf '%s' "$arg" | sed "s#$FAKE/locked/#$FAKE/#g")"
done
case "$1" in
  install)
    shift 5
    case "$4" in *.jar) exit 6 ;; esac
    set -- install "$@" ;;
  cp) [ -z "$TAMPER_BACKUP" ] || { echo changed > "$3"; exit 0; } ;;
esac
"$@"
status=$?
count=0
for jar in "$FAKE"/volume/sonarqube/plugins/*.jar; do
  [ ! -e "$jar" ] || count=$((count + 1))
done
echo "$count $*" >> "$FAKE/jars"
exit "$status"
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
    "TAMPER_RESTART TAMPER_UPLOAD TAMPER_BACKUP STOPPED FAIL_SUDO"
).split()


class DeployTest(unittest.TestCase):
    def setUp(self, start=None):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp)
        self.plugins = self.tmp / "volume/sonarqube/plugins"
        for directory in ("bin", "home", "userhome", "work/backend/target"):
            (self.tmp / directory).mkdir(parents=True)
        self.plugins.mkdir(parents=True)
        shutil.copytree(ROOT / ".ci", self.tmp / "work/.ci")
        artifact = self.tmp / f"work/backend/target/sonarqube-quality-plugin-{VERSION}.jar"
        artifact.write_text("new\n")
        for name, content in (FIRST if start is None else start).items():
            (self.plugins / name).write_text(content)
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

    def fresh(self, start=None):
        self.doCleanups()
        self.setUp(start)

    def loaded(self):
        """The plugins SonarQube found at each restart ("a+b" for two JARs)."""
        path = self.tmp / "loaded"
        return path.read_text().splitlines() if path.exists() else []

    def files(self):
        return {path.name: path.read_text() for path in self.plugins.iterdir()}

    def jars(self):
        """The files SonarQube would load: every *.jar of the plugin directory."""
        return {name: text for name, text in self.files().items() if name.endswith(".jar")}

    def assert_one_jar_throughout(self):
        """After every command run as root, and at every restart, exactly one JAR."""
        counts = (self.tmp / "jars").read_text().splitlines()
        self.assertTrue(counts)
        self.assertEqual([line for line in counts if not line.startswith("1 ")], [])
        self.assertEqual([jars for jars in self.loaded() if jars.count("+") or not jars], [])

    def test_installs_the_plugin_and_restarts_once(self):
        """The first deploy after the rename and every later one end with one JAR."""
        for start in (FIRST, LATER):
            with self.subTest(start=start):
                self.fresh(start)
                result = self.deploy()

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(self.loaded(), ["new"])
                self.assertEqual(self.files(), {JAR: "new\n"})
                self.assertIn(hashlib.sha256(b"new\n").hexdigest(), result.stdout)
                self.assert_one_jar_throughout()

    def test_deploys_the_artifact_of_the_pom_version(self):
        script = (ROOT / ".ci/deploy.sh").read_text()

        self.assertIn(f'artifact="backend/target/sonarqube-quality-plugin-{VERSION}.jar"', script)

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
        """Under its previous name: a failed first deploy leaves the fixed name again."""
        failures = {
            "install fails": {"FAIL_FILES": "install"},
            "copy fails after the rename": {"FAIL_SUDO": "0644 *candidate.jar"},
            "connection lost after install": {"LOSE_FILES": "install"},
            "update fails": {"FAIL_RESTART": "1"},
            "Swarm rolls back": {"ROLLBACK_RESTART": "1"},
            "old task keeps running": {"STUCK_RESTART": "1"},
            "SonarQube never gets up": {"DOWN_RESTART": "1"},
            "installed JAR differs": {"TAMPER_RESTART": "1"},
            "finish fails": {"FAIL_FILES": "finish"},
        }
        for start in (FIRST, LATER):
            for name, switches in failures.items():
                with self.subTest(name, start=start):
                    self.fresh(start)
                    result = self.deploy(**switches)

                    self.assertNotEqual(result.returncode, 0)
                    self.assertEqual(self.loaded()[-1], "old")
                    self.assertEqual(self.jars(), start)
                    self.assertIn("Previous plugin restored", result.stderr)
                    self.assert_one_jar_throughout()

    def test_says_so_when_the_restore_fails(self):
        for switches in ({"FAIL_FILES": "restore"}, {"DOWN_RESTART": "2"}):
            with self.subTest(switches):
                self.fresh()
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
        for start in (FIRST, LATER):
            for name, switches in failures.items():
                with self.subTest(name, start=start):
                    self.fresh(start)
                    result = self.deploy(**switches)

                    self.assertNotEqual(result.returncode, 0)
                    self.assertEqual(self.loaded(), [])
                    self.assertEqual(self.jars(), start)

    def test_refuses_a_leftover_it_cannot_resolve(self):
        """Both names (SonarQube would not start), no JAR, or a backup under the other name."""
        leftovers = {
            "both names": ({LEGACY: "old\n", JAR: "other\n"}, "both"),
            "no plugin": ({}, "install it once by hand"),
            "backup of the fixed name": ({JAR: "old\n", LEGACY + ".previous": "older\n"}, "left"),
            "backup of the stable name": ({LEGACY: "old\n", JAR + ".previous": "older\n"}, "left"),
        }
        for name, (start, reason) in leftovers.items():
            with self.subTest(name):
                self.fresh(start)
                result = self.deploy()

                self.assertNotEqual(result.returncode, 0)
                self.assertIn(reason, result.stderr)
                self.assertEqual(self.loaded(), [])
                self.assertEqual(self.files(), start)

    def test_a_check_that_sudo_cannot_answer_stops_the_deploy(self):
        """A failing sudo is no "absent": nothing changes and SonarQube is not restarted."""
        for start in (FIRST, LATER):
            with self.subTest(start=start):
                self.fresh(start)
                result = self.deploy(FAIL_SUDO="sh -c")

                self.assertNotEqual(result.returncode, 0)
                self.assertIn("Cannot check", result.stderr)
                self.assertEqual(self.loaded(), [])
                self.assertEqual(self.files(), start)

    def test_replaces_a_stale_backup_of_the_same_name(self):
        """A backup left by a killed deploy of the installed JAR is simply taken anew."""
        for start in (FIRST, LATER):
            with self.subTest(start=start):
                stale = {**start, next(iter(start)) + ".previous": "stale\n"}
                self.fresh(stale)
                result = self.deploy()

                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(self.files(), {JAR: "new\n"})

    def test_deploys_with_and_without_the_former_upload_token_mount(self):
        """The plugin no longer reads the upload token, so its Swarm secret may stay or go."""
        for mounted in ("chillcode_mutation_upload_token", "other", ""):
            with self.subTest(mounted=mounted):
                self.fresh()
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
