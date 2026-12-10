"""Stand-in for CPython's _multiprocessing, which Ren'Py's bundled Python does not ship.

Added to the Ren'Py SDK's Python interpreter in PyCharm (by the Ren'Py plugin) only so that
PyCharm's skeleton generator, which needs multiprocessing.Pipe and Process, can run:
- the "fork" start method lets the worker inherit this module instead of re-importing it;
- PyCharm's vendored pyparsing imports unittest, which Ren'Py's trimmed stdlib also lacks,
  so a minimal one is registered in this process only (no unittest file is added);
- no skeletons are made for the `renpy` package's compiled modules: PyCharm searches the
  skeletons before the Ren'Py SDK folder, so an (empty) skeleton `renpy/__init__.py` would hide
  the real `renpy` package from code insight.
Ren'Py games never see this module.
"""
import importlib.util as _util
import multiprocessing as _mp
import sys as _sys
import types as _types

_mp.set_start_method("fork", force=True)

def _has_real_unittest():
    # PyCharm also puts its typeshed stdlib folder on the path; its unittest/ holds only .pyi
    # files and would import as an empty namespace package, so it does not count.
    try:
        spec = _util.find_spec("unittest")
    except (ImportError, ValueError):
        return False
    return spec is not None and spec.origin not in (None, "namespace")


if "unittest" not in _sys.modules and not _has_real_unittest():
    _unittest = _types.ModuleType("unittest")

    class TestCase(object):
        pass

    _unittest.TestCase = TestCase
    _sys.modules["unittest"] = _unittest



def _skip_renpy_skeletons():
    # This module is first imported while the generator handles its first module, so
    # generator3.core is loaded; patching the class affects every module after that one.
    core = _sys.modules.get("generator3.core")
    generator = getattr(core, "SkeletonGenerator", None)
    status = getattr(core, "GenerationStatus", None)
    original = getattr(generator, "reuse_or_generate_skeleton", None)
    if original is None or status is None or getattr(original, "_renpy_shim", False):
        return

    def reuse_or_generate_skeleton(self, mod_name, *args, **kwargs):
        if mod_name == "renpy" or mod_name.startswith("renpy."):
            return status.FAILED
        return original(self, mod_name, *args, **kwargs)

    reuse_or_generate_skeleton._renpy_shim = True
    generator.reuse_or_generate_skeleton = reuse_or_generate_skeleton


_skip_renpy_skeletons()

flags = {}


def sem_unlink(name):
    raise OSError("semaphores are not available")
