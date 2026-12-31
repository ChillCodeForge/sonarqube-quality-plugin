# ChillCode SonarQube Quality Plugin

SonarQube plugin for mutation-testing data. It adds mutation metrics, a quality dashboard, a mutation-results page, report storage, an SVG badge endpoint, and an upload API for CI.

## Supported report inputs

| Report source | Upload input | Conversion needed |
|---|---|---|
| Stryker | Raw `mutation.json` | No. The plugin parses Stryker JSON directly. |
| PITest | Raw `mutations.xml` | No. The plugin parses PITest XML directly. |
| cargo-mutants | Raw `mutants.out/outcomes.json` | No. The plugin parses it directly; unviable mutants are left out of the score. |
| mutant (Ruby) 0.16+ | A session file from `.mutant/results/` | No. The plugin parses it directly; only `evil` mutations count, and locations are accurate at method granularity. |
| mutmut 3.x | `mutants/` artifacts from `mutmut run` | Yes. Use the bundled `scripts/mutmut_to_stryker.py` converter or wrapper. |
| Stryker.NET | Raw `mutation-report.json` (`--reporter json`) | No. Its files are listed relative to the report's `projectRoot`. |
| Stryker4s | Raw `report.json` | No. The plugin parses it directly. |
| Mull (C, C++) | The `Elements` reporter's JSON (`--reporters Elements`) | No. A mutant that crashed the program (`RuntimeError`) counts as killed, as in the score Mull prints. |
| Infection (PHP) | The JSON log (`logs.json`) | No. Errors and syntax errors count as killed, as in Infection's MSI. The score differs from the MSI with `timeoutsAsEscaped`, since a timeout counts as detected here, and in only-covered mode, whose log lists no uncovered mutants. |
| gremlins (Go) | The JSON file of `gremlins unleash --output` | No. Uncovered and timed out mutants are scored, so the score can differ from the test efficacy gremlins prints. |
| cosmic-ray (Python) | The output of `cosmic-ray dump` | No. A mutant whose tests could not be started is a runtime error, not killed. |
| mutation-test (shell and any other language) | The JUnit report (`-f junit`) | No. The language comes from each file's extension; a caught mutant shows its line and rule, not its replacement. |
| Stryker-compatible JSON | JSON with `schemaVersion` and `files` | No. The plugin parses it directly and names the tool from `framework.name`. |

Mull and Infection name each file by its absolute path, and their reports carry no project root to shorten it by, so an upload from CI shows the path of the CI checkout.

Raw mutmut JSON is **not** accepted. The bundled converter maps mutmut's on-disk metadata to the Stryker-compatible shape already handled by the plugin. mutmut does not retain one source location per mutation, so reported locations are accurate at function granularity.

## Compatibility

The Maven build targets Java 21 and SonarQube plugin API `13.5.0.4319`; its SonarQube dependency is `26.8.0.126808`. The deployed ChillCode stack currently uses SonarQube Community `26.9.0.129388`.

## Build

Build the frontend before packaging the plugin. The frontend build writes the two self-contained SonarQube page-extension bundles into `backend/src/main/resources/static/`. Those bundles are committed, so a backend-only change packages without rebuilding them.

The frontend needs Node 22 (CI uses `node:22.23.1`) and the ChillCode npm registry: the `@chillcode/*` packages and about half the lockfile resolve from `artifacts.chillcode.de`, so `npm ci` fails without `NPM_CONFIG_REGISTRY=https://artifacts.chillcode.de/npm/npm-virtual/`.

```bash
cd frontend
npm ci
npm run build

cd ../backend
mvn clean verify package
```

The artifact is `backend/target/sonarqube-quality-plugin-1.4.0.jar`.

## Install or upgrade

Replacing a SonarQube plugin JAR requires a SonarQube restart or stack redeployment. Plan a maintenance window: SonarQube is unavailable while it starts and loads the plugin.

1. Build the frontend and JAR as above.
2. Copy exactly one version of the plugin JAR into SonarQube's plugin directory, as `sonarqube-quality-plugin.jar`: two JARs of one plugin stop SonarQube from starting. The ChillCode Swarm deployment uses `/mnt/docker/volume/sonarqube/plugins/`, mounted at `/opt/sonarqube/extensions/plugins/`.
3. Ensure the persistent report directory exists and is writable by the SonarQube container user. The ChillCode deployment uses `/mnt/docker/volume/sonarqube/mutation-reports/`, mounted at `/opt/sonarqube/mutation-reports/`.
4. Redeploy or restart SonarQube through the configured `homelab-docker-compose/sonarqube/docker-compose.yaml` stack.
5. Verify the startup log reports the plugin loading, then open the project Quality Dashboard and Mutation Testing pages.

The runtime storage default is `/opt/sonarqube/mutation-reports`. Reports are stored under the `projectKey` and `branch` submitted with the upload request; those request parameters override report metadata.

### Deployment from Drone

The pipeline step `release-deploy-plugin` runs `.ci/deploy.sh`. It works on two hosts, both as the SSH user `omarchy`:

- `infra-swarm` (`192.168.178.30`) runs SonarQube and holds its plugin directory, whose files stay owned by `ansible:ansible`. `.ci/deploy-remote.sh` does the file steps there. Drone secret: `sonarqube_plugin_deploy_key`.
- `core-swarm` (`192.168.178.32`) is the Swarm manager and takes the service commands. Drone secret: `sonarqube_swarm_deploy_key`. The step sends three fixed commands for `sonarqube_sonarqube-app` (`docker service ps`, one `inspect` of the update state and `update --force`), so the key can be limited to them with `restrict` and a forced command; change that list with the script. The account needs passwordless `sudo docker` there.

The JAR is installed under the stable name `sonarqube-quality-plugin.jar`. Deploys up to plugin 1.2.0 used the fixed name `sonarqube-quality-plugin-1.0.0-SNAPSHOT.jar`; the first deploy of 1.3.0 renames that file with one atomic rename before it installs the new JAR, so the directory holds exactly one JAR of the plugin at every moment, and a failed deploy renames it back. A deploy refuses to start, and changes nothing, when it finds both names, no JAR at all, or a backup under the name not in use: that is left from a manual change or an interrupted deploy and needs a look by hand. The deploy user cannot traverse the plugin directory, so every look into it, existence checks included, runs through `sudo -n`; a check that sudo cannot answer stops the deploy before anything changes.

The script saves the previous JAR as `*.previous` under its current name, installs the new one, forces a service update, waits for `status: UP` and checks the installed JAR's SHA-256 against the build artifact. If any of that fails, it puts the previous JAR back and restarts SonarQube again; after success it deletes the backup. If the pipeline container itself is killed in between, nothing restores the JAR: the backup is then still next to it.

The plugin must be installed once by hand. It needs no secret of its own: the step neither reads nor changes the service's secrets, so a service that still mounts the former upload token (`chillcode_mutation_upload_token`) deploys just like one that does not. Removing that unused Swarm secret, and the Drone repository secret `mutation_upload_token`, is a separate infrastructure step.

### Configuration

Set these in `conf/sonar.properties`:

| Key | Default | Effect |
|---|---|---|
| `chillcode.mutation.storage` | `/opt/sonarqube/mutation-reports` | Where the upload API stores reports. The measure computer always reads the default path, so moving it stops measures being published. |
| `chillcode.mutation.maxReportSize` | `52428800` (50 MB) | Largest decompressed upload, in bytes. |
| `chillcode.mutation.retention.prDays` | `14` | Days a closed pull request keeps its reports at least, see "Branch cap and pull request cleanup". `0` keeps everything; a negative value falls back to the default (logged). |
| `chillcode.mutation.maxBranchesPerProject` | `64` | Most branches of one project that may hold reports. An upload that would open one more answers 413 and stores nothing; uploads to a branch that already has a report are not limited by it, also after the value was lowered. A value below 1 falls back to the default (logged). |
| `chillcode.mutation.maxToolsPerBranch` | `8` | Most tool reports one branch may hold (stale ones and a legacy report included). An upload under a new tool name beyond it answers 413 and stores nothing; replacing an existing tool is always allowed, also after the value was lowered below the stored count. Reads load at most this many reports, the newest first; the measures of an analysis read the same key from the analysis settings (see "Checking the tool cap in the Compute Engine"). A value below 1 falls back to the default (logged). |
| `chillcode.mutation.toolRetentionDays` | `14` | How many days a tool's report may be older than the branch's newest tool report and still count in the aggregate (see "Reports per tool"). |
| `chillcode.mutation.state.maxSize` | `67108864` (64 MiB) | Largest raw mutation-state file `state_upload` accepts, in bytes. Larger uploads answer 413 and keep the stored file. |
| `chillcode.mutation.state.maxFilesPerProject` | `128` | Most state files one project may hold, over all branches and names. A `state_upload` under a new (branch, name) beyond it answers 413 and stores nothing; replacing an existing file never fails on this limit. A value below 1 falls back to the default (logged). |
| `chillcode.mutation.state.maxBytesPerProject` | `1073741824` (1 GiB) | Most state bytes one project may hold, over all branches and names. A `state_upload` that would exceed it answers 413 and keeps the stored file; a replacement counts with its new size minus the old one. A value below 1 falls back to the default (logged). |
| `chillcode.mutation.state.idleDays` | `60` | A state file neither uploaded nor downloaded for this many days (or longer) is removed by the next `state_upload` of the same project. `0` disables the removal; a negative value falls back to the default (logged). |
| `chillcode.ci.handoff.storage` | `/opt/sonarqube/mutation-reports/@ci-handoff` | Root of the CI handoff files. The default sits on the mutation volume; `@` never occurs in a mutation project directory, so the two cannot collide. |
| `chillcode.ci.handoff.maxFileSize` | `33554432` (32 MiB) | Largest handoff file, in bytes. Larger uploads are cut off while streaming and answered 413. |
| `chillcode.ci.handoff.maxFilesPerCommit` | `50` | Most live files per project and commit; one more is answered 413. Replacing a file needs no free slot. |
| `chillcode.ci.handoff.maxBytesPerCommit` | `268435456` (256 MiB) | Most live bytes per project and commit; an upload that would pass it is answered 413. |
| `chillcode.ci.handoff.ttlHours` | `48` | Hours a handoff file lives. Expired files are invisible at once; an upload deletes them with a sweep, at most once every 5 minutes. |

## CI upload

The upload API expects a gzip-compressed report in a multipart form field named `report` and a SonarQube token as bearer credential: the CI job's `SONAR_TOKEN`, the token its analysis already uses. `upload` and `delete` require SonarQube's "Execute Analysis" permission on the named project, checked as for the mutation state (see "Authorization" there) before the plugin reads anything of the request body: an anonymous caller gets 401, a caller without the permission on that project, or for a project SonarQube does not know, 403, and nothing is stored or deleted. There is no dedicated upload token any more; the former `MUTATION_UPLOAD_TOKEN` is refused like any other value SonarQube does not accept. Never pass the token on a command line or commit it: the examples below hand the header to curl on stdin (`-H @-`), because any local user can read a command line from the process list.

```bash
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -X POST \
  -H @- \
  -F "report=@report.json.gz;type=application/gzip" \
  "$SONAR_HOST_URL/api/chillcode_mutation/upload?projectKey=$PROJECT_KEY&branch=${DRONE_BRANCH:-main}"
```

Use the target SonarQube server's configured authentication policy and keep credentials out of source code and logs.

A successful upload stores the report. A subsequent SonarQube analysis of that project publishes the stored mutation data as custom measures: the server's Compute Engine reads the report while processing the analysis. Each branch analysis publishes the report uploaded for that branch (`sonar.branch.name`, `main` when unset); a branch without an upload gets no mutation measures. Pull request analyses get none, because uploads are per branch.

The plugin computes every count and score itself from the report's mutants; it never stores or publishes counts or a score the upload supplies. A report in the normalized format (the `schemas/mutation-report-v1.schema.json` shape the `download` action returns) is rebuilt from its mutants: the top-level `mutants` list, or the per-file lists when that one is missing or empty. Its `summary` and per-file `metrics` are ignored, so a normalized upload without mutants is refused.

The upload refuses, with HTTP 422 and every reason in the plain-text body, a report that cannot be rebuilt or whose numbers describe the test runner rather than the tests, and keeps the stored report:

- a normalized report lists no mutants;
- timeouts and `RuntimeError`s (the test runner crashed; Mull's are kills and do not count here) together exceed 10 % of the scored mutants (killed, timed out, survived, no coverage). The reports stored on 2026-11-14 stay at or below 4.1 %; a mass-timeout nightly reached 88.5 %;
- a mutant's status is missing or outside the documented list `KILLED`, `SURVIVED`, `NO_COVERAGE`, `TIMEOUT`, `IGNORED`, `COMPILE_ERROR`, `RUNTIME_ERROR`, `ERROR`. The parsers turn a status they do not know, such as Stryker `Pending` or PIT `NOT_STARTED`/`STARTED`, into `UNKNOWN`, which is refused as well; the body names each refused status.

CompileErrors and other ignored outcomes stay allowed. `curl --fail` and `scripts/upload-mutation-report.sh` exit non-zero on it, so the CI step fails visibly.

When the scanner runs in the same job that produced the report, `sonar.chillcode.mutationReport` can instead point the scanner-side sensor at the local report file. For that analysis the local report takes precedence over a stored one.

### Stryker

```bash
gzip -c reports/mutation/mutation.json > /tmp/stryker-mutation.json.gz
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -X POST \
  -H @- \
  -F "report=@/tmp/stryker-mutation.json.gz;type=application/gzip" \
  "$SONAR_HOST_URL/api/chillcode_mutation/upload?projectKey=$PROJECT_KEY&branch=${DRONE_BRANCH:-main}"
```

### PITest

```bash
gzip -c target/pit-reports/mutations.xml > /tmp/pitest-mutations.xml.gz
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -X POST \
  -H @- \
  -F "report=@/tmp/pitest-mutations.xml.gz;type=application/gzip" \
  "$SONAR_HOST_URL/api/chillcode_mutation/upload?projectKey=$PROJECT_KEY&branch=${DRONE_BRANCH:-main}"
```

### cargo-mutants

```bash
gzip -c mutants.out/outcomes.json > /tmp/cargo-mutants-outcomes.json.gz
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -X POST \
  -H @- \
  -F "report=@/tmp/cargo-mutants-outcomes.json.gz;type=application/gzip" \
  "$SONAR_HOST_URL/api/chillcode_mutation/upload?projectKey=$PROJECT_KEY&branch=${DRONE_BRANCH:-main}"
```

### mutant (Ruby)

mutant writes one session file per run; upload the newest.

```bash
gzip -c "$(ls -t .mutant/results/*.json | head -n 1)" > /tmp/mutant-session.json.gz
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -X POST \
  -H @- \
  -F "report=@/tmp/mutant-session.json.gz;type=application/gzip" \
  "$SONAR_HOST_URL/api/chillcode_mutation/upload?projectKey=$PROJECT_KEY&branch=${DRONE_BRANCH:-main}"
```

### Other tools

Stryker.NET, Stryker4s, Mull, Infection, gremlins, cosmic-ray and mutation-test upload the same way: write the report, compress it, post it.

```bash
dotnet stryker --reporter json --output reports/stryker        # reports/stryker/reports/mutation-report.json
mull-runner-21 --reporters Elements --report-dir reports --report-name mull ./tests   # reports/mull.json
infection --logger-json=reports/infection.json
gremlins unleash --output reports/gremlins.json
cosmic-ray dump session.sqlite > reports/cosmic-ray.jsonl
mutation_test --rules shell-rules.xml -f junit -o reports mutation-test.xml   # reports/mutation-test.junit.xml
```

### mutmut

```bash
python3 scripts/mutmut_to_stryker.py mutants . "$PROJECT_KEY" > /tmp/mutmut-stryker.json
gzip -c /tmp/mutmut-stryker.json > /tmp/mutmut-stryker.json.gz
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -X POST \
  -H @- \
  -F "report=@/tmp/mutmut-stryker.json.gz;type=application/gzip" \
  "$SONAR_HOST_URL/api/chillcode_mutation/upload?projectKey=$PROJECT_KEY&branch=${DRONE_BRANCH:-main}"
```

`scripts/normalize-mutation-report.sh` is a convenience wrapper. For every tool but mutmut it only gzip-compresses the native report; for mutmut it invokes the bundled Python converter. Its final optional argument is the source root used to map mutmut artifact paths back to real Python files.

```bash
# stryker, stryker-net, stryker4s, pitest, cargo-mutants, mutant, mull,
# infection, gremlins, cosmic-ray or mutation-test
./scripts/normalize-mutation-report.sh stryker reports/mutation/mutation.json /tmp/stryker
./scripts/normalize-mutation-report.sh pitest target/pit-reports/mutations.xml /tmp/pitest
./scripts/normalize-mutation-report.sh cargo-mutants mutants.out/outcomes.json /tmp/cargo-mutants
./scripts/normalize-mutation-report.sh mull reports/mull.json /tmp/mull
./scripts/normalize-mutation-report.sh mutant "$(ls -t .mutant/results/*.json | head -n 1)" /tmp/mutant

# mutmut: argument 7 is the source root
./scripts/normalize-mutation-report.sh mutmut mutants /tmp/mutmut \
  "$PROJECT_KEY" main "$(git rev-parse HEAD)" .
```

Each command writes `<output-file>.gz`. `scripts/upload-mutation-report.sh` accepts that artifact:

```bash
SONAR_TOKEN="$SONAR_TOKEN" ./scripts/upload-mutation-report.sh \
  "$PROJECT_KEY" "${DRONE_BRANCH:-main}" "$(git rev-parse HEAD)" \
  /tmp/mutmut.gz "$SONAR_HOST_URL"
```

The helper sends the commit as a `commit` query parameter, which the server ignores. When `CI`, `SONAR_TOKEN` and `sonar-scanner` are all present it also runs a SonarScanner analysis of the current directory, passing `sonar.chillcode.mutation*` properties the plugin does not read; the measures come from the stored report either way.

## Reports per tool

A branch keeps one report per mutation tool, so a repository whose CI uploads twice per run (for example PIT for the backend and Stryker for the frontend) shows both, not only the last upload.

- Each upload is stored under a tool name: the optional `tool` parameter (`[A-Za-z0-9][A-Za-z0-9._-]{0,63}`, otherwise 400 and nothing stored; stored and matched in lower case, so `Stryker` and `stryker` are one tool) or, without it, a name derived from the report: its tool plus the sorted languages of its files, lower case, for example `pitest-java`, `stryker-typescript`, `stryker-net-csharp`, `mull-cpp` or `stryker-python` (a mutmut report converted to Stryker JSON). Characters outside the name alphabet become `_`; a report without a usable tool name is `unknown`. A PIT run without mutations has no file but is named `pitest-java` like every other PIT run, so it replaces the earlier PIT report instead of leaving it to be aggregated stale; it never touches another tool's report or a PIT report stored under another name (for example `--tool-key pitest-kotlin`). The upload's JSON answer names the tool it was stored under (`tool`). An upload replaces only that tool's report; when it names its tool explicitly it also replaces a report stored without a name under its derived name, and a legacy report of that derived kind, so a client that starts sending `tool` does not count twice.
- At most `chillcode.mutation.maxToolsPerBranch` (default 8) tool reports per branch: a store under a new name that would exceed it answers 413 (`Payload Too Large`) and stores nothing. Stale reports and a legacy report of another kind occupy a slot; replacing an existing tool (or the report the upload supersedes) never needs one. The check runs under the branch's lock: one of 64 locks that all branch directories share by hash, so the locks stay bounded however many branch names clients send. Reads deserialize at most the newest `maxToolsPerBranch` reports.
- Files: `<storage>/@mutation-reports/<project>/<branch>/tools/<tool>.json.gz`, written to a temporary file and moved into place atomically. See "Storage layout" below for how project key and branch become directory names.
- `download`, `summary`, `status`, `badge` and the Sonar measures read the aggregate of the branch's tools: files and mutants side by side (a file reported by two tools becomes one row with both tools' mutants and the alphabetically first language they give it, whatever order they uploaded in), counts summed and the score recomputed over all mutants with the same formula as a single tool's. A single tool reads exactly as before. `summary` adds a per-tool breakdown `tools` (tool name, report tool, language, `updatedAt`, score and counts per tool); with several tools its `tool` and `language` list the distinct values, comma-separated.
- Stale tools: a tool report stored more than `chillcode.mutation.toolRetentionDays` (default 14) days before the branch's newest tool report is ignored by all reads but kept on disk, so a tool that stopped uploading drops out of the numbers instead of freezing them. It counts again with its next upload. To remove it at once, call `delete` with its `tool`.
- Legacy single reports (plugin 1.1.0 and older, `current.json.gz` in the branch directory) are read as one tool under their derived name until that tool uploads again, which removes the legacy file. An unreadable report file is skipped with a warning.
- `delete` without `tool` removes every tool report of the branch (the legacy one included); with `tool` only that tool's. Reports of closed pull requests are removed only by `delete_closed_pull_request`, see "Branch cap and pull request cleanup".

### Storage layout

Reports live under `<storage>/@mutation-reports/<project>/<branch>/`. Project key and branch are encoded injectively, like the mutation state and the CI handoff: letters, digits, `.` and `-` stay, every other UTF-8 byte (including `_`) becomes `_` plus two hex digits. So `a:b` and `a_b`, or `feature/x` and `feature_x`, never share a directory, and a caller allowed to write one project cannot read or overwrite another project's report through a similar key. Empty, dot-only or over-long values (encoded segment above 255 characters), and values with a lone UTF-16 surrogate (which has no UTF-8 form), answer 400.

Plugin 1.2.0 and older kept reports in `<storage>/<project>/<branch>/`, with every character outside `[a-zA-Z0-9._-]` replaced by `_`, so different keys could share one directory. After the upgrade, a legacy directory is used only by the one key that provably owns it: both project key and branch consist of letters, digits, `.` and `-` only (no `_`). Such a value keeps every character under the old replacement, and any other value with the same directory name would have needed a kept character at each position, so it is the same value. Every live project key and the branch `main` qualify. On its first access (any read, upload, delete or the measures of an analysis), that legacy branch directory is moved to its new place with one atomic rename under the branch lock: a crash leaves the old or the new directory, and the next access completes the move. A symbolic link, or a directory below one, is never moved. If the new directory already exists, it wins and the legacy one is left alone.

Legacy data of any other key (for example a project key with `_` or `:`, or a branch like `feature/x`) is never read, moved or deleted through that key; it stays on disk until removed by hand (`delete_closed_pull_request` never enters a legacy directory, so this holds for old `pull-<n>`/`PR-<n>` directories too). Such a key starts empty, and its next upload creates its report in the new layout.

### Branch cap and pull request cleanup

Each project may hold reports for at most `chillcode.mutation.maxBranchesPerProject` branches (default 64). `delete` without `tool` frees a branch's slot.

An upload removes nothing: the plugin cannot know whether a pull request is open, and the reports of an open one are kept however old they are. Cleanup needs a caller that does know, normally a CI job that asks the Git server:

`POST api/chillcode_mutation/delete_closed_pull_request?projectKey=<key>&branch=pull-<n>&closedAt=<time>` (Execute Analysis on the project)

`closedAt` is when the pull request was merged or closed, with a zone, such as `2026-12-01T10:00:00Z`; times before 2000 count as not set. Send it only for a pull request the Git server currently reports as closed; if the state cannot be determined, do not call. The reports are removed only if `closedAt` and the branch's newest report are both older than `chillcode.mutation.retention.prDays` days. The answer's `status` says what happened:

| `status` | Meaning |
|---|---|
| `deleted` | The branch's report files were removed. There is no undo. |
| `recent` | Closed or uploaded within the retention; nothing was removed. |
| `no_report` | The current layout holds no report for this branch; nothing was removed. |
| `retention_off` | `prDays` is `0`; nothing was removed. |

`branch` must be `pull-<n>` or `PR-<n>` (in any case), otherwise 400, also for a `closedAt` that is no time, has no zone or lies before 2000. Legacy directories and mutation state are never touched.

**Nothing calls this action yet.** Until a CI job does, pull request reports accumulate and count toward the cap. A project that holds the cap or more keeps its existing branches writable and answers 413 only for new ones; free slots with `delete`, this action, or a higher `chillcode.mutation.maxBranchesPerProject`.

### Legacy directory inventory

`GET api/chillcode_mutation/legacy_inventory` lists what is left of the old layout. It needs the global "Administer System" permission (401 anonymous, 403 otherwise) and changes nothing on disk. Each entry has the directory names as they are on disk (never a guessed project key or branch), the number, bytes and newest time of its reports, the number of other entries, and a `status`:

| Status | Meaning |
|---|---|
| `NO_OWNER` | A name holds a character the old sanitizer replaced, so no key owns the directory. |
| `MOVES_ON_ACCESS` | The key and branch of the same names own it; their next access moves it. Whether such a project exists is not checked. |
| `SHADOWED` | Owned, but the current layout already has that branch, so it is not read while that branch exists. After a `delete` or `delete_closed_pull_request` removes the branch, the next access moves the old reports back. |
| `EMPTY` | A project directory without a branch directory. |
| `LINK` | A symbolic link, not followed. |
| `UNREADABLE` | The plugin could not read it. |

The list stops at 1000 entries and then says `truncated: true`. The plugin has no action that removes a legacy directory. Removal stays a manual step of the host's owner, who maps the storage path on the host themselves.

### Checking the tool cap in the Compute Engine

The web service reads `chillcode.mutation.maxToolsPerBranch` from the server configuration, the measure computer from the analysis settings. The unit tests cover what the computer does with the value, not whether SonarQube passes a `sonar.properties` value to the Compute Engine. To check that once, on a test instance only:

1. With the default cap, upload two reports under different tool names with different mutant counts to one branch of a test project.
2. Set `chillcode.mutation.maxToolsPerBranch=1` in `conf/sonar.properties` and restart the test instance.
3. `summary` now reports only the newest tool's `totalMutants`.
4. Run a branch analysis of the same branch (not a pull request, and without `sonar.chillcode.mutationReport`, which bypasses the stored reports) and read the measure `mutation_total`. The newest tool's count means the Compute Engine sees the setting; the sum of both means it uses the default. Then restore the setting and restart.

### Upgrading to 1.4.0

One behaviour is new for existing data: **new branches can be refused.** A project that holds 64 report branches answers 413 for a further one. The upgrade deletes no report.

A push to `main` runs the deployment and restarts SonarQube, so check this **before the merge**: on the storage volume, count the directories in each `@mutation-reports/<project>/`. For a project at or near 64, set a higher `chillcode.mutation.maxBranchesPerProject` in `conf/sonar.properties` first, or delete branches that are no longer needed. The plugin has no action that lists the current layout; `legacy_inventory` covers only the old one.

## Mutation state (incremental runs)

Incremental mutation runs keep a tool-native state file between runs, for example Stryker's `stryker-incremental.json` or PIT's history file. The plugin stores that file per project and branch next to the reports, as opaque bytes, and returns it unchanged.

- `name` is one file name matching `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`; anything else, including path separators, `..` or a leading dot, answers 400.
- An upload replaces only the file with the same project, branch and name, atomically: a reader sees the old or the new file, never a mix. Other branches and names are untouched.
- Files live under `<storage>/@mutation-state/<project>/<branch>/<name>` (with the default storage `/opt/sonarqube/mutation-reports/@mutation-state/...`). Project key and branch are encoded injectively, like the CI handoff's project directory: letters, digits, `.` and `-` stay, every other UTF-8 byte (including `_`) becomes `_` plus two hex digits, so `a:b`/`a_b` and `feature/x`/`feature_x` never share a file. Empty, dot-only or over-long values (encoded segment above 255 characters), and values with a lone UTF-16 surrogate (which has no UTF-8 form), answer 400. Deleting the branch's report (`delete` or `delete_closed_pull_request`) never removes state files.
- `state_download` streams the stored bytes as `application/octet-stream` with their SHA-256 in the `X-Content-SHA256` header, or answers 404.
- The upload streams to a temporary file. Above `chillcode.mutation.state.maxSize` (default 64 MiB) it answers 413 and leaves no partial file.
- Quota per project, over all its branches and names: at most `chillcode.mutation.state.maxFilesPerProject` files (default 128) and `chillcode.mutation.state.maxBytesPerProject` bytes (default 1 GiB). An upload that would exceed either answers 413 (`Payload Too Large`, the message names the limit and its setting), stores nothing and leaves no temporary file. Replacing an existing project/branch/name counts with its new size minus the old one and never fails on the file count, so a nightly run can always refresh its own state within the byte limit. Check and write happen under one per-project lock, so two parallel uploads cannot both take the last slot.
- Idle cleanup: a state file that was neither uploaded nor downloaded for `chillcode.mutation.state.idleDays` days (default 60; a file exactly that old goes) is removed. The removal runs on `state_upload` for the same project only, before the quota check, so idle files free quota; it removes at most 64 files per upload, never follows a symbolic link, never touches the file being replaced, and removes branch directories it empties. A download marks the file as used (its modification time becomes the download time). A cleanup error is logged and the upload goes on. Nothing else triggers the sweep: a project that stops uploading state keeps its state files, however idle, until an administrator removes them with `state_delete`. Idleness rather than SonarQube's branch list decides, because a state's branch name is chosen by the client and need not exist as a SonarQube branch.

**Authorization:** both actions require SonarQube's "Execute Analysis" permission on that project (project permission or global). The plugin asks SonarQube itself through the local web-service connector, with the same call the scanner makes before pushing an analysis (`batch/project?key=`, only 200 allows), so the CI job's existing analysis token (`sonar_token`) is enough and no further token exists. A project analysis token passes only for its own project. On this instance the group `sonar-users` holds the global scan permission, so any logged-in user token currently passes for every project. An anonymous caller gets 401, a caller without the permission on that project 403; any error during the check also answers 403.

**Deleting a state:** `state_delete` (same `projectKey`, `branch` and `name` as the upload) removes one state file a tool no longer reads, for example a replaced `pit-history.bin`. It is no part of a CI run, so only a caller with SonarQube's global "Administer System" permission may use it: an anonymous caller gets 401, any other caller 403, also with "Execute Analysis" on the project. The plugin reads the caller's global permissions from `api/users/current` through the local web-service connector and fails closed on any error or unexpected answer. It answers JSON with `status: deleted` or 404 when there is no such file, and removes the branch and project directories it empties.

Accepted risk: a pull-request build of the same project holds the same analysis token and could overwrite a branch's state, which only skews the next incremental run's score. Mutation pipelines must therefore receive no secrets that pull-request builds do not already have, so a tampered state file (for example PIT's Java-serialized history) cannot reach additional secrets.

```bash
# Fetch the previous state; the first run of a branch has none (404) and runs in full.
status=$(printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --silent --show-error -H @- \
  -o /tmp/state.part -w '%{http_code}' \
  "$SONAR_HOST_URL/api/chillcode_mutation/state_download?projectKey=$PROJECT_KEY&branch=${DRONE_BRANCH:-main}&name=stryker-incremental.json")
case "$status" in
  200) mv /tmp/state.part reports/stryker-incremental.json ;;
  404) echo "No stored mutation state yet, running in full" ;;
  *) echo "state_download failed with HTTP $status" >&2; exit 1 ;;
esac

# Store the new state after the run.
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -X POST \
  -H @- \
  -F "state=@reports/stryker-incremental.json;type=application/octet-stream" \
  "$SONAR_HOST_URL/api/chillcode_mutation/state_upload?projectKey=$PROJECT_KEY&branch=${DRONE_BRANCH:-main}&name=stryker-incremental.json"
```

The upload answers JSON with `projectKey`, `branch`, `name`, `size`, `sha256` and `updatedAt`; compare `sha256` with `X-Content-SHA256` of a later download to verify the round trip.

## CI handoff (CI-Ablage)

A CI stage that cannot mount the build's shared volume (for example a Windows exec runner) hands files such as coverage reports to a later stage of the same build through the plugin. Files are kept per project and commit and removed after the TTL (`chillcode.ci.handoff.ttlHours`, 48 hours by default); they are opaque bytes, stored and returned unchanged.

Authentication is the build's own SonarQube token (`SONAR_TOKEN`): every handoff action requires the SonarQube permission **Execute Analysis** on the named project, the permission an analysis already needs. There is no extra token. Without a valid login the answer is 401, without Execute Analysis on that project 403. The plugin asks SonarQube itself (`batch/project`, the scanner's own bootstrap call), so project analysis tokens are limited to their project and a failed check is always 403. The check runs on every call and is never cached, so a revoked permission takes effect with the next call. Note that on an instance where a group holds the global Execute Analysis permission, every member passes for every project. A project that does not exist in SonarQube yet (no project created and no analysis so far) answers 403, because SonarQube itself answers 404 for the unknown key; create the project or run its first analysis before using the handoff.

`commit` is the full lowercase commit SHA (40 or 64 hex characters). `name` starts with a letter or digit and continues with letters, digits, `.`, `_` or `-` (at most 128 characters); uploading the same name again for the same commit replaces the file atomically, so a re-run build does not fail. Hand the token to curl on stdin (`-H @-`), never on the command line.

```bash
# Upload (Windows stage)
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -X POST \
  -H @- \
  -F "file=@coverage/cobertura.xml" \
  "$SONAR_HOST_URL/api/chillcode_ci/handoff_upload?projectKey=$PROJECT_KEY&commit=$DRONE_COMMIT_SHA&name=coverage-windows.xml"

# List and download (analysis stage); compare the X-Content-SHA256 header if needed
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -H @- \
  "$SONAR_HOST_URL/api/chillcode_ci/handoff_list?projectKey=$PROJECT_KEY&commit=$DRONE_COMMIT_SHA"
printf 'Authorization: Bearer %s\n' "$SONAR_TOKEN" | curl --fail --silent --show-error -H @- \
  -o coverage-windows.xml \
  "$SONAR_HOST_URL/api/chillcode_ci/handoff_download?projectKey=$PROJECT_KEY&commit=$DRONE_COMMIT_SHA&name=coverage-windows.xml"
```

Limits (each answered 413, nothing partial is kept): one file at most `chillcode.ci.handoff.maxFileSize` (32 MiB), at most `chillcode.ci.handoff.maxFilesPerCommit` (50) files and `chillcode.ci.handoff.maxBytesPerCommit` (256 MiB) per project and commit.

## API

| Endpoint | Purpose |
|---|---|
| `POST /api/chillcode_mutation/upload?projectKey={key}&branch={branch}[&tool={tool}]` | Store a gzip-compressed report of any tool under "Supported report inputs", or a normalized report, as the report of one tool (see "Reports per tool"). `report` is required multipart data. Requires "Execute Analysis" on the project. |
| `GET /api/chillcode_mutation/download?projectKey={key}&branch={branch}` | Return the normalized report aggregated over the branch's tools. |
| `GET /api/chillcode_mutation/summary?projectKey={key}&branch={branch}` | Return mutation score and aggregate counts, plus the per-tool breakdown `tools`. |
| `GET /api/chillcode_mutation/status?projectKey={key}&branch={branch}` | Return whether a report exists and its basic score data. |
| `POST /api/chillcode_mutation/delete?projectKey={key}&branch={branch}[&tool={tool}]` | Delete the stored reports of a project/branch, or only one tool's. Requires "Execute Analysis" on the project. |
| `GET /api/chillcode_mutation/badge?projectKey={key}&branch={branch}` | Return a mutation-score SVG badge. |
| `POST /api/chillcode_mutation/state_upload?projectKey={key}&branch={branch}&name={name}` | Store a raw mutation-tool state file (multipart part `state`) byte for byte, replacing only the same project, branch and name. Requires "Execute Analysis" on the project. |
| `GET /api/chillcode_mutation/state_download?projectKey={key}&branch={branch}&name={name}` | Return the stored state file as `application/octet-stream` with header `X-Content-SHA256`; 404 when absent. Requires "Execute Analysis" on the project. |
| `POST /api/chillcode_mutation/delete_closed_pull_request?projectKey={key}&branch=pull-{n}&closedAt={time}` | Delete the reports of a closed pull request after the retention. Requires "Execute Analysis" on the project. |
| `POST /api/chillcode_mutation/state_delete?projectKey={key}&branch={branch}&name={name}` | Delete one stored state file and the branch and project directories this empties; 404 when absent, 400 for an invalid name, project key or branch. Requires the global "Administer System" permission. |
| `POST /api/chillcode_ci/handoff_upload?projectKey={key}&commit={sha}&name={name}` | Store a CI handoff file (`file` is required multipart data). Answers `name`, `size`, `sha256`, `expiresAt`. Requires Execute Analysis on the project. |
| `GET /api/chillcode_ci/handoff_download?projectKey={key}&commit={sha}&name={name}` | Return the file as `application/octet-stream` with header `X-Content-SHA256`; 404 when absent or expired. Requires Execute Analysis on the project. |
| `GET /api/chillcode_ci/handoff_list?projectKey={key}&commit={sha}` | List the live files (`name`, `size`, `sha256`, `uploadedAt`, `expiresAt`). Requires Execute Analysis on the project. |

`branch` defaults to `main` when omitted. `download`, `summary` and `status` answer 404 unless the caller may browse the project in SonarQube; `badge` stays public so a README can embed it. `upload`, `delete`, `state_upload` and `state_download` answer 401 to an anonymous caller and 403 without "Execute Analysis" on the project.

## Quality gate

After a report has been uploaded and a later analysis has published the custom measure, add `mutation_score < 60` as an Error condition to the relevant SonarQube Quality Gate.

The analysis publishes `mutation_score` (percent), the counts `mutation_total`, `mutation_killed`, `mutation_survived`, `mutation_no_coverage`, `mutation_timeout` and `mutation_ignored`, and `mutation_tool` and `mutation_language`. `mutation_duration` is defined but never written. The score, overall and per file, is Stryker's mutation score: detected mutants (killed and timed out) over valid ones (detected, survived and no coverage). Ignored, compile-error, runtime-error, non-viable and unknown mutants are counted in `mutation_ignored` and left out of the score. PITest reports are scored as PITest scores them, detected mutations over all mutations: its `NON_VIABLE`, `MEMORY_ERROR`, `RUN_ERROR` and `EQUIVALENT` statuses count as detected, so they are reported as killed with the PITest status as the mutant's status reason. The score is computed when a report is uploaded, so a stored report keeps its score until the next upload.

## Development checks

```bash
(cd frontend && npm ci && npm run build)
(cd backend && mvn verify)
python3 scripts/tests/test_normalize_mutation_report.py
bash -n scripts/normalize-mutation-report.sh scripts/upload-mutation-report.sh
python3 -m pip install 'defusedxml==0.7.1'
python3 scripts/tests/test_check_jacoco_full_coverage.py
# after mvn verify; a pull request must leave no line or branch of the backend uncovered
python3 scripts/check_jacoco_full_coverage.py backend/target/site/jacoco/jacoco.xml
```

## Repository layout

```text
backend/     SonarQube plugin, API, storage, CI handoff, parser, metrics, and pages
frontend/    React page extensions built into backend resources
scripts/     Upload helper and mutation-report converters
schemas/     Normalized report schema
.ci/         Swarm deploy scripts the Drone pipeline runs
```

## License

MIT License. See `LICENSE`.
