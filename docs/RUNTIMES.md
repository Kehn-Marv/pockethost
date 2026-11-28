# Runtime compatibility

PocketHost has one runtime: CPython 3.14.10 from the official python.org Android release, embedded in the APK. Every workload runs as a child process of the app, started through a small native launcher. Node.js and WebAssembly runtimes are not implemented (see [Future runtimes](#future-runtimes)).

This document describes what ships, how the interpreter starts, which environment it gets, how packages are installed, what the filesystem guard does, and which Python features work. Everything here comes from these sources:

| File | Role |
|---|---|
| [`scripts/stage_runtime.py`](../scripts/stage_runtime.py) | Downloads, verifies, trims and stages the interpreter |
| [`app/build.gradle.kts`](../app/build.gradle.kts) | ABIs, native packaging, launcher build |
| [`app/src/main/cpp/launcher.c`](../app/src/main/cpp/launcher.c), [`CMakeLists.txt`](../app/src/main/cpp/CMakeLists.txt) | The native launcher |
| [`PythonInstallation.kt`](../app/src/main/kotlin/dev/pockethost/runtime/PythonInstallation.kt) | Extracts and verifies the runtime on the device |
| [`PythonRuntimeProvider.kt`](../app/src/main/kotlin/dev/pockethost/runtime/PythonRuntimeProvider.kt) | Preparation, pip, command line |
| [`PythonEnv.kt`](../app/src/main/kotlin/dev/pockethost/runtime/PythonEnv.kt) | Interpreter environment |
| [`NativeProcessBackend.kt`](../app/src/main/kotlin/dev/pockethost/runtime/NativeProcessBackend.kt) | Process creation, PIDs, signals, output |
| [`CaBundle.kt`](../app/src/main/kotlin/dev/pockethost/runtime/CaBundle.kt) | CA certificates for OpenSSL |
| [`sitecustomize.py`](../app/src/main/assets/guard/sitecustomize.py) | Filesystem guard |
| [`RuntimeProvider.kt`](../core/src/main/kotlin/dev/pockethost/core/runtime/RuntimeProvider.kt), [`ExecutionBackend.kt`](../core/src/main/kotlin/dev/pockethost/core/runtime/ExecutionBackend.kt) | Interfaces for runtimes and execution backends |

Paths in this document that start with `files/` or `cache/` are inside the app's private storage (`Context.filesDir` and `Context.cacheDir`).

Related documents: [MANIFEST.md](MANIFEST.md) (how `pockethost.yaml` becomes a command and an environment), [THREAT_MODEL.md](THREAT_MODEL.md) (isolation and the shared user ID), [FEASIBILITY.md](FEASIBILITY.md) (Android platform constraints), [BUILDING.md](BUILDING.md) (staging the runtime and building the APK), [ARCHITECTURE.md](ARCHITECTURE.md), [LIFECYCLE.md](LIFECYCLE.md) and [../README.md](../README.md).

## Test status

- The device tests `PythonExecTest` and `EndToEndTest` run on the Android emulator Pixel_8 (API 35, x86_64). [TESTING.md](TESTING.md) records their results.
- `PythonExecTest` starts the interpreter through `PythonRuntimeProvider.adHocSpec`, which sets no filesystem guard and no dependency directory. `EndToEndTest` runs workloads through the full supervisor, with the guard. Its test `dependencies_install_with_pip_and_are_importable` installs a local pure-Python wheel with the bundled pip and no package index, and `stopping_a_workload_also_stops_the_processes_it_started` checks that a child process started with `subprocess` ends with its workload.
- Not executed: `pip install` from PyPI on a device, because the emulator's internet connection was unreliable. Nothing has run on arm64-v8a, because no physical device was available.

The app's Diagnostics screen runs its own interpreter self-test on any device: it imports `ssl`, `sqlite3`, `hashlib`, `socket` and `json` and reports `ssl.OPENSSL_VERSION`.

## What ships

### Interpreter package

| Item | Value |
|---|---|
| Version | CPython 3.14.10 (`PYTHON_VERSION` in `stage_runtime.py`) |
| Source URL pattern | `https://www.python.org/ftp/python/3.14.10/python-3.14.10-<triple>.tar.gz` |
| ABIs | arm64-v8a (`aarch64-linux-android`) and x86_64 (`x86_64-linux-android`) |
| Android versions | `minSdk = 29` (Android 10), `targetSdk = 36` |

`stage_runtime.py` pins the SHA-256 of each archive:

| ABI | Triple | Pinned SHA-256 of the `.tar.gz` |
|---|---|---|
| x86_64 | `x86_64-linux-android` | `6ebda1fc3f28efc5861cad397254e8ce5d81ba4f83a3cb6a0c124c3826a0e14c` |
| arm64-v8a | `aarch64-linux-android` | `423c80b957330cf0ebb92b9b20f2294c292144a441bdb0ceb8c69d14928e569b` |

The script downloads an archive unless it is already in the cache directory (`--cache`, default `~/.pockethost-build-cache`). It hashes the archive and stops with `SHA-256 mismatch for <file>` if the hash differs from the pin.

There are no 32-bit builds. `abiFilters` in `app/build.gradle.kts` lists only `arm64-v8a` and `x86_64`, and `stage_runtime.py` rejects any other ABI with `unknown abi '<abi>'`. If `runtime.json` has no entry for any of the device's ABIs, `PythonInstallation` fails and the runtime reports `No embedded Python for this device's CPU (<ABIs>)`.

### Build configuration of the staged interpreter

These values come from `_sysconfigdata__android_x86_64-linux-android.py` and `_sysconfigdata__android_aarch64-linux-android.py` in the two staged standard libraries. Of the values below, only `SOABI` and `CC` differ between the ABIs.

| Setting | Value | Meaning |
|---|---|---|
| `ANDROID_API_LEVEL` | `24` | API level the interpreter was built for |
| `SOABI` | `cpython-314-x86_64-linux-android`, or `cpython-314-aarch64-linux-android` on arm64-v8a | Extension module suffix tag |
| `Py_GIL_DISABLED` | `0` | Standard build with the GIL, not free-threaded |
| `Py_DEBUG` | `0` | Release build |
| `PY_SUPPORT_TIER` | `3` | CPython support tier of the platform |
| `HAVE_SEM_OPEN` | `0` | No POSIX named semaphores |
| `CC` | A clang path inside NDK 27.3.13750724, under `/usr/local/lib/android/sdk/` for x86_64 and `/Users/runner/Library/Android/sdk/` for arm64-v8a | The path is on the machine that built CPython, not on the phone |

### Files in the APK

| APK location | Contents | Produced by |
|---|---|---|
| `lib/<abi>/libpython3.14.so`, `libpython3.so` | The interpreter | `stage_runtime.py`, via `app/src/main/jniLibs/<abi>/` |
| `lib/<abi>/libcrypto_python.so`, `libssl_python.so` | OpenSSL | Same |
| `lib/<abi>/libsqlite3_python.so` | SQLite | Same |
| `lib/<abi>/libpocketpython.so` | The launcher (an executable) | CMake, from `launcher.c` |
| `assets/python/python-<abi>.phz` | Zip of `lib/python3.14/`: standard library, `lib-dynload` extension modules and the bundled pip wheel | `stage_runtime.py` |
| `assets/python/runtime.json` | Version, home directory name, and per ABI: asset name, asset SHA-256 and library list | `stage_runtime.py` |
| `assets/guard/sitecustomize.py` | Filesystem guard | Source file |

`useLegacyPackaging = true` makes the package installer extract the native libraries to the app's `nativeLibraryDir`. `noCompress += "phz"` stores the standard-library zip uncompressed in the APK. The zip's own entries are deflate-compressed by the staging script.

The staged files in this workspace have these sizes in bytes:

| File | x86_64 | arm64-v8a |
|---|---|---|
| `python-<abi>.phz` | 7,296,610 (653 entries, 20,877,005 uncompressed) | 7,208,366 (653 entries, 20,568,540 uncompressed) |
| `libpython3.14.so` | 5,797,424 | 5,909,352 |
| `libcrypto_python.so` | 4,640,208 | 4,544,368 |
| `libsqlite3_python.so` | 1,205,160 | 1,217,120 |
| `libssl_python.so` | 1,010,720 | 963,112 |
| `libpython3.so` | 3,504 | 3,768 |

The bundled pip wheel is `pip-26.2.2-py3-none-any.whl` in both. Both `lib-dynload` directories contain the same 67 extension modules.

Staged files are not committed. `.gitignore` lists `/app/src/main/jniLibs/` and `/app/src/main/assets/python/`. Run `python scripts/stage_runtime.py` before building. Its `--abis` option defaults to `x86_64,arm64-v8a`. The `runtime.json` staged in this workspace lists both ABIs. See [BUILDING.md](BUILDING.md).

The script writes the zip entries in archive order, each with the modification time of its archive member (at the earliest 1980-01-01, the zip format's minimum) and permissions 0644. Its docstring states that re-running it under the same host Python version, and therefore the same zlib, produces byte-identical output.

`CMakeLists.txt` links the launcher with `-Wl,-z,max-page-size=16384` and `-Wl,-z,common-page-size=16384` for devices with 16 KB pages. The five staged libraries of each ABI have an ELF LOAD segment alignment of `0x4000` (16 KB), read from their program headers.

## What is removed from the package

`stage_runtime.py` copies two things from the archive: the five libraries in `JNILIBS` from `prefix/lib/`, and the files under `prefix/lib/python3.14/`. Inside the standard library it skips the following:

| Excluded path | Rule in `stage_runtime.py` |
|---|---|
| `test/` | `STDLIB_EXCLUDE_TOP`. The script's comment puts the test suite at about 33 MB. |
| `idlelib/` | `STDLIB_EXCLUDE_TOP` |
| `tkinter/` | `STDLIB_EXCLUDE_TOP` |
| `turtledemo/` | `STDLIB_EXCLUDE_TOP` |
| Any path that contains `__pycache__` | `is_excluded_stdlib` |
| Symbolic links and hard links | Skipped for every archive member |

Nothing else from the archive is staged. The file list of the cached x86_64 archive shows that this leaves out the C headers (`prefix/include`), the pkg-config files (`prefix/lib/pkgconfig`), the OpenSSL engines (`prefix/lib/engines-3`), the OpenSSL legacy provider (`prefix/lib/ossl-modules/legacy.so`), the unsuffixed `libcrypto.so`, `libssl.so` and `libsqlite3.so`, and the `testbed` Gradle project.

Consequences:

- C test-helper modules such as `_testcapi` and `_testinternalcapi` stay in `lib-dynload`, because only the `test` package directory is excluded.
- No `__pycache__` ships, and PocketHost sets `PYTHONDONTWRITEBYTECODE=1`. Python cannot reuse cached bytecode, so it compiles the `.py` files it imports each time a process starts.
- Algorithms that OpenSSL 3 provides only through its legacy provider are unavailable.

## Preparing the runtime on the device

`PythonInstallation.ensurePrepared` runs before every launch. After the first extraction it only reads `runtime.json`, checks for the launcher and reads a marker file. The steps are:

1. Read `assets/python/runtime.json`.
2. Pick the first ABI in `Build.SUPPORTED_ABIS` that has an entry in `runtime.json`. If there is none, fail with `No embedded Python for this device's ABIs: <ABIs>`.
3. Check that `libpocketpython.so` exists in `nativeLibraryDir`. If not, fail with `launcher libpocketpython.so missing from nativeLibraryDir; was the ABI built?`.
4. Compare `files/runtimes/python-3.14.10/<abi>/.staged` with the asset's `assetSha256`. If they differ, extract:
   1. Hash the asset and compare it with `assetSha256`. A mismatch fails with `Python asset <asset> failed integrity check (expected <x>, got <y>)`.
   2. Unzip into `<abi>.tmp`. An entry that would land outside that directory fails with `illegal zip entry <name>`.
   3. Replace the old directory with the new one.
   4. Write the asset hash into `.staged`.
5. Return the interpreter home (`files/runtimes/python-3.14.10/<abi>`), `nativeLibraryDir` and the launcher path.

PocketHost re-extracts the runtime only when the asset hash in `runtime.json` changes, for example after an app update that ships a new asset. It does not re-check the extracted files. The filesystem guard makes the extracted runtime read-only to workloads (see [Filesystem guard](#filesystem-guard)).

`PythonRuntimeProvider.prepare` also exports the CA bundle. `CaBundle.ensure` reads the system certificates from the `AndroidCAStore` keystore and writes them as PEM to `files/runtime/ca-bundle.pem`. It skips aliases that start with `user:`, so user-installed CAs are not trusted by workloads. The file is rewritten when it is older than 24 hours at the time `CaBundle.ensure` runs. `PythonRuntimeProvider` calls `CaBundle.ensure` once and reuses the result for the rest of the app process.

## How the interpreter is launched

### Why a launcher in `nativeLibraryDir`

Android applies a W^X rule to apps that target API level 29 or higher: an app cannot execute files from its writable data directories. PocketHost targets API 36 and requires at least API 29. The app's `nativeLibraryDir` is written by the package installer, is read-only for the app, and allows execution. The comment in `launcher.c` calls it one of the few locations an unrooted app may execute from. PocketHost therefore ships its own executable there. [FEASIBILITY.md](FEASIBILITY.md) discusses the platform constraint.

The launcher is an ELF executable named `libpocketpython.so`. The `lib` prefix and the `.so` suffix make the Android packager treat it as a native library, so the installer extracts it to `nativeLibraryDir`. CMake builds it as a position-independent executable that links only `libdl`. The build passes `-DANDROID_STL=none`, and the launcher needs no Python headers or import libraries.

Loading a shared object is a different operation from executing a file. The standard library's extension modules are loaded with `dlopen` from the extracted runtime in app storage. `PythonExecTest.loads_native_extension_modules` exercises this layout.

### Launch sequence

1. `NativeProcessBackend.launch` starts `<launcher path> <interpreter arguments>` with `ProcessBuilder`, in the working directory of the `ExecSpec`.
2. It clears the inherited environment and sets exactly the `ExecSpec` environment, plus `POCKETHOST_PIDFILE=cache/run/<random UUID>.pid`.
3. When the backend has set `POCKETHOST_PROCESS_GROUP=1` (it always does for the process it starts), the launcher calls `setpgid(0, 0)`, so it leads a new process group whose ID is its own PID, and removes the variable. Processes that the workload starts inherit that group; a launcher they start (for example through `sys.executable`) does not see the variable and stays in the group. If the call fails, the backend later falls back to signalling the launcher alone.
4. The launcher writes its PID to `<pidfile>.tmp` and renames it to the pidfile. It then removes `POCKETHOST_PIDFILE` from its environment, so processes that the workload starts do not inherit it.
5. The launcher calls `dlopen` with `RTLD_NOW | RTLD_GLOBAL` on the value of `POCKETHOST_LIBPYTHON`, or on `libpython3.14.so` when that variable is unset or empty. The dynamic linker finds the library through `LD_LIBRARY_PATH`, which PocketHost sets to `nativeLibraryDir`. `RTLD_GLOBAL` makes the interpreter's symbols visible to extension modules that are loaded later. PocketHost never sets `POCKETHOST_LIBPYTHON`, and a project cannot set it because the name is reserved.
6. The launcher looks up `Py_BytesMain` and calls it with its own `argc` and `argv`. Python behaves like the `python` command, and `sys.executable` is the launcher path.
7. The launcher exits with Python's exit code. If `libpython` cannot be loaded, it prints a `pockethost-launcher:` message to stderr and exits with 127. If `Py_BytesMain` is missing, it prints a similar message and exits with 126.

The arguments come from the manifest, as described in [MANIFEST.md](MANIFEST.md#how-the-command-is-built).

### PIDs, signals and output

- `NativeProcessBackend` gets the child's PID from `Process.pid()` (called through reflection), then from the `pid=<n>` text of `Process.toString()`, then from the pidfile. It polls the pidfile up to 150 times at 20 ms intervals. Without a PID, pause and resume are unavailable, and only SIGTERM and SIGKILL work, through the `Process` API.
- Signals go to the launcher's process group, through `Os.kill(-pid, signal)`. If signalling the group fails, the backend signals the main process alone through `android.os.Process.sendSignal`. Stop sends SIGTERM, then SIGKILL after 10 seconds. Pause sends SIGSTOP and resume sends SIGCONT.
- When the main process exits, and at the end of a stop, every process still left in the group gets SIGKILL, so a forgotten child cannot keep running or keep holding the port. A process that moves itself to another process group or session, for example with `setsid`, is not reached. If such a process keeps the workload's stdout or stderr open, PocketHost stops reading them 3 seconds after the main process exits and logs a warning, so the stop still completes.
- The memory limit samples the resident memory of the main process only ([MANIFEST.md](MANIFEST.md#memorymb)).
- stdout and stderr are read line by line. The supervisor masks secret values, then truncates lines longer than 8,192 characters, so a cut never leaves part of a secret visible. It assigns a log level from common prefixes such as `ERROR` and from tracebacks. `PYTHONUNBUFFERED=1` makes output appear without buffering delay.
- PocketHost never writes to the workload's standard input, so a read from stdin blocks.

## Environment

`PythonEnv.base` builds the interpreter environment. The backend then replaces the process environment with it, so nothing is inherited from the PocketHost app process. "Project values" below means manifest `env`, environment variables set in the app, and secrets; [MANIFEST.md](MANIFEST.md#environment-variables) gives their order.

| Variable | Value for a workload | Can project values change it? |
|---|---|---|
| `PYTHONHOME` | `files/runtimes/python-3.14.10/<abi>` | No. Reserved; a project value is dropped. |
| `LD_LIBRARY_PATH` | The app's `nativeLibraryDir` | No. Reserved. |
| `PYTHONPATH` | Guard directory, then any project `PYTHONPATH` value, then the dependency directory (when the project has dependencies), then the working directory | A project value is inserted, not substituted. |
| `POCKETHOST_FS_PROTECT` | The app's data directory | No. Reserved. |
| `POCKETHOST_FS_ALLOW` | The roots the workload may read and write, separated by `:` | No. Reserved. |
| `POCKETHOST_FS_READONLY` | The interpreter home and `files/runtime`, separated by `:` | No. Reserved. |
| `POCKETHOST_LIBPYTHON` | Not set; the launcher uses `libpython3.14.so` | No. Reserved. |
| `POCKETHOST_PIDFILE` | `cache/run/<UUID>.pid`, removed by the launcher before Python starts | No. The backend sets it last. |
| `PYTHONUNBUFFERED` | `1` | Yes |
| `PYTHONUTF8` | `1` | Yes |
| `PYTHONDONTWRITEBYTECODE` | `1` | Yes |
| `PYTHONNOUSERSITE` | `1` | Yes |
| `LANG`, `LC_ALL` | `C.UTF-8` | Yes |
| `HOME` | `files/projects/<project id>/home` | Yes |
| `TMPDIR` | `cache/projects/<project id>/tmp` | Yes |
| `PATH` | `/system/bin` | Yes |
| `SSL_CERT_FILE`, `REQUESTS_CA_BUNDLE`, `PIP_CERT` | `files/runtime/ca-bundle.pem`, set only when the file exists | Yes |

The supervisor also sets `PORT`, `PORT_<NAME>`, `POCKETHOST_DATA_DIR`, `POCKETHOST_VOLUME_<NAME>`, `POCKETHOST_PROJECT` and `POCKETHOST_DEPLOYMENT` (see [MANIFEST.md](MANIFEST.md#variables-pockethost-sets)).

Other interpreter runs get these environments:

- **`migrate:` at deploy time** runs exactly like the workload: the same environment, secrets, guard and variables, with the new deployment's `app/` folder as the working directory. The command is split on spaces and a leading `python` is dropped, as for `start`; no shell is involved. Its output goes to the project's logs with a `[migrate]` prefix. It has no health check and no restart policy, and it is stopped after 15 minutes.
- **pip at deploy time** gets the same defaults and the guard. Its `PYTHONPATH` is the guard directory, the bundled pip wheel and the working directory, in that order, and the interpreter runs with `-P`. It receives no manifest `env`, no app variables and no secrets.
- **Ad hoc runs** (the Diagnostics self-test, `PythonExecTest`, and the SQLite check of a data import) get no guard. `HOME` is the working directory and `TMPDIR` is `.tmp` inside it. The SQLite check runs in an empty scratch folder beside the staged import, with `-P`, and receives the database paths as arguments, so files in the import can never be imported as Python modules.

## Installing packages with pip

Dependencies are installed when a deployment is built, before the code is frozen. The steps around this one, and the dependency key that lets deployments share an install, are described in [MANIFEST.md](MANIFEST.md#what-happens-at-deploy-time). PocketHost runs pip only if the manifest has `packages` or a requirements file with at least one line that is neither blank nor a comment, and only if that dependency set is not already installed for the project.

### The command

```
libpocketpython.so -P -m pip install --no-input --disable-pip-version-check --no-cache-dir \
    --target files/projects/<project id>/deps/<key>.tmp [-r <requirements file>] [<packages>...]
```

- pip runs from the wheel bundled in the standard library (`ensurepip/_bundled/pip-26.2.2-py3-none-any.whl` in both staged builds). `PythonEnv` puts the wheel on `PYTHONPATH` for this step only, right after the guard directory and before the working directory. pip is not installed into the runtime.
- `-P` keeps Python from putting the working directory first on `sys.path`. Together with the order of `PYTHONPATH`, this means a project file or folder named `pip` cannot shadow pip.
- `--target` puts packages in a per-project directory that later appears on the workload's `PYTHONPATH`. pip does not install into the interpreter's shared `site-packages`.
- stdout and stderr are merged. Each line goes to the deploy log, which starts with `$ pip install ...`.
- `PIP_CERT` and `SSL_CERT_FILE` point pip at the exported CA bundle.
- Manifest `env` is not passed to pip, so `PIP_*` variables set there have no effect on installs. pip does read options such as `--index-url` from a requirements file (a standard pip feature).

### Result

- Exit code 0: the directory is renamed to `deps/<key>` and marked complete.
- Any other exit code fails the build with `pip exited with code <n>`. If one of the last 20 output lines contains `No matching distribution`, `requires a compiler`, `Failed building wheel` or `subprocess-exited-with-error`, PocketHost appends `. Some packages need native code that has no Android build.` The new deployment is marked FAILED and its files are deleted. The active deployment does not change.

### What can and cannot be installed

- **Pure-Python wheels** (`py3-none-any`) need no compilation. PocketHost is written for this case: the http-api template's `requirements.txt` says `# Add pure-Python dependencies here, one per line.` `EndToEndTest.dependencies_install_with_pip_and_are_importable` installs a local wheel this way. Installing from PyPI has not been run on a device.
- **Packages that must be compiled** cannot be installed. There is no compiler on the phone: the `CC` value in the staged build configuration is a path on the build machine, and `PATH` is `/system/bin`. When pip finds no matching wheel, it tries to build the source distribution, and that fails for C, C++ or Rust code.
- **Wheels with compiled code** install only if pip considers them compatible with this interpreter. PocketHost passes no `--platform`, `--abi`, `--python-version`, `--only-binary` or `--prefer-binary` option, so pip applies its own tag rules for the running interpreter. Such a wheel must be built for Android, for CPython 3.14 (or the stable ABI) and for the device's ABI. Wheels tagged `manylinux` or `musllinux` target glibc or musl Linux, not Android. No Android wheel with compiled code has been tested.
- **Internet access** is required. pip downloads from the package index, and `--no-cache-dir` means nothing is cached, so each new dependency key downloads everything again. The exception is a requirements file that points pip at local files, for example with `--no-index` and `--find-links` to wheels in the project. The `Templates.kt` comment says each template deploys offline because its only dependency is the standard library.

### Limits of installing with `--target`

- The dependency directory is on `PYTHONPATH`, not a site directory. Python does not process `.pth` files there, so packages that rely on a `.pth` hook do not get it.
- Console scripts that pip writes into the dependency directory are not on `PATH`, and the W^X rule forbids executing files from app storage. Start tools with `python -m <module>` in `start`.
- `.venv` and `venv` directories are not copied into deployments, so a virtual environment in the source has no effect. Declare dependencies in the manifest or a requirements file instead.

## Filesystem guard

### Why it exists

Every workload, every pip run and PocketHost itself run under the app's single Linux user ID. The guard's docstring explains that unrooted Android gives an app no way to create more users. Without a guard, one project could read another project's files or PocketHost's database and wrapped key files, or modify the shared Python runtime that every other project loads.

The guard is a Python audit hook (PEP 578) installed by `sitecustomize.py`. It is defence in depth, not a sandbox. Its docstring names the ways around it: native extensions or `ctypes`, starting another program (for example through `subprocess` or `os.system`), and launching the interpreter with `-S` or `-I` so that the guard is never imported. It asks users to run only code they trust. [THREAT_MODEL.md](THREAT_MODEL.md) covers the wider isolation model.

### How it is loaded

1. `PythonRuntimeProvider` copies `assets/guard/sitecustomize.py` to `files/runtime/guard/sitecustomize.py`, and rewrites it if it differs from the bundled copy. It makes this check once per app process.
2. `PythonEnv` puts `files/runtime/guard` first on `PYTHONPATH` and sets `POCKETHOST_FS_PROTECT`, `POCKETHOST_FS_ALLOW` and `POCKETHOST_FS_READONLY` (lists separated by `:`). A project cannot set these names.
3. At start-up, Python's `site` module imports `sitecustomize`, which installs the hook with `sys.addaudithook`. If `POCKETHOST_FS_PROTECT` is empty, no hook is installed.
4. The guard then runs the first other `sitecustomize.py` it finds on `sys.path`, such as one in the project, so a project's own file is not silently shadowed.

### What it protects

| Setting | Value for a workload and for its pip runs |
|---|---|
| Protected root (`POCKETHOST_FS_PROTECT`) | The app's data directory (`applicationInfo.dataDir`), which contains `files/`, `cache/` and the database |
| Allowed roots, read and write (`POCKETHOST_FS_ALLOW`) | `files/projects/<project id>/` (the project's source, deployments, dependencies, volumes and home) and `cache/projects/<project id>/tmp/` (`TMPDIR`) |
| Read-only roots (`POCKETHOST_FS_READONLY`) | `files/runtimes/python-3.14.10/<abi>/` (the interpreter home) and `files/runtime/` (the guard and the CA bundle) |
| Private files of other processes | `/proc/<pid>/environ`, `mem`, `pagemap` and `auxv`, also under `/proc/<pid>/task/<tid>/`, for every PID other than the process's own. All projects share one user ID, so these files would otherwise expose other workloads' environments, including their secrets, and their memory. |

### How a check works

- Events checked as reads of their first argument: `os.listdir`, `os.scandir`, `os.chdir`.
- Events checked as writes of their first argument: `os.mkdir`, `os.rmdir`, `os.remove`, `os.chmod`, `os.truncate`, `os.utime`, `shutil.rmtree`, `os.chown`.
- Events checked as writes of their first two arguments: `os.rename`, `os.link`, `os.symlink`, `shutil.move`.
- `open` counts as a write when its mode contains `w`, `a`, `x` or `+`, or its flags contain `O_WRONLY`, `O_RDWR`, `O_CREAT`, `O_TRUNC` or `O_APPEND`, and as a read otherwise. `shutil.copyfile` reads its source and writes its destination.
- `sqlite3.connect` counts as a write of the database path, because SQLite opens files in C, without an `open` event. For a `file:` URI the guard checks the path without the query and fragment. `:memory:` is not checked.
- The hook resolves each path with `os.path.realpath`, so symbolic links are followed. `/proc/self` therefore resolves to the process's own PID.
- The checks run in this order. Another process's private `/proc` file raises `PermissionError(13, "PocketHost: another process's private /proc data is blocked", path)`. A path inside an allowed root passes. A path inside a read-only root passes for a read and raises `PermissionError(13, "PocketHost: the shared runtime is read-only", path)` for a write. Any other path inside the protected root raises `PermissionError(13, "PocketHost: access outside this project is blocked", path)`.
- Apart from the `/proc` files above, paths outside the protected root are not checked. Integer file descriptors and arguments that are not paths are not checked.

`EndToEndTest.guard_blocks_access_to_other_projects_and_app_secrets` covers these rules. It expects the guard to refuse `open()` on another project's volume file, `os.listdir()` on `files/keys`, `open()` on the database file, writes to the standard library and to the guard file, reading the parent process's `/proc/<pid>/environ`, and `sqlite3.connect` on a database in another project's volume. It expects the workload to be able to read the standard library and its own `/proc/self/environ`, and to write and read its own volume. [TESTING.md](TESTING.md) records the result.

### Limitations

- Native code bypasses audit hooks. That includes C extension modules and `ctypes`.
- Only the events listed above are checked. Other operations pass without a check, including `subprocess.Popen`, `os.exec`, `os.posix_spawn` and `os.system`, and the files that a started program opens.
- A child process that is not Python, such as a program in `/system/bin`, does not load the guard. A Python child process started with `sys.executable` and the inherited environment loads it again.
- The guard loads through the `site` module from `PYTHONPATH`. A `start` command that passes `-S` (do not import `site`) or `-I` (isolated mode, which ignores `PYTHONPATH`) runs without it.
- The read-only roots hold only against Python file operations. Native code, other programs and an interpreter started with `-S` or `-I` can still write to the interpreter home and `files/runtime/`, and such a change affects every project. PocketHost re-checks the guard file once per app process and re-extracts the interpreter only when the asset hash changes.
- Inside its own project directory, a workload can change anything, including its source, older deployments and the read-only permission on its deployed code.

## Compatibility table

| Feature | Status | Notes |
|---|---|---|
| CPython 3.14.10 on x86_64 | Supported | Exercised by `PythonExecTest` and `EndToEndTest` on the Pixel_8 emulator, API 35. [TESTING.md](TESTING.md) records the results. |
| CPython 3.14.10 on arm64-v8a | Not verified | The archive checksum is pinned, the ABI is in `abiFilters`, and both ABIs are staged in this workspace with 16 KB-aligned libraries. No physical device was available. |
| 32-bit ABIs (armeabi-v7a, x86) | Not supported | Not in `abiFilters` or `ABI_INFO`. |
| Android 9 (API 28) and older | Not supported | `minSdk = 29`. |
| Choosing a Python version | Not supported | One interpreter per APK. The manifest's `runtimeVersion` is only displayed. |
| Free-threaded (no-GIL) Python | Not supported | `Py_GIL_DISABLED` is 0. |
| Standard output and error | Supported | `PythonExecTest.prints_and_reports_version`. Log lines over 8,192 characters are truncated. |
| Standard input | Not supported | PocketHost never writes to the stdin pipe. |
| `ssl`, `sqlite3`, `hashlib`, `json`, `zlib`, `lzma`, `ctypes` | Supported | Imported by `PythonExecTest.loads_native_extension_modules`, which also prints the OpenSSL and SQLite versions and a SHA-256 digest. |
| Other standard-library C modules (for example `_asyncio`, `_decimal`, `_bz2`, `_zstd`, `_zoneinfo`, `mmap`, `_interpreters`) | Not verified | Present in the staged `lib-dynload` of both ABIs. No test imports them. |
| Threads | Supported | The http-api template's `ThreadingHTTPServer` serves the requests of `EndToEndTest.http_api_deploys_serves_and_persists_across_restart`. |
| TCP and HTTP servers on `127.0.0.1` | Supported | `PythonExecTest.serves_a_local_http_request` and the `EndToEndTest` HTTP tests. |
| Reading and writing files in the working directory and volumes | Supported | `PythonExecTest.can_write_and_read_project_files` (an ad hoc run without the guard). The `EndToEndTest` guard test writes and reads its own volume. |
| Pause and resume (SIGSTOP, SIGCONT) | Supported | Sent to the whole process group. `EndToEndTest.pause_freezes_and_resume_continues_a_real_process` checks that the kernel reports state `T` while paused and that the server answers again after resume. |
| Stop (SIGTERM, then SIGKILL after 10 s) | Supported | Sent to the whole process group. `EndToEndTest` stops workloads and checks for STOPPED. Whether a program's SIGTERM handler ran is not asserted. |
| Outbound network and TLS (`ssl`, `urllib`) | Not verified | The CA bundle from `AndroidCAStore` is set through `SSL_CERT_FILE`. The app's network security configuration covers only the app's own Kotlin networking, so it does not restrict workloads. The emulator's internet connection was unreliable. |
| User-installed CA certificates | Not supported | `CaBundle` skips aliases that start with `user:`, and no caller enables `includeUserCas`. |
| pip: pure-Python wheels | Not verified from PyPI | Implemented with `pip install --target`. `EndToEndTest.dependencies_install_with_pip_and_are_importable` installs a local wheel with `--no-index` ([TESTING.md](TESTING.md) records the result). Installing from PyPI needs internet and has not been run on a device. |
| pip: source distributions that need a compiler | Not supported | No compiler on the phone. |
| pip: wheels with compiled code built for Android | Not verified | pip chooses wheels by its own tag rules. PocketHost passes no platform options. |
| pip: `manylinux` and `musllinux` wheels | Not supported | Built for glibc or musl Linux, not Android. |
| `.pth` files in dependencies | Not supported | Dependencies are on `PYTHONPATH`, not in a site directory. |
| Console scripts installed by pip | Not supported | Not on `PATH`, and app storage is not executable. Use `python -m`. |
| Virtual environments | Not supported | `.venv` and `venv` are excluded from snapshots. Dependencies go through `pip --target`. |
| `subprocess` | Not verified | `_posixsubprocess` is present, `PATH` is `/system/bin` and `sys.executable` is the launcher. Children share the workload's process group, so stop, pause and resume reach them, and they are killed when the main process exits. `EndToEndTest.stopping_a_workload_also_stops_the_processes_it_started` covers a Python child ([TESTING.md](TESTING.md) records the result). Non-Python children are outside the guard. The memory of child processes does not count against `memoryMb`. See also the child-process limit below. |
| `multiprocessing` locks, queues and pools, `multiprocessing.shared_memory`, `ProcessPoolExecutor` | Not supported | `_multiprocessing` and `_posixshmem` are absent from the staged build, and `HAVE_SEM_OPEN` is 0. |
| `ctypes` calls into C libraries | Not verified | The module imports (see above), but no test calls a C function through it. Native calls bypass the filesystem guard. |
| `curses`, `readline`, `grp` | Not supported | `_curses`, `readline` and `grp` are absent from the staged build. |
| `tkinter`, `turtledemo`, `idlelib`, `test` | Not supported | Removed by `stage_runtime.py`. |
| `dbm.gnu`, `dbm.ndbm` | Not supported | `_gdbm` and `_dbm` are absent from the staged build. |
| OpenSSL legacy-provider algorithms (for example MD4) | Not supported | `ossl-modules/legacy.so` is not staged. |
| `zoneinfo` time zones | Not verified | The build's `TZPATH` is `/usr/share/zoneinfo:/usr/lib/zoneinfo:/usr/share/lib/zoneinfo:/etc/zoneinfo`. If no time zone files exist there, `ZoneInfo` raises `ZoneInfoNotFoundError` unless the `tzdata` package is installed. |
| Filesystem guard | Supported with limitations | Covered by the `EndToEndTest` guard test ([TESTING.md](TESTING.md) records the result). It is an audit hook, not a sandbox (see [Limitations](#limitations)). |
| Running a program other than Python as the workload | Not supported | The executable is always the launcher. |
| Node.js | Not supported | Not implemented. |
| WebAssembly | Not supported | Not implemented. |

The module lists come from the staged x86_64 build: its `lib-dynload` directory and the `PyInit_` symbols in `libpython3.14.so`, which are the built-in modules. The staged arm64-v8a `lib-dynload` contains the same modules.

## Platform limits outside Python

- **Hosting Mode.** PocketHost runs workloads only while Hosting Mode is on. The `HostingController` comment gives the reason: only a foreground service keeps the app process, and therefore its child processes, alive and unfrozen.
- **Screen off.** The Keep CPU awake setting is on by default and holds a partial wake lock while hosting. With it off, Diagnostics reports that timers in workloads pause while the screen is off.
- **Child processes.** Diagnostics notes that Android 12 and later may kill app child processes when more than 32 exist device-wide (the "phantom process" limit). Each workload is an app child process.
- **One user ID.** `NativeProcessBackend` describes its isolation as a separate OS process per workload under the app's single Linux UID, and states that it is not a security sandbox between projects.
- **Loopback.** The app notes that other apps on the same phone can reach loopback ports.

## Future runtimes

Node.js and WebAssembly are not implemented. The repository contains no code for either. `ManifestValidator` accepts only `runtime: python` (`KNOWN_RUNTIMES = setOf("python")`), so `runtime: node` fails with `runtime 'node' is not supported (supported: python)`.

The `:core` module defines two interfaces for adding runtimes and execution mechanisms. Both are pure Kotlin, without Android dependencies.

### `RuntimeProvider`

A runtime provider manages one language runtime: discovery, preparation, dependency installation, and turning a project into an `ExecSpec`. From [`RuntimeProvider.kt`](../core/src/main/kotlin/dev/pockethost/core/runtime/RuntimeProvider.kt), with comments removed and short declarations joined:

```kotlin
interface RuntimeProvider {
    val runtimeId: String
    val displayName: String
    suspend fun discover(): RuntimeStatus
    suspend fun prepare(log: RuntimeLog = RuntimeLog { }): RuntimeDescriptor
    suspend fun installDependencies(context: LaunchContext, log: RuntimeLog = RuntimeLog { }): DependencyResult
    fun buildExecSpec(descriptor: RuntimeDescriptor, context: LaunchContext): ExecSpec
}

data class RuntimeStatus(val runtimeId: String, val available: Boolean, val installed: Boolean,
                         val version: String?, val detail: String? = null)
data class RuntimeDescriptor(val runtimeId: String, val version: String,
                             val executablePath: String, val baseEnv: Map<String, String>)
data class LaunchContext(val manifest: Manifest, val projectWorkingDir: String, val projectDepsDir: String,
                         val resolvedEnv: Map<String, String>, val homeDir: String? = null,
                         val tmpDir: String? = null, val allowedPaths: List<String> = emptyList())
sealed interface DependencyResult {
    data class Success(val installed: List<String>) : DependencyResult
    data class Failure(val reason: String, val unsupported: List<String> = emptyList()) : DependencyResult
}
fun interface RuntimeLog { fun line(text: String) }
```

`PythonRuntimeProvider` implements it as follows:

| Member | Python implementation |
|---|---|
| `runtimeId`, `displayName` | `python`, `Python` |
| `discover()` | Checks for a matching ABI in `runtime.json` and reports `Embedded CPython for <abi>` |
| `prepare()` | Extracts the runtime, exports the CA bundle, returns the launcher as `executablePath` and an empty `baseEnv` |
| `installDependencies()` | Runs pip with `--target` into `projectDepsDir` |
| `buildExecSpec()` | Builds the arguments with `PythonCommand.resolve` and the environment with `PythonEnv.base`, including the guard |

### `ExecutionBackend`

An execution backend launches processes. From [`ExecutionBackend.kt`](../core/src/main/kotlin/dev/pockethost/core/runtime/ExecutionBackend.kt), with comments removed and short declarations joined:

```kotlin
interface ExecutionBackend {
    val id: String
    val isolationDescription: String
    fun isAvailable(): Boolean
    suspend fun launch(spec: ExecSpec): ProcessHandle
}

data class ExecSpec(val executablePath: String, val args: List<String>, val workingDir: String,
                    val env: Map<String, String>, val redirectErrorStream: Boolean = false)

interface ProcessHandle {
    val pid: Long
    val isAlive: Boolean
    val output: Flow<OutputLine>
    suspend fun awaitExit(): Int
    fun signal(signal: PosixSignal): Boolean
    suspend fun terminate(graceMillis: Long = 10_000)
}

enum class PosixSignal(val number: Int) { SIGHUP(1), SIGINT(2), SIGKILL(9), SIGTERM(15), SIGCONT(18), SIGSTOP(19) }
```

The interface comments set these contracts:

- `ExecSpec.env` is the complete, final environment. The backend does not merge it with its own.
- `output` is meant to be collected exactly once. It completes after the process exits and both streams drain.
- `awaitExit` suspends until the process exits and returns its exit code.
- `signal` is best effort and returns `false` if the process is already gone.
- `terminate` sends SIGTERM and then SIGKILL after `graceMillis`.
- The `SIGCONT` and `SIGSTOP` numbers are the Linux values on arm64 and x86_64.

The only implementation is `NativeProcessBackend` (`id` = `native-process`), which uses `ProcessBuilder` and applies `signal` and `terminate` to the launcher's process group ([PIDs, signals and output](#pids-signals-and-output)). The interface comment names isolated services and the Android Virtualization Framework as possible future backends. Neither exists. No code calls `isAvailable()` yet.

### What adding a runtime would involve today

Implementing `RuntimeProvider` is not enough on its own, because the app wires the Python provider in directly:

- `ManifestValidator.KNOWN_RUNTIMES` must include the new runtime ID.
- `Supervisor` and `DeploymentManager` take a `PythonRuntimeProvider` in their constructors, not a `RuntimeProvider`. `DeploymentManager` also calls `dependencyKey`, which is not part of the interface. Both would need to choose a provider from `manifest.runtime`.
- `AppGraph` constructs exactly one provider.
- `ProjectManager` records `runtime = "python"` for every new project.
- Crash recovery in `Supervisor.reconcileAfterRestart` identifies orphaned processes by the text `libpocketpython.so` in `/proc/<pid>/cmdline`.
- The new runtime's executable faces the same W^X rule as the Python launcher, so it would have to run from `nativeLibraryDir`.
- The filesystem guard is specific to Python. Another runtime would need its own mechanism or would run without one.

A new `ExecutionBackend` plugs in at a single place: `AppGraph` passes the backend to `PythonRuntimeProvider` and `Supervisor`, and `WorkloadController` depends only on the interface. Memory sampling reads `/proc/<pid>/status` through `ProcessMetrics`, using `ProcessHandle.pid`.
