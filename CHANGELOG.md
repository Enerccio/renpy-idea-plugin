# Changelog

All notable changes to the Ren'Py Support plugin. Every feature that mirrors a Ren'Py behaviour is
tested against Ren'Py 8.6.2 itself (see `docs/DESIGN.md`).

## 0.13.0

- Screen designer, first part: a script that defines screens has a Design view (beside or instead
  of the editor) showing the screen at the caret exactly as the project's Ren'Py renders it, with
  the game's styles, images and `gui` settings. Clicking a widget goes to the line that made it;
  the widgets of the caret's line are highlighted; edits show without saving. Screens that take
  parameters get sample values (editable). Ren'Py runs in the background, with no window.
- Screen designer, second part: the screen's statements as a tree (with `use`d screens inside)
  and the selected statement's properties in a table, synced with the caret and the preview.
  Changing, adding (from the properties Ren'Py accepts for that statement) and removing a property
  edits that line of the script, one undo step each. Saving the screen's file, styles included,
  no longer reloads the game.
- Screen designer, third part: a palette of widgets (text, buttons, images, bars, boxes, frames,
  viewports…) to drag into the preview or double-click into the selected statement. A drop
  between two buttons of a vbox writes the new statement between theirs; in a free container it
  goes at the drop point. Drag the selected widget to move it: its own position (pos, align,
  offset) changes when it is a plain number, else an offset is added. Drag its corner handle to
  resize it. Each change is one undo step.
- Screen designer, fourth part: Device and Language pickers. The preview renders as on an Android
  or iOS phone or tablet or a television (Ren'Py's screen variants, `variant "touch"` screens and
  the GUI's small-screen settings) and in any of the game's translations. If the caret's screen is
  defined for another variant, the status line says which device shows it.
- Scene designer: a script with `scene` and `show` statements has a Scene view showing the scene
  at the caret as the project's Ren'Py draws it: the background and the characters shown, with
  their positions and transforms, as the statements on the way to the caret leave them (choices
  and branches the caret is not in are left out). Click an image to go to the statement that
  showed it; drag it to move it, which writes its position into the statement's ATL block.
- ATL preview: a "Ren'Py ATL" tool window plays the animation at the caret, as the project's
  Ren'Py draws it: a `transform` (on a silhouette, or on an image picked by name), an `image`
  with an ATL block, or the scene at a line of a label with its `show` blocks and `at`
  transforms. It plays for as long as the animation moves (up to 8 seconds), with a timeline to
  scrub and Loop. Edits show without saving; clicking the picture goes to the animation's line.
- The ATL window plays transitions: on a `with` statement (or a `with` clause) it plays the
  transition from the scene the game last showed to the new one, as Ren'Py does. Its ◀ and ▶
  buttons step through a label's `scene`, `show`, `hide` and `with` statements.
- Imagemap editor: in the screen designer, drag in a selected `imagemap` to draw a hotspot;
  drag a selected `hotspot` (or `hotbar`) to move it, its corner to resize it.
- Breakpoints in ATL: a breakpoint on an ATL line (`linear`, `function`, `pause`, `repeat`…)
  stops the game when that statement starts, with the transform's properties in view.
- Scene view: the image of the caret's statement has handles. Drag its corner to zoom it, or the
  handle above it to turn it; the statement's ATL block gets `zoom` or `rotate`. Dragging to move
  now keeps the anchor an `xalign`/`align` gave, and replaces the position the block opens with
  instead of adding a second one.
- Scene view and ATL window: `camera` statements (and `show layer`) apply, the ones before the
  last `scene` too, since a scene keeps the camera. Images are outlined, clicked and dragged where
  the camera draws them. The file's `image`, `layeredimage` and `transform` statements run as the
  editor has them, so a layered image edited and not saved shows as edited. In the ATL window, the
  caret in a `layeredimage` shows that image, with the attribute the caret is on.
- The assets view plays music and sound effects: double-click or Space plays a sound, Space
  pauses, with Stop, the position and length, and a slider to seek. It plays through the SDK's
  Ren'Py, so every format the game uses (Opus, Ogg, MP3, FLAC, WAV) sounds as in the game.
- Ren'Py Outline tool window: the game's init code in the order Ren'Py runs it (by priority,
  then script and line, with `init offset`; optionally Ren'Py's own scripts too), and every label,
  script by script in load order. Checked against the running Ren'Py's own list.
- Documentation on hover, from the manual of the project's Ren'Py SDK: statements, screen language,
  ATL, style and transform properties, `config.*`/`gui.*` variables and the `renpy.*` API in Python.
  The game's own labels, screens, images and `define`s show their line and the `##` comment above.
- In the Project view a compiled `.rpyc` folds under its `.rpy`, as one node.
- Python in Ren'Py files: `renpy.` is Ren'Py's API (`renpy.exports`, as at runtime), so calls like
  `renpy.block_rollback()`, `renpy.rollback()` and `renpy.pause()` no longer read as "not callable"
  or unresolved, while `renpy.config` and the other modules still work. A variable set with
  `$ name = ...` in a label is a store variable every file's Python sees, and store variables from
  other files keep their type (`game.runner`, `e.predict`). Python blocks have no tinted background.
- The screen designer's preview no longer saves the game's data: picking a language in the
  designer made that the game's own language the next time it ran.
- On Linux the screen preview no longer opens a game window on the desktop: it renders offscreen,
  needs no display, and falls back to a window only where that cannot start.
- The screen preview runs the game's `default` statements, so screens that use defaulted variables
  (like the quick menu) render.

## 0.12.0

- Scripts a game has only compiled (`.rpyc`, `.rpymc`, also inside `.rpa` archives) are
  decompiled with the project SDK and shown read-only, every statement on its original line:
  their labels, screens and images resolve, and the debugger steps through them and stops at
  breakpoints in them. Opening a `.rpyc` opens its decompiled script.
- The debugger steps into the Python standard library. Ren'Py ships it compiled only; on the first
  debug session the plugin offers to download CPython's sources of the SDK's exact Python version
  from python.org (also in Settings | Ren'Py), and keeps each module only if it compiles, with the
  SDK's interpreter, to the module the SDK runs, line for line (448 of 450 for Ren'Py 8.6.2; the
  two Ren'Py changed are left out). Breakpoints can be set in them too.
- UI tests on macOS run the IDE and the games as background apps, so they do not take the focus.
- After a crash, `traceback.txt` / `errors.txt` is printed into the run console (with links), as
  soon as Ren'Py writes it, instead of opening in the editor.
- The tests run on Windows too.

## 0.11.0

- Translation identifiers for monologue (triple-quoted) dialogue: one per paragraph, in every
  `rpy monologue` mode, as Ren'Py's `translate` writes them.
- Image names in `renpy.show("x")`, `renpy.hide("x")`, `renpy.showing("x")` and similar calls:
  navigation, completion, find usages, and a weak warning for `renpy.show` of an image that does not exist.
- Ren'Py's lint no longer repeats an undefined image or name the plugin already marks on that line.
- Spell checking only of what the player reads: dialogue, menu choices and captions, and comments.
- Backspace in a line's indentation goes back to the enclosing block's indentation.
- Code | Normalize Ren'Py Indentation: four spaces a block, without changing how Ren'Py reads the script.
- "Ren'Py Assets" tool window: the game's images with thumbnails, and its sounds with the `audio.`
  names Ren'Py gives them; navigation and copying of `show` and `play` statements.
- No internal PyCharm API: the project setup waits for the project to be configured with the
  public `Observation.awaitConfiguration`. Tested on Linux arm64 as well as macOS.

## 0.10.0

- String translations: menu choices and `_()` strings linked to their `translate <language> strings:`
  blocks both ways; strings a language is missing and translations no script uses are reported.

## 0.9.0

- Inspections that follow Ren'Py's own rules: unreachable statements, malformed or unclosed text
  tags, `define`d names changed while the game runs, tabs, indentation at the start of a file.
- Ren'Py's lint runs in the background after saving; its messages show in the editor.
- Screen names in `Show("x")`, `renpy.show_screen("x")` and similar calls.
- Debugger: the game's variables and persistent data as Ren'Py's own viewers list them.
- Label names in `Jump("x")`, `renpy.jump("x")` and similar calls.

## 0.8.0

- Dialogue statistics by speaker, label, file and translation, counted as Ren'Py's lint counts them.

## 0.7.0

- Story graph: a "Ren'Py Story" tool window of labels and how jumps, calls, menu choices,
  fall-throughs and screen actions connect them.

## 0.6.0

- Translations: dialogue and its `translate` blocks linked both ways, with Ren'Py's identifiers;
  untranslated dialogue and unused translations reported; generation with the SDK's `translate`.

## 0.5.0

- Completion for statements, screen language, ATL, styles, image attributes, text tags and
  `[variables]`, with the vocabulary read from the project's own Ren'Py SDK.

## 0.4.0

- New Project wizard using the SDK's own game template; Ren'Py Debug Server for games started
  elsewhere; Distribute run configuration.

## 0.3.0

- Python code insight in `python:` blocks, `$` lines and `define`/`default` values; debugging with
  Python and Ren'Py statement breakpoints.

## 0.2.0

- Parser, indices, go to declaration, find usages, rename, structure view, folding and the first inspections.

## 0.1.0

- Ren'Py SDK management, the SDK's Python as interpreter, Run/Lint/Compile/Warp Here run
  configurations, clickable tracebacks, highlighting of `.rpy` and `.rpym` files.
