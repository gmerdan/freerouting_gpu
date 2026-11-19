"""Process control for benchmark tools: nothing a benchmark command starts outlives it or escapes `stop`.

Shared by the benchmark front-ends (compare_upstream.py and local benches), so `ps`, `stop`, `pause`
and `resume` from any of them see every benchmark process on the machine.

Containment
  A command that starts processes first puts itself in a new Windows job object that is killed when
  its last handle closes (JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE). Every process it starts joins the job
  when it is created, so when the command ends - normally, with Ctrl+C, killed by `stop` or by Task
  Manager - Windows terminates everything it started, grandchildren included. The handle is not
  inheritable: no child keeps the job alive. Elsewhere the command kills its children at exit.

Parent watch
  The command also watches the shell that started it. When that shell goes away (a terminal is
  closed, a background task is stopped), the command ends, and with it what it started. Shell
  scripts that start background lanes lack this: stopping such a script leaves its lanes running,
  and they keep starting new runs.

Supervision of a run
  A run that has saved its result but has not exited within the exit grace is killed and recorded
  as an exit hang; a run longer than its timeout is killed and recorded as timed out. A run that
  cannot be killed (already exiting, stuck in a driver) is reported loudly.

Registry
  Managers and runs are registered in one folder per user (FREEROUTING_BENCH_PROCS, by default
  %LOCALAPPDATA%/freerouting-bench/procs): pid, creation time, what they are. Entries of dead
  processes are ignored and removed. psutil does the process work (listing, suspend, resume, kill).

Pause
  `pause` writes the PAUSE flag in the registry and suspends every run; managers start nothing while
  the flag exists, and do not count paused time against timeouts. `resume` removes it and resumes
  the runs. A run that was paused has paused_s > 0: its wall time is not a clean timing.
"""
from __future__ import annotations

import atexit
import json
import os
import subprocess
import sys
import threading
import time
from pathlib import Path

try:
    import psutil
except ImportError as e:  # pragma: no cover - reported to the user
    raise SystemExit(f"{e}: install the benchmark requirements (pip install -r scripts/benchmark/requirements.txt)")

WINDOWS = os.name == "nt"
REPO = Path(__file__).resolve().parents[2]


def _default_registry() -> Path:
    if os.environ.get("FREEROUTING_BENCH_PROCS"):
        return Path(os.environ["FREEROUTING_BENCH_PROCS"])
    base = os.environ.get("LOCALAPPDATA") if WINDOWS else os.environ.get("XDG_CACHE_HOME")
    return Path(base or Path.home() / ".cache") / "freerouting-bench" / "procs"


PROCS = _default_registry()
PAUSE_FLAG = PROCS / "PAUSE"
MAX_JOBS = 8  # AGENTS.md: at most 8 benchmark jobs at a time

SAVED_MARKERS = (b"Successfully saved output file",)

# Folders and command fragments that make an unregistered process a benchmark process (a stray):
# each front-end adds its own (see strays()).
STRAY_ROOTS: list[Path] = []
STRAY_COMMANDS: list[str] = []

# ----------------------------------------------------------------------------- Windows job object
_job = None  # the handle stays open for the life of this process; closing it kills the job

if WINDOWS:
    import ctypes
    from ctypes import wintypes as wt

    _k32 = ctypes.WinDLL("kernel32", use_last_error=True)
    _k32.CreateJobObjectW.argtypes = [ctypes.c_void_p, wt.LPCWSTR]
    _k32.CreateJobObjectW.restype = wt.HANDLE
    _k32.SetInformationJobObject.argtypes = [wt.HANDLE, ctypes.c_int, ctypes.c_void_p, wt.DWORD]
    _k32.SetInformationJobObject.restype = wt.BOOL
    _k32.AssignProcessToJobObject.argtypes = [wt.HANDLE, wt.HANDLE]
    _k32.AssignProcessToJobObject.restype = wt.BOOL
    _k32.TerminateJobObject.argtypes = [wt.HANDLE, wt.UINT]
    _k32.TerminateJobObject.restype = wt.BOOL
    _k32.IsProcessInJob.argtypes = [wt.HANDLE, wt.HANDLE, ctypes.POINTER(wt.BOOL)]
    _k32.IsProcessInJob.restype = wt.BOOL
    _k32.GetCurrentProcess.restype = wt.HANDLE
    _k32.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
    _k32.OpenProcess.restype = wt.HANDLE
    _k32.GetExitCodeProcess.argtypes = [wt.HANDLE, ctypes.POINTER(wt.DWORD)]
    _k32.GetExitCodeProcess.restype = wt.BOOL
    _k32.CloseHandle.argtypes = [wt.HANDLE]
    _k32.CloseHandle.restype = wt.BOOL

    _JOB_OBJECT_EXTENDED_LIMIT_INFORMATION = 9
    _JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000
    _PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
    _STILL_ACTIVE = 259

    class _BasicLimits(ctypes.Structure):
        _fields_ = [("PerProcessUserTimeLimit", ctypes.c_longlong), ("PerJobUserTimeLimit", ctypes.c_longlong),
                    ("LimitFlags", wt.DWORD), ("MinimumWorkingSetSize", ctypes.c_size_t),
                    ("MaximumWorkingSetSize", ctypes.c_size_t), ("ActiveProcessLimit", wt.DWORD),
                    ("Affinity", ctypes.c_size_t), ("PriorityClass", wt.DWORD), ("SchedulingClass", wt.DWORD)]

    class _IoCounters(ctypes.Structure):
        _fields_ = [(name, ctypes.c_ulonglong) for name in
                    ("ReadOperationCount", "WriteOperationCount", "OtherOperationCount",
                     "ReadTransferCount", "WriteTransferCount", "OtherTransferCount")]

    class _ExtendedLimits(ctypes.Structure):
        _fields_ = [("BasicLimitInformation", _BasicLimits), ("IoInfo", _IoCounters),
                    ("ProcessMemoryLimit", ctypes.c_size_t), ("JobMemoryLimit", ctypes.c_size_t),
                    ("PeakProcessMemoryUsed", ctypes.c_size_t), ("PeakJobMemoryUsed", ctypes.c_size_t)]


def _kill_children() -> None:
    for child in psutil.Process().children(recursive=True):
        try:
            child.kill()
        except psutil.Error:
            pass


def contain() -> bool:
    """Puts this process, and so everything it starts from now on, in a job that dies with it.
    Elsewhere than on Windows, kills the children when this process exits."""
    global _job
    if _job is not None:
        return True
    if not WINDOWS:
        atexit.register(_kill_children)
        return False
    job = _k32.CreateJobObjectW(None, None)
    if not job:
        warn(f"could not create a job object (error {ctypes.get_last_error()}); children are "
             "tracked one by one instead")
        atexit.register(_kill_children)
        return False
    limits = _ExtendedLimits()
    limits.BasicLimitInformation.LimitFlags = _JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
    if not _k32.SetInformationJobObject(job, _JOB_OBJECT_EXTENDED_LIMIT_INFORMATION,
                                        ctypes.byref(limits), ctypes.sizeof(limits)) \
            or not _k32.AssignProcessToJobObject(job, _k32.GetCurrentProcess()):
        warn(f"could not join a job object (error {ctypes.get_last_error()}); children are "
             "tracked one by one instead")
        _k32.CloseHandle(job)
        atexit.register(_kill_children)
        return False
    _job = job
    return True


def in_my_job(pid: int) -> bool:
    if _job is None:
        return False
    handle = _k32.OpenProcess(_PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not handle:
        return False
    try:
        result = wt.BOOL()
        return bool(_k32.IsProcessInJob(handle, _job, ctypes.byref(result))) and bool(result.value)
    finally:
        _k32.CloseHandle(handle)


def end_everything(code: int = 1) -> None:
    """Terminates every process this command started, then this process."""
    if _job is not None:
        _k32.TerminateJobObject(_job, code)  # includes this process
    _kill_children()
    os._exit(code)


def is_exiting(pid: int) -> bool:
    """True for a process that has an exit status but is still there: it is stuck in its exit
    path (a driver call that never returns) and can no longer be terminated."""
    if not WINDOWS:
        return False
    handle = _k32.OpenProcess(_PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not handle:
        return False
    try:
        code = wt.DWORD()
        return bool(_k32.GetExitCodeProcess(handle, ctypes.byref(code))) and code.value != _STILL_ACTIVE
    finally:
        _k32.CloseHandle(handle)


# ----------------------------------------------------------------------------- output
_print_lock = threading.Lock()


def say(message: str) -> None:
    with _print_lock:
        print(message, flush=True)


def warn(message: str) -> None:
    say(f"WARNING: {message}")


# ----------------------------------------------------------------------------- registry
def _entry_path(kind: str, pid: int) -> Path:
    return PROCS / f"{kind}-{pid}.json"


def register(kind: str, pid: int, **info) -> Path:
    PROCS.mkdir(parents=True, exist_ok=True)
    try:
        created = psutil.Process(pid).create_time()
    except psutil.Error:
        created = None
    path = _entry_path(kind, pid)
    path.write_text(json.dumps({"kind": kind, "pid": pid, "created": created,
                                "started": time.strftime("%Y-%m-%d %H:%M:%S"), **info}, indent=2))
    return path


def unregister(kind: str, pid: int) -> None:
    try:
        _entry_path(kind, pid).unlink()
    except FileNotFoundError:
        pass


def _process_of(entry: dict) -> psutil.Process | None:
    try:
        process = psutil.Process(entry["pid"])
        if entry.get("created") is not None and abs(process.create_time() - entry["created"]) > 1.0:
            return None  # the pid was reused
        return process
    except psutil.Error:
        return None


def entries() -> list[tuple[dict, psutil.Process]]:
    """Registered processes that are still alive; entries of dead ones are removed."""
    alive = []
    for path in sorted(PROCS.glob("*-*.json")):
        try:
            entry = json.loads(path.read_text())
        except (OSError, ValueError):
            continue
        process = _process_of(entry)
        if process is None:
            try:
                path.unlink()
            except OSError:
                pass
            continue
        alive.append((entry, process))
    return alive


# ----------------------------------------------------------------------------- parent watch
_LAUNCHER_NAMES = ("python.exe", "pythonw.exe", "py.exe", "python", "python3")


def _shell() -> psutil.Process | None:
    """The process that started this command. A venv's python.exe is a launcher that runs the real
    interpreter as its child with the same arguments; it is skipped, as it lives exactly as long as
    this process and would never be seen to go away."""
    me = psutil.Process()
    parent = me.parent()
    try:
        args = me.cmdline()[1:]
        while parent is not None and parent.name().lower() in _LAUNCHER_NAMES and parent.cmdline()[1:] == args:
            parent = parent.parent()
    except psutil.Error:
        pass
    return parent


def watch_parent(pid: int | None = None, poll_s: float = 1.0) -> None:
    """Ends this command, and everything it started, when process `pid` (default: the shell that
    started it) goes away."""
    try:
        parent = psutil.Process(pid) if pid is not None else _shell()
    except psutil.Error:
        parent = None
    if parent is None:
        warn("the process that started this command is already gone; not watching it")
        return

    def loop():
        while True:
            time.sleep(poll_s)
            if not parent.is_running():
                say(f"The shell that started this command (pid {parent.pid}) is gone: stopping "
                    "everything this command started.")
                end_everything(1)

    threading.Thread(target=loop, name="parent-watch", daemon=True).start()


# ----------------------------------------------------------------------------- pause flag
def paused() -> bool:
    return PAUSE_FLAG.exists()


def wait_while_paused(poll_s: float = 1.0) -> float:
    """Blocks while the pause flag is set; returns the seconds waited."""
    if not paused():
        return 0.0
    start = time.monotonic()
    while paused():
        time.sleep(poll_s)
    return time.monotonic() - start


def _family(process: psutil.Process) -> list[psutil.Process]:
    try:
        return [process] + process.children(recursive=True)
    except psutil.Error:
        return [process]


def _suspend(process: psutil.Process) -> None:
    for p in _family(process):
        try:
            p.suspend()
        except psutil.Error:
            pass


def _resume(process: psutil.Process) -> None:
    for p in _family(process):
        try:
            p.resume()
        except psutil.Error:
            pass


# ----------------------------------------------------------------------------- supervised run
class _LogWatch:
    """Reads a growing console log incrementally and tells when the result was saved."""

    def __init__(self, path: Path):
        self.path = path
        self.position = 0
        self.tail = b""

    def saved(self) -> bool:
        try:
            with open(self.path, "rb") as fh:
                fh.seek(self.position)
                chunk = fh.read()
        except OSError:
            return False
        self.position += len(chunk)
        text = self.tail + chunk
        self.tail = text[-200:]
        return any(marker in text for marker in SAVED_MARKERS)


def supervise(cmd: list[str], console: Path, env: dict | None, label: str, timeout_s: float,
              exit_grace_s: float, cwd: str | Path | None = None, **info) -> dict:
    """Runs `cmd` with its output in `console` and watches it to the end (see the module doc).
    Returns rc, wall_s (time not paused), paused_s, peak_rss_mb (sampled every second) and the flags
    timed_out, exit_hang, unkillable."""
    result = {"timed_out": False, "exit_hang": False, "unkillable": False, "paused_s": 0.0}
    peak_rss = 0
    start = time.monotonic()
    paused_total = 0.0
    paused_since = None
    saved_at = None  # active seconds at which the result was saved
    watch = _LogWatch(console)
    with open(console, "w", encoding="utf-8") as fh:
        proc = subprocess.Popen(cmd, stdout=fh, stderr=subprocess.STDOUT, env=env, cwd=cwd)
    if _job is not None and not in_my_job(proc.pid):
        warn(f"{label}: pid {proc.pid} is not in this command's job object")
    register("run", proc.pid, label=label, console=str(console), **info)
    process = _process_of({"pid": proc.pid, "created": None})
    reason = None
    try:
        while True:
            try:
                proc.wait(timeout=1.0)
                break
            except subprocess.TimeoutExpired:
                pass
            now = time.monotonic()
            if paused():
                if paused_since is None:
                    paused_since = now
                    if process is not None:
                        _suspend(process)
                continue
            if paused_since is not None:
                if process is not None:
                    _resume(process)
                paused_total += now - paused_since
                paused_since = None
            if process is not None:
                try:
                    peak_rss = max(peak_rss, process.memory_info().rss)
                except psutil.Error:
                    pass
            active = now - start - paused_total
            if saved_at is None and watch.saved():
                saved_at = active
            if timeout_s and active > timeout_s:
                reason = "timed_out"
            elif saved_at is not None and active - saved_at > exit_grace_s:
                reason = "exit_hang"
            if reason:
                result[reason] = True
                if reason == "timed_out":
                    warn(f"{label}: still running after {timeout_s:.0f} s; killing pid {proc.pid}")
                else:
                    warn(f"{label}: saved its result {active - saved_at:.0f} s ago but has not exited; "
                         f"killing pid {proc.pid}")
                proc.kill()
                try:
                    proc.wait(timeout=30)
                except subprocess.TimeoutExpired:
                    result["unkillable"] = True
                    warn(f"{label}: pid {proc.pid} could not be terminated"
                         + (" (it is stuck exiting, probably in the GPU driver; a driver reset with"
                            " Win+Ctrl+Shift+B or a reboot clears it)" if is_exiting(proc.pid) else ""))
                break
    finally:
        unregister("run", proc.pid)
    end = time.monotonic()
    if paused_since is not None:
        paused_total += end - paused_since
    result["rc"] = proc.returncode
    result["wall_s"] = round(end - start - paused_total, 3)
    result["paused_s"] = round(paused_total, 3)
    result["peak_rss_mb"] = round(peak_rss / 2**20) if peak_rss else None
    return result


def run_capped(cmd: list[str], timeout_s: float, **kwargs) -> subprocess.CompletedProcess | None:
    """subprocess.run with a timeout that kills the child (and returns None) instead of hanging."""
    try:
        return subprocess.run(cmd, timeout=timeout_s, **kwargs)
    except subprocess.TimeoutExpired:
        warn(f"{Path(cmd[0]).name} did not finish within {timeout_s:.0f} s and was killed")
        return None


# ----------------------------------------------------------------------------- finding processes
def _mine() -> set[int]:
    me = psutil.Process()
    return {me.pid} | {p.pid for p in me.parents()}


# Only these can be benchmark processes; an editor or terminal that names a folder is left alone.
_BENCH_PROCESS_NAMES = {"java.exe", "javaw.exe", "python.exe", "pythonw.exe", "py.exe", "bash.exe", "sh.exe",
                        "kicad-cli.exe", "java", "python", "python3", "bash", "sh", "kicad-cli"}
_ROUTING_NAMES = {"java.exe", "javaw.exe", "kicad-cli.exe", "java", "kicad-cli"}


def _norm(text: str) -> str:
    return text.replace("/", "\\").lower()


def _is_stray_candidate(process: psutil.Process) -> bool:
    try:
        name = process.name().lower()
        if name not in _BENCH_PROCESS_NAMES:
            return False
        line = _norm(" ".join(process.cmdline()))
    except psutil.Error:
        return False
    roots = [_norm(str(r)) for r in STRAY_ROOTS]
    roots += [r.replace("d:\\", "\\d\\").replace("c:\\", "\\c\\") for r in roots]  # Git-bash spelling
    if not any(r in line for r in roots):
        return False
    # Routing and KiCad processes, and whatever starts them (a benchmark command, a shell script);
    # not the watchers and one-liners (ps, follow, ...), which start nothing.
    return name in _ROUTING_NAMES or ".sh" in line or any(_norm(c) in line for c in STRAY_COMMANDS)


def strays(exclude: set[int]) -> list[psutil.Process]:
    """Processes that belong to a benchmark (their command line names one of STRAY_ROOTS) but are
    not registered: leftovers of old scripts, or of a command that lost its registry."""
    registered = set()
    for entry, process in entries():
        # A manager's shell and launcher exit with it, and what it runs is in its job: not strays.
        registered |= {p.pid for p in _family(process)}
        if entry["kind"] == "manager":
            try:
                registered |= {p.pid for p in process.parents()}
            except psutil.Error:
                pass
    found = []
    for process in psutil.process_iter():
        if process.pid in exclude or process.pid in registered or process.pid == 0:
            continue
        if _is_stray_candidate(process):
            found.append(process)
    return found


def busy_processes(exclude: set[int], sample_s: float = 1.0,
                   threshold: float = 50.0) -> list[tuple[psutil.Process, float]]:
    """Processes outside `exclude` using more than `threshold` % of a core over `sample_s`."""
    processes = []
    for process in psutil.process_iter():
        if process.pid in exclude or process.pid in (0, 4):
            continue
        try:
            process.cpu_percent(None)
            processes.append(process)
        except psutil.Error:
            pass
    time.sleep(sample_s)
    busy = []
    for process in processes:
        try:
            load = process.cpu_percent(None)
        except psutil.Error:
            continue
        if load > threshold:
            busy.append((process, load))
    return sorted(busy, key=lambda pl: -pl[1])


# False keeps other processes' command lines (which can name private files) out of the output.
SHOW_COMMAND_LINES = True


def describe(process: psutil.Process) -> str:
    try:
        line = " ".join(process.cmdline()) if SHOW_COMMAND_LINES else ""
    except psutil.Error:
        line = ""
    try:
        name = process.name()
    except psutil.Error:
        name = "?"
    stuck = " [stuck exiting]" if is_exiting(process.pid) else ""
    return f"{name} pid {process.pid}{stuck}" + (f": {line[:140]}" if line else "")


def preflight(require_quiet: bool, planned_jobs: int) -> dict:
    """Refuses to start more than MAX_JOBS runs in all; reports what else loads the machine and
    processes stuck in exit (with require_quiet, refuses to start while there are any). Returns a
    summary of the machine's state for the record."""
    live_runs = [e for e, _ in entries() if e["kind"] == "run"]
    if len(live_runs) + planned_jobs > MAX_JOBS:
        raise SystemExit(f"{len(live_runs)} benchmark runs are already running and {planned_jobs} are planned: "
                         f"more than {MAX_JOBS} at a time is not allowed (see `ps`).")
    mine = _mine()
    stuck = [p for p in psutil.process_iter() if p.pid not in mine and p.pid not in (0, 4) and is_exiting(p.pid)]
    leftovers = strays(mine)
    busy = [(p, load) for p, load in busy_processes(mine | {p.pid for p in stuck})
            if p.pid not in {r["pid"] for r in live_runs}]
    for p in stuck:
        warn(f"stuck in exit, cannot be terminated (driver reset Win+Ctrl+Shift+B or reboot): {describe(p)}")
    for p in leftovers:
        warn(f"unregistered benchmark process (end it with `stop`): {describe(p)}")
    for p, load in busy:
        warn(f"{load:.0f}% CPU: {describe(p)}")
    if live_runs:
        say(f"{len(live_runs)} other benchmark run(s) are running (see `ps`).")
    if require_quiet and (stuck or leftovers or busy or live_runs):
        raise SystemExit("--require-quiet: the machine is not quiet; not starting (timings would be contended).")
    return {"other_benchmark_runs": len(live_runs), "stuck_processes": len(stuck), "strays": len(leftovers),
            "busy_processes": len(busy), "busy_cores": round(sum(load for _, load in busy) / 100.0, 1)}


# ----------------------------------------------------------------------------- commands
def _ago(seconds: float) -> str:
    seconds = int(seconds)
    return f"{seconds // 3600:d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}"


def cmd_ps(_args=None) -> None:
    live = entries()
    mine = _mine()
    for _, p in live:
        try:
            p.cpu_percent(None)
        except psutil.Error:
            pass
    time.sleep(1.0)
    say(f"{'kind':8s} {'pid':>6s} {'state':10s} {'cpu%':>6s} {'MB':>7s} {'time':>8s}  what")
    for entry, p in live:
        try:
            with p.oneshot():
                state = "exiting" if is_exiting(p.pid) else ("paused" if p.status() == psutil.STATUS_STOPPED else p.status())
                load, mb, age = p.cpu_percent(None), p.memory_info().rss / 2**20, time.time() - p.create_time()
        except psutil.Error:
            continue
        what = entry.get("label") or entry.get("what", "")
        say(f"{entry['kind']:8s} {p.pid:6d} {state:10s} {load:6.0f} {mb:7.0f} {_ago(age):>8s}  {what}")
    if not live:
        say("(no registered benchmark processes)")
    if paused():
        say("PAUSED: managers start nothing until `resume`.")
    for p in strays(mine):
        say(f"stray    {describe(p)}")
    for p in psutil.process_iter():
        if p.pid not in mine and p.pid not in (0, 4) and is_exiting(p.pid):
            say(f"STUCK    {describe(p)}")


def cmd_stop(args=None) -> None:
    """Stops every benchmark process: managers first (so no lane starts another run), then runs and
    strays. Suspends them all before killing, so nothing starts anything in between."""
    mine = _mine()
    live = [(e, p) for e, p in entries() if p.pid not in mine]
    targets = [p for _, p in live] + strays(mine)
    for p in targets:
        _suspend(p)
    family = {}
    for p in targets:
        for q in _family(p):
            if q.pid not in mine:
                family[q.pid] = q
    for q in family.values():
        try:
            q.kill()
        except psutil.Error:
            pass
    gone, alive = psutil.wait_procs(list(family.values()), timeout=15)
    try:
        PAUSE_FLAG.unlink()
    except FileNotFoundError:
        pass
    say(f"stopped {len(gone)} process(es)")
    for p in alive:
        warn(f"could not stop {describe(p)}"
             + (" - stuck exiting; a driver reset (Win+Ctrl+Shift+B) or a reboot clears it" if is_exiting(p.pid) else ""))
    entries()  # drop the entries of the processes that are gone
    if getattr(args, "all", False):
        stop_gradle()


def jdk_home() -> Path | None:
    """JAVA_HOME, else the newest JDK 25 under ~/.jdks (IntelliJ's download folder)."""
    if os.environ.get("JAVA_HOME"):
        return Path(os.environ["JAVA_HOME"])
    candidates = sorted((Path.home() / ".jdks").glob("jdk-25*"))
    return candidates[-1] if candidates else None


def stop_gradle() -> None:
    """Stops the Gradle daemons of the repository's builds (they idle for hours holding memory)."""
    env = dict(os.environ)
    home = jdk_home()
    if home:
        env["JAVA_HOME"] = str(home)
    gradlew = ["cmd", "/c", str(REPO / "gradlew.bat")] if WINDOWS else [str(REPO / "gradlew")]
    done = run_capped([*gradlew, "--stop"], 120, cwd=str(REPO), env=env, capture_output=True, text=True)
    if done is not None:
        lines = [line for line in (done.stdout or "").splitlines() if line.strip()]
        say(f"gradle: {lines[-1] if lines else 'rc ' + str(done.returncode)}")


def cmd_pause(_args=None) -> None:
    PROCS.mkdir(parents=True, exist_ok=True)
    PAUSE_FLAG.write_text(time.strftime("%Y-%m-%d %H:%M:%S"))
    mine = _mine()
    count = 0
    for entry, p in entries():
        if p.pid in mine:
            continue
        if entry["kind"] == "run":
            _suspend(p)
            count += 1
        else:  # a manager: leave it running (it waits), suspend what it runs (KiCad DRC, ...)
            for child in p.children(recursive=True):
                try:
                    child.suspend()
                except psutil.Error:
                    pass
    say(f"paused: {count} run(s) suspended; nothing new starts until `resume`")


def cmd_resume(_args=None) -> None:
    try:
        PAUSE_FLAG.unlink()
    except FileNotFoundError:
        pass
    mine = _mine()
    for entry, p in entries():
        if p.pid not in mine:
            for q in _family(p):
                if entry["kind"] == "run" or q.pid != p.pid:
                    try:
                        q.resume()
                    except psutil.Error:
                        pass
    say("resumed")


def add_process_commands(subparsers) -> None:
    """Adds ps, stop, pause and resume to a front-end's argparse subparsers."""
    subparsers.add_parser("ps", help="list benchmark processes").set_defaults(fn=cmd_ps)
    stop = subparsers.add_parser("stop", help="stop every benchmark process, wherever it was started")
    stop.add_argument("--all", action="store_true", help="also stop the Gradle daemons of the repository builds")
    stop.set_defaults(fn=cmd_stop)
    subparsers.add_parser("pause", help="suspend every run; nothing new starts until resume").set_defaults(fn=cmd_pause)
    subparsers.add_parser("resume", help="resume the runs").set_defaults(fn=cmd_resume)


def start_managing(what: str, planned_jobs: int, detach: bool = False, require_quiet: bool = False) -> dict:
    """Contain this command, watch the shell that started it, register it, check the machine."""
    contain()
    if not detach:
        watch_parent()
    register("manager", os.getpid(), what=what[:200])
    return preflight(require_quiet, planned_jobs)


if __name__ == "__main__":  # pragma: no cover
    sys.exit("procctl is a library; use a benchmark front-end (compare_upstream.py, ...)")
