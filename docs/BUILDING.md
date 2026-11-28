# Building and developer setup

This guide covers building the app and the relay from source, running the tests, and setting up an
emulator for development. Every command here was used while developing PocketHost 0.1.0 on
Windows 11 with the tool versions in the table, except where a step says it was not run.

## Requirements

| Tool | Version used | Notes |
|---|---|---|
| JDK | Eclipse Temurin 21.0.10 | Gradle 9.9.2 and AGP 9.5.3 need JDK 17 or newer. Only JDK 21 was used. Bytecode targets Java 17. |
| Gradle | 9.9.2 | Downloaded by the wrapper (`gradlew` / `gradlew.bat`); the distribution's SHA-256 is pinned in `gradle/wrapper/gradle-wrapper.properties`. |
| Android Gradle Plugin | 9.5.3 | Uses AGP 9's built-in Kotlin support; the `kotlin-android` plugin is not applied. |
| Kotlin | 2.4.21 | |
| Android SDK platform | android-37.1 | `compileSdk = 37` with `compileSdkMinor = 1`, because current AndroidX releases require it. `targetSdk = 36`, `minSdk = 29`. |
| Android NDK | 26.1.10909125 | Builds the native launcher `libpocketpython.so`. |
| CMake | 3.22.1 | Install from the SDK Manager. |
| Python | 3.13 on the build machine | Only for `scripts/stage_runtime.py`. |
| Network | python.org, Google Maven, Maven Central, services.gradle.org | Needed for the first build. |

Point Gradle at the SDK with a `local.properties` file in the repository root (it is git-ignored):

```properties
sdk.dir=/path/to/Android/Sdk
```

On Windows, escape the path: `sdk.dir=C\:\\Users\\you\\AppData\\Local\\Android\\Sdk`.

## 1. Stage the Python runtime

The APK embeds the official CPython 3.14.10 Android build from python.org. The binaries are not
committed; a script downloads them, checks their pinned SHA-256 values and lays them out:

```sh
python scripts/stage_runtime.py --abis x86_64,arm64-v8a
```

What it does:

- downloads `python-3.14.10-x86_64-linux-android.tar.gz` and
  `python-3.14.10-aarch64-linux-android.tar.gz` (about 23 MB each) into
  `~/.pockethost-build-cache`, and stops if a SHA-256 value does not match;
- writes the interpreter's shared libraries to `app/src/main/jniLibs/<abi>/`;
- writes a trimmed standard library (653 files, about 7 MB compressed per ABI) to
  `app/src/main/assets/python/python-<abi>.phz`, and `runtime.json` next to it.

The output is deterministic: two runs on the development machine produced the same SHA-256 for
`python-x86_64.phz`. Stage both ABIs for a build you give to other people. A build with only
`x86_64` runs on the emulator, but a real arm64 phone would report that no embedded Python exists
for its CPU.

## 2. Build the app

```sh
./gradlew :app:assembleDebug            # Windows: gradlew.bat :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. With both ABIs staged it is
about 95 MB, mostly the two copies of the interpreter and its standard library.

Install it on a connected device or emulator:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Release builds

`./gradlew :app:assembleRelease` produces an unsigned APK unless these environment variables
name a signing key: `POCKETHOST_KEYSTORE` (path to the keystore file),
`POCKETHOST_KEYSTORE_PASSWORD`, `POCKETHOST_KEY_ALIAS` and `POCKETHOST_KEY_PASSWORD`. The
repository never contains a key. R8 minification is off (`isMinifyEnabled = false`);
`app/proguard-rules.pro` contains starting rules that have not been tested. On 2026-11-28 a
release APK was built unsigned and once signed with a throwaway key (checked with
`apksigner verify`), but it was never installed or run.

Keep one release key for the life of the app. Android installs an update only if it is signed
with the same key, and the only way around a different key is to uninstall, which deletes all of
PocketHost's projects and data.

### Continuous integration

`.github/workflows/build.yml` runs on GitHub Actions. APKs are built there, not committed.

- **Every push to `main` and every pull request:** stages the runtime, runs `:core:test` and
  `:relay:test`, builds the debug APK and the test APK, and keeps the debug APK as a run artifact
  for 30 days. The "Full guide" links in that APK point at the repository's own docs.
- **A pushed tag such as `v0.1.0`:** also builds a release APK signed with your key and attaches
  it, with its SHA-256, to a new GitHub release.

Debug APKs from CI are signed with a shared debug key kept in the repository secret
`POCKETHOST_DEBUG_KEYSTORE_BASE64`, so each one installs over the previous one. Create it once:

```sh
keytool -genkeypair -keystore pockethost-ci-debug.keystore -storetype PKCS12 \
    -alias androiddebugkey -storepass android -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=PocketHost CI debug"
base64 -w0 pockethost-ci-debug.keystore   # paste the output into the secret
```

It uses Android's standard debug-key passwords, so the file itself is what must stay private:
anyone holding it can sign an APK that installs as an update over these debug builds and reads
their data. Without the secret (for example in pull requests from forks), CI signs with a
throwaway key and the run shows a warning. A local build uses the same key when the environment
variable `POCKETHOST_DEBUG_KEYSTORE` points at the file; otherwise it uses the PC's own debug key
and cannot update a CI build. Debug and release builds always have different keys.

To set up release signing once:

```sh
keytool -genkeypair -keystore pockethost-release.jks -alias pockethost \
    -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 pockethost-release.jks        # PowerShell: [Convert]::ToBase64String([IO.File]::ReadAllBytes("pockethost-release.jks"))
```

Add four repository secrets (Settings, Secrets and variables, Actions):
`POCKETHOST_KEYSTORE_BASE64` (the base64 text), `POCKETHOST_KEYSTORE_PASSWORD`,
`POCKETHOST_KEY_ALIAS` (`pockethost` above) and `POCKETHOST_KEY_PASSWORD`. Back up the keystore
and its passwords somewhere safe outside the repository. Then publish a release with
`git tag v0.1.0` and `git push origin v0.1.0`. Without the secrets, the release job stops with
an error and publishes nothing.

### Link to the full guides

The "Moving an app?" dialog on the Data card shows a short guide. It also shows a "Full guide"
link to `MIGRATING.md` when the build knows where the docs are published. Set the base URL of the
repository's `docs` folder in `gradle.properties`, or pass it with `-P`:

```properties
pockethost.docsUrl=https://github.com/<owner>/pockethost/blob/main/docs
```

The build accepts only an `https://` URL. With the property empty (the default), the link is
hidden.

## 3. Run the tests

Host (JVM) tests for the `core` library and the relay:

```sh
./gradlew :core:test :relay:test
```

Instrumented tests run real Python processes, so they need an emulator or a device. Build both
APKs, then use the script, which installs them and runs each test class with `am instrument`:

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
powershell -File scripts/device-tests.ps1 -Adb /path/to/adb
```

Results go to `device-results/`. On other systems, run the same steps by hand:

```sh
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r -e class dev.pockethost.EndToEndTest \
    dev.pockethost.test/androidx.test.runner.AndroidJUnitRunner
```

AGP's `connectedDebugAndroidTest` task failed with "Unknown API Level" against the API 35
emulator used for development, which is why the tests are started with `am instrument`.

The lifecycle checks (closing the UI, Doze, killing processes, force-stop, reboot) are driven by
`scripts/lifecycle.ps1` through a debug-only broadcast receiver. See [TESTING.md](TESTING.md) for
what each script covers and the recorded results.

## 4. Build the relay

The relay is a plain JVM program that uses Gradle's `application` plugin:

```sh
./gradlew :relay:installDist
relay/build/install/pockethost-relay/bin/pockethost-relay new-device my-phone
```

`./gradlew :relay:distZip` produces a zip of the same files. Operating the relay is covered in
[RELAY.md](RELAY.md).

## Developer setup

### Android Studio

Open the repository root. The project uses a version catalog (`gradle/libs.versions.toml`) and
AGP 9's built-in Kotlin. Run `scripts/stage_runtime.py` once before the first build; without it
the APK has no interpreter and the Python tests fail.

### Emulator

Development used an Android Virtual Device named `Pixel_8` with the API 35 x86_64 Google Play
system image. Only x86_64 images can run the x86_64 interpreter. This command starts it without a
window, which leaves more memory for Gradle on an 8 GB machine:

```sh
emulator -avd Pixel_8 -no-snapshot-load -no-snapshot-save -no-boot-anim -no-window \
    -gpu swiftshader_indirect -no-audio -memory 2048 -cores 2
```

Two settings reduce flaky UI tests on a slow emulator:

```sh
adb shell settings put global hide_error_dialogs 1   # hide "app isn't responding" dialogs
adb shell pm disable-user com.google.android.apps.messaging
```

Take screenshots with `scripts/shot.ps1 -Name <name>`. It writes through `/data/local/tmp`,
because redirecting `adb exec-out screencap` through PowerShell corrupts the PNG data.

### Low-memory machines

With an emulator running on an 8 GB machine, Gradle runs out of memory with the default settings.
These flags kept builds working:

```sh
./gradlew <tasks> -Dorg.gradle.jvmargs=-Xmx1200m -Pkotlin.compiler.execution.strategy=in-process --no-daemon
```

`scripts/gradle-bg.ps1 -Name <name> -Tasks "<tasks and flags>"` runs a build in the background and
writes `build-<name>.log` and a `build-<name>.done` marker containing the exit code.

### Debug-only lifecycle receiver

Debug builds include `dev.pockethost.debug.DebugCommandReceiver` (in `app/src/debug/`). It accepts
commands over `adb shell am broadcast` to set up a test project and report status, and it is
protected by `android.permission.DUMP`, which only the shell and system hold. Release builds do
not contain it.

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| The wrapper download times out | The wrapper downloads about 130 MB. The timeout in `gradle-wrapper.properties` is 60 seconds; on a very slow link, download `gradle-9.9.2-bin.zip` yourself and place it where the wrapper expects it under `~/.gradle/wrapper/dists/`. |
| "SHA-256 mismatch" from `stage_runtime.py` | The download is corrupt or not the pinned release. Delete it from `~/.pockethost-build-cache` and run the script again. |
| The app reports "No embedded Python for this device's CPU" | The APK lacks the device's ABI. Stage it (`--abis arm64-v8a` for phones) and rebuild. |
| Gradle fails with an out-of-memory error | Use the low-memory flags above, or stop the emulator during builds. |
| `connectedDebugAndroidTest` fails with "Unknown API Level" | Use `scripts/device-tests.ps1` or the `am instrument` commands. |
| A device test class ends at once with "Process crashed", and logcat says the app "failed to complete startup" | Seen on a slow emulator right after a cold boot: Android killed the app while it was still starting. Wait for the emulator to settle, compile both packages ahead of time (`adb shell cmd package compile -m speed -f dev.pockethost`, then the same for `dev.pockethost.test`) and run the script with `-SkipInstall`, because installing again discards the compiled code. |
