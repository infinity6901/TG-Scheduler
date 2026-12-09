"""Host-side Python runtime for user bot scripts (Chaquopy).

Each hosted bot runs on its own Python thread. ``os.environ`` is replaced once with a proxy
which layers a *thread-local* overlay over the real environment, so two bots that both read
``os.getenv("BOT_TOKEN")`` never see each other's values (CPython's ``os.environ`` is
process-global by default).

User scripts are executed with ``__name__ == "__main__"`` so both plain top-level code and
``if __name__ == "__main__":`` entry points work. The script directory and its ``extra/``
folder are prepended to ``sys.path`` only for the duration of that run.
"""

import json
import os
import sys
import threading
import traceback

_tls = threading.local()
_lock = threading.Lock()
_bots = {}
_proxy_installed = False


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


def _install_proxy():
    global _proxy_installed
    if _proxy_installed:
        return
    if not isinstance(os.environ, _EnvProxy):
        os.environ = _EnvProxy(os.environ)
    _proxy_installed = True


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
    stream = sys.stderr if str(level) == "ERROR" else sys.stdout
    try:
        stream.write("[%s] %s\n" % (level, line))
    except Exception:
        pass


def _register(bot_object):
    bot_id = getattr(_tls, "bot_id", None)
    with _lock:
        entry = _bots.get(bot_id)
        if entry is not None:
            entry["obj"] = bot_object


def _safe_stop(bot_object, sink):
    if sink is not None:
        _tls.sink = sink
    try:
        bot_object.stop()
    except Exception:
        _log("WARN", "Registered bot.stop() raised: %s" % traceback.format_exc())


def run_bot(bot_id, script_path, env_json, work_dir, data_dir, extra_dir, sink):
    """Runs a user script. Called from Kotlin on a background thread; blocks until it returns."""
    try:
        env = json.loads(env_json) if env_json else {}
    except Exception:
        env = {}
    if not isinstance(env, dict):
        env = {}
    env["BOT_ID"] = bot_id
    env["BOT_WORK_DIR"] = work_dir or env.get("BOT_WORK_DIR", "")
    env["BOT_DATA_DIR"] = data_dir or env.get("BOT_DATA_DIR", "")
    env["BOT_EXTRA_DIR"] = extra_dir or env.get("BOT_EXTRA_DIR", "")

    stop_event = threading.Event()
    with _lock:
        _bots[bot_id] = {"event": stop_event, "obj": None, "sink": sink}

    previous_overlay = getattr(_tls, "env_overlay", None)
    previous_sink = getattr(_tls, "sink", None)
    previous_event = getattr(_tls, "stop_event", None)
    previous_bot_id = getattr(_tls, "bot_id", None)

    _tls.env_overlay = dict(env)
    _tls.sink = sink
    _tls.stop_event = stop_event
    _tls.bot_id = bot_id

    _install_proxy()

    for extra_path in (extra_dir, work_dir):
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
        _log("INFO", "Script called sys.exit().")
    except BaseException:
        _log("ERROR", traceback.format_exc())
        raise
    finally:
        # Paths are intentionally kept in sys.path: removing them here would break another bot
        # that is still running concurrently (sys.path is process-global). Entries are small and
        # de-duplicated on the next start.
        _tls.env_overlay = previous_overlay
        _tls.sink = previous_sink
        _tls.stop_event = previous_event
        _tls.bot_id = previous_bot_id
        with _lock:
            _bots.pop(bot_id, None)


def stop_bot(bot_id):
    """Signals the bot thread to stop and calls ``stop()`` on a bot registered via bot_runtime."""
    with _lock:
        entry = _bots.get(bot_id)
        if entry is None:
            return False
        entry["event"].set()
        bot_object = entry.get("obj")
        sink = entry.get("sink")
    if bot_object is not None and hasattr(bot_object, "stop"):
        thread = threading.Thread(target=_safe_stop, args=(bot_object, sink), daemon=True)
        thread.start()
    return True
