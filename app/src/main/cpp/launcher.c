/*
 * PocketHost native Python launcher.
 *
 * This tiny program is built as "libpocketpython.so" (an ELF executable despite the .so name) so
 * Android extracts it into the app's nativeLibraryDir, which is one of the few locations an
 * unrooted app may execute from. The supervisor execs it as a real child process, which gives us a
 * genuine PID, signal delivery, independent crash isolation, and real stdout/stderr pipes.
 *
 * It loads libpython at runtime with dlopen and hands control to Py_BytesMain, so it behaves
 * exactly like the standard `python` executable: `libpocketpython.so script.py`,
 * `libpocketpython.so -m pip ...`, etc. Because argv[0] is this launcher, Python sets
 * sys.executable to it, so subprocess re-execution and pip both work.
 *
 * Process group: when POCKETHOST_PROCESS_GROUP=1 (set by the supervisor for the process it
 * spawns), the launcher calls setpgid(0, 0) first, so the workload and everything it spawns share
 * one process group whose id is the launcher's PID.
 *
 * PID reporting: Java's Process API does not reliably expose the child PID on every Android
 * release, yet the supervisor needs it to deliver SIGTERM/SIGSTOP/SIGCONT and to read /proc. If
 * POCKETHOST_PIDFILE is set, the launcher writes its own PID there (atomically, via rename) before
 * starting Python. exec() preserves the PID, so this is exactly the process the supervisor spawned.
 *
 * Deliberately dependency-free (ANDROID_STL=none): the native build never needs the Python
 * headers or import libraries, so it always compiles regardless of which runtime is staged.
 */
#include <dlfcn.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef int (*py_bytes_main_t)(int, char **);

static void write_pidfile(void) {
    const char *pidfile = getenv("POCKETHOST_PIDFILE");
    if (pidfile == NULL || pidfile[0] == '\0') {
        return;
    }
    char tmp[PATH_MAX];
    if (snprintf(tmp, sizeof tmp, "%s.tmp", pidfile) >= (int) sizeof tmp) {
        return;
    }
    int fd = open(tmp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd >= 0) {
        char buf[32];
        int n = snprintf(buf, sizeof buf, "%d\n", (int) getpid());
        if (n > 0 && write(fd, buf, (size_t) n) == n) {
            close(fd);
            rename(tmp, pidfile);
        } else {
            close(fd);
            unlink(tmp);
        }
    }
    /* Do not leak the variable to processes the workload spawns. */
    unsetenv("POCKETHOST_PIDFILE");
}

/*
 * Lead a new process group (pgid == pid) when the supervisor asks for it. Processes the workload
 * starts inherit the group, so the supervisor can signal all of them: a stop or pause reaches
 * them too. The request is removed from the environment, so a nested launcher (for example a
 * subprocess started with sys.executable) stays in its parent's group instead of escaping into a
 * group of its own. Failure is harmless; the supervisor then signals this process alone.
 */
static void enter_own_process_group(void) {
    const char *flag = getenv("POCKETHOST_PROCESS_GROUP");
    if (flag != NULL && strcmp(flag, "1") == 0) {
        setpgid(0, 0);
    }
    unsetenv("POCKETHOST_PROCESS_GROUP");
}

int main(int argc, char **argv) {
    enter_own_process_group();
    write_pidfile();

    const char *libname = getenv("POCKETHOST_LIBPYTHON");
    if (libname == NULL || libname[0] == '\0') {
        libname = "libpython3.14.so";
    }

    /* RTLD_GLOBAL so the interpreter's symbols are visible to extension modules
     * (lib-dynload/*.so) that are dlopened later during import. */
    void *handle = dlopen(libname, RTLD_NOW | RTLD_GLOBAL);
    if (handle == NULL) {
        fprintf(stderr, "pockethost-launcher: cannot load %s: %s\n", libname, dlerror());
        fflush(stderr);
        return 127;
    }

    py_bytes_main_t py_main = (py_bytes_main_t) dlsym(handle, "Py_BytesMain");
    if (py_main == NULL) {
        fprintf(stderr, "pockethost-launcher: Py_BytesMain not found in %s: %s\n", libname, dlerror());
        fflush(stderr);
        return 126;
    }

    return py_main(argc, argv);
}
