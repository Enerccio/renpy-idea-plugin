# The IDE's screen preview. This file is put on the game's search path (RENPY_SEARCHPATH) only
# for the preview process the IDE starts with the command `ide_screen_preview`; a game run any
# other way never sees it. It adds nothing to the game: the command is all it defines.
#
# The command loads the game as Ren'Py does, starts the display without showing a window, and
# serves the IDE on 127.0.0.1:$RENPY_IDE_PREVIEW_PORT, one JSON object per line each way:
#
#   {"op": "screens"}
#       -> {"screens": [{"name", "variant", "file", "line", "parameters": [[name, has_default], ...]}]}
#   {"op": "render", "screen": name, "args": "who='Eileen'", "out": "/abs/x.rgba",
#    "file": "game/screens.rpy", "text": "<the file's current text>"}
#       -> {"width", "height", "samples", "pixels": [w, h], "boxes": [[file, line, kind, x, y, w, h], ...]}
#          Parameters `args` leaves without a value get a sample; `samples` says which (`who="Eileen"`).
#          `out` gets the surface's pixels as they are: rows of `pitch` bytes, `bytes` (4) a pixel,
#          a little-endian integer whose channels `masks` (r, g, b, a) give; pixels[0] x pixels[1]
#          is the window's scale of the screen.
#          With `text`, that file's screens are parsed again from it first, so edits that are not
#          saved are shown. Boxes are in the screen's virtual pixels, in drawing order.
#   {"op": "quit"}
# Any failure answers {"error": message, "file": f, "line": n} (the script line, when known).

init -1500 python:

    def _ide_screen_preview_command():
        import json
        import os
        import socket
        import sys
        import time
        import traceback

        renpy.game.contexts = [renpy.execution.Context(True)]
        renpy.display.interface.start()
        # What the first interaction would do: the game's (deferred) styles and its language.
        renpy.translation.change_language(renpy.game.preferences.language, force=True)
        renpy.display.screen.prepare_screens()

        class Item(object):
            """What the `choice` screen's `items` are made of."""

            def __init__(self, caption):
                self.caption = caption
                self.action = renpy.store.NullAction()
                self.chosen = False
                self.args = ()
                self.kwargs = {}

        renpy.store._ide_menu_items = lambda *captions: [Item(c) for c in captions]

        # Values for parameters the IDE gave none, by name: what the standard screens expect.
        SAMPLES = {
            "who": '"Eileen"',
            "what": '"This is what the character says."',
            "items": '_ide_menu_items("First choice", "Second choice")',
            "message": '"Are you sure?"',
            "yes_action": "NullAction()",
            "no_action": "NullAction()",
            "prompt": '"What is your name?"',
            "title": '"Title"',
            "dialogue": "[]",
        }

        def script_location(tb):
            for frame in reversed(traceback.extract_tb(tb)):
                if frame.filename.endswith((".rpy", ".rpym", "_ren.py")) and "zz_ide_screen_preview" not in frame.filename:
                    return frame.filename, frame.lineno
            return None, None

        def screens():
            rv = []
            for (name, variant), s in sorted(renpy.display.screen.screens.items(), key=lambda i: (i[0][0], str(i[0][1]))):
                ast = getattr(s, "ast", None)
                location = getattr(ast, "location", None)
                if location is None:
                    continue
                params = []
                sig = getattr(ast, "parameters", None)
                if sig is not None:
                    for p in sig.parameters.values():
                        if p.kind in (p.VAR_POSITIONAL, p.VAR_KEYWORD):
                            continue
                        params.append([p.name, p.has_default])
                rv.append({"name": name, "variant": variant, "file": location[0], "line": location[1], "parameters": params})
            return {"screens": rv}

        def redefine(filename, text, redefined):
            del renpy.parser.parse_errors[:]
            stmts = renpy.parser.parse(filename, text)
            if renpy.parser.parse_errors:
                message = renpy.parser.parse_errors[0]
                del renpy.parser.parse_errors[:]
                line = None
                import re
                m = re.search(r'line (\d+)', message)
                if m:
                    line = int(m.group(1))
                return {"error": message.strip(), "file": filename, "line": line}

            found = []

            def walk(nodes):
                for n in nodes or ():
                    # (In the store `renpy` is the scripting API, not the package: compare by name.)
                    if type(n).__name__ == "Screen" and type(n).__module__ == "renpy.ast":
                        found.append(n)
                    # (`list` in the store is Ren'Py's revertable list: check the type's name.)
                    block = getattr(n, "block", None)
                    if type(block).__name__ == "list":
                        walk(block)

            walk(stmts)
            redefined.extend(n.screen.name for n in found)
            # Only the screens defined again are analyzed and prepared (all of them takes seconds).
            old_predicting = renpy.display.predict.predicting
            renpy.display.predict.predicting = True
            try:
                for n in found:
                    n.screen.define((n.filename, n.linenumber))
                # The analysis cache is keyed by name, variant and location: an edit below the
                # `screen` line keeps the key, so drop what was cached for these.
                scache = renpy.sl2.slast.scache
                for n in found:
                    key = (n.screen.name, n.screen.variant, n.screen.location)
                    scache.const_analyzed.pop(key, None)
                    scache.not_const_analyzed.pop(key, None)
                for n in found:
                    n.screen.analyze_screen()
                for n in found:
                    n.screen.prepare_screen()
                renpy.atl.compile_all()
            finally:
                renpy.display.predict.predicting = old_predicting
            renpy.display.screen.predict_cache.clear()
            return None

        def boxes_of(render):
            rv = []
            seen = set()

            def walk(r, x, y):
                for d in getattr(r, "render_of", None) or ():
                    loc = getattr(d, "_location", None)
                    if loc:
                        box = (loc[0], loc[1], type(d).__name__, x, y, r.width, r.height)
                        if box not in seen:
                            seen.add(box)
                            rv.append(list(box))
                for child, cx, cy, _focus, _main in r.children:
                    if isinstance(child, renpy.display.render.Render):
                        walk(child, x + cx, y + cy)

            walk(render, 0, 0)
            return rv

        def render(req):
            redefined = []
            if req.get("text") is not None and req.get("file"):
                failed = redefine(req["file"], req["text"], redefined)
                if failed:
                    return failed
            name = req["screen"]
            screen = renpy.display.screen.get_screen_variant(name)
            if screen is None:
                return {"error": "No screen named %s." % name}
            args = req.get("args") or ""
            kwargs = renpy.python.py_eval("dict(%s)" % args) if args.strip() else {}
            # Parameters still without a value get a sample (reported, so the IDE can offer it).
            samples = []
            sig = getattr(getattr(screen, "ast", None), "parameters", None)
            if sig is not None:
                for p in sig.parameters.values():
                    if p.kind in (p.VAR_POSITIONAL, p.VAR_KEYWORD) or p.has_default or p.name in kwargs:
                        continue
                    expr = SAMPLES.get(p.name, repr(p.name))
                    kwargs[p.name] = renpy.python.py_eval(expr)
                    samples.append("%s=%s" % (p.name, expr))
            renpy.store.main_menu = name == "main_menu"
            if screen.parameters:
                scope = {"_args": (), "_kwargs": kwargs}
            else:
                scope = dict(kwargs)
            # `say` takes its text styles from the character that speaks, by widget id (`who`,
            # `what`, `window`): those of the game's default character, `adv`.
            widget_properties = {}
            if name == "say":
                adv = getattr(renpy.store, "adv", None)
                if adv is not None:
                    widget_properties = renpy.character.compute_widget_properties(adv.who_args, adv.what_args, adv.window_args, adv.properties)
            d = renpy.display.screen.ScreenDisplayable(screen, name, renpy.display.screen.get_screen_layer(name), widget_properties, scope)
            width, height = renpy.config.screen_width, renpy.config.screen_height
            t0 = time.time()
            r = renpy.display.render.render(d, width, height, 0, 0)
            t1 = time.time()
            surf = renpy.display.draw.screenshot(r)
            t2 = time.time()
            # Raw RGBA rows, not PNG: encoding a full-screen PNG takes seconds.
            out = req["out"]
            tmp = out + ".tmp"
            with open(tmp, "wb") as f:
                f.write(bytes(surf.get_buffer()))
            os.replace(tmp, out)
            t3 = time.time()
            return {
                "width": width, "height": height, "samples": ", ".join(samples), "redefined": redefined,
                "pixels": list(surf.get_size()), "pitch": surf.get_pitch(),
                "bytes": surf.get_bytesize(), "masks": list(surf.get_masks()), "boxes": boxes_of(r),
                "ms": [int(1000 * (t1 - t0)), int(1000 * (t2 - t1)), int(1000 * (t3 - t2))],
            }

        sock = socket.create_connection(("127.0.0.1", int(os.environ["RENPY_IDE_PREVIEW_PORT"])))
        reader = sock.makefile("r", encoding="utf-8")
        writer = sock.makefile("w", encoding="utf-8")

        def reply(obj):
            writer.write(json.dumps(obj) + "\n")
            writer.flush()

        reply({"ready": True, "version": renpy.version_only})
        for line in reader:
            if not line.strip():
                continue
            req = json.loads(line)
            op = req.get("op")
            if op == "quit":
                break
            try:
                if op == "screens":
                    result = screens()
                elif op == "render":
                    result = render(req)
                else:
                    result = {"error": "unknown op %r" % op}
            except Exception as e:
                f, n = script_location(sys.exc_info()[2])
                result = {"error": "%s: %s" % (type(e).__name__, e), "file": f, "line": n}
            result["id"] = req.get("id")
            reply(result)
        sock.close()
        return False

    renpy.arguments.register_command("ide_screen_preview", _ide_screen_preview_command, False)
