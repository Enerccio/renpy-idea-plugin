# The IDE's screen preview. This file is put on the game's search path (RENPY_SEARCHPATH) only
# for the preview process the IDE starts with the command `ide_screen_preview`; a game run any
# other way never sees it. It adds nothing to the game: the command is all it defines.
#
# The command loads the game as Ren'Py does, starts the display without showing a window, and
# serves the IDE on 127.0.0.1:$RENPY_IDE_PREVIEW_PORT, one JSON object per line each way:
#
# The device it renders for is the process's: RENPY_VARIANT, as for a game run (the ready line
# lists `variants`; `languages` are the game's translations).
#   {"op": "screens"}
#       -> {"screens": [{"name", "variant", "file", "line", "parameters": [[name, has_default], ...]}]}
#   {"op": "render", "screen": name, "args": "who='Eileen'", "out": "/abs/x.rgba",
#    "file": "game/screens.rpy", "text": "<the file's current text>", "language": "french"}
#       -> {"width", "height", "samples", "pixels": [w, h], "boxes": [[file, line, kind, x, y, w, h], ...]}
#          Parameters `args` leaves without a value get a sample; `samples` says which (`who="Eileen"`).
#          `out` gets the surface's pixels as they are: rows of `pitch` bytes, `bytes` (4) a pixel,
#          a little-endian integer whose channels `masks` (r, g, b, a) give; pixels[0] x pixels[1]
#          is the window's scale of the screen.
#          `language` (null or "" for the game's own) switches the language first, as the
#          preference does. With `text`, that file's screens are parsed again from it, so edits
#          that are not saved are shown. Boxes are in the screen's virtual pixels, in drawing order.
#          `tree`: the screen's statements, {kind, label, file, line, props: [[name, expr, line]],
#          children}, with `use`d screens' statements inside their `use`.
#   {"op": "properties", "statement": "textbutton"} -> {"properties": [names]}
#   {"op": "scene", "definitions": [...], "statements": [{"file", "line", "text"}, ...], "out", "language"}
#       -> {"width", "height", "pixels", "pitch", "bytes", "masks",
#           "sprites": [{"statement", "layer", "tag", "name", "x", "y", "w", "h", "posx", "posy",
#                        "matrix", "zoom", "rotate"}]}
#          First the `image`, `layeredimage` and `transform` statements of `definitions` run (as
#          the script has them, in the init phase). Then the `scene`/`show`/`hide`/`camera`/
#          `show layer` statements run in a new context, in order, and the layers are rendered as
#          they then are, at the time they start.
#          A sprite's `statement` is the index of the one that last showed it; `x`, `y`, `w`, `h`
#          the box it is drawn in on the screen. `posx`/`posy` is its position point (`xpos`/`ypos`)
#          in its layer's pixels, and `matrix` [a, b, c, d, e, f] maps the layer's pixels to the
#          screen's (x' = a x + b y + e, y' = c x + d y + f): a camera or `show layer` transform
#          moves, zooms or turns the layer. `zoom`/`rotate` are those its statement's own ATL block
#          gives it (1.0 and 0.0 when the statement has no block).
#   {"op": "atl", "key", "definitions": [{"file", "line", "text"}], "statements": [...], "start",
#    "count", "fps", "width", "out"}
#       -> {"frames", "width", "height", "pitch", "size" (bytes a frame), "masks", "done", "end"}
#          The scene of `statements` (as for "scene") over time: frames `count` from `start` (in
#          seconds, `fps` a second), scaled to `width`, one after the other in `out`. First the
#          `transform` and `image` statements of `definitions` run (as the script has them), and
#          the images `ide_atl_sample` (a silhouette) and `ide_atl_background` exist. A request
#          with the `key` of the last one, starting where it ended, goes on with the same
#          displayables. `done`: nothing moves any more (from `end`, seconds). With "transition"
#          (an expression, `dissolve`) and "old" (a count), the frames are of that transition from
#          the scene of the first `old` statements to the scene of them all, as `with` plays it.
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
        # A preview never changes the game's saved state: picking a language here would otherwise
        # become the player's language preference, saved with the game's persistent data.
        renpy.config.save_persistent = False
        sys.modules["renpy.persistent"].should_save_persistent = False
        if os.environ.get("SDL_VIDEODRIVER") == "offscreen":
            # No window (Linux): SDL's offscreen "screen" is 1024x768, and Ren'Py would shrink its
            # window to fit it. Report a screen the game's size fits in, so it renders at full size.
            import renpy.pygame as rpg
            w = renpy.config.screen_width + 200
            h = renpy.config.screen_height + 200
            bounds = rpg.display.get_display_bounds
            # One rectangle per display.
            rpg.display.get_display_bounds = lambda: tuple((x, y, max(bw, w), max(bh, h)) for (x, y, bw, bh) in bounds())
            # And the cached display info, which Ren'Py also sizes the window by.
            info = renpy.display.get_info()

            class Info(object):
                def __getattr__(self, name):
                    return getattr(info, name)

            big = Info()
            big.current_w = max(info.current_w, w)
            big.current_h = max(info.current_h, h)
            renpy.display.info = big
        renpy.display.interface.start()
        # What the first interaction would do: the game's (deferred) styles and its language.
        renpy.translation.change_language(renpy.game.preferences.language, force=True)
        renpy.display.screen.prepare_screens()
        # The game's `default` variables, as at the start of a game (screens read them: quick_menu).
        renpy.exports.execute_default_statement(True)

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
            styles = []

            def walk(nodes):
                for n in nodes or ():
                    # (In the store `renpy` is the scripting API, not the package: compare by name.)
                    if type(n).__module__ == "renpy.ast" and type(n).__name__ == "Screen":
                        found.append(n)
                    elif type(n).__module__ == "renpy.ast" and type(n).__name__ == "Style":
                        styles.append(n)
                    # (`list` in the store is Ren'Py's revertable list: check the type's name.)
                    block = getattr(n, "block", None)
                    if type(block).__name__ == "list":
                        walk(block)

            walk(stmts)
            redefined.extend(n.screen.name for n in found)
            # The file's `style` statements are applied again, so a style edited there shows
            # without loading the game again. (A property removed stays until Refresh does.)
            if styles:
                for n in styles:
                    n.apply()
                renpy.style.rebuild()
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

        def located(expr, default_line):
            return [str(expr), getattr(expr, "linenumber", None) or default_line]

        def keywords_of(node, line):
            return [[k, ] + located(v, line) for k, v in getattr(node, "keyword", None) or []]

        def tree_of(n, stack):
            """A screen statement and what it contains: kind, label, file, line, properties, children.
            An `if` gives its branches (`if`, `elif`, `else`), a list; `python` and `pass` nothing."""
            sl = renpy.sl2.slast
            loc = getattr(n, "location", None) or (None, None)
            f, line = loc[0], loc[1]
            node = {"kind": type(n).__name__, "label": type(n).__name__, "file": f, "line": line, "props": [], "children": []}
            name = type(n).__name__

            def children(nodes, st):
                rv = []
                for x in nodes or ():
                    c = tree_of(x, st)
                    if isinstance(c, dict):
                        rv.append(c)
                    elif c:
                        rv.extend(c)  # an if's branches, side by side
                return rv

            if name == "SLScreen":
                node.update(kind="screen", label="screen " + n.name + (str(n.parameters) if n.parameters is not None else ""),
                            props=keywords_of(n, line), children=children(n.children, stack))
            elif name == "SLDisplayable":
                node.update(kind=n.name, label=" ".join([n.name] + [str(p) for p in n.positional]),
                            props=keywords_of(n, line), children=children(n.children, stack))
            elif name in ("SLIf", "SLShowIf"):
                word = "if" if name == "SLIf" else "showif"
                branches = []
                for index, (condition, block) in enumerate(n.entries):
                    bl = getattr(block, "location", (f, line))
                    label = ("%s %s" % (word, condition)) if index == 0 else ("else" if condition is None else "elif %s" % condition)
                    branches.append({"kind": label.split(" ")[0], "label": label, "file": bl[0], "line": line if index == 0 else bl[1],
                                     "props": keywords_of(block, bl[1]), "children": children(block.children, stack)})
                return branches
            elif name == "SLFor":
                node.update(kind="for", label="for %s in %s" % (n.variable, n.expression), props=keywords_of(n, line),
                            children=children(n.children, stack))
            elif name == "SLUse":
                target = n.target
                node.update(kind="use", label="use %s%s" % (target, str(n.args) if n.args is not None else ""))
                used = []
                if isinstance(target, str) and target not in stack:
                    screen = renpy.display.screen.get_screen_variant(target)
                    ast = getattr(screen, "ast", None)
                    if ast is not None:
                        used = children(ast.children, stack + [target])
                if n.block is not None:
                    used += children(n.block.children, stack)
                node["children"] = used
            elif name == "SLCustomUse":
                node.update(kind=n.target, label=" ".join([n.target] + [str(p) for p in n.positional]))
                if n.block is not None:
                    node.update(props=keywords_of(n.block, line), children=children(n.block.children, stack))
            elif name == "SLPython":
                return None
            elif name == "SLDefault":
                node.update(kind="default", label="default %s = %s" % (n.variable, n.expression))
            elif name == "SLTransclude":
                node.update(kind="transclude", label="transclude")
            elif name == "SLPass":
                return None
            return node

        def properties(statement):
            """The keyword properties a screen statement accepts, without the state-prefixed copies."""
            parser = renpy.sl2.slparser.statements.get(statement)
            if parser is None:
                return {"properties": []}
            prefixes = ("hover_", "idle_", "selected_", "insensitive_", "activate_", "selected_hover_", "selected_idle_",
                        "selected_insensitive_", "selected_activate_")
            names = sorted(k for k in parser.keyword if not k.startswith(prefixes))
            return {"properties": names}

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

        def set_language(language):
            language = language or None
            if language != renpy.game.preferences.language:
                renpy.game.preferences.language = language
                # Translations, the language's styles and its fonts; the game's own styles again.
                renpy.translation.change_language(language, force=True)
                renpy.display.screen.prepare_screens()

        def render(req):
            if "language" in req:
                set_language(req["language"])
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
            tree = tree_of(screen.ast, [name]) if getattr(screen, "ast", None) is not None else None
            return {
                "tree": tree,
                "width": width, "height": height, "samples": ", ".join(samples), "redefined": redefined,
                "pixels": list(surf.get_size()), "pitch": surf.get_pitch(),
                "bytes": surf.get_bytesize(), "masks": list(surf.get_masks()), "boxes": boxes_of(r),
                "ms": [int(1000 * (t1 - t0)), int(1000 * (t2 - t1)), int(1000 * (t3 - t2))],
            }

        def resolve(value, size):
            """A position as Ren'Py has it (int pixels, float fraction, absolute, position) in pixels."""
            if value is None:
                return 0.0
            if hasattr(value, "absolute") and hasattr(value, "relative"):
                return float(value.absolute) + float(value.relative) * size
            if type(value).__name__ == "absolute" or isinstance(value, int):
                return float(value)
            return float(value) * size

        def scene(req):
            # The screens rendered later are the main menu's as before: put back what this changes.
            saved = (renpy.game.contexts, renpy.store.main_menu)
            try:
                return scene_in_context(req)
            finally:
                renpy.game.contexts, renpy.store.main_menu = saved

        def scene_in_context(req):
            if "language" in req:
                set_language(req["language"])
            failed = in_init_phase(run_definitions, req.get("definitions", ()))
            if failed:
                return failed
            renpy.game.contexts = [renpy.execution.Context(True)]
            context = renpy.game.context()
            # As the game's start does (`_start_store`): not in a menu.
            context.info._menu = False
            context.info._main_menu = False
            renpy.store.main_menu = False
            layers = renpy.config.layers

            def shown():
                rv = {}
                for layer in layers:
                    for e in context.scene_lists.layers.get(layer, []):
                        if e.tag is not None:
                            rv[(layer, e.tag)] = id(e.displayable)
                return rv

            owners = {}
            blocks = set()
            for index, st in enumerate(req["statements"]):
                del renpy.parser.parse_errors[:]
                nodes = renpy.parser.parse(st["file"], st["text"], linenumber=st["line"])
                if renpy.parser.parse_errors:
                    message = renpy.parser.parse_errors[0].strip()
                    del renpy.parser.parse_errors[:]
                    return {"error": message, "file": st["file"], "line": st["line"]}
                renpy.atl.compile_all()
                before = shown()
                try:
                    for n in nodes or ():
                        if type(n).__module__ == "renpy.ast" and type(n).__name__ in ("Show", "Scene", "Hide", "ShowLayer", "Camera"):
                            n.execute()
                            if type(n).__name__ in ("Show", "Scene") and getattr(n, "atl", None) is not None:
                                blocks.add(index)
                except Exception as e:
                    return {"error": "%s: %s" % (type(e).__name__, e), "file": st["file"], "line": st["line"]}
                after = shown()
                for key in list(owners):
                    if key not in after:
                        del owners[key]
                for key, ident in after.items():
                    if before.get(key) != ident:
                        owners[key] = index

            width, height = renpy.config.screen_width, renpy.config.screen_height
            root = renpy.game.interface.compute_scene(context.scene_lists)[None]
            r = renpy.display.render.render(root, width, height, 0, 0)
            surf = renpy.display.draw.screenshot(r)
            out = req["out"]
            tmp = out + ".tmp"
            with open(tmp, "wb") as f:
                f.write(bytes(surf.get_buffer()))
            os.replace(tmp, out)

            # Where each shown displayable was drawn: the first render made of it, with the matrices
            # to the screen from its parent's pixels (where it is placed) and from its own.
            Matrix = renpy.display.matrix.Matrix
            drawn = {}

            # A child is drawn at its offset in its parent, and the parent's `reverse` turns, zooms
            # or moves the child's own pixels: parent * offset * reverse.
            def walk(rr, parent, here):
                for d in getattr(rr, "render_of", None) or ():
                    drawn.setdefault(id(d), (parent, here, rr.width, rr.height))
                for child, ccx, ccy, _focus, _main in rr.children:
                    if isinstance(child, renpy.display.render.Render):
                        m = here * Matrix.offset(ccx, ccy, 0)
                        if rr.reverse is not None:
                            m = m * rr.reverse
                        walk(child, here, m)

            identity = Matrix.offset(0, 0, 0)
            walk(r, identity, identity)

            def affine(m):
                ox, oy = m.transform(0, 0)
                ax, ay = m.transform(1, 0)
                bx, by = m.transform(0, 1)
                return [ax - ox, bx - ox, ay - oy, by - oy, ox, oy]
            sprites = []
            for layer in layers:
                for e in context.scene_lists.layers.get(layer, []):
                    index = owners.get((layer, e.tag))
                    where = drawn.get(id(e.displayable))
                    if index is None or where is None:
                        continue
                    parent, here, w, h = where
                    corners = [here.transform(px, py) for px, py in ((0, 0), (w, 0), (0, h), (w, h))]
                    xs = [c[0] for c in corners]
                    ys = [c[1] for c in corners]
                    placement = e.displayable.get_placement()
                    d = e.displayable
                    own = index in blocks and isinstance(d, renpy.display.transform.Transform)
                    sprites.append({
                        "statement": index, "layer": layer, "tag": e.tag, "name": " ".join(e.name or ()),
                        "x": min(xs), "y": min(ys), "w": max(xs) - min(xs), "h": max(ys) - min(ys),
                        "posx": resolve(placement[0], width), "posy": resolve(placement[1], height),
                        "matrix": affine(parent),
                        "zoom": float(d.zoom if own and d.zoom is not None else 1.0),
                        "rotate": float(d.rotate if own and d.rotate is not None else 0.0),
                    })
            return {
                "width": width, "height": height, "sprites": sprites,
                "pixels": list(surf.get_size()), "pitch": surf.get_pitch(),
                "bytes": surf.get_bytesize(), "masks": list(surf.get_masks()),
            }

        ATL_BASE = 100000.0
        atl_session = {"key": None, "root": None, "next": None}

        def atl_build(req):
            # Images and transforms are defined as at load time: in the init phase.
            context = renpy.game.context()
            init_phase = context.init_phase
            context.init_phase = True
            try:
                return atl_define(req) or atl_scene(req)
            finally:
                context.init_phase = init_phase

        def in_init_phase(fn, *args):
            # Images and transforms are defined as at load time: in the init phase.
            context = renpy.game.context()
            init_phase = context.init_phase
            context.init_phase = True
            try:
                return fn(*args)
            finally:
                context.init_phase = init_phase

        def atl_define(req):
            renpy.exports.image("ide_atl_sample", renpy.store.Placeholder(base="girl", text="sample"))
            renpy.exports.image("ide_atl_background", renpy.display.imagelike.Solid("#9aa7b4"))
            return run_definitions(req.get("definitions", ()))

        def run_definitions(definitions):
            """Runs the `transform`, `image` and `layeredimage` statements, as the script has them."""
            for st in definitions:
                del renpy.parser.parse_errors[:]
                nodes = renpy.parser.parse(st["file"], st["text"], linenumber=st["line"])
                if renpy.parser.parse_errors:
                    message = renpy.parser.parse_errors[0].strip()
                    del renpy.parser.parse_errors[:]
                    return {"error": message, "file": st["file"], "line": st["line"]}
                renpy.atl.compile_all()
                # (`transform` and `image` come wrapped in an `init` node.)
                def definitions(nodes):
                    for n in nodes or ():
                        if type(n).__module__ != "renpy.ast":
                            continue
                        if type(n).__name__ == "Init":
                            for d in definitions(n.block):
                                yield d
                        elif type(n).__name__ in ("Transform", "Image"):
                            yield n
                        elif type(n).__name__ == "UserStatement" and n.get_name() == "layeredimage":
                            yield n
                try:
                    for n in definitions(nodes):
                        n.execute()
                except Exception as e:
                    return {"error": "%s: %s" % (type(e).__name__, e), "file": st["file"], "line": st["line"]}
            return None

        def atl_scene(req):
            saved = (renpy.game.contexts, renpy.store.main_menu)
            try:
                renpy.game.contexts = [renpy.execution.Context(True)]
                context = renpy.game.context()
                context.info._menu = False
                context.info._main_menu = False
                renpy.store.main_menu = False
                transition = req.get("transition")
                old_count = int(req.get("old", 0))
                old_root = None
                for index, st in enumerate(req["statements"]):
                    if transition and index == old_count:
                        old_root = renpy.game.interface.compute_scene(context.scene_lists)[None]
                    del renpy.parser.parse_errors[:]
                    nodes = renpy.parser.parse(st["file"], st["text"], linenumber=st["line"])
                    if renpy.parser.parse_errors:
                        message = renpy.parser.parse_errors[0].strip()
                        del renpy.parser.parse_errors[:]
                        return {"error": message, "file": st["file"], "line": st["line"]}
                    renpy.atl.compile_all()
                    try:
                        for n in nodes or ():
                            if type(n).__module__ == "renpy.ast" and type(n).__name__ in ("Show", "Scene", "Hide", "ShowLayer", "Camera"):
                                n.execute()
                    except Exception as e:
                        return {"error": "%s: %s" % (type(e).__name__, e), "file": st["file"], "line": st["line"]}
                new_root = renpy.game.interface.compute_scene(context.scene_lists)[None]
                if not transition:
                    return new_root
                if old_root is None:
                    old_root = new_root
                # As the `with` statement does: the transition from the old scene to the new.
                last = req["statements"][-1]
                try:
                    trans = renpy.python.py_eval(transition)
                    if isinstance(trans, dict):
                        trans = trans.get("master") or next(iter(trans.values()))
                    return trans(old_widget=old_root, new_widget=new_root)
                except Exception as e:
                    return {"error": "%s: %s" % (type(e).__name__, e), "file": last["file"], "line": last["line"]}
            finally:
                renpy.game.contexts, renpy.store.main_menu = saved

        def atl(req):
            if "language" in req:
                set_language(req["language"])
            start = float(req.get("start", 0.0))
            fps = float(req.get("fps", 20.0))
            count = int(req.get("count", 1))
            if atl_session["key"] != req.get("key") or atl_session["next"] is None or abs(atl_session["next"] - start) > 1e-6:
                atl_session["key"] = None
                root = atl_build(req)
                if isinstance(root, dict):
                    return root
                atl_session.update(key=req.get("key"), root=root, next=start)
            root = atl_session["root"]
            width, height = renpy.config.screen_width, renpy.config.screen_height
            ow = max(16, min(width, int(req.get("width", 640))))
            oh = max(9, int(round(height * ow / float(width))))
            interface = renpy.game.interface
            saved_times = (interface.interact_time, interface.frame_time)
            render_module = renpy.display.render
            real_redraw = render_module.redraw
            requested = []

            def redraw(d, when):
                requested.append(when)

            out = req["out"]
            tmp = out + ".tmp"
            frames = 0
            done = False
            end = None
            pitch, masks, size = 0, [], 0
            render_module.redraw = redraw
            try:
                interface.interact_time = ATL_BASE
                with open(tmp, "wb") as f:
                    for i in range(count):
                        t = start + i / fps
                        del requested[:]
                        interface.frame_time = ATL_BASE + t
                        r = renpy.display.render.render(root, width, height, t, t)
                        surf = renpy.display.draw.screenshot(r)
                        small = renpy.display.scale.smoothscale(surf, (ow, oh))
                        data = bytes(small.get_buffer())
                        size = len(data)
                        f.write(data)
                        pitch, masks = small.get_pitch(), list(small.get_masks())
                        frames += 1
                        if not requested:
                            done = True
                            end = t
                            break
                os.replace(tmp, out)
            except Exception as e:
                atl_session["key"] = None
                return {"error": "%s: %s" % (type(e).__name__, e)}
            finally:
                render_module.redraw = real_redraw
                interface.interact_time, interface.frame_time = saved_times
            atl_session["next"] = start + frames / fps
            if done:
                atl_session["key"] = None
                renpy.display.render.free_memory()
            return {"frames": frames, "width": ow, "height": oh, "pitch": pitch, "size": size, "masks": masks, "done": done, "end": end}

        sock = socket.create_connection(("127.0.0.1", int(os.environ["RENPY_IDE_PREVIEW_PORT"])))
        reader = sock.makefile("r", encoding="utf-8")
        writer = sock.makefile("w", encoding="utf-8")

        def reply(obj):
            writer.write(json.dumps(obj) + "\n")
            writer.flush()

        reply({
            "ready": True, "version": renpy.version_only,
            "variants": [v for v in renpy.config.variants if v],
            "languages": sorted(l for l in renpy.known_languages() if l),
        })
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
                elif op == "scene":
                    result = scene(req)
                elif op == "atl":
                    result = atl(req)
                elif op == "properties":
                    result = properties(req.get("statement", ""))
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
