# Deployment manifest reference: `pockethost.yaml`

The deployment manifest tells PocketHost how to run one project. It is a YAML file named `pockethost.yaml` in the root of the project source. PocketHost reads it when you deploy, stores the text with the new deployment, and starts the workload from that stored copy. Edits to the file therefore take effect on the next deploy.

The manifest contains secret names only. Secret values are kept in the app's encrypted secret store, so a manifest can be exported, shared and committed to source control.

Everything in this document comes from the source code. The main files are:

| File | What it defines |
|---|---|
| [`Manifest.kt`](../core/src/main/kotlin/dev/pockethost/core/manifest/Manifest.kt) | Fields, types and defaults |
| [`ManifestParser.kt`](../core/src/main/kotlin/dev/pockethost/core/manifest/ManifestParser.kt) | YAML decoding (strict mode) |
| [`ManifestValidator.kt`](../core/src/main/kotlin/dev/pockethost/core/manifest/ManifestValidator.kt) | Errors and warnings |
| [`PythonRuntimeProvider.kt`](../app/src/main/kotlin/dev/pockethost/runtime/PythonRuntimeProvider.kt), [`PythonEnv.kt`](../app/src/main/kotlin/dev/pockethost/runtime/PythonEnv.kt) | Command line, interpreter environment, pip |
| [`Supervisor.kt`](../app/src/main/kotlin/dev/pockethost/supervisor/Supervisor.kt) | Environment variables, secrets, port conflicts |
| [`WorkloadController.kt`](../core/src/main/kotlin/dev/pockethost/core/supervisor/WorkloadController.kt), [`RestartController.kt`](../core/src/main/kotlin/dev/pockethost/core/lifecycle/RestartController.kt) | Health checks, limits and restarts at runtime |
| [`DeploymentManager.kt`](../app/src/main/kotlin/dev/pockethost/deploy/DeploymentManager.kt) | Snapshot, volumes, checksums and dependencies at deploy time |

Related documents: [RUNTIMES.md](RUNTIMES.md) covers the interpreter, pip and the filesystem guard. [LIFECYCLE.md](LIFECYCLE.md) describes the workload states named here (STARTING, RUNNING, DEGRADED, RETRY_WAIT, FAILED, STOPPED). [THREAT_MODEL.md](THREAT_MODEL.md) covers secrets, exposure and isolation. [TESTING.md](TESTING.md) records which tests were run and their results.

Paths that start with `files/` or `cache/` are inside the app's private storage (`Context.filesDir` and `Context.cacheDir`). The device tests named here are in `EndToEndTest`, which runs on the Android emulator Pixel_8 (API 35, x86_64). [TESTING.md](TESTING.md) records their results.

## Contents

- [Minimal example](#minimal-example)
- [Full annotated example](#full-annotated-example)
- [Field reference](#field-reference)
- [Validation](#validation)
- [How the command is built](#how-the-command-is-built)
- [Environment variables](#environment-variables)
- [Secrets](#secrets)
- [Ports, the gateway and health checks](#ports-the-gateway-and-health-checks)
- [Health checks at runtime](#health-checks-at-runtime)
- [Resources at runtime](#resources-at-runtime)
- [Restart policy and back-off](#restart-policy-and-back-off)
- [Volumes and `POCKETHOST_DATA_DIR`](#volumes-and-pockethost_data_dir)
- [What happens at deploy time](#what-happens-at-deploy-time)
  - [Data snapshots and rollback](#data-snapshots-and-rollback)
  - [Migrations on deploy](#migrations-on-deploy)
- [Template manifests](#template-manifests)

## Minimal example

```yaml
name: tiny
entrypoint: app.py
```

This is the smallest valid manifest. `ManifestParserTest` contains it as a test case. PocketHost runs it as `python app.py` in the deployment's working directory. All other fields take their defaults: no ports, no health check, restart on failure up to 10 times, and a 256 MB memory limit.

If you import a project (zip, folder or Git) without a `pockethost.yaml`, PocketHost writes one for you. It picks the first of `main.py`, `app.py`, `bot.py`, `server.py` and `run.py` that exists in the project root. If none of them exists, the import is rejected. The generated file has this form (`ProjectManager.ensureManifest`):

```yaml
name: <project name>
runtime: python
entrypoint: <first file found>
```

## Full annotated example

Every field is shown below. The example passes validation. A YAML comment starts with `#`.

```yaml
name: weather-api              # required: 1-40 of a-z, 0-9 and '-', no '-' at either end
runtime: python                # optional: "python" is the only accepted value
runtimeVersion: "3.14"         # optional: shown in the app only; a value not starting with 3.14 warns

entrypoint: main.py            # run as: python main.py --log-level info
args:                          # appended after entrypoint; ignored when start is set
  - "--log-level"
  - "info"
# start: python -m http.server 8100 --bind 127.0.0.1   # alternative to entrypoint; wins if both are set

env:                           # plain configuration, visible to anyone who reads the manifest
  LOG_LEVEL: info
  CACHE_TTL_SECONDS: "300"     # values are strings; the worker template quotes numbers like this
secrets:                       # names only; values are entered in the app and stored encrypted
  - WEATHER_API_KEY

dependencies:
  requirements: requirements.txt   # optional; requirements.txt is also used when this is absent
  packages:                        # extra pip requirement specifiers
    - requests

ports:
  - name: http                 # first port: exported as PORT and used by the gateway
    port: 8100                 # also exported as PORT_HTTP
  - name: metrics
    port: 8101                 # exported as PORT_METRICS

volumes:
  - name: data                 # first volume: exported as POCKETHOST_DATA_DIR
    path: data                 # a link is created at <working dir>/data
  - name: cache
    path: var/cache            # exported as POCKETHOST_VOLUME_CACHE

health:
  type: http                   # none | http | tcp
  path: /healthz
  port: http                   # the name of an entry in ports, not a number
  intervalSeconds: 30
  timeoutSeconds: 5            # must be less than intervalSeconds
  gracePeriodSeconds: 15       # lengthens the start-up window (see "Health checks at runtime")
  unhealthyThreshold: 3

resources:
  memoryMb: 128                # soft limit on resident memory, sampled every 10 s
  profile: balanced            # not applied per project; any other value warns
  maxRuntimeSeconds: 0         # 0 means no limit

restart:
  policy: on-failure           # never | on-failure | always
  maxRetries: 10
  backoffBaseSeconds: 2
  backoffMaxSeconds: 300
```

## Field reference

"Required" means the field has no default and decoding fails without it. The rules apply after the YAML has been decoded.

### Top level

| Field | Type | Default | Rules and behaviour |
|---|---|---|---|
| `name` | string | required | Must match `^[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?$`: 1 to 40 lowercase letters, digits or hyphens, with no hyphen at the start or end. The workload receives it as `POCKETHOST_PROJECT`. It does not have to match the project name shown in the app. |
| `runtime` | string | `python` | Must be `python`, the only entry in `KNOWN_RUNTIMES`. |
| `runtimeVersion` | string | none | A value that does not start with `3.14` produces a warning. The field is not used to choose an interpreter: every workload runs the embedded CPython 3.14.10. The Overview tab's Configuration card shows `python <runtimeVersion>`, with `3.14` in place of a missing value. |
| `entrypoint` | string | none | A script path such as `main.py` or a module name such as `app.main`. Required unless `start` is set. Must not contain `..`, `:` or whitespace, and must not start with `/`. See [How the command is built](#how-the-command-is-built). |
| `start` | string | none | An interpreter command line. Required unless `entrypoint` is set. It takes precedence over `entrypoint`. Its content is not validated. |
| `migrate` | string | none | A one-off command, such as `python manage.py migrate`, run against the data on every deploy before the new version starts. See [Migrations on deploy](#migrations-on-deploy). Not run through a shell. |
| `args` | list of strings | `[]` | Appended after `entrypoint`. Ignored when `start` is set. |
| `env` | map of string to string | `{}` | Each key must match `^[A-Za-z_][A-Za-z0-9_]*$`. A key must not also be listed in `secrets`. |
| `secrets` | list of strings | `[]` | Secret names. Each name must match `^[A-Za-z_][A-Za-z0-9_]*$` and may appear once. See [Secrets](#secrets). |
| `dependencies` | map | see below | Python packages that pip installs at deploy time. |
| `ports` | list of maps | `[]` | Loopback ports the workload listens on. |
| `volumes` | list of maps | `[]` | Persistent directories linked into the working directory. |
| `health` | map | `type: none` | Health check settings. |
| `resources` | map | see below | Memory and run-time limits. |
| `restart` | map | see below | Restart policy and back-off. |

### `dependencies`

| Field | Type | Default | Rules and behaviour |
|---|---|---|---|
| `requirements` | string | none | Path of a pip requirements file, relative to the project root. When the field is absent, PocketHost uses `requirements.txt` if that file exists. The path must not be blank, must not start with `/`, and must not contain a `..` segment. The validator does not check that the file exists. If the named file does not exist, PocketHost installs no requirements file and reports no error. It does not fall back to `requirements.txt` in that case. A file that contains only blank lines and `#` comments counts as no dependencies. |
| `packages` | list of strings | `[]` | pip requirement specifiers. They are passed to `pip install` as separate arguments after the requirements file. They are not validated. |

### `ports` entries

| Field | Type | Default | Rules and behaviour |
|---|---|---|---|
| `name` | string | required | Must match `^[a-z0-9][a-z0-9-]{0,30}$` (1 to 31 characters; a trailing hyphen is allowed). Must be unique in the manifest. |
| `port` | integer | required | Must be in the range 1 to 65535. Ports 1 to 1023 produce a warning because a non-root Android app usually cannot bind below 1024. Each number may appear only once. |

### `volumes` entries

| Field | Type | Default | Rules and behaviour |
|---|---|---|---|
| `name` | string | required | Same pattern as port names: `^[a-z0-9][a-z0-9-]{0,30}$`. Must be unique in the manifest. |
| `path` | string | required | Where the volume appears, relative to the working directory. Must not start with `/` and must not contain `..`. Must name a directory below the working directory, not the working directory itself, so an empty path, `.` and `./` are rejected. No two volumes may use the same path after normalization, which treats `\` as `/` and ignores empty and `.` segments: `data`, `./data` and `data/` are the same path. Missing parent directories are created. |

### `health`

| Field | Type | Default | Rules and behaviour |
|---|---|---|---|
| `type` | `none`, `http` or `tcp` | `none` | With `none`, the other health fields are neither validated nor used. |
| `path` | string | `/` | Request path for `http` checks. PocketHost adds a leading `/` if it is missing. |
| `port` | string | none | The `name` of an entry in `ports`. Required when `type` is `http` or `tcp`. |
| `intervalSeconds` | integer | `30` | Time between checks after start-up. Must be at least 1. Values below 5 produce a warning. |
| `timeoutSeconds` | integer | `5` | Connect timeout and read timeout of one check. Must be at least 1 and less than `intervalSeconds`. The probe never waits less than 250 ms. |
| `gracePeriodSeconds` | integer | `15` | Lengthens the start-up window. Must not be negative. |
| `unhealthyThreshold` | integer | `3` | Consecutive failed checks before a RUNNING workload is marked DEGRADED. Must be at least 1. |

The rules for `port`, `intervalSeconds`, `timeoutSeconds`, `gracePeriodSeconds` and `unhealthyThreshold` apply only when `type` is `http` or `tcp`.

### `resources`

| Field | Type | Default | Rules and behaviour |
|---|---|---|---|
| `memoryMb` | integer | `256` | Soft limit on the resident memory of the workload's main process. Must be at least 16. Values above 2048 produce a warning. |
| `profile` | `battery_saver`, `balanced` or `performance` | `balanced` | Accepted but not applied per project. A value other than `balanced` produces a warning. Admission control uses the Hosting Mode profile chosen in the app's settings instead. |
| `maxRuntimeSeconds` | integer | `0` | Wall-clock limit for each process start. `0` means no limit. Must not be negative. |

### `restart`

| Field | Type | Default | Rules and behaviour |
|---|---|---|---|
| `policy` | `never`, `on-failure` or `always` | `on-failure` | When PocketHost restarts the process after it exits. |
| `maxRetries` | integer | `10` | Automatic restarts allowed before PocketHost gives up. Must not be negative. `0` disables automatic restarts. |
| `backoffBaseSeconds` | integer | `2` | Basis of the delay before the first restart. Must not be negative. |
| `backoffMaxSeconds` | integer | `300` | Ceiling of the exponential delay. Must be greater than or equal to `backoffBaseSeconds`. |

## Validation

### Parse, then validate

`ManifestParser.parse` processes a manifest in three steps:

1. Empty or whitespace-only text fails with the error `manifest is empty`.
2. The YAML is decoded by kaml with `strictMode = true`. Strict mode rejects unknown keys, which catches typos such as `entrypiont`. Any decoding failure produces exactly one error: `could not parse manifest: ` followed by the first line of the decoder's message. Unknown keys, YAML syntax errors, a missing `name` or a port without `port`, a value of the wrong type, and an enum value outside the allowed set all fail at this step. Validation does not run after a decoding failure.
3. `ManifestValidator.validate` checks the rules and returns all errors and all warnings together.

Errors block a deploy. Warnings do not.

### Errors

| Error message (from `ManifestValidator`) | Cause |
|---|---|
| `name '<name>' must be 1-40 lowercase letters, digits or hyphens and cannot start or end with a hyphen` | `name` does not match the pattern. |
| `runtime '<runtime>' is not supported (supported: python)` | `runtime` is not `python`. |
| `either 'entrypoint' or 'start' must be provided` | Both are absent or blank. |
| `entrypoint must be a path inside the project (no '..' or leading '/')` | `entrypoint` contains `..` or starts with `/`. |
| `entrypoint must be a script such as main.py or a module such as app.main; use 'start' for a full command` | `entrypoint` contains `:` or whitespace. |
| `dependencies.requirements must be a file path inside the project (no '..' or leading '/')` | `requirements` is blank, starts with `/`, or has a `..` path segment. |
| `port name '<name>' is not a valid identifier` | A port name does not match the pattern. |
| `duplicate port name '<name>'` | Two ports share a name. |
| `port '<name>' number <n> is out of range` | A port number is outside 1 to 65535. |
| `port number <n> is declared more than once` | Two ports use the same number. |
| `environment variable name '<key>' is invalid` | An `env` key does not match the pattern. |
| `'<key>' is declared as both an env var and a secret; choose one` | A name appears in `env` and in `secrets`. |
| `secret name '<name>' is invalid` | A secret name does not match the pattern. |
| `duplicate secret '<name>'` | A secret name appears twice. |
| `volume name '<name>' is not a valid identifier` | A volume name does not match the pattern. |
| `duplicate volume name '<name>'` | Two volumes share a name. |
| `volume '<name>' path must be relative and must not contain '..'` | A volume path starts with `/` or contains `..`. |
| `volume '<name>' path must name a directory inside the project, not the project root` | A volume path is empty or has only `.` and `/` segments, such as `.` or `./`. |
| `volume path '<path>' is used by more than one volume` | Two volumes have the same path after normalization. The message shows the later volume's path as written. |
| `health check of type '<type>' requires a 'port'` | `health.type` is `http` or `tcp` and `health.port` is absent. |
| `health check references undefined port '<port>'` | `health.port` is not the name of a declared port. |
| `health intervalSeconds must be at least 1` | `intervalSeconds` is below 1. |
| `health timeoutSeconds must be at least 1` | `timeoutSeconds` is below 1. |
| `health timeout (<t>s) must be less than interval (<i>s)` | `timeoutSeconds` is greater than or equal to `intervalSeconds`. |
| `health gracePeriodSeconds cannot be negative` | `gracePeriodSeconds` is below 0. |
| `health unhealthyThreshold must be >= 1` | `unhealthyThreshold` is below 1. |
| `resources.memoryMb must be at least 16` | `memoryMb` is below 16. |
| `resources.maxRuntimeSeconds cannot be negative` | `maxRuntimeSeconds` is below 0. |
| `restart.maxRetries cannot be negative` | `maxRetries` is below 0. |
| `restart.backoffBaseSeconds cannot be negative` | `backoffBaseSeconds` is below 0. |
| `restart.backoffMaxSeconds must be >= backoffBaseSeconds` | `backoffMaxSeconds` is smaller than `backoffBaseSeconds`. |
| `migrate must be a command such as 'python manage.py migrate', or be left out` | `migrate` is present but blank. |

The `health` errors apply only when `type` is `http` or `tcp`.

### Warnings

| Warning message | Cause |
|---|---|
| `runtimeVersion '<value>' is not available; PocketHost runs Python 3.14` | `runtimeVersion` is set and does not start with `3.14`. |
| `port '<name>' uses privileged port <n>; a non-root Android app usually cannot bind below 1024` | A port number is in the range 1 to 1023. |
| `health check interval below 5s may drain the battery` | `intervalSeconds` is 1 to 4 and `type` is not `none`. |
| `resources.profile is not applied per project; the resource profile chosen in Settings decides admission` | `resources.profile` is `battery_saver` or `performance`. |
| `resources.memoryMb of <n> is large for a phone and may be killed under memory pressure` | `memoryMb` is above 2048. |
| `migrate is not run through a shell, so '&&', '\|', ';', '>' and $VARIABLES are passed to the program as plain text; put several steps in one script instead` | `migrate` contains `&&`, `\|\|`, `\|`, `;`, `<`, `>`, a backtick, or `$` followed by a letter, `_`, `{` or `(`. |

### What the validator does not check

The validator does not look at the following. Each is described in the relevant section.

- The content of `start`.
- Whether the `dependencies.requirements` file exists, and the `packages` entries.
- `health.path`.
- A volume path nested inside another volume's path, such as `data` and `data/cache`.
- Whether each declared secret has a stored value.

### Where results appear

- The project's Config tab shows `Valid. Changes apply on the next deploy.` followed by any warnings, or it lists the errors.
- The in-app editor does not save a `pockethost.yaml` that has errors. It shows `Not saved: ` with the first error.
- Deploying an invalid manifest fails with `Invalid manifest: ` followed by the errors joined with `; `. The active deployment does not change.
- Warnings are not written to the deploy log.

`ManifestParserTest` has cases for a complete valid manifest, the minimal manifest, a missing `entrypoint` and `start`, an invalid name, an unknown key, a health check that names an undefined port, an `env` and secret name collision, the privileged-port warning, an absolute volume path, a volume path that names the project root, two volumes on one path, a requirements path outside the project, health timings below their minimums, duplicate port numbers, an `entrypoint` of the form `app:main`, the warnings for an unshipped `runtimeVersion` and a per-project `profile`, the `migrate` command and its shell-syntax warning, and an encode and parse round trip. [TESTING.md](TESTING.md) records the results.

## How the command is built

The program PocketHost starts is always the embedded Python launcher (`libpocketpython.so`). The manifest only decides the interpreter's arguments. `PythonCommand.resolve` builds them:

1. If `start` is set and not blank, PocketHost trims it and splits it on whitespace. If the first word is `python`, `python3`, `python3.14` or `py`, that word is dropped. The remaining words become the interpreter arguments. `args` is not used.
2. Otherwise PocketHost uses `entrypoint`. A value that ends in `.py` or contains `/` is passed as a file path. Any other value is run as a module with `-m`. `args` is appended in both cases.

The working directory is the deployment's snapshot of the source: `files/projects/<project id>/deployments/<deployment id>/app`.

| Manifest | Interpreter arguments |
|---|---|
| `entrypoint: main.py` | `main.py` |
| `entrypoint: src/server.py` with `args: ["--port", "8100"]` | `src/server.py --port 8100` |
| `entrypoint: myapp` | `-m myapp` |
| `entrypoint: myapp.cli` | `-m myapp.cli` |
| `start: python -m http.server 8100 --bind 127.0.0.1` | `-m http.server 8100 --bind 127.0.0.1` |
| `start: -u main.py` | `-u main.py` |
| `start: gunicorn app:app` | `gunicorn app:app`, so Python tries to open a file named `gunicorn` and fails |

Rules that follow from this code:

- There is no shell. Quotes are not interpreted, so a quoted argument that contains spaces is split into several words.
- Environment variables are not expanded. `start: python main.py --port $PORT` passes the literal text `$PORT`. Read `PORT` inside the program instead.
- `start` cannot run a program other than Python. Run a tool through its module, for example `python -m uvicorn ...`, if the package supports `-m`.
- The validator rejects an `entrypoint` that contains `:` or whitespace, such as `app:main` or `main.py --debug`. To call a function, add a short script that imports and calls it, and use that script as the `entrypoint`. Put arguments in `args`, or write the full command in `start`.
- Interpreter options in `start` reach Python unchanged. [RUNTIMES.md](RUNTIMES.md#filesystem-guard) explains why `-S` and `-I` matter for the filesystem guard.
- The Overview tab's Configuration card shows `start` if it is set, otherwise `entrypoint`.

## Environment variables

PocketHost replaces the workload's environment completely. The workload does not inherit any variable from the PocketHost app process (`NativeProcessBackend` clears the environment before it adds the final set).

### Variables PocketHost sets

| Variable | Value |
|---|---|
| `PORT` | Number of the first entry in `ports`. Not set when there are no ports. |
| `PORT_<NAME>` | Number of each port. `<NAME>` is the port name in upper case with `-` replaced by `_`, for example `PORT_ADMIN_API` for `admin-api`. |
| `POCKETHOST_DATA_DIR` | Absolute path of the first declared volume. Without volumes, the path of the project's default `data` volume. |
| `POCKETHOST_VOLUME_<NAME>` | Absolute path of each declared volume, named like `PORT_<NAME>`. |
| `POCKETHOST_PROJECT` | The manifest `name`. |
| `POCKETHOST_DEPLOYMENT` | The ID of the running deployment. |
| `POCKETHOST_TELEGRAM_BOTS` | JSON array of the project's enabled Telegram bots, each `{"id","username","path"}`. Set only when at least one bot is enabled. Lets the workload route updates (by the `X-PocketHost-Bot` header or the path) and know each bot. Never contains tokens. |
| `HOME` | `files/projects/<project id>/home` |
| `TMPDIR` | `cache/projects/<project id>/tmp`. The ProjectPaths comment notes that the OS may clear this directory. |
| `PATH` | `/system/bin` |

The interpreter variables (`PYTHONHOME`, `PYTHONPATH`, `LD_LIBRARY_PATH`, `SSL_CERT_FILE` and others) are listed in [RUNTIMES.md](RUNTIMES.md#environment).

### Precedence

PocketHost builds the environment in this order. A later step overrides an earlier one for the same name.

| Step | Source | Notes |
|---|---|---|
| 1 | Interpreter defaults from `PythonEnv.base` | `HOME`, `TMPDIR`, `PATH`, `LANG`, `LC_ALL`, `PYTHONUNBUFFERED`, `PYTHONUTF8`, `PYTHONDONTWRITEBYTECODE`, `PYTHONNOUSERSITE`, `SSL_CERT_FILE`, `REQUESTS_CA_BUNDLE`, `PIP_CERT`. |
| 2 | Secrets stored in the app but not listed in `secrets` | Added only for names that steps 3 to 5 did not set. |
| 3 | Manifest `env` | |
| 4 | Environment variables set in the app (Config tab, Environment section) | Override manifest `env`. |
| 5 | Secrets listed in `secrets` | Override steps 3 and 4 when the secret has a stored value. |
| 6 | PocketHost variables | `PORT`, `PORT_<NAME>`, `POCKETHOST_DATA_DIR`, `POCKETHOST_VOLUME_<NAME>`, `POCKETHOST_PROJECT`, `POCKETHOST_DEPLOYMENT`, and `POCKETHOST_TELEGRAM_BOTS` when any bot is enabled. |
| 7 | Reserved runtime variables | `PYTHONHOME`, `LD_LIBRARY_PATH`, `POCKETHOST_LIBPYTHON`, `POCKETHOST_FS_PROTECT`, `POCKETHOST_FS_ALLOW` and `POCKETHOST_FS_READONLY`. A value for these names from steps 2 to 6 is dropped without a message. |

`PYTHONPATH` is handled differently. A `PYTHONPATH` value from steps 2 to 6 is inserted into PocketHost's module path instead of replacing it. It comes after the filesystem guard directory and before the dependency directory.

PocketHost builds the environment once per run, when you start or restart the workload (or Hosting Mode starts it). Automatic restarts within a run reuse it. Changes to environment variables or secrets in the app therefore apply after the next start or restart, and the app says `Restart to apply.` when you save one. Changes to manifest `env` apply on the next deploy.

The dependency install step at deploy time does not receive manifest `env`, app variables or secrets. See [RUNTIMES.md](RUNTIMES.md#installing-packages-with-pip).

## Secrets

- The manifest lists secret names only. You enter values in the app, in the Secrets section of the Config tab. The app does not show a value again after you save it.
- `SecretStore` encrypts each value with AES-256-GCM and binds the ciphertext to the project and the secret name.
- Secret names in the manifest and in the app must match `^[A-Za-z_][A-Za-z0-9_]*$`.
- A name listed in `secrets` that has no stored value is left out of the environment. PocketHost reports no error or warning for it.
- Every non-reserved secret stored for the project is injected, whether or not `secrets` lists it. The `secrets` list is not an allow-list. Listed secrets override app variables and manifest `env`. Unlisted secrets do not override them.
- Names that start with `ph.` are reserved for PocketHost's own credentials (`ph.gateway.token` for the access token, and `ph.telegram.token` or `ph.telegram.token.<bot>` for each Telegram bot's token). They are never injected.
- `SecretRedactor` masks secret values in every captured output line. It replaces each value of 6 or more characters with `███REDACTED███`. It masks all of the project's secrets, including the reserved ones. Shorter values are not masked. Masking happens before a long line is truncated to 8,192 characters, so a cut never leaves part of a secret visible.

EndToEndTest `secrets_are_injected_but_never_logged` covers this: a secret set in the app, and not listed in the manifest, must reach the workload, and its value must not appear in the live logs, the stored logs or the event log. [TESTING.md](TESTING.md) records the result.

## Ports, the gateway and health checks

A `ports` entry declares a port that the workload itself listens on. PocketHost does not open or reserve the port, so the program must bind it. The templates read `PORT` and bind to `127.0.0.1`.

PocketHost uses declared ports in these places:

| Consumer | Which port | Behaviour |
|---|---|---|
| Environment | All | `PORT` holds the first port; `PORT_<NAME>` holds each port. |
| Health check | The port named in `health.port` | Probed on `127.0.0.1`. |
| Gateway (LAN and public exposure) | The first port only | Forwards to `127.0.0.1:<port>`. |
| Telegram connector | The first port only | Posts each bot's updates to its delivery path (`/telegram` by default), tagged with an `X-PocketHost-Bot` header. One project can run several bots. |
| App UI | All | Lists `http://127.0.0.1:<port>` for each port on the Overview tab. |
| Start-up conflict check | All | Refuses to start if another active project declares the same number. |

### Exposure and the gateway

Exposure is a per-project setting in the app. It is not a manifest field. The default is local only. For LAN exposure, PocketHost runs an HTTPS gateway bound to the Wi-Fi address and, if present, the VPN address. The gateway listens on its own port, assigned from 9443 upward, and requires the project's access token. Public exposure goes through the user's relay tunnel. In both cases the gateway forwards requests to `127.0.0.1:<first declared port>`. It answers `503 Service Unavailable` with `Retry-After: 5` unless the workload is RUNNING or DEGRADED. See [ARCHITECTURE.md](ARCHITECTURE.md) and [THREAT_MODEL.md](THREAT_MODEL.md).

Two consequences for manifest authors:

- Only the first entry in `ports` is reachable through the gateway. Put the public HTTP port first.
- PocketHost does not control which address the workload binds. A workload that binds `0.0.0.0` instead of `127.0.0.1` can be reached from the network without the gateway and without the access token.

The app notes that other apps on the same phone can reach loopback ports too.

### Port conflicts

`Supervisor.start` refuses to start a workload if any of its port numbers is declared by another project whose workload is active or waiting to restart. The message is `Port <n> is already used by running project '<name>'`. New projects created from a template get the first port from 8100 upward that no other project declares (`ProjectManager.nextFreePort`).

## Health checks at runtime

`WorkloadController.healthLoop` runs the check for each process start. `SocketHealthProbe` performs one check over a raw loopback socket to `127.0.0.1`:

- A `tcp` check passes when the TCP connection succeeds.
- An `http` check connects, sends `GET <path> HTTP/1.1` with the headers `Host: 127.0.0.1:<port>`, `User-Agent: PocketHost-Health/1` and `Connection: close`, and reads the status line. It passes on any status from 200 to 399. It then drains the rest of the response before closing — honoring `Content-Length` when present, otherwise reading to EOF, capped at 64 KB and bounded by the timeout — so the probe's close never lands on a workload that is still writing and turns into a connection reset in the workload's logs. Draining cannot change the verdict, which is fixed from the status line.
- Each check uses `timeoutSeconds` for the connect and the read, with a minimum of 250 ms. Any exception counts as a failure.

### With `type: none`

There is no probe. The workload moves to RUNNING once the process has been alive for 1.5 seconds. The Overview tab describes this as `none (alive = healthy)`.

### Start-up window

With `http` or `tcp`, probing starts as soon as the process is launched. It does not wait for `gracePeriodSeconds`. PocketHost makes up to (`gracePeriodSeconds` × 1000 + 30,000) / 500 attempts, 500 ms apart. With the defaults that is 90 attempts over at least 45 seconds.

- The first passing check moves the workload to RUNNING and logs `Health check passing on port <port>`.
- If no check passes, the workload moves to DEGRADED. PocketHost logs `Did not pass its <type> health check on port <port> within <n>s` and records it as an `unhealthy` event.

### After start-up

PocketHost checks every `intervalSeconds`. Checks are skipped while the workload is paused.

- After `unhealthyThreshold` consecutive failures, a RUNNING workload moves to DEGRADED. PocketHost logs `Health check failed <n> times in a row` and records it as an `unhealthy` event.
- A passing check moves a DEGRADED workload back to RUNNING and logs `Health recovered`.

A failing health check never stops or restarts the process. DEGRADED is a status only, and the gateway still forwards requests to a DEGRADED workload.

### Effect on restarts and deploys

- A workload counts as stable after 60 seconds of consecutive passing checks. With `type: none`, it counts as stable 60 seconds after it reached RUNNING. Stability resets the restart counter (see [Restart policy and back-off](#restart-policy-and-back-off)).
- When you deploy a new version while the project's workload is running, PocketHost restarts it on the new deployment. It then waits up to `gracePeriodSeconds` + 45 seconds (60 seconds with the defaults) for the first of RUNNING, DEGRADED, FAILED, RETRY_WAIT or STOPPED (`Operations.deploy`). The restart leaves the resting state before the wait begins, so the STOPPED state of the previous run is never taken as the result. If that first state is not RUNNING, or if the wait times out, the new deployment is marked FAILED and the previous deployment is activated and started again. Without an earlier deployment, the new one stays active and the deploy reports that it did not become healthy.

EndToEndTest `failed_deploy_rolls_back_automatically` covers this: a version that exits at start-up must be rolled back, and the previous version must serve requests again. [TESTING.md](TESTING.md) records the result.

## Resources at runtime

None of these limits is enforced by the kernel. PocketHost sets no rlimit or cgroup. It measures the process and stops it from the app.

### `memoryMb`

- Every 10 seconds, PocketHost reads `VmRSS` from `/proc/<pid>/status` of the workload's main process. The Overview tab shows the value as `<n> MB of <memoryMb> MB limit`.
- A sample above `memoryMb` × 1024 KiB counts as a strike. A sample at or below the limit resets the count.
- On the third consecutive strike, PocketHost logs `Using <n> MB, over its <memoryMb> MB limit; terminating`, records a `memory_limit` event, and terminates the workload. Termination sends SIGTERM to the workload's process group, and SIGKILL if the main process is still alive after 10 seconds. Processes still left in the group then get SIGKILL as well.
- Three samples are needed, so SIGTERM arrives 20 to 30 seconds after the process first exceeds the limit and stays above it. A sample that cannot be read is skipped and does not reset the count.

Consequences of this design:

- A process can use more memory than `memoryMb` between samples.
- Memory used by child processes is not counted. Only the main process ID is sampled, although termination reaches the children through the process group.
- Android can kill the process earlier under memory pressure. The validator's warning above 2048 MB says so.
- `memoryMb` plays no part in admission control. Admission checks the device's free memory against the Hosting Mode profile.

### `maxRuntimeSeconds`

When the value is above 0, a timer starts each time the process is launched. When it fires, PocketHost logs `Maximum runtime of <n>s reached; terminating` and terminates the workload's process group (SIGTERM, then SIGKILL after 10 seconds). The timer applies to every workload, including long-running services, and restarts with each launch.

### After a limit stops the process

Both limits end in an ordinary process exit, and the restart policy then decides what happens. Under `on-failure`, a process killed by SIGTERM exits non-zero and is restarted while the restart budget lasts. A program that handles SIGTERM and exits with code 0, as the templates do, is not restarted under `on-failure`. Under `always`, it is restarted either way.

### `profile`

No code applies the manifest's `resources.profile`, and the validator warns when it is not `balanced`. Admission control uses the Hosting Mode profile from the app's settings (stored as the setting `resources.profile`). The profile limits are:

| Hosting Mode profile | Max concurrent workloads | Min free memory | Min battery when unplugged | Highest thermal state allowed at start |
|---|---|---|---|---|
| `battery_saver` | 1 | 400 MB | 30% | LIGHT |
| `balanced` | 3 | 250 MB | 15% | MODERATE |
| `performance` | 6 | 150 MB | 5% | SEVERE |

## Restart policy and back-off

PocketHost starts workloads only while Hosting Mode is on. Within a run, `RestartController.onExit` decides what happens after each exit:

| Policy | Exit code 0 | Non-zero exit code |
|---|---|---|
| `never` | STOPPED | FAILED; event `crashed` with `restart policy is 'never'` |
| `on-failure` | STOPPED; the attempt counter resets | Restart, until the budget is used up |
| `always` | Restart, until the budget is used up | Restart, until the budget is used up |

- If the process cannot be launched at all, PocketHost treats it as exit code 127 (`could not launch or command not found`).
- Exit codes above 128 are shown as `terminated by <signal>` (128 plus the signal number).
- `maxRetries` restarts are allowed. The next exit that calls for a restart gives up instead: the workload moves to FAILED, and PocketHost logs and records the `crash_loop` event `Giving up after <n> restarts (last <exit>)`. With `maxRetries: 0`, the first such exit gives up.
- While waiting, the workload is in RETRY_WAIT. PocketHost logs `Restarting in <seconds>s (attempt <n>)` and records a `restart_scheduled` event. The Overview tab shows the time of the next attempt.
- Stopping the workload during RETRY_WAIT cancels the restart.

### Back-off delay

For restart attempt *n*, PocketHost computes `min(backoffBaseSeconds × 2^(n-1), backoffMaxSeconds)`. It then applies "equal jitter": the actual delay is a random value between half of that number and the full number. With `backoffBaseSeconds: 0`, restarts happen without delay.

| Attempt | Delay range with the defaults (base 2 s, max 300 s) |
|---|---|
| 1 | 1 to 2 s |
| 2 | 2 to 4 s |
| 3 | 4 to 8 s |
| 4 | 8 to 16 s |
| 5 | 16 to 32 s |
| 6 | 32 to 64 s |
| 7 | 64 to 128 s |
| 8 | 128 to 256 s |
| 9 and 10 | 150 to 300 s |

### When the counter resets

- When a run starts. Each start or restart from the app, each start by Hosting Mode, and each redeploy of a running project creates a new counter.
- When the workload has been stable for 60 seconds (see [Health checks at runtime](#health-checks-at-runtime)). A crash after a stable period gets the full budget again.
- On a clean exit (code 0) under `on-failure`.

EndToEndTest `crashing_workload_is_restarted_by_policy` covers this with `policy: on-failure`, `maxRetries: 5`, `backoffBaseSeconds: 1` and `backoffMaxSeconds: 2`: the first run exits with code 3, and the second run must stay up with a restart count of 1. [TESTING.md](TESTING.md) records the result. [LIFECYCLE.md](LIFECYCLE.md) describes the full state machine.

## Volumes and `POCKETHOST_DATA_DIR`

A volume is a directory that survives restarts and redeploys. Each declared volume lives at `files/projects/<project id>/volumes/<name>/`.

Data normally gets into a volume in one of two ways:

- **Import data** on the project's Overview tab: a ZIP, tar.gz, single file, folder or download, checked and snapshot-protected. [MIGRATING.md](MIGRATING.md) describes it.
- **A data folder in the imported project.** When a project is created from a ZIP, folder or Git repository, a non-empty folder at a declared volume `path` is moved out of the source into the volume, so the data is stored once. When "Pull latest from Git" brings such a folder, it goes into the volume only if the volume is empty and the workload is stopped; otherwise it is left out of the source and PocketHost says so.

At deploy time, `DeploymentManager` handles each declared volume in this order. Paths are compared in normalized form, so `./data/` and `data` are the same path.

1. It creates the volume directory if needed. The folder at `path` is not copied into the deployment snapshot.
2. If the source still has a non-empty folder at `path` (for example one created in the Files tab) and the volume is empty, it copies the folder into the volume (`Seeded volume '<name>' from the source folder <path>/`). If the volume already has data, it leaves the volume alone and writes a warning to the deploy log that suggests Import data.
3. It deletes anything else at `path` in the snapshot, such as a regular file.
4. It creates a symbolic link at `path` that points to the volume directory.

The project's default volume `data` (`files/projects/<project id>/volumes/data/`) is always created, even when the manifest declares no volumes. It is linked into the working directory only if the manifest declares it.

The workload finds its volumes through environment variables:

- `POCKETHOST_DATA_DIR` is the path of the first declared volume, or of the default `data` volume when none is declared.
- `POCKETHOST_VOLUME_<NAME>` is the path of each declared volume.

Volume contents are not part of the deployment. The integrity manifest skips the links, and deleting an old deployment removes the link but never the target, because `FileOps` does not follow symbolic links.

EndToEndTest `http_api_deploys_serves_and_persists_across_restart` covers this: the http-api template's visit counter, stored in its volume, must keep its value across a stop and a start. [TESTING.md](TESTING.md) records the result.

## What happens at deploy time

`DeploymentManager.build` turns the current source into an immutable deployment. It does not touch the active deployment, so a failed build leaves the running version as it was. The steps are:

1. **Parse and validate** the source `pockethost.yaml`. Errors fail the build.
2. **Snapshot** the source into `deployments/<deployment id>/app`. The copy skips symbolic links and directories named `.git`, `__pycache__`, `.venv`, `venv`, `node_modules`, `.mypy_cache`, `.pytest_cache` and `.tmp`.
3. **Link volumes** as described above.
4. **Write `CHECKSUMS.sha256`** next to `app/`. It holds one `<sha256>  <relative path>` line for each regular file in the snapshot. Links are excluded. The app's deployment verification recomputes these sums and reports `missing`, `modified` and `unexpected` files.
5. **Install dependencies** if the manifest declares any (see below).
6. **Freeze the code.** PocketHost clears the owner write permission on every regular file in the snapshot. Directories stay writable, so the workload can still create and delete files there. A workload runs as the app's user and owns these files, so it can also restore the permission. The step prevents accidental overwrites; it is not a security boundary.

### Dependencies at deploy time

- PocketHost computes a dependency key from the Python version, the ABI, the text of the requirements file and the sorted `packages` list. The key is the first 16 hex characters of a SHA-256 over that text.
- Dependencies install into `files/projects/<project id>/deps/<key>/`. Deployments of the same project with the same key share one install. A directory with a `.complete` marker is reused, and the deploy log says `Dependencies unchanged; reusing installed set <key>`.
- A new key installs into `deps/<key>.tmp` first and is renamed on success. A pip failure fails the build and deletes the partial install.
- The key covers the requirements file's text only. Unpinned specifiers are not resolved again while the text stays the same. Files included with `-r` from the requirements file are not part of the key. Pin versions (`name==version`) to control what is installed.
- Pruning old deployments deletes dependency sets that no remaining deployment uses.

The pip command, its environment, and what it can and cannot install are described in [RUNTIMES.md](RUNTIMES.md#installing-packages-with-pip).

### Data snapshots and rollback

When a deploy can change data, `Operations.deploy` takes a snapshot of all of the project's volumes first: before the migration when `migrate` is set, otherwise before a running project restarts on the new version. Without `migrate`, a running workload is paused, not stopped, for that copy; with `migrate`, it is stopped first (see below). If there is not enough free storage (the volumes' size plus 256 MB kept free), a deploy without `migrate` continues without a snapshot and records an event; a deploy with `migrate` is refused.

If a running project does not become healthy on the new version, PocketHost rolls the code back automatically. It does not roll the data back, because that would discard changes made in the meantime. Instead it records the snapshot, and the Overview tab offers "Restore data" with the version that failed. PocketHost keeps the newest 3 snapshots it takes on its own.

### Migrations on deploy

```yaml
migrate: python manage.py migrate
```

With `migrate` set, every deploy does this, while no start of the project is allowed:

1. If the workload is running, it is stopped.
2. A snapshot of all volumes is taken.
3. The command runs once with the new deployment's code and dependencies, and with the project's volumes, environment variables, secrets and filesystem guard, the same way the workload runs. It is split on whitespace like `start` (a leading `python` is dropped, and the remaining words are interpreter arguments, so a tool is started by module name: `python -m alembic upgrade head`) and is not run through a shell. Its output goes to the project's logs with the prefix `[migrate]`, with secrets masked.
4. If it exits with a code other than 0, or is still running after 15 minutes (then it is stopped), PocketHost restores the snapshot, marks the new deployment failed, keeps the previous version active and starts it again if it was running. The deploy result says `the migration failed`.
5. Otherwise the new version is activated, and started if the project was running, with the health watch and code rollback described above.

`DataImportDeviceTest.migrate_runs_before_the_new_version_and_a_failure_restores_the_data` covers a successful and a failing migration. [TESTING.md](TESTING.md) records the result.

## Template manifests

The built-in templates in [`Templates.kt`](../app/src/main/kotlin/dev/pockethost/project/Templates.kt) are complete projects that use only the standard library. They are shown here with `{{NAME}}` and `{{PORT}}` replaced by example values.

**HTTP API** (`http-api`): a JSON API with a health check and a visit counter in a volume.

```yaml
name: my-api
runtime: python
entrypoint: main.py
ports:
  - name: http
    port: 8100
volumes:
  - name: data
    path: data
health:
  type: http
  path: /healthz
  port: http
  intervalSeconds: 30
  timeoutSeconds: 5
restart:
  policy: on-failure
  maxRetries: 10
resources:
  memoryMb: 128
```

**Telegram bot** (`telegram-bot`): receives updates from PocketHost's Telegram connector on its first port. The bot token stays in PocketHost and never reaches the workload.

```yaml
name: my-bot
runtime: python
entrypoint: bot.py
ports:
  - name: http
    port: 8101
health:
  type: http
  path: /healthz
  port: http
  intervalSeconds: 30
  timeoutSeconds: 5
restart:
  policy: always
  maxRetries: 20
resources:
  memoryMb: 96
```

**Background worker** (`worker`): no port and no health check, so it counts as RUNNING once it has been alive for 1.5 seconds.

```yaml
name: my-worker
runtime: python
entrypoint: worker.py
env:
  INTERVAL_SECONDS: "30"
volumes:
  - name: data
    path: data
restart:
  policy: on-failure
  maxRetries: 10
resources:
  memoryMb: 64
```

**Blank project** (`blank`): a script that prints and exits. With `policy: never`, a clean exit leaves the workload STOPPED.

```yaml
name: my-project
runtime: python
entrypoint: main.py
restart:
  policy: never
```

See also [../README.md](../README.md), [ARCHITECTURE.md](ARCHITECTURE.md), [FEASIBILITY.md](FEASIBILITY.md) and [BUILDING.md](BUILDING.md).
