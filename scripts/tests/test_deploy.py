"""Runs .ci/deploy.sh against stand-ins for both hosts: a directory for the plugin
host and a small fake of the Swarm service for the manager."""

import hashlib
import os
import shutil
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
JAR = "sonarqube-quality-plugin-1.0.0-SNAPSHOT.jar"

SSH = r"""#!/bin/sh
# Options end at the host; the rest is the remote command.
while :; do case "$1" in -n) shift ;; -o|-i) shift 2 ;; *) break ;; esac; done
host="$1"; shift
echo "$host $*" >> "$FAKE/calls"
case "$host" in
  *.30)
    case "$*" in "sh -s -- $FAIL_FILES"*) [ -z "$FAIL_FILES" ] || exit 1 ;; esac
    sed "s#/mnt/docker/volume#$FAKE/volume#; s#/home/omarchy#$FAKE/home#" > "$FAKE/script" <&0
    cmd=$(printf '%s' "$*" | sed "s#/home/omarchy#$FAKE/home#g")
    sh -c "$cmd" < "$FAKE/script" ;;
  *.32)
    case "$*" in
      *" update --force "*)
        n=$(($(cat "$FAKE/restarts") + 1)); echo "$n" > "$FAKE/restarts"
        cat "$FAKE/volume/sonarqube/plugins/JAR" >> "$FAKE/loaded"
        [ "$n" != "$FAIL_RESTART" ] ;;
      *UpdateStatus*)
        if [ "$(cat "$FAKE/restarts")" = "$ROLLBACK_RESTART" ]; then echo rollback_completed; else echo completed; fi ;;
      *Secrets*) echo "$SECRETS" ;;
      *" ps "*) echo "task$(cat "$FAKE/restarts")|Running 1 second ago" ;;
      *) exit 9 ;;
    esac ;;
esac
""".replace("JAR", JAR)

SCP = r"""#!/bin/sh
while :; do case "$1" in -o|-i) shift 2 ;; *) break ;; esac; done
cp "$1" "$(printf '%s' "${2#*:}" | sed "s#/home/omarchy#$FAKE/home#")"
"""

SUDO = r"""#!/bin/sh
shift
if [ "$1" = install ]; then shift 5; set -- install "$@"; fi
exec "$@"
"""

STUBS = {
    "ssh": SSH,
    "scp": SCP,
    "sudo": SUDO,
    "apk": "#!/bin/sh\n",
    "sleep": "#!/bin/sh\n",
    "curl": "#!/bin/sh\necho '{\"status\":\"UP\"}'\n",
}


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
        for name, body in STUBS.items():
            stub = self.tmp / "bin" / name
            stub.write_text(textwrap.dedent(body))
            stub.chmod(0o755)

    def deploy(self, **overrides):
        env = {
            "PATH": f"{self.tmp / 'bin'}:{os.environ['PATH']}",
            "HOME": str(self.tmp / "userhome"),
            "FAKE": str(self.tmp),
            "DEPLOY_KEY_B64": "a2V5",
            "SWARM_KEY_B64": "a2V5",
            "SECRETS": "chillcode_mutation_upload_token",
            "FAIL_FILES": "",
            "FAIL_RESTART": "",
            "ROLLBACK_RESTART": "",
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

    def test_sends_service_commands_to_the_manager_only(self):
        self.deploy()

        calls = (self.tmp / "calls").read_text().splitlines()
        docker = [call for call in calls if "docker service" in call]
        self.assertTrue(docker)
        self.assertTrue(all(call.startswith("omarchy@192.168.178.32 ") for call in docker))
        self.assertEqual(len(set(docker)), 4)

    def test_restores_the_previous_plugin_when_the_update_fails(self):
        result = self.deploy(FAIL_RESTART="1")

        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.loaded(), ["new", "old"])
        self.assertEqual(self.files()[JAR], "old\n")
        self.assertIn("Previous plugin restored", result.stderr)

    def test_restores_the_previous_plugin_when_swarm_rolls_back(self):
        result = self.deploy(ROLLBACK_RESTART="1")

        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.loaded(), ["new", "old"])
        self.assertEqual(self.files()[JAR], "old\n")

    def test_restores_the_previous_plugin_when_the_last_check_fails(self):
        result = self.deploy(FAIL_FILES="finish")

        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.loaded(), ["new", "old"])
        self.assertEqual(self.files()[JAR], "old\n")

    def test_says_so_when_the_restore_fails(self):
        result = self.deploy(FAIL_RESTART="1", FAIL_FILES="restore")

        self.assertNotEqual(result.returncode, 0)
        self.assertIn("RESTORE FAILED", result.stderr)

    def test_touches_nothing_without_the_upload_secret(self):
        result = self.deploy(SECRETS="other")

        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.loaded(), [])
        self.assertEqual(self.files(), {JAR: "old\n"})

    def test_does_not_restart_when_the_backup_fails(self):
        result = self.deploy(FAIL_FILES="prepare")

        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.loaded(), [])
        self.assertEqual(self.files(), {JAR: "old\n"})


if __name__ == "__main__":
    unittest.main()
