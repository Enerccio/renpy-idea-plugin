"""Decompiles Ren'Py compiled scripts (.rpyc, .rpymc) back into Ren'Py source.

Run with the Python of the Ren'Py SDK the game uses; the SDK's own engine reads the files, so the
format always matches that Ren'Py version:

    python -I renpy_decompile.py <sdk-dir> --game <game-base> <out-dir>

decompiles every compiled script of the game that has no source (loose `.rpyc`/`.rpymc`, and those
in `.rpa` archives) into <out-dir>/src, at the path Ren'Py reports for it (`game/script.rpy`), and
writes <out-dir>/manifest.json, which maps them. Files that did not change since the last run are
not decompiled again.

    python -I renpy_decompile.py <sdk-dir>  < requests.json

decompiles single files: `requests.json` is a list of {"rpyc": <compiled file>, "out": <file to
write>}; one JSON object per request is printed.

Every statement is written on the line it had in the original file (the compiled file keeps the
line of each statement), so the debugger's line numbers point at the right text. Comments, blank
lines and formatting inside a line are not kept. When two statements would need the same line
(which the original can only do in a few ways), the later one moves down and is counted as
misplaced.
"""

import io
import json
import os
import pickle
import struct
import sys
import tokenize
import zlib

_renpy = None


def setup(sdk):
    """Imports the SDK's engine well enough to unpickle and parse scripts outside a game."""
    global _renpy
    if _renpy is not None:
        return _renpy
    sys.path.insert(0, sdk)
    import renpy

    renpy.import_all()

    class Script(object):
        record_pycode = False
        all_pycode = []

    class Log(object):
        mutated = {}

    renpy.game.script = Script()
    renpy.game.log = Log()
    _renpy = renpy
    return renpy


# Compiled scripts can come from anyone's game, and unpickling can run code, so only the classes
# compiled scripts are made of are loaded. Displayables and screen functions they refer to by name,
# and classes of a game's own store, become inert stand-ins: decompiling never uses them.
_AST_MODULES = {
    "renpy.ast", "renpy.astsupport", "renpy.atl", "renpy.sl2.slast", "renpy.parameter", "renpy.lexer",
    "renpy.object", "renpy.cslots", "renpy.test.testast",
}
_REVERTABLE_MODULES = {"renpy.revertable", "renpy.python"}
_STAND_IN_PREFIXES = ("renpy.display.", "renpy.text.", "renpy.ui", "renpy.sl2.sldisplayables", "store")
_BUILTINS = {
    ("builtins", "list"): list, ("builtins", "dict"): dict, ("builtins", "set"): set,
    ("builtins", "frozenset"): frozenset, ("builtins", "tuple"): tuple, ("builtins", "object"): object,
    ("__builtin__", "list"): list, ("__builtin__", "dict"): dict, ("__builtin__", "set"): set,
    ("__builtin__", "frozenset"): frozenset, ("__builtin__", "tuple"): tuple, ("__builtin__", "object"): object,
    ("collections", "defaultdict"): None, ("collections", "OrderedDict"): None,
}
_stand_ins = {}


def _stand_in(module, name):
    key = (module, name)
    if key not in _stand_ins:
        def __init__(self, *args, **kwargs):
            pass

        def __setstate__(self, state):
            pass

        _stand_ins[key] = type(name, (object,), {"__module__": module, "__init__": __init__,
                                                  "__setstate__": __setstate__})
    return _stand_ins[key]


class _Unpickler(pickle.Unpickler):

    def find_class(self, module, name):
        if "." in name or name.startswith("__"):
            raise pickle.UnpicklingError("refused %s.%s" % (module, name))
        if (module, name) in _BUILTINS:
            import collections
            return _BUILTINS[(module, name)] or getattr(collections, name)
        if module in _AST_MODULES:
            value = super(_Unpickler, self).find_class(module, name)
            if isinstance(value, type):
                return value
        elif module in _REVERTABLE_MODULES and name.startswith("Revertable"):
            value = super(_Unpickler, self).find_class(module, name)
            if isinstance(value, type):
                return value
        elif module.startswith(_STAND_IN_PREFIXES):
            return _stand_in(module, name)
        raise pickle.UnpicklingError("refused %s.%s" % (module, name))


class _DataUnpickler(pickle.Unpickler):
    """For an archive's index: plain data only."""

    def find_class(self, module, name):
        if (module, name) == ("_codecs", "encode"):
            import _codecs
            return _codecs.encode
        if (module, name) in (("builtins", "bytes"), ("__builtin__", "bytes")):
            return bytes
        raise pickle.UnpicklingError("refused %s.%s" % (module, name))


def read_rpyc(path):
    """Returns (data, statements) from slot 1 of a compiled script: the parser's own output."""
    with open(path, "rb") as f:
        return read_rpyc_bytes(f.read(), path)


def read_rpyc_bytes(raw, name):
    if raw.startswith(b"RENPY RPC2"):
        pos = 10
        slots = {}
        while pos + 12 <= len(raw):
            slot, start, length = struct.unpack("III", raw[pos:pos + 12])
            pos += 12
            if slot == 0:
                break
            slots[slot] = raw[start:start + length]
        if 1 not in slots:
            raise ValueError("no script data in " + name)
        payload = zlib.decompress(slots[1])
    else:
        payload = zlib.decompress(raw)
    obj = _Unpickler(io.BytesIO(payload)).load()
    if isinstance(obj, tuple):
        return obj
    return {}, obj


class Archive(object):
    """A Ren'Py archive (.rpa), RPA-3.0 or RPA-2.0, read the way Ren'Py's loader reads it."""

    def __init__(self, path):
        self.path = path
        with open(path, "rb") as f:
            header = f.read(64)
            first = header.split(b"\n", 1)[0].decode("ascii", "replace").split()
            if not first or not first[0].startswith("RPA-"):
                raise ValueError("not a Ren'Py archive")
            version = first[0]
            offset = int(first[1], 16)
            key = 0
            if version == "RPA-3.0":
                key = int(first[2], 16)
            elif version != "RPA-2.0":
                raise ValueError("unsupported archive " + version)
            f.seek(offset)
            index = _DataUnpickler(io.BytesIO(zlib.decompress(f.read()))).load()
        self.index = {}
        for name, entries in index.items():
            if isinstance(name, bytes):
                name = name.decode("utf-8")
            parts = []
            for e in entries:
                start = e[2] if len(e) > 2 else b""
                if isinstance(start, str):
                    start = start.encode("latin-1")
                parts.append((e[0] ^ key, e[1] ^ key, start))
            self.index[name.replace("\\", "/")] = parts

    def read(self, name):
        out = []
        with open(self.path, "rb") as f:
            for offset, length, start in self.index[name]:
                f.seek(offset)
                out.append(start + f.read(length))
        return b"".join(out)


# --- output -------------------------------------------------------------------------------------


class Writer(object):
    """Lines of the output, placed at the line numbers the statements had."""

    def __init__(self):
        self.lines = []
        self.misplaced = 0
        self.last_atl = None  # (line, indent) of the last ATL statement, for comma joining
        self.prefix = ""  # put before the next statement written (`init 5 `, `translate fr `)

    @property
    def current(self):
        return len(self.lines)

    def put(self, line, indent, text):
        """Writes `text` (may span lines; later lines are written as they are) at `line`."""
        self.last_atl = None
        if line is not None and line > self.current:
            while self.current < line - 1:
                self.lines.append("")
        elif line is not None:
            self.misplaced += 1
        parts = text.split("\n")
        self.lines.append(" " * indent + self.prefix + parts[0])
        self.prefix = ""
        self.lines.extend(parts[1:])
        return self.current

    def put_raw(self, line, text):
        """Writes a line exactly as given, at `line` if that line is still free."""
        self.last_atl = None
        if line is not None and line > self.current:
            while self.current < line - 1:
                self.lines.append("")
        elif line is not None:
            self.misplaced += 1
        self.lines.append(text)

    def text(self):
        return "\n".join(self.lines) + "\n"


def say_string(s):
    """Quotes `s` as a Ren'Py string that the lexer turns back into exactly `s`."""
    out = []
    prev_space = False
    for ch in s:
        if ch == "\\":
            out.append("\\\\")
        elif ch == '"':
            out.append('\\"')
        elif ch == "\n":
            out.append("\\n")
        elif ch == " ":
            out.append("\\ " if prev_space else " ")
        else:
            out.append(ch)
        prev_space = ch == " "
    return '"' + "".join(out) + '"'


def py_string(s):
    """Quotes `s` as a Python string literal."""
    out = []
    for ch in s:
        if ch == "\\":
            out.append("\\\\")
        elif ch == '"':
            out.append('\\"')
        elif ch == "\n":
            out.append("\\n")
        elif ch == "\r":
            out.append("\\r")
        elif ch == "\t":
            out.append("\\t")
        elif ord(ch) < 32 or ord(ch) == 127:
            out.append("\\x%02x" % ord(ch))
        else:
            out.append(ch)
    return '"' + "".join(out) + '"'


def line_of(node):
    return getattr(node, "linenumber", None)


def loc_line(loc):
    if loc is None:
        return None
    try:
        return loc[1]
    except (TypeError, IndexError):
        return None


class _Located(str):
    """A string with the line it goes on."""

    def __new__(cls, value, linenumber):
        rv = str.__new__(cls, value)
        rv.linenumber = linenumber
        return rv


def is_one_line(source):
    """
    True for the code of a `$` statement, which starts on the statement's own line (it may go on
    over more lines inside brackets); a `python:` block's code starts on the line after.
    """
    return source.split("\n", 1)[0].strip() != ""


def store_prefix(store):
    return "" if store == "store" else store[len("store."):] + "."


def python_source_lines(source):
    """
    Splits python block source into (line offset, text, starts a logical line). Lines that
    continue a logical line (inside brackets or strings) are written exactly as they are.
    """
    lines = source.split("\n")
    continuation = set()
    try:
        tokens = tokenize.generate_tokens(io.StringIO(source).readline)
        first = None
        for tok in tokens:
            if tok.type in (tokenize.NL, tokenize.COMMENT, tokenize.INDENT, tokenize.DEDENT,
                            tokenize.ENDMARKER):
                if tok.type == tokenize.NL and first is not None and tok.start[0] > first:
                    pass
                continue
            if tok.type == tokenize.NEWLINE:
                if first is not None:
                    for row in range(first + 1, tok.end[0] + 1):
                        continuation.add(row)
                first = None
                continue
            if first is None:
                first = tok.start[0]
            # A token spanning lines (a triple-quoted string) continues the line it starts on.
            if tok.end[0] > tok.start[0]:
                for row in range(tok.start[0] + 1, tok.end[0] + 1):
                    continuation.add(row)
    except (tokenize.TokenError, IndentationError, SyntaxError):
        continuation = set()
    return [(i, text, (i + 1) not in continuation) for i, text in enumerate(lines)]


# --- statements ---------------------------------------------------------------------------------


class Decompiler(object):
    def __init__(self, renpy):
        self.renpy = renpy
        self.ast = renpy.ast
        self.atl = renpy.atl
        self.sl = renpy.sl2.slast
        self.w = Writer()
        self.unsupported = []

    # helpers

    def is_expr(self, v):
        return isinstance(v, self.ast.PyExpr)

    def code_source(self, code):
        return code.source if isinstance(code, self.ast.PyCode) else code

    def args(self, a):
        if a is None:
            return ""
        return a.get_code()

    def put(self, node_or_line, indent, text):
        line = node_or_line if isinstance(node_or_line, int) or node_or_line is None else line_of(node_or_line)
        return self.w.put(line, indent, text)

    def python_block(self, header_line, indent, header, code):
        """A statement ending in `:` followed by python code that keeps its line numbers."""
        self.w.put(header_line, indent, header)
        base = header_line if header_line is not None else self.w.current
        source = self.code_source(code)
        lines = python_source_lines(source)
        # Ren'Py stores the code without the margin common to its lines, and how wide that margin
        # was (`col_offset`); putting the margin back gives the lines exactly as they were.
        margin = getattr(code, "col_offset", None) if isinstance(code, self.ast.PyCode) else None
        starts = [len(t) - len(t.lstrip(" ")) for o, t, s in lines if o and s and t.strip()]
        least = min(starts) if starts else 0
        if not margin:
            margin = 0
        if least + margin <= indent:
            margin = indent + 4 - least
        # The source starts with the header's own line; its line k is the file's line base + k.
        for offset, text, starts_line in lines:
            if offset == 0:
                continue
            if text.strip() == "" and starts_line:
                continue  # blank lines between statements come back by themselves
            self.w.put_raw(base + offset, (" " * margin + text) if text.startswith(" ") or text.strip() else " " * margin + text)

    # blocks

    def block(self, nodes, indent, in_init=False):
        i = 0
        while i < len(nodes):
            i = self.statement(nodes, i, indent, in_init)

    def statement(self, nodes, i, indent, in_init):
        """Writes the statement starting at nodes[i]; returns the index after it."""
        ast = self.ast
        node = nodes[i]
        nxt = nodes[i + 1] if i + 1 < len(nodes) else None
        line = line_of(node)

        # `show x with t` is With(paired) / statement / With.
        if isinstance(node, ast.With) and node.expr is None and getattr(node, "paired", None) is not None \
                and i + 2 < len(nodes) and isinstance(nodes[i + 2], ast.With) and line_of(nodes[i + 2]) == line:
            self.simple(nodes[i + 1], indent, in_init, suffix=" with " + node.paired)
            return i + 3

        # `menu name:` is Label / [Say] / Menu.
        if isinstance(node, ast.Label) and not node.block and node.parameters is None:
            j = i + 1
            if j < len(nodes) and isinstance(nodes[j], ast.Say) and not nodes[j].interact:
                j += 1
            if j < len(nodes) and isinstance(nodes[j], ast.Menu) and getattr(nodes[j], "statement_start", None) is node:
                self.menu(nodes[j], indent, label=node, say=nodes[i + 1] if j == i + 2 else None)
                return j + 1

        if isinstance(node, ast.Say) and not node.interact and isinstance(nxt, ast.Menu) \
                and getattr(nxt, "statement_start", None) is node:
            self.menu(nxt, indent, say=node)
            return i + 2

        if isinstance(node, ast.Menu):
            self.menu(node, indent)
            return i + 1

        # `call x from y` is Call / Label / Pass; `call x` is Call / Pass.
        if isinstance(node, ast.Call):
            text = self.call(node)
            j = i + 1
            if j < len(nodes) and isinstance(nodes[j], ast.Label) and line_of(nodes[j]) == line and not nodes[j].block:
                text += " from " + nodes[j].name
                j += 1
            if j < len(nodes) and isinstance(nodes[j], ast.Pass) and line_of(nodes[j]) == line:
                j += 1
            self.put(node, indent, text)
            return j

        if isinstance(node, ast.Translate) and isinstance(nxt, ast.EndTranslate):
            self.simple(node, indent, in_init)
            return i + 2

        if isinstance(node, ast.TranslateString):
            j = i
            while j < len(nodes) and isinstance(nodes[j], ast.TranslateString) and nodes[j].language == node.language:
                j += 1
            self.translate_strings(nodes[i:j], None, indent)
            return j

        self.simple(node, indent, in_init)
        return i + 1

    def simple(self, node, indent, in_init, suffix=""):
        ast = self.ast
        kind = type(node).__name__
        handler = getattr(self, "s_" + kind, None)
        if handler is None:
            self.unsupported.append(kind)
            self.put(node, indent, "# (decompiler: %s statement not supported)" % kind)
            return
        handler(node, indent, in_init, suffix)

    # statement handlers: each writes one statement (and its block)

    def s_Say(self, n, indent, in_init, suffix, interact_default=True):
        self.put(n, indent, self.say(n, interact_default) + suffix)

    def say(self, n, interact_default=True):
        parts = []
        if n.who is not None:
            parts.append(n.who)
        if n.attributes:
            parts.extend(n.attributes)
        if getattr(n, "temporary_attributes", None):
            parts.append("@")
            parts.extend(n.temporary_attributes)
        parts.append(say_string(n.what))
        if interact_default and not n.interact:
            parts.append("nointeract")
        with_ = getattr(n, "with_", None)
        if with_ is not None:
            parts.append("with " + with_)
        if getattr(n, "explicit_identifier", False) and n.identifier:
            parts.append("id " + n.identifier)
        if n.arguments is not None:
            parts.append(self.args(n.arguments))
        return " ".join(parts)

    def s_TranslateSay(self, n, indent, in_init, suffix):
        self.s_Say(n, indent, in_init, suffix)

    def s_Init(self, n, indent, in_init, suffix):
        ast = self.ast
        block = n.block
        p = n.priority
        if block and all(isinstance(c, ast.TranslateString) for c in block) and p == 0:
            self.translate_strings(block, n, indent)
            return
        if len(block) == 1 and line_of(block[0]) == line_of(n):
            child = block[0]
            default = {
                ast.Define: 0, ast.Default: 0, ast.Transform: 0, ast.Style: 0,
                ast.Image: 500, ast.Screen: -500,
            }.get(type(child))
            if default is not None and p == default and not in_init:
                self.simple(child, indent, False)
                return
            if isinstance(child, (ast.Python, ast.EarlyPython)):
                self.python(child, indent, "init python" if p == 0 else "init %d python" % p)
                return
            # `init 5 define x = 1` and the like: one statement, inside init.
            self.w.prefix = "init %d " % p
            self.simple(child, indent, True)
            self.w.prefix = ""
            return
        self.put(n, indent, "init:" if p == 0 else "init %d:" % p)
        self.block(block, indent + 4, in_init=True)

    def s_Label(self, n, indent, in_init, suffix):
        ast = self.ast
        text = "label " + n.name
        if n.parameters is not None:
            text += str(n.parameters)
        if getattr(n, "hide", False):
            text += " hide"
        init_label = any(isinstance(c, (ast.Define, ast.Default, ast.Image, ast.Screen, ast.Style, ast.Transform))
                         for c in n.block)
        if init_label:
            text = "init " + text
        self.put(n, indent, text + ":")
        self.block(n.block, indent + 4, in_init=init_label)

    def python(self, n, indent, keyword):
        ast = self.ast
        source = self.code_source(n.code)
        header = keyword
        if isinstance(n, ast.EarlyPython):
            header += " early"
        if getattr(n, "hide", False):
            header += " hide"
        if n.store != "store":
            header += " in " + n.store[len("store."):]
        if is_one_line(source) and keyword == "python" and not isinstance(n, ast.EarlyPython) \
                and not getattr(n, "hide", False) and n.store == "store":
            self.put(n, indent, "$ " + source)
            return
        self.python_block(line_of(n), indent, header + ":", n.code)

    def s_Python(self, n, indent, in_init, suffix):
        self.python(n, indent, "python")

    def s_EarlyPython(self, n, indent, in_init, suffix):
        self.python(n, indent, "python")

    def s_Define(self, n, indent, in_init, suffix):
        text = "define " + store_prefix(n.store) + n.varname
        index = getattr(n, "index", None)
        if index is not None:
            text += "[" + self.code_source(index) + "]"
        text += " " + getattr(n, "operator", "=") + " " + self.code_source(n.code)
        self.put(n, indent, text)

    def s_Default(self, n, indent, in_init, suffix):
        self.put(n, indent, "default " + store_prefix(n.store) + n.varname + " = " + self.code_source(n.code))

    def imspec(self, imspec):
        if len(imspec) == 7:
            name, expression, tag, at_list, layer, zorder, behind = imspec
        elif len(imspec) == 6:
            name, expression, tag, at_list, layer, zorder = imspec
            behind = []
        else:
            name, at_list, layer = imspec
            expression = tag = zorder = None
            behind = []
        parts = ["expression " + expression] if expression is not None else [" ".join(name)]
        if tag is not None:
            parts.append("as " + tag)
        if at_list:
            parts.append("at " + ", ".join(at_list))
        if layer is not None:
            parts.append("onlayer " + layer)
        if zorder is not None:
            parts.append("zorder " + zorder)
        if behind:
            parts.append("behind " + ", ".join(behind))
        return " ".join(parts)

    def with_atl(self, n, indent, text, atl):
        if atl is not None:
            self.put(n, indent, text + ":")
            self.atl_block(atl, indent + 4)
        else:
            self.put(n, indent, text)

    def s_Show(self, n, indent, in_init, suffix):
        self.with_atl(n, indent, "show " + self.imspec(n.imspec) + suffix, getattr(n, "atl", None))

    def s_Scene(self, n, indent, in_init, suffix):
        if n.imspec is None:
            text = "scene" + (" onlayer " + n.layer if n.layer else "")
        else:
            text = "scene " + self.imspec(n.imspec)
        self.with_atl(n, indent, text + suffix, getattr(n, "atl", None))

    def s_Hide(self, n, indent, in_init, suffix):
        self.put(n, indent, "hide " + self.imspec(n.imspec) + suffix)

    def s_ShowLayer(self, n, indent, in_init, suffix):
        text = "show layer " + n.layer
        if n.at_list:
            text += " at " + ", ".join(n.at_list)
        self.with_atl(n, indent, text, n.atl)

    def s_Camera(self, n, indent, in_init, suffix):
        text = "camera" + ("" if n.layer == "master" else " " + n.layer)
        if n.at_list:
            text += " at " + ", ".join(n.at_list)
        self.with_atl(n, indent, text, n.atl)

    def s_With(self, n, indent, in_init, suffix):
        self.put(n, indent, "with " + (n.expr if n.expr is not None else "None"))

    def s_Image(self, n, indent, in_init, suffix):
        text = "image " + " ".join(n.imgname)
        if n.atl is not None:
            self.put(n, indent, text + ":")
            self.atl_block(n.atl, indent + 4)
        else:
            self.put(n, indent, text + " = " + self.code_source(n.code))

    def s_Transform(self, n, indent, in_init, suffix):
        text = "transform " + store_prefix(n.store) + n.varname
        if n.parameters is not None:
            text += str(n.parameters)
        self.put(n, indent, text + ":")
        self.atl_block(n.atl, indent + 4)

    def call(self, n):
        if n.expression:
            text = "call expression " + n.label
            if n.arguments is not None:
                text += " pass " + self.args(n.arguments)
        else:
            text = "call " + n.label
            if n.arguments is not None:
                text += self.args(n.arguments)
        return text

    def s_Call(self, n, indent, in_init, suffix):
        self.put(n, indent, self.call(n))

    def s_Jump(self, n, indent, in_init, suffix):
        self.put(n, indent, ("jump expression " if n.expression else "jump ") + n.target)

    def s_Return(self, n, indent, in_init, suffix):
        self.put(n, indent, "return" + ("" if n.expression is None else " " + n.expression))

    def s_Pass(self, n, indent, in_init, suffix):
        self.put(n, indent, "pass")

    def s_While(self, n, indent, in_init, suffix):
        self.put(n, indent, "while " + n.condition + ":")
        self.block(n.block, indent + 4)

    def first_line(self, block, default=None):
        for c in block or ():
            l = line_of(c)
            if l is not None:
                return l
        return default

    def s_If(self, n, indent, in_init, suffix):
        for index, (condition, block) in enumerate(n.entries):
            if index == 0:
                self.put(n, indent, "if " + condition + ":")
            else:
                header_line = self.first_line(block)
                header_line = header_line - 1 if header_line is not None else None
                last = index == len(n.entries) - 1
                if last and condition == "True":
                    self.w.put(header_line, indent, "else:")
                else:
                    self.w.put(header_line, indent, "elif " + condition + ":")
            self.block(block, indent + 4, in_init)

    def menu(self, n, indent, label=None, say=None):
        start = label or n
        text = "menu"
        if label is not None:
            text += " " + label.name
        if n.arguments is not None:
            text += self.args(n.arguments)
        self.put(start, indent, text + ":")
        if say is not None:
            self.put(say, indent + 4, self.say(say, interact_default=False))
        if getattr(n, "with_", None) is not None:
            self.w.put(None, indent + 4, "with " + n.with_)
        if getattr(n, "set", None) is not None:
            self.w.put(None, indent + 4, "set " + n.set)
        item_arguments = getattr(n, "item_arguments", None) or [None] * len(n.items)
        for (label_text, condition, block), arguments in zip(n.items, item_arguments):
            if block is None:
                self.w.put(None, indent + 4, say_string(label_text))
                continue
            text = say_string(label_text)
            if arguments is not None:
                text += " " + self.args(arguments)
            if condition != "True":
                text += " if " + condition
            header_line = self.first_line(block)
            self.w.put(header_line - 1 if header_line else None, indent + 4, text + ":")
            self.block(block, indent + 8)

    def s_UserStatement(self, n, indent, in_init, suffix):
        self.put(n, indent, n.line)
        lines = getattr(n, "block", None) or []
        if lines:
            shift = indent + 4 - lines[0][2]
            self.grouped_lines(lines, shift)

    def grouped_lines(self, lines, shift):
        for gl in lines:
            _fn, number, line_indent, text, sub = gl[0], gl[1], gl[2], gl[3], gl[4]
            self.w.put(number, max(0, line_indent + shift), text)
            if sub:
                self.grouped_lines(sub, shift)

    def s_PostUserStatement(self, n, indent, in_init, suffix):
        pass

    def s_EndTranslate(self, n, indent, in_init, suffix):
        pass

    def s_Translate(self, n, indent, in_init, suffix):
        language = n.language if n.language is not None else "None"
        self.put(n, indent, "translate %s %s:" % (language, n.identifier))
        self.block(n.block, indent + 4)

    def s_TranslateBlock(self, n, indent, in_init, suffix):
        language = n.language if n.language is not None else "None"
        for c in n.block:
            self.w.prefix = "translate %s " % language
            self.simple(c, indent, True)
            self.w.prefix = ""

    def s_TranslateEarlyBlock(self, n, indent, in_init, suffix):
        self.s_TranslateBlock(n, indent, in_init, suffix)

    def translate_strings(self, strings, init, indent):
        language = strings[0].language if strings[0].language is not None else "None"
        if init is not None:
            header_line = line_of(init)
        else:
            header_line = loc_line((None, line_of(strings[0]))) - 1 if line_of(strings[0]) else None
        self.w.put(header_line, indent, "translate %s strings:" % language)
        for s in strings:
            self.put(s, indent + 4, "old " + py_string(s.old))
            self.w.put(loc_line(getattr(s, "newloc", None)), indent + 4, "new " + py_string(s.new))

    def s_Style(self, n, indent, in_init, suffix):
        parts = ["style", n.style_name]
        if n.parent is not None:
            parts += ["is", n.parent]
        if n.clear:
            parts.append("clear")
        if n.take is not None:
            parts += ["take", n.take]
        for d in n.delattr:
            parts += ["del", d]
        line = line_of(n)
        later = []
        clauses = list(n.properties.items())
        if n.variant is not None:
            clauses.insert(0, ("variant", n.variant))
        for k, v in clauses:
            l = getattr(v, "linenumber", None)
            if l is None or l == line or later or (l is not None and l < line):
                if later or (l is not None and l > line):
                    later.append((l, k, v))
                else:
                    parts += [k, v]
            else:
                later.append((l, k, v))
        if not later:
            self.put(n, indent, " ".join(parts))
            return
        self.put(n, indent, " ".join(parts) + ":")
        current, pending = None, []
        for l, k, v in later:
            if pending and l == current:
                pending += [k, v]
                continue
            if pending:
                self.w.put(current, indent + 4, " ".join(pending))
            current, pending = l, [k, v]
        if pending:
            self.w.put(current, indent + 4, " ".join(pending))

    def s_RPY(self, n, indent, in_init, suffix):
        a, b = n.rest
        self.put(n, indent, "rpy %s %s" % (a, b))

    def s_Screen(self, n, indent, in_init, suffix):
        self.sl_screen(n.screen, indent)

    # --- ATL ------------------------------------------------------------------------------------

    def atl_block(self, block, indent):
        atl = self.atl
        if block.animation:
            self.w.put(loc_line(block.loc), indent, "animation")
        previous = None
        for st in block.statements:
            mergeable = (atl.RawParallel, atl.RawChoice, atl.RawChild, atl.RawOn)
            if previous is not None and type(previous) is type(st) and isinstance(st, mergeable):
                self.w.put(None, indent, "pass")
            self.atl_statement(st, indent)
            previous = st

    def atl_line(self, st, indent, text):
        """A one-line ATL statement; one on the same line as the previous is joined with a comma."""
        line = loc_line(st.loc)
        last = self.w.last_atl
        if last is not None and line is not None and last == (line, indent) and line == self.w.current:
            self.w.lines[-1] += ", " + text
        else:
            self.w.put(line, indent, text)
        self.w.last_atl = (self.w.current, indent)

    def sub_block_header(self, block, indent, text, fallback_line=None):
        first = loc_line(block.loc)
        line = first - 1 if first is not None else fallback_line
        self.w.put(line, indent, text)
        self.atl_block(block, indent + 4)

    def atl_statement(self, st, indent):
        atl = self.atl
        line = loc_line(st.loc)
        if isinstance(st, atl.RawMultipurpose):
            self.atl_line(st, indent, self.multipurpose(st))
        elif isinstance(st, atl.RawRepeat):
            self.atl_line(st, indent, "repeat" + ("" if st.repeats is None else " " + st.repeats))
        elif isinstance(st, atl.RawBlock):
            self.sub_block_header(st, indent, "block:")
        elif isinstance(st, atl.RawContainsExpr):
            self.atl_line(st, indent, "contains " + st.expression)
        elif isinstance(st, atl.RawChild):
            for index, child in enumerate(st.children):
                self.sub_block_header(child, indent, "contains:", line if index == 0 else None)
        elif isinstance(st, atl.RawParallel):
            for index, child in enumerate(st.blocks):
                self.sub_block_header(child, indent, "parallel:", line if index == 0 else None)
        elif isinstance(st, atl.RawChoice):
            for index, (chance, child) in enumerate(st.choices):
                text = "choice:" if chance == "1.0" else "choice " + chance + ":"
                self.sub_block_header(child, indent, text, line if index == 0 else None)
        elif isinstance(st, atl.RawOn):
            groups = []
            for name, child in st.handlers.items():
                for g in groups:
                    if g[1] is child:
                        g[0].append(name)
                        break
                else:
                    groups.append(([name], child))
            for index, (names, child) in enumerate(groups):
                self.sub_block_header(child, indent, "on " + ", ".join(names) + ":", line if index == 0 else None)
        elif isinstance(st, atl.RawTime):
            self.atl_line(st, indent, "time " + st.time)
        elif isinstance(st, atl.RawFunction):
            self.atl_line(st, indent, "function " + st.expr)
        elif isinstance(st, atl.RawEvent):
            self.atl_line(st, indent, "event " + st.name)
        else:
            self.unsupported.append("ATL " + type(st).__name__)
            self.w.put(line, indent, "# (decompiler: ATL %s not supported)" % type(st).__name__)

    def multipurpose(self, st):
        parts = []
        if st.warper is not None:
            parts += [st.warper, st.duration]
        elif st.warp_function is not None:
            parts += ["warp", st.warp_function, st.duration]
        if st.revolution is not None:
            parts.append(st.revolution)
        if st.circles != "0":
            parts += ["circles", st.circles]
        for name, expr in st.properties:
            parts += [name, expr]
        for name, knots in st.splines:
            parts += [name, knots[-1]]
            for k in knots[:-1]:
                parts += ["knot", k]
        previous_expression = False
        for expr, with_expr in st.expressions:
            if previous_expression:
                parts.append("pass")
            parts.append(expr)
            if with_expr is not None:
                parts += ["with", with_expr]
            previous_expression = True
        return " ".join(parts) if parts else "pass"

    # --- screen language ------------------------------------------------------------------------

    def sl_keywords(self, keywords):
        return " ".join("%s %s" % (k, v) for k, v in keywords)

    def expr_line(self, v):
        return getattr(v, "linenumber", None)

    def sl_body(self, header_line, indent, header, keywords, children, block_only=False, extra=None):
        """
        A screen statement with its keywords and children. Keywords go on the line their value
        was on: on the header's line, or on lines of their own in the block, among the children.
        """
        if block_only:
            on_header, in_block = [], list(keywords)
        else:
            on_header = [kv for kv in keywords if self.expr_line(kv[1]) in (None, header_line)]
            in_block = [kv for kv in keywords if self.expr_line(kv[1]) not in (None, header_line)]
        text = header
        if on_header:
            text += " " + self.sl_keywords(on_header)
        has_block = bool(in_block or children or extra)
        self.w.put(header_line, indent, text + (":" if has_block else ""))
        groups = []
        for k, v in in_block:
            line = self.expr_line(v)
            if groups and groups[-1][0] == line and line is not None:
                groups[-1][1].append((k, v))
            else:
                groups.append((line, [(k, v)]))
        children = list(children)
        while groups or children:
            child_line = loc_line(getattr(children[0], "location", None)) if children else None
            if groups and (not children or groups[0][0] is None or child_line is None or groups[0][0] < child_line):
                line, kws = groups.pop(0)
                self.w.put(line, indent + 4, self.sl_keywords(kws))
            else:
                self.sl_node(children.pop(0), indent + 4)
        if extra is not None:
            extra()

    def sl_screen(self, s, indent):
        text = "screen " + s.name
        if s.parameters is not None:
            text += str(s.parameters)
        keywords = list(s.keyword)
        docstring = getattr(s, "docstring", None)
        line = loc_line(s.location)
        if s.tag is not None:
            # `tag` must be on a line of its own; its line was not kept, so it goes first.
            keywords.insert(0, ("tag", _Located(s.tag, line + 1 if line is not None else None)))
        if docstring:
            # The docstring is the block's first line.
            self.sl_body(line, indent, text, [kv for kv in keywords if self.expr_line(kv[1]) in (None, line)],
                         [], extra=lambda: self.w.put(None, indent + 4, py_string(docstring)))
            rest = [kv for kv in keywords if self.expr_line(kv[1]) not in (None, line)]
            self.sl_body_continued(indent, rest, s.children)
        elif not s.children and not [kv for kv in keywords if self.expr_line(kv[1]) not in (None, line)]:
            # A screen needs a block, even an empty one.
            self.sl_body(line, indent, text, keywords, [], extra=lambda: self.w.put(None, indent + 4, "pass"))
        else:
            self.sl_body(line, indent, text, keywords, s.children)

    def sl_body_continued(self, indent, keywords, children):
        """The rest of a block whose header is already written."""
        groups = [(self.expr_line(v), [(k, v)]) for k, v in keywords]
        children = list(children)
        while groups or children:
            child_line = loc_line(getattr(children[0], "location", None)) if children else None
            if groups and (not children or groups[0][0] is None or child_line is None or groups[0][0] < child_line):
                line, kws = groups.pop(0)
                self.w.put(line, indent + 4, self.sl_keywords(kws))
            else:
                self.sl_node(children.pop(0), indent + 4)

    def sl_children(self, children, indent):
        for c in children:
            self.sl_node(c, indent)

    def sl_block_contents(self, block, indent, header_line):
        """The keywords and children of an if/use block, which must go inside the block."""
        self.sl_body_continued(indent - 4, block.keyword, block.children)
        atl_transform = getattr(block, "atl_transform", None)
        if atl_transform is not None:
            self.sub_block_header(atl_transform, indent, "at transform:")

    def first_sl_line(self, children):
        for c in children:
            l = loc_line(getattr(c, "location", None))
            if l is not None:
                return l
        return None

    def sl_node(self, n, indent):
        sl = self.sl
        line = loc_line(getattr(n, "location", None))
        if isinstance(n, sl.SLScreen):
            self.sl_screen(n, indent)
        elif isinstance(n, sl.SLDisplayable):
            parts = [n.name] + list(n.positional)
            if getattr(n, "variable", None) is not None:
                parts += ["as", n.variable]
            atl_transform = getattr(n, "atl_transform", None)
            extra = None
            if atl_transform is not None:
                extra = lambda: self.sub_block_header(atl_transform, indent + 4, "at transform:")
            self.sl_body(line, indent, " ".join(parts), n.keyword, n.children, extra=extra)
        elif isinstance(n, (sl.SLIf, sl.SLShowIf)):
            keyword = "if" if isinstance(n, sl.SLIf) else "showif"
            for index, (condition, block) in enumerate(n.entries):
                block_line = loc_line(block.location)
                if index == 0:
                    self.w.put(line, indent, "%s %s:" % (keyword, condition))
                elif condition is None:
                    self.w.put(block_line, indent, "else:")
                else:
                    self.w.put(block_line, indent, "elif %s:" % condition)
                self.sl_block_contents(block, indent + 4, block_line if index else line)
        elif isinstance(n, sl.SLFor):
            children = list(n.children)
            target = n.variable
            if target == "_sl2_i" and children and isinstance(children[0], sl.SLPython):
                source = self.code_source(children[0].code)
                target = source.rsplit(" = _sl2_i", 1)[0].strip()
                children = children[1:]
            text = "for " + target
            if n.index_expression is not None:
                text += " index " + n.index_expression
            text += " in " + n.expression
            self.sl_body(line, indent, text, n.keyword, children, block_only=True)
        elif isinstance(n, sl.SLPython):
            source = self.code_source(n.code)
            if not is_one_line(source):
                self.python_block(line, indent, "python:", n.code)
            else:
                self.w.put(line, indent, "$ " + source)
        elif isinstance(n, sl.SLDefault):
            self.w.put(line, indent, "default %s = %s" % (n.variable, n.expression))
        elif isinstance(n, sl.SLUse):
            if isinstance(n.target, self.ast.PyExpr):
                text = "use expression " + n.target
                if n.args is not None:
                    text += " pass " + self.args(n.args)
            else:
                text = "use " + n.target
                if n.args is not None:
                    text += self.args(n.args)
            if n.id is not None:
                text += " id " + n.id
            if getattr(n, "variable", None) is not None:
                text += " as " + n.variable
            if n.block is not None:
                self.sl_body(line, indent, text, n.block.keyword, n.block.children, block_only=True)
            else:
                self.w.put(line, indent, text)
        elif isinstance(n, sl.SLCustomUse):
            parts = [n.target] + list(n.positional)
            block = n.block
            if getattr(n, "variable", None) is not None:
                parts += ["as", n.variable]
            keywords = block.keyword if block is not None else []
            children = block.children if block is not None else []
            self.sl_body(line, indent, " ".join(parts), keywords, children)
        elif isinstance(n, sl.SLTransclude):
            self.w.put(line, indent, "transclude")
        elif isinstance(n, sl.SLBreak):
            self.w.put(line, indent, "break")
        elif isinstance(n, sl.SLContinue):
            self.w.put(line, indent, "continue")
        elif isinstance(n, sl.SLPass):
            self.w.put(line, indent, "pass")
        elif isinstance(n, sl.SLBlock):
            self.sl_block_contents(n, indent, line)
        else:
            self.unsupported.append("screen " + type(n).__name__)
            self.w.put(line, indent, "# (decompiler: screen %s not supported)" % type(n).__name__)


def decompile(renpy, stmts):
    d = Decompiler(renpy)
    # The parser ends every file with a `return` of its own, after the last line.
    if stmts and isinstance(stmts[-1], renpy.ast.Return) and stmts[-1].expression is None:
        stmts = stmts[:-1]
    d.block(stmts, 0)
    return d.w.text(), d.w.misplaced, d.unsupported


# --- a whole game -------------------------------------------------------------------------------

# Bumped when the output changes, so cached files are decompiled again.
VERSION = 2

SOURCES = {".rpyc": (".rpy", "_ren.py"), ".rpymc": (".rpym",)}
SKIPPED_DIRS = {"cache", "saves"}


def compiled_extension(name):
    for ext in SOURCES:
        if name.endswith(ext):
            return ext
    return None


def runtime_filename(original, loaded):
    """
    The file name Ren'Py gives the statements of a compiled script loaded from `loaded` (relative to
    the game's base): the one they were compiled with, unless the file was moved or renamed.
    """
    check = loaded[:-1]
    if original and original.lower().endswith(check.lower()):
        return original
    return loaded


def output_name(runtime, fallback):
    name = runtime.replace("\\", "/")
    if os.path.isabs(name) or ".." in name.split("/") or not name:
        name = fallback
    for ext, sources in SOURCES.items():
        if name.endswith(ext):
            name = name[:-1]
    if name.endswith("_ren.py"):
        name = name[:-len("_ren.py")] + "_ren.rpy"
    return name


def write_output(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    if os.path.exists(path):
        os.chmod(path, 0o644)
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)
    # Read-only: the file shows what the game runs, editing it would change nothing.
    os.chmod(path, 0o444)


def find_jobs(base):
    """Compiled scripts of the game at `base` that have no source, on disk and in archives."""
    game = os.path.join(base, "game")
    disk = set()
    archives = []
    for root, dirs, files in os.walk(game):
        if os.path.normpath(root) == os.path.normpath(game):
            dirs[:] = [d for d in dirs if d not in SKIPPED_DIRS]
        for f in files:
            rel = os.path.relpath(os.path.join(root, f), game).replace(os.sep, "/")
            disk.add(rel)
            if f.endswith(".rpa"):
                archives.append(rel)
    jobs = []
    for rel in sorted(disk):
        ext = compiled_extension(rel)
        if ext is None:
            continue
        stem = rel[:-len(ext)]
        if any(stem + s in disk for s in SOURCES[ext]):
            continue
        path = os.path.join(game, rel)
        st = os.stat(path)
        jobs.append({"key": "game/" + rel, "stamp": "%d:%d" % (st.st_size, st.st_mtime_ns),
                     "loaded": "game/" + rel, "path": path})
    for arel in sorted(archives):
        apath = os.path.join(game, arel)
        try:
            archive = Archive(apath)
        except Exception as e:
            jobs.append({"key": "game/" + arel, "error": "%s: %s" % (type(e).__name__, e)})
            continue
        st = os.stat(apath)
        names = set(archive.index)
        for name in sorted(names):
            ext = compiled_extension(name)
            if ext is None:
                continue
            stem = name[:-len(ext)]
            # A script on disk is loaded instead of the archive's.
            if name in disk or any(stem + s in disk for s in SOURCES[ext]):
                continue
            source = next((stem + s for s in SOURCES[ext] if stem + s in names), None)
            jobs.append({"key": "game/%s:%s" % (arel, name),
                         "stamp": "%d:%d" % (st.st_size, st.st_mtime_ns),
                         "loaded": name, "archive": archive, "name": name, "source": source})
    return jobs


def decompile_game(sdk, base, out_dir):
    """Decompiles into <out_dir>/src; <out_dir>/manifest.json says which file is which."""
    manifest_path = os.path.join(out_dir, "manifest.json")
    src_dir = os.path.join(out_dir, "src")
    try:
        with open(manifest_path, encoding="utf-8") as f:
            manifest = json.load(f)
        if manifest.get("version") != VERSION:
            manifest = {}
    except Exception:
        manifest = {}
    old = manifest.get("entries", {})
    entries = {}
    renpy = None
    for job in find_jobs(base):
        key = job["key"]
        if "error" in job:
            entries[key] = {"ok": False, "error": job["error"]}
            continue
        previous = old.get(key)
        if previous and previous.get("stamp") == job["stamp"] and (
                not previous.get("ok") or os.path.exists(os.path.join(src_dir, previous["out"]))):
            entries[key] = previous
            continue
        entry = {"stamp": job["stamp"]}
        try:
            if renpy is None:
                renpy = setup(sdk)
            raw = job["archive"].read(job["name"]) if "archive" in job else None
            _data, stmts = read_rpyc_bytes(raw, key) if raw is not None else read_rpyc(job["path"])
            original = stmts[0].filename if stmts else None
            runtime = runtime_filename(original, job["loaded"])
            out = output_name(runtime, "game/" + job["loaded"])
            if job.get("source"):
                # The archive has the source too; it is shown as it is.
                text = job["archive"].read(job["source"]).decode("utf-8-sig")
                misplaced, unsupported = 0, []
                entry["from_source"] = True
            else:
                text, misplaced, unsupported = decompile(renpy, stmts or [])
            entry.update(ok=True, original=original, runtime=runtime, out=out, misplaced=misplaced,
                         unsupported=sorted(set(unsupported)))
        except Exception as e:
            entry.update(ok=False, error="%s: %s" % (type(e).__name__, e))
            entries[key] = entry
            continue
        taken = {e.get("out") for k, e in entries.items() if e.get("ok")}
        if out in taken:
            stem, ext = os.path.splitext(out)
            n = 2
            while "%s_%d%s" % (stem, n, ext) in taken:
                n += 1
            out = "%s_%d%s" % (stem, n, ext)
            entry["out"] = out
        write_output(os.path.join(src_dir, out), text)
        entries[key] = entry
    # Files of scripts that are gone, or now have their source, are removed.
    kept = {os.path.normpath(os.path.join(src_dir, e["out"])) for e in entries.values() if e.get("ok")}
    for e in old.values():
        if e.get("ok"):
            path = os.path.normpath(os.path.join(src_dir, e["out"]))
            if path not in kept and os.path.exists(path):
                os.chmod(path, 0o644)
                os.remove(path)
    os.makedirs(out_dir, exist_ok=True)
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump({"version": VERSION, "base": base, "entries": entries}, f, indent=1, sort_keys=True)
    return entries


def main():
    sdk = sys.argv[1]
    if len(sys.argv) > 2 and sys.argv[2] == "--game":
        entries = decompile_game(sdk, sys.argv[3], sys.argv[4])
        ok = sum(1 for e in entries.values() if e.get("ok"))
        sys.stdout.write(json.dumps({"ok": ok, "failed": len(entries) - ok}) + "\n")
        return
    renpy = setup(sdk)
    requests = json.load(sys.stdin)
    for request in requests:
        rpyc = request["rpyc"]
        try:
            _data, stmts = read_rpyc(rpyc)
            text, misplaced, unsupported = decompile(renpy, stmts or [])
            write_output(request["out"], text)
            result = {"rpyc": rpyc, "ok": True, "misplaced": misplaced, "unsupported": sorted(set(unsupported))}
        except Exception as e:
            result = {"rpyc": rpyc, "ok": False, "error": "%s: %s" % (type(e).__name__, e)}
        sys.stdout.write(json.dumps(result) + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    main()
