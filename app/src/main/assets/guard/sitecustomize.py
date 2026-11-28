"""PocketHost filesystem guard, loaded automatically at interpreter start-up.

Every hosted project runs under PocketHost's single Linux user ID, because unrooted Android gives an
app no way to create additional users. Without a guard, one project could read another project's
files or PocketHost's own database and wrapped key files, or modify the shared Python runtime that
every other project loads.

This module installs a Python audit hook (PEP 578) that refuses file operations inside PocketHost's
private data directory unless the path belongs to this project, and refuses writes to the shared
runtime. It is defence in depth, not a sandbox. Code can bypass it with native extensions or ctypes,
by starting another program (for example through subprocess or os.system), or by launching the
interpreter with -S or -I so this module is never imported. Only run code you trust.

Configuration arrives through environment variables set by PocketHost:
  POCKETHOST_FS_PROTECT   roots that are off-limits (path-separator list)
  POCKETHOST_FS_ALLOW     roots inside those that this project may read and write
  POCKETHOST_FS_READONLY  roots inside those that this project may read but not modify
"""
import os
import sys


def _roots(var):
    out = []
    for p in os.environ.get(var, "").split(os.pathsep):
        if p:
            try:
                out.append(os.path.realpath(p))
            except (OSError, ValueError):
                pass
    return out


def _install():
    protected = _roots("POCKETHOST_FS_PROTECT")
    if not protected:
        return
    allowed = _roots("POCKETHOST_FS_ALLOW")
    readonly = _roots("POCKETHOST_FS_READONLY")
    sep = os.sep
    write_flags = os.O_WRONLY | os.O_RDWR | os.O_CREAT | os.O_TRUNC | os.O_APPEND

    def inside(path, root):
        return path == root or path.startswith(root + sep)

    # Every project shares one UID, so /proc would otherwise expose other workloads' environment
    # (including their secrets) and memory.
    proc_private = {"environ", "mem", "pagemap", "auxv"}

    def foreign_proc_entry(real):
        parts = real.split("/")  # ["", "proc", "<pid>", "<entry>", ...]
        if len(parts) < 4 or parts[1] != "proc" or not parts[2].isdigit():
            return False
        entry = parts[5] if parts[3] == "task" and len(parts) >= 6 else parts[3]
        return entry in proc_private and int(parts[2]) != os.getpid()

    def check(target, write):
        if target is None or isinstance(target, int):
            return  # file descriptors were already authorised when opened
        try:
            path = os.fsdecode(os.fspath(target))
        except TypeError:
            return
        try:
            real = os.path.realpath(path)
        except (OSError, ValueError):
            return
        if foreign_proc_entry(real):
            raise PermissionError(13, "PocketHost: another process's private /proc data is blocked", path)
        for root in allowed:
            if inside(real, root):
                return
        for root in readonly:
            if inside(real, root):
                if write:
                    raise PermissionError(13, "PocketHost: the shared runtime is read-only", path)
                return
        for root in protected:
            if inside(real, root):
                raise PermissionError(13, "PocketHost: access outside this project is blocked", path)

    def opens_for_writing(args):
        mode = args[1] if len(args) > 1 else None
        flags = args[2] if len(args) > 2 else 0
        if isinstance(mode, str) and any(c in mode for c in "wax+"):
            return True
        return isinstance(flags, int) and bool(flags & write_flags)

    reads = {"os.listdir", "os.scandir", "os.chdir"}
    writes = {"os.mkdir", "os.rmdir", "os.remove", "os.chmod", "os.truncate", "os.utime",
              "shutil.rmtree", "os.chown"}
    both_written = {"os.rename", "os.link", "os.symlink", "shutil.move"}

    def hook(event, args):
        if event == "open":
            if args:
                check(args[0], opens_for_writing(args))
        elif event in reads:
            if args:
                check(args[0], False)
        elif event in writes:
            if args:
                check(args[0], True)
        elif event in both_written:
            for a in args[:2]:
                check(a, True)
        elif event == "shutil.copyfile":
            if len(args) >= 2:
                check(args[0], False)
                check(args[1], True)
        elif event == "sqlite3.connect":
            # SQLite opens files in C, outside the "open" event; check the database path here.
            if args and isinstance(args[0], (str, bytes, os.PathLike)):
                db = os.fsdecode(os.fspath(args[0]))
                if db.startswith("file:"):
                    db = db[len("file:"):].split("?", 1)[0].split("#", 1)[0]
                    if db.startswith("//"):
                        db = "/" + db[2:].split("/", 1)[-1] if "/" in db[2:] else ""
                if db and db != ":memory:":
                    check(db, True)

    sys.addaudithook(hook)


_install()
del _install, _roots

# If the project ships its own sitecustomize.py, run it too so we never silently shadow it.
def _chain():
    here = os.path.dirname(os.path.abspath(__file__))
    for entry in sys.path:
        try:
            if not entry or os.path.realpath(entry) == os.path.realpath(here):
                continue
        except (OSError, ValueError):
            continue
        candidate = os.path.join(entry, "sitecustomize.py")
        if os.path.isfile(candidate):
            with open(candidate, "rb") as f:
                code = compile(f.read(), candidate, "exec")
            exec(code, {"__name__": "sitecustomize", "__file__": candidate})
            break


_chain()
del _chain
