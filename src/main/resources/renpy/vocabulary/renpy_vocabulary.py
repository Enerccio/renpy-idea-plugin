"""Lists Ren'Py's language vocabulary as JSON, for the IDE's completion.

Run with a Ren'Py SDK's bundled Python: ``python renpy_vocabulary.py <sdk home>``. Everything is
read from that SDK's own registries, so the result matches its version exactly:

* ``statements``: the script statements, as phrases like "init python": the parser's own
  (``renpy.parser.statements``) and those ``renpy/common`` registers (``play music``, ``voice`` ...);
* ``screen``: each screen language statement with its keywords, style properties and children;
* ``style_prefixes``: the prefixes every style property also takes (``hover_``, ``selected_`` ...);
* ``atl_properties``, ``atl_warpers``, ``atl_keywords``: transform properties, warpers (``ease``...,
  most of them defined in ``renpy/common``) and ATL's own statements;
* ``text_tags``: text tag names, and whether each one needs a closing tag.
"""
import inspect
import json
import os
import re
import sys


def main():
    home = sys.argv[1]
    sys.path.insert(0, home)
    os.chdir(home)
    import renpy
    renpy.import_all()
    import renpy.parser
    import renpy.atl
    import renpy.text.extras
    import renpy.sl2.slparser as slp
    import renpy.sl2.sldisplayables  # noqa: F401  (registers the displayables)

    statements = []

    def walk(trie, words):
        if trie.default is not None and words:
            statements.append(" ".join(words))
        for word, sub in trie.words.items():
            walk(sub, words + [word])

    walk(renpy.parser.statements, [])

    # renpy/common registers more statements and warpers when a game loads; read them from source.
    common = os.path.join(home, "renpy", "common")
    warpers = set(renpy.atl.warpers)
    for fn in sorted(os.listdir(common)):
        if not fn.endswith((".rpy", ".py")):
            continue
        with open(os.path.join(common, fn), encoding="utf-8") as f:
            text = f.read()
        statements.extend(re.findall(r"(?:register_statement|statements\.register)\(\s*['\"]([a-z_ ]+)['\"]", text))
        warpers.update(re.findall(r"@renpy\.atl_warper\s+def ([a-z_0-9]+)", text))
    statements = [s for s in statements if s == s.lower() and s not in ("$",) and not s.startswith("rpy ")]

    screen = {}
    for name, parser in slp.statements.items():
        if name.startswith("_") or not re.match(r"^[a-z]", name):
            continue
        keywords, styles = set(), set()
        for kw, clause in parser.keyword.items():
            if isinstance(clause, slp.Style):
                styles.add(clause.name)
            elif isinstance(clause, slp.PrefixStyle):
                styles.add(kw)
            else:
                keywords.add(kw)
        nchildren = getattr(parser, "nchildren", "many")
        screen[name] = {
            "keywords": sorted(keywords),
            "styles": sorted(styles),
            "children": nchildren if isinstance(nchildren, int) else "many",
        }

    atl_source = inspect.getsource(renpy.atl.parse_atl)
    atl_keywords = sorted(set(re.findall(r'l\.keyword\("([a-z_]+)"\)', atl_source)))

    json.dump({
        "version": ".".join(str(i) for i in renpy.version_tuple[:3]),
        "statements": sorted(set(statements)),
        "screen": screen,
        "style_prefixes": [p for p in slp.STYLE_PREFIXES if p],
        "atl_properties": sorted(p for p in renpy.atl.PROPERTIES if not p.startswith("_")),
        "atl_warpers": sorted(warpers),
        "atl_keywords": atl_keywords,
        "text_tags": {k: bool(v) for k, v in sorted(renpy.text.extras.text_tags.items()) if k},
    }, sys.stdout, indent=1, sort_keys=True)


if __name__ == "__main__":
    main()
