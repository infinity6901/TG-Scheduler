"""Host-side Python runtime for user bot scripts (Chaquopy).

Each hosted bot runs on its own Python thread. Process-global state is isolated as far as CPython
allows:

* ``os.environ`` is replaced once with a proxy which layers a *thread-local* overlay over the real
  environment, so two bots that both read ``os.getenv("BOT_TOKEN")`` never see each other's values.
* ``sys.stdout`` / ``sys.stderr`` are replaced with thread-aware line proxies which forward a bot's
  ``print()`` / ``logging`` output to that bot's in-app console (and fall back to logcat when the
  writing thread is not a bot).
* Each run gets its own stop event, registry entry and script directory on ``sys.path``.

User scripts are executed with ``__name__ == "__main__"`` so both plain top-level code and
``if __name__ == "__main__":`` entry points work.
"""

import json
import os
import socket
import sys
import threading
import time
import traceback

_tls = threading.local()
_lock = threading.Lock()
_bots = {}  # bot_id -> list of run entries; a restart may briefly overlap with the old thread
_proxy_installed = False
_io_installed = False
_socket_timeout_set = False

HARD_STOP_DELAY_SEC = 2.0
DEFAULT_SOCKET_TIMEOUT_SEC = 35.0


# --------------------------------------------------------------------------------------------
# Environment isolation
# --------------------------------------------------------------------------------------------

class _EnvProxy(object):
    """dict-like ``os.environ`` view with a per-thread overlay."""

    def __init__(self, base):
        self._base = base

    def _overlay(self):
        return getattr(_tls, "env_overlay", None)

    def _effective(self):
        overlay = self._overlay()
        if not overlay:
            return self._base
        merged = dict(self._base)
        merged.update(overlay)
        return merged

    def __getitem__(self, key):
        return self._effective()[key]

    def __setitem__(self, key, value):
        overlay = self._overlay()
        if overlay is not None:
            overlay[key] = value
        else:
            self._base[key] = value

    def __delitem__(self, key):
        overlay = self._overlay()
        if overlay is not None and key in overlay:
            del overlay[key]
        else:
            del self._base[key]

    def __contains__(self, key):
        return key in self._effective()

    def __iter__(self):
        return iter(self._effective())

    def __len__(self):
        return len(self._effective())

    def __repr__(self):
        return repr(self._effective())

    def get(self, key, default=None):
        return self._effective().get(key, default)

    def keys(self):
        return self._effective().keys()

    def values(self):
        return self._effective().values()

    def items(self):
        return self._effective().items()

    def setdefault(self, key, default=None):
        effective = self._effective()
        if key in effective:
            return effective[key]
        self[key] = default
        return default

    def pop(self, key, *args):
        overlay = self._overlay()
        if overlay is not None and key in overlay:
            return overlay.pop(key)
        return self._base.pop(key, *args)

    def update(self, *args, **kwargs):
        for key, value in dict(*args, **kwargs).items():
            self[key] = value

    def clear(self):
        overlay = self._overlay()
        if overlay is not None:
            for key in list(overlay):
                del overlay[key]
        else:
            self._base.clear()

    def copy(self):
        return dict(self._effective())


# --------------------------------------------------------------------------------------------
# Thread-aware stdout / stderr
# --------------------------------------------------------------------------------------------

class _StreamProxy(object):
    """Replacement for ``sys.stdout`` / ``sys.stderr`` which routes bot output per thread."""

    def __init__(self, base, level):
        self._base = base
        self._level = level

    def _sink(self):
        return getattr(_tls, "sink", None)

    def _buffer(self):
        buf = getattr(_tls, "stream_buffers", None)
        if buf is None:
            buf = {}
            _tls.stream_buffers = buf
        buffered = buf.get(self._level)
        if buffered is None:
            buffered = []
            buf[self._level] = buffered
        return buffered

    def write(self, text):
        sink = self._sink()
        if sink is None:
            return self._base.write(text)
        if not isinstance(text, str):
            text = str(text)
        buffered = self._buffer()
        buffered.append(text)
        pending = "".join(buffered)
        del buffered[:]
        if "\n" not in pending:
            buffered.append(pending)
            return len(text)
        lines = pending.split("\n")
        tail = lines.pop()
        for line in lines:
            self._emit(sink, line.rstrip("\r"))
        if tail:
            buffered.append(tail)
        return len(text)

    def _emit(self, sink, line):
        try:
            sink.log(self._level, line)
        except Exception:
            pass

    def flush(self):
        sink = self._sink()
        if sink is None:
            return self._base.flush()
        buffered = self._buffer()
        if buffered:
            pending = "".join(buffered)
            del buffered[:]
            if pending:
                self._emit(sink, pending.rstrip("\r\n"))
        try:
            self._base.flush()
        except Exception:
            pass

    def writelines(self, lines):
        for line in lines:
            self.write(line)

    def isatty(self):
        return False

    def fileno(self):
        return self._base.fileno()

    @property
    def buffer(self):
        return getattr(self._base, "buffer", self._base)

    @property
    def encoding(self):
        return "utf-8"

    @property
    def errors(self):
        return "replace"


def _install_proxy():
    global _proxy_installed
    if _proxy_installed:
        return
    if not isinstance(os.environ, _EnvProxy):
        os.environ = _EnvProxy(os.environ)
    _proxy_installed = True


def _install_io():
    global _io_installed, _socket_timeout_set
    if _io_installed:
        return
    if not isinstance(sys.stdout, _StreamProxy):
        sys.stdout = _StreamProxy(sys.stdout, "STDOUT")
    if not isinstance(sys.stderr, _StreamProxy):
        sys.stderr = _StreamProxy(sys.stderr, "STDERR")
    _io_installed = True
    if not _socket_timeout_set:
        try:
            socket.setdefaulttimeout(DEFAULT_SOCKET_TIMEOUT_SEC)
            _socket_timeout_set = True
        except Exception:
            pass


# --------------------------------------------------------------------------------------------
# Logging helpers
# --------------------------------------------------------------------------------------------

def _current_env():
    return _tls.env_overlay or {}


def _should_stop():
    event = getattr(_tls, "stop_event", None)
    return bool(event is not None and event.is_set())


def _log(level, text):
    sink = getattr(_tls, "sink", None)
    line = str(text)
    if sink is not None:
        try:
            sink.log(str(level), line)
            return
        except Exception:
            pass
    stream = sys.stderr if str(level) in ("ERROR", "STDERR") else sys.stdout
    try:
        stream.write("[%s] %s\n" % (level, line))
        stream.flush()
    except Exception:
        pass


# --------------------------------------------------------------------------------------------
# Public helpers (also exposed via bot_runtime / import bot_host)
# --------------------------------------------------------------------------------------------

def should_stop():
    """True once the user (or the host) has requested this bot to stop."""
    return _should_stop()


def data_dir():
    return _current_env().get("BOT_DATA_DIR", "")


def work_dir():
    return _current_env().get("BOT_WORK_DIR", "")


def log(text, level="INFO"):
    """Writes a line to the bot's in-app log console."""
    _log(level, text)


def _register(bot_object):
    entry = getattr(_tls, "entry", None)
    if entry is not None:
        entry["obj"] = bot_object


# --------------------------------------------------------------------------------------------
# Run / stop
# --------------------------------------------------------------------------------------------

def _safe_stop(bot_object, sink):
    if sink is not None:
        _tls.sink = sink
    try:
        bot_object.stop()
    except Exception:
        _log("WARN", "Registered bot.stop() raised: %s" % traceback.format_exc())


def _inject_async_exit(thread_id):
    try:
        import ctypes

        result = ctypes.pythonapi.PyThreadState_SetAsyncExc(
            ctypes.c_ulong(thread_id), ctypes.py_object(SystemExit)
        )
        if result > 1:
            # Something went wrong: reset the exception state.
            ctypes.pythonapi.PyThreadState_SetAsyncExc(ctypes.c_ulong(thread_id), None)
    except Exception:
        pass


def _hard_stop_later(entries, delay):
    time.sleep(max(0.05, delay))
    for entry in entries:
        if entry.get("alive"):
            _inject_async_exit(entry["thread_id"])
            _log_entry(entry, "WARN", "Stop timeout elapsed; forced the script to exit.")


def _log_entry(entry, level, text):
    sink = entry.get("sink")
    if sink is not None:
        try:
            sink.log(str(level), str(text))
            return
        except Exception:
            pass


def stop_bot(bot_id):
    """Signals the bot to stop; forces the script out if it ignores the cooperative stop."""
    with _lock:
        entries = list(_bots.get(bot_id, ()))
    if not entries:
        return False
    for entry in entries:
        entry["event"].set()
        bot_object = entry.get("obj")
        if bot_object is not None and hasattr(bot_object, "stop"):
            threading.Thread(
                target=_safe_stop, args=(bot_object, entry.get("sink")), daemon=True
            ).start()
    try:
        delay = float(os.getenv("BOT_HARD_STOP_DELAY", HARD_STOP_DELAY_SEC))
    except Exception:
        delay = HARD_STOP_DELAY_SEC
    if delay > 0:
        threading.Thread(target=_hard_stop_later, args=(entries, delay), daemon=True).start()
    return True


def run_bot(bot_id, script_path, env_json, work_dir_arg, data_dir_arg, extra_dir, sink):
    """Runs a user script. Called from Kotlin on a background thread; blocks until it returns."""
    try:
        env = json.loads(env_json) if env_json else {}
    except Exception:
        env = {}
    if not isinstance(env, dict):
        env = {}
    env["BOT_ID"] = bot_id
    env["BOT_WORK_DIR"] = work_dir_arg or env.get("BOT_WORK_DIR", "")
    env["BOT_DATA_DIR"] = data_dir_arg or env.get("BOT_DATA_DIR", "")
    env["BOT_EXTRA_DIR"] = extra_dir or env.get("BOT_EXTRA_DIR", "")

    stop_event = threading.Event()
    entry = {
        "event": stop_event,
        "obj": None,
        "sink": sink,
        "thread_id": threading.get_ident(),
        "alive": True,
    }
    with _lock:
        _bots.setdefault(bot_id, []).append(entry)

    previous_overlay = getattr(_tls, "env_overlay", None)
    previous_sink = getattr(_tls, "sink", None)
    previous_event = getattr(_tls, "stop_event", None)
    previous_bot_id = getattr(_tls, "bot_id", None)
    previous_entry = getattr(_tls, "entry", None)

    _tls.env_overlay = dict(env)
    _tls.sink = sink
    _tls.stop_event = stop_event
    _tls.bot_id = bot_id
    _tls.entry = entry

    _install_proxy()
    _install_io()

    for extra_path in (extra_dir, work_dir_arg):
        if extra_path and extra_path not in sys.path:
            sys.path.insert(0, extra_path)

    try:
        _log("INFO", "Python engine started (thread %s)." % threading.current_thread().name)
        with open(script_path, "r", encoding="utf-8") as handle:
            source = handle.read()
        globals_dict = {
            "__name__": "__main__",
            "__file__": script_path,
            "__package__": None,
            "__builtins__": __builtins__,
        }
        try:
            exec(compile(source, script_path, "exec"), globals_dict)
        finally:
            globals_dict.pop("__builtins__", None)
        if not stop_event.is_set():
            _log("WARN", "Script finished; no long-running loop kept the bot alive.")
    except SystemExit:
        _log("INFO", "Script stopped (SystemExit).")
    except BaseException:
        _log("ERROR", traceback.format_exc())
        raise
    finally:
        entry["alive"] = False
        # Paths are intentionally kept in sys.path: removing them here would break another bot
        # that is still running concurrently (sys.path is process-global). Entries are small and
        # de-duplicated on the next start.
        try:
            sys.stdout.flush()
            sys.stderr.flush()
        except Exception:
            pass
        _tls.env_overlay = previous_overlay
        _tls.sink = previous_sink
        _tls.stop_event = previous_event
        _tls.bot_id = previous_bot_id
        _tls.entry = previous_entry
        with _lock:
            runs = _bots.get(bot_id)
            if runs is not None:
                try:
                    runs.remove(entry)
                except ValueError:
                    pass
                if not runs:
                    _bots.pop(bot_id, None)
