"""Standard library sources for a Ren'Py SDK, so the debugger can show and step through them.

Ren'Py ships its Python's standard library compiled only (`lib/python3.X/*.pyc`). CPython's
source release of the very same version has the sources: this takes from its tarball exactly
the modules the SDK has, compiles each with the SDK's own interpreter and keeps it only if the
result has the same code and line numbers as the SDK's `.pyc`. Modules Ren'Py changed (and the
third-party packages it bundles, which the tarball does not have) are left out, so a source shown
is always the one that runs, line for line.

Run with the SDK's Python, isolated:
    python -I -B renpy_stdlib_sources.py version
    python -I -B renpy_stdlib_sources.py extract <Python-X.Y.Z.tgz> <sdk>/lib/python3.X <out>

`extract` writes the kept sources to `<out>/<rel>.py` (read-only) and `<out>/manifest.json`. Only
regular-file members named after a `.pyc` of the SDK are read; nothing in the tarball is executed
or extracted by its own name.
"""

import json
import marshal
import os
import shutil
import stat
import sys
import tarfile

VERSION = "%d.%d.%d" % sys.version_info[:3]


def load_pyc(path):
    with open(path, "rb") as f:
        f.read(16)
        return marshal.load(f)


def line_table(code):
    out = []

    def walk(c):
        out.append((c.co_qualname, c.co_firstlineno, tuple(line for _, _, line in c.co_lines())))
        for k in c.co_consts:
            if hasattr(k, "co_code"):
                walk(k)

    walk(code)
    return out


def matches(source, compiled):
    """'identical' or 'same lines' when the source compiles to the module the SDK runs, else None."""
    try:
        for optimize in (0, 1, 2):
            ours = compile(source, compiled.co_filename, "exec", dont_inherit=True, optimize=optimize)
            if marshal.dumps(ours) == marshal.dumps(compiled):
                return "identical"
        ours = compile(source, compiled.co_filename, "exec", dont_inherit=True)
    except (SyntaxError, ValueError):
        return None
    return "same lines" if line_table(ours) == line_table(compiled) else None


def compiled_modules(lib):
    """{'json/__init__.py': '<lib>/json/__init__.pyc', ...}"""
    result = {}
    for root, dirs, files in os.walk(lib):
        dirs[:] = sorted(d for d in dirs if d != "__pycache__")
        for name in sorted(files):
            if name.endswith(".pyc"):
                path = os.path.join(root, name)
                rel = os.path.relpath(path, lib)[:-1].replace(os.sep, "/")
                result[rel] = path
    return result


def extract(tgz, lib, out):
    modules = compiled_modules(lib)
    prefix = "Python-%s/Lib/" % VERSION
    tmp = out + ".tmp"
    if os.path.isdir(tmp):
        shutil.rmtree(tmp)
    os.makedirs(tmp)
    kept, different = [], []
    with tarfile.open(tgz, "r:gz") as tar:
        for member in tar:
            if not member.isfile() or not member.name.startswith(prefix):
                continue
            rel = member.name[len(prefix):]
            pyc = modules.get(rel)
            if pyc is None:
                continue
            source = tar.extractfile(member).read()
            kind = matches(source, load_pyc(pyc))
            if kind is None:
                different.append(rel)
                continue
            target = os.path.join(tmp, *rel.split("/"))
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with open(target, "wb") as f:
                f.write(source)
            os.chmod(target, stat.S_IRUSR | stat.S_IRGRP | stat.S_IROTH)
            kept.append(rel)
    missing = sorted(set(modules) - set(kept) - set(different))
    manifest = {
        "python": VERSION,
        "kept": len(kept),
        "different": sorted(different),
        "missing": len(missing),
    }
    with open(os.path.join(tmp, "manifest.json"), "w") as f:
        json.dump(manifest, f, indent=1)
    if os.path.isdir(out):
        make_writable(out)
        shutil.rmtree(out)
    os.replace(tmp, out)
    return manifest


def make_writable(path):
    for root, dirs, files in os.walk(path):
        for name in files:
            os.chmod(os.path.join(root, name), stat.S_IRUSR | stat.S_IWUSR)


def main(argv):
    if argv[:1] == ["version"]:
        print(VERSION)
        return 0
    if len(argv) == 4 and argv[0] == "extract":
        print(json.dumps(extract(argv[1], argv[2], argv[3])))
        return 0
    sys.stderr.write(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
