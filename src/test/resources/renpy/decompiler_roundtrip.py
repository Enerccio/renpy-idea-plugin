"""Round-trip check for renpy_decompile.py.

    python -I decompiler_roundtrip.py <sdk-dir> <decompiler.py> <out-dir> <rpyc>...

For each compiled script: decompile it, parse the result with the SDK's own parser, and compare the
two statement trees field by field, line numbers included. Prints one JSON line per file:
{"rpyc", "ok", "same_tree", "same_lines", "difference", "misplaced", "unsupported"}.
"""

import importlib.util
import json
import os
import sys


def load_decompiler(path):
    spec = importlib.util.spec_from_file_location("renpy_decompile", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


SKIP = {"name", "_name", "name_serial", "name_version", "next", "serial", "hashcode", "bytecode",
        "analysis", "prepared", "code_block", "subparses", "atl", "init_priority", "init_offset",
        "col_offset", "global_label", "who_fast", "statement_start", "parsed",
        # The Python version a file was compiled for: 2 in files from Ren'Py 7.
        "py"}


def dump(o, lines, path="", depth=0, ids=None):
    """A comparable form of `o`. Line numbers go to `lines` (path -> line) instead of the dump."""
    renpy = sys.modules["renpy"]
    if ids is None:
        ids = set()
    if depth > 200:
        return "<deep>"
    if o is None or isinstance(o, (bool, int, float)):
        return o
    if isinstance(o, str):
        if isinstance(o, renpy.ast.PyExpr):
            lines[path + "@expr"] = getattr(o, "linenumber", None)
        return str(o)
    if isinstance(o, (list, tuple)):
        if type(o).__name__ == "GroupedLine":
            lines[path + "@grouped"] = o[1]
            return ["GroupedLine", o[3], dump(list(o[4]), lines, path + ".block", depth + 1, ids)]
        return [dump(x, lines, "%s[%d]" % (path, i), depth + 1, ids) for i, x in enumerate(o)]
    if isinstance(o, dict):
        return {str(k): dump(v, lines, path + "." + str(k), depth + 1, ids) for k, v in o.items()}
    if isinstance(o, set):
        return sorted(dump(x, lines, path, depth + 1, ids) for x in o)
    if callable(o) and not hasattr(o, "__dict__") or isinstance(o, type) or type(o).__name__ == "function":
        return "<%s>" % getattr(o, "__qualname__", type(o).__name__)
    if id(o) in ids:
        return "<cycle %s>" % type(o).__name__
    ids = ids | {id(o)}
    fields = {}
    import renpy.cslots as cs
    for cls in type(o).__mro__:
        for k, v in vars(cls).items():
            if isinstance(v, (cs.Slot, cs.IntegerSlot)) and k not in fields:
                try:
                    fields[k] = getattr(o, k)
                except AttributeError:
                    pass
    if hasattr(o, "__dict__"):
        for k, v in vars(o).items():
            fields.setdefault(k, v)
    for line_field in ("linenumber",):
        if hasattr(o, line_field):
            lines[path + "@line"] = getattr(o, line_field)
    out = {"__type__": type(o).__name__}
    for k in sorted(fields):
        v = fields[k]
        if k in SKIP or k in ("linenumber", "filename"):
            continue
        if k in ("loc", "location", "newloc") and isinstance(v, tuple):
            lines[path + "." + k] = v[1] if len(v) > 1 else None
            continue
        out[k] = dump(v, lines, path + "." + k, depth + 1, ids)
    return out


def first_difference(a, b, path=""):
    if type(a) != type(b):
        return "%s: %r != %r" % (path, a, b)
    if isinstance(a, dict):
        for k in sorted(set(a) | set(b)):
            if k not in a or k not in b:
                return "%s.%s: only in %s" % (path, k, "original" if k in a else "decompiled")
            d = first_difference(a[k], b[k], path + "." + k)
            if d:
                return d
        return None
    if isinstance(a, list):
        for i, (x, y) in enumerate(zip(a, b)):
            d = first_difference(x, y, "%s[%d]" % (path, i))
            if d:
                return d
        if len(a) != len(b):
            return "%s: %d items != %d" % (path, len(a), len(b))
        return None
    if a != b:
        return "%s: %r != %r" % (path, a, b)
    return None


def register_user_statements(renpy, nodes, registered):
    def walk(o, depth=0):
        if depth > 100:
            return
        if isinstance(o, renpy.ast.UserStatement):
            name = " ".join(o.parsed[0])
            if name not in registered:
                registered.add(name)
                renpy.statements.register(name, parse=lambda l: l.rest(), block="possible",
                                          translatable=bool(getattr(o, "translatable", False)),
                                          force_begin_rollback=getattr(o, "rollback", "normal") == "force")
        if isinstance(o, renpy.atl.RawMultipurpose) and o.warper is not None:
            renpy.atl.warpers.setdefault(o.warper, lambda t: t)
        if isinstance(o, (list, tuple)):
            for x in o:
                walk(x, depth + 1)
        elif isinstance(o, (renpy.ast.Node, renpy.atl.RawStatement)):
            for attr in ("block", "entries", "items", "atl", "statements", "blocks", "children", "choices", "screen"):
                walk(getattr(o, attr, None), depth + 1)
            handlers = getattr(o, "handlers", None)
            if isinstance(handlers, dict):
                walk(list(handlers.values()), depth + 1)
        elif isinstance(o, renpy.sl2.slast.SLNode):
            walk(getattr(o, "atl_transform", None), depth + 1)
            walk(getattr(o, "children", None), depth + 1)
            for _c, b in getattr(o, "entries", None) or ():
                walk(b, depth + 1)
    walk(nodes)


def main():
    sdk, decompiler_path, out_dir = sys.argv[1:4]
    decompiler = load_decompiler(decompiler_path)
    renpy = decompiler.setup(sdk)
    # A game registers these while it starts: the screen language's statements, and creator-defined
    # statements (renpy/common's and the game's own). Stand-ins are registered for the latter from
    # the files being checked, so they parse back into the same kind of node.
    renpy.sl2.slparser.init()
    registered = set()
    for rpyc in sys.argv[4:]:
        result = {"rpyc": rpyc}
        try:
            _data, original = decompiler.read_rpyc(rpyc)
            register_user_statements(renpy, original, registered)
            text, misplaced, unsupported = decompiler.decompile(renpy, original)
            result["misplaced"] = misplaced
            result["unsupported"] = sorted(set(unsupported))
            filename = original[0].filename if original else os.path.basename(rpyc)[:-1]
            out = os.path.join(out_dir, os.path.splitdrive(os.path.abspath(rpyc))[1].lstrip("/\\") + ".rpy")
            os.makedirs(os.path.dirname(out), exist_ok=True)
            with open(out, "w", encoding="utf-8") as f:
                f.write(text)
            renpy.parser.parse_errors[:] = []
            # A `_ren.py` file's statements decompile to an ordinary script.
            parse_name = filename[:-len("_ren.py")] + ".rpy" if filename.endswith("_ren.py") else filename
            reparsed = renpy.parser.parse(parse_name, text)
            if reparsed is None:
                result.update(ok=False, difference="parse errors: " + " | ".join(renpy.parser.parse_errors)[:2000])
            else:
                # parse() adds a final Return after the last line; the compiled file has one too.
                lines_a, lines_b = {}, {}
                a = dump(original[:-1], lines_a)
                b = dump(reparsed[:-1], lines_b)
                diff = first_difference(a, b)
                line_diff = None
                for k in sorted(set(lines_a) | set(lines_b)):
                    # Files from old Ren'Py versions did not record the line of every expression.
                    if lines_a.get(k) is None and k.endswith("@expr"):
                        continue
                    if lines_a.get(k) != lines_b.get(k):
                        line_diff = "%s: line %s != %s" % (k, lines_a.get(k), lines_b.get(k))
                        break
                result.update(ok=diff is None, same_tree=diff is None, same_lines=line_diff is None,
                              difference=diff or line_diff)
        except Exception as e:
            import traceback
            result.update(ok=False, difference="%s: %s" % (type(e).__name__, e), trace=traceback.format_exc()[-1500:])
        sys.stdout.write(json.dumps(result) + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    main()
