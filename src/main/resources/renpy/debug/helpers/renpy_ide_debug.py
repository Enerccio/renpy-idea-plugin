"""Game side of the Ren'Py IDE debugger.

Imported by ``0000_ide_debug.rpy`` (``python early``) when the IDE starts a game for debugging. It
connects pydevd to the IDE, which listens, and adds what pydevd does not know about Ren'Py:

* Python line breakpoints in ``.rpy`` files arrive as type ``renpy-python-line`` and are handed to
  pydevd as ordinary ``python-line`` breakpoints: Ren'Py compiles ``$`` lines and ``python:``
  blocks with the ``.rpy`` file name and its real line numbers.
* Statement breakpoints (type ``renpy-statement``) stop on any Ren'Py statement, such as ``say``,
  ``show`` or ``jump``. pydevd keeps no record of them; a ``config.statement_callbacks`` entry
  checks each statement and suspends in a one-line frame that carries the statement's file and
  line, with the store as its globals.
* The same breakpoints stop in ATL (``transform`` blocks, ``show`` blocks, ``image`` blocks), where
  ``function`` and expressions run game code: when an ATL statement starts (``linear``, ``pause``,
  ``function``, ``repeat``, ``block``, ``on`` …), each time it starts, with the time into its
  block and the transform's properties in view.

Everything lives in this module and not in the store, which Ren'Py wipes at game start.
"""
import os
import sys
import threading

PYTHON_LINE = "renpy-python-line"
STATEMENT = "renpy-statement"

_lock = threading.Lock()
_statement_breaks = {}  # (normalized path, line) -> breakpoint id
_cfg = {}


def _norm(path):
    return os.path.normcase(os.path.realpath(path))


def _rewrite(cmd_id, text):
    """Returns the command text pydevd should see, or None when the command is handled here."""
    from _pydevd_bundle.pydevd_comm_constants import CMD_SET_BREAK, CMD_REMOVE_BREAK

    if cmd_id == CMD_SET_BREAK:
        # id \t type \t file \t line \t ...  (older form without the id: type \t file \t line ...)
        parts = text.split("\t")
        at = 1 if len(parts) > 1 and parts[1] in (PYTHON_LINE, STATEMENT) else 0
        if parts[at] == STATEMENT:
            bp_id = int(parts[0]) if at == 1 else int(parts[at + 2])
            with _lock:
                _statement_breaks[(_norm(parts[at + 1]), int(parts[at + 2]))] = bp_id
            return None
        if parts[at] == PYTHON_LINE:
            parts[at] = "python-line"
            return "\t".join(parts)
    elif cmd_id == CMD_REMOVE_BREAK:
        # type \t file \t id
        parts = text.split("\t")
        if parts[0] == STATEMENT:
            path, bp_id = _norm(parts[1]), int(parts[2])
            with _lock:
                for key in [k for k, v in _statement_breaks.items() if k[0] == path and v == bp_id]:
                    del _statement_breaks[key]
            return None
        if parts[0] == PYTHON_LINE:
            parts[0] = "python-line"
            return "\t".join(parts)
    return text


def _patch_pydevd():
    """Wraps pydevd's command handler. Must run before pydevd starts its reader thread."""
    from _pydevd_bundle import pydevd_process_net_command as commands

    original = commands.process_net_command
    if getattr(original, "_renpy_ide", False):
        return

    def process_net_command(py_db, cmd_id, seq, text):
        try:
            text = _rewrite(cmd_id, text)
        except Exception:
            sys.stderr.write("renpy_ide_debug: could not read command %s %r\n" % (cmd_id, text))
        if text is not None:
            return original(py_db, cmd_id, seq, text)

    process_net_command._renpy_ide = True
    commands.process_net_command = process_net_command


def _statement(kind):
    if not _statement_breaks:
        return
    import renpy
    try:
        node = renpy.game.script.namemap[renpy.game.context().current]
        filename, line = node.filename, node.linenumber
    except Exception:
        return
    path = filename if os.path.isabs(filename) else os.path.join(renpy.config.basedir, filename)
    with _lock:
        hit = (_norm(path), line) in _statement_breaks
    if hit:
        _suspend_at(path, line, "%s %s:%d" % (kind, filename, line))


_atl_last = [None]


def _atl_properties(trans):
    """The transform's properties that are set, as ATL names them (``xalign`` too) now."""
    import renpy
    rv = {}
    state = getattr(trans, "state", None)
    for name in sorted(renpy.atl.PROPERTIES):
        if name.startswith("_"):
            continue
        try:
            value = getattr(state, name)
        except Exception:
            continue
        if value is not None and not callable(value):
            rv[name] = _plain(value)
    return rv


def _plain(value):
    """A position as the number it is when it is one: position(0, 0.5) is 0.5, position(10, 0) is 10."""
    if hasattr(value, "absolute") and hasattr(value, "relative"):
        if not value.absolute:
            return float(value.relative)
        if not value.relative:
            return value.absolute
        return value
    if isinstance(value, tuple):
        return tuple(_plain(v) for v in value)
    return value


def _atl_started(loc, trans, st):
    import renpy
    filename, line = loc
    path = filename if os.path.isabs(filename) else os.path.join(renpy.config.basedir, filename)
    with _lock:
        hit = (_norm(path), line) in _statement_breaks
    if not hit:
        return
    # A block starts with its first statement, at the same place and time: one stop for both.
    key = (_norm(path), line, id(trans), st)
    if _atl_last[0] == key:
        return
    _atl_last[0] = key
    extra = {"atl_time": st}
    try:
        extra["atl_transform"] = _atl_properties(trans)
    except Exception:
        pass
    _suspend_at(path, line, "ATL %s:%d" % (filename, line), extra)


def _patch_atl():
    """Wraps the execute method of every ATL statement: a statement starts when its state is None."""
    import renpy.atl as atl

    def wrap(cls):
        original = cls.__dict__["execute"]
        if getattr(original, "_renpy_ide", False):
            return

        def execute(self, trans, st, state, events):
            if state is None and _statement_breaks:
                try:
                    _atl_started(self.loc, trans, st)
                except Exception as e:
                    sys.stderr.write("renpy_ide_debug: ATL breakpoint check failed: %r\n" % (e,))
            return original(self, trans, st, state, events)

        execute._renpy_ide = True
        cls.execute = execute

    for cls in list(vars(atl).values()):
        if isinstance(cls, type) and issubclass(cls, atl.Statement) and cls is not atl.Statement and "execute" in cls.__dict__:
            wrap(cls)


_state = {"label": None}


def _label(name, abnormal):
    _state["label"] = name


class _Deleted(object):
    """A variable the game set and then deleted, as the Variable Viewer marks it."""

    def __repr__(self):
        return "<deleted>"


DELETED = _Deleted()


def variables():
    """The game's variables as Ren'Py's Variable Viewer (Shift+D) lists them, with live values.

    Only names the game has set (``default``, ``define``, ``$ x = ...``) in the store and in named
    stores (``achievements.unlocked``); Ren'Py's own ``_`` names and ``store._*`` stores are left out.
    """
    import renpy
    entries = {}
    for store_name, store in renpy.python.store_dicts.items():
        if store_name.startswith("store._"):
            continue
        for name in store.ever_been_changed:
            if name.startswith("__00") or (name.startswith("_") and not name.startswith("__")):
                continue
            if name == "nvl_list":
                continue
            entries[(store_name + "." + name)[6:]] = store[name] if name in store else DELETED
    return dict(sorted(entries.items()))


def persistent():
    """The game's persistent data as Ren'Py's Persistent Viewer lists it, with live values."""
    import renpy
    entries = {}
    for name, value in vars(renpy.game.persistent).items():
        if name.startswith("__00") or (name.startswith("_") and not name.startswith("__")):
            continue
        entries[name] = value
    return dict(sorted(entries.items()))


def _game_state():
    """What the debugger shows next to the store at a statement stop. Never fails."""
    import renpy
    state = {"renpy_label": _state["label"]}
    try:
        state["renpy_call_stack"] = [str(name) for name in renpy.exports.get_return_stack()]
    except Exception:
        pass
    try:
        state["renpy_showing"] = {
            layer: sorted(renpy.exports.get_showing_tags(layer)) for layer in renpy.config.layers
        }
    except Exception:
        pass
    for key, view in (("renpy_variables", variables), ("renpy_persistent", persistent)):
        try:
            state[key] = view()
        except Exception:
            pass
    return state


def _suspend_at(path, line, description, extra=None):
    """Suspends in a frame whose code is the statement's own file and line, with the store as globals."""
    import pydevd
    code = compile("\n" * (line - 1) + "__renpy_ide_suspend__(suspend=True)\n", path, "exec")
    store = sys.modules.get("store")
    scope = {"__renpy_ide_suspend__": pydevd.settrace, "renpy_statement": description}
    scope.update(_game_state())
    if extra:
        scope.update(extra)
    try:
        exec(code, vars(store) if store is not None else {}, scope)
    except Exception as e:
        # The IDE went away (stopped, quit) while the game waited here: the game goes on.
        sys.stderr.write("renpy_ide_debug: could not stop at %s: %r\n" % (description, e))


def _is_launcher(basedir):
    """The SDK's own launcher, which also loads the hook when the IDE starts it for attaching."""
    game = os.path.join(basedir, "game")
    return os.path.isfile(os.path.join(game, "front_page.rpy")) and os.path.isfile(os.path.join(game, "distribute.rpy"))


def attach(cfg):
    import renpy
    basedir = renpy.config.basedir
    if _is_launcher(basedir):
        return
    if cfg.get("attach") and os.path.isdir(basedir):
        # Ren'Py names game scripts relative to the base folder (game/script.rpy) and pydevd makes
        # them absolute against the working directory; a game started elsewhere would not match.
        os.chdir(basedir)
    _cfg.update(cfg)
    _patch_pydevd()
    import pydevd_pycharm
    # Blocks until the IDE has sent its breakpoints and said "run", so none is missed.
    pydevd_pycharm.settrace(cfg["host"], port=int(cfg["port"]), suspend=bool(cfg.get("suspend")),
                            stdout_to_server=False, stderr_to_server=False)
    # So a watch can show the same views at a Python breakpoint, whatever frame it stops in:
    # renpy_ide_debug.variables() and renpy_ide_debug.persistent().
    import builtins
    builtins.renpy_ide_debug = sys.modules[__name__]
    renpy.config.statement_callbacks.append(_statement)
    renpy.config.label_callbacks.append(_label)
    try:
        _patch_atl()
    except Exception as e:
        sys.stderr.write("renpy_ide_debug: no ATL breakpoints: %r\n" % (e,))
