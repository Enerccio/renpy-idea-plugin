# Ren'Py support for JetBrains IDEs — design

Status: draft 4 · 2026-12-10, checked against Ren'Py 8.6.2

## 1. Goal

A plugin for PyCharm (and IntelliJ IDEA with the Python plugin) that makes writing a Ren'Py visual novel feel like writing code in a first-class language. The pieces:

- **The SDK handled like Tomcat.** Pick a Ren'Py version, the IDE downloads it (or you point it at one already on disk), and everything else is configured from it: the interpreter, library roots, and run configurations.
- **Run, warp, lint and debug from the IDE.** The game starts from the SDK's `renpy.sh` / `renpy.exe`, without the launcher GUI. Debug follows rpydb's model: a drop-in `python early` hook connects the game to PyCharm's own debugger, including breakpoints in `.rpy` files.
- **A real language**: highlighting, navigation between labels, screens, images and characters, Python that resolves against the SDK, and inspections that catch what `lint` catches, before you run.

Platform: PyCharm-based, so the dependency on `com.intellij.modules.python` is **required**. Target Ren'Py 8.x (newest stable is 8.6.2). Ren'Py 7 is best effort: syntax only.

## 2. What the plugin has to understand

A `.rpy` file is four languages layered on one indentation-based block structure:

| Layer | Examples | Approach |
|---|---|---|
| **Script statements** | `label`, `jump`, `call`, `menu`, `scene`, `show`, `hide`, `with`, `say`, `define`, `default`, `image`, `init`, `translate`, `return`, `pause`, `play`/`stop`/`queue`, `nvl`, `window` | Our own lexer and parser |
| **ATL** | `transform t:` blocks, `show x:` blocks, `linear 1.0 xalign 0.5`, `repeat`, `parallel`, `block`, `choice`, `on` | Our own parser |
| **Screen language** | `screen s():`, `vbox`, `text`, `textbutton ... action ...`, `use`, `for`, `if`, `has` | Our own parser; property values are Python expressions |
| **Python** | `$ x = 1`, `python:` / `init python:` blocks, conditions, `define` right-hand sides, screen property values, `*_ren.py` files | Injected PyCharm Python PSI |

Dialogue strings contain a fifth mini-language: text tags (`{b}`, `{color=#f00}`, `{w=0.5}`) and interpolation (`[player_name]`, `[x!t]`). A sub-lexer over string tokens handles it.

File types:
- `.rpy`, `.rpym` → Ren'Py script
- `*_ren.py` → Python, with its `"""renpy ... """` blocks injected as Ren'Py script
- `.rpyc`, `.rpymc`, `.rpyb` → binary, excluded from indexing

## 3. Module layout

```
renpy-intellij/
  build.gradle.kts           IntelliJ Platform Gradle Plugin 2.x, Kotlin, targets PyCharm (Community)
  src/main/kotlin/…/renpy/
    lang/        Language, FileType, icons
    lexer/       JFlex lexer + indent/dedent layer + text-tag sub-lexer
    parser/      hand-written PsiBuilder parser (script, ATL, screen)
    psi/         PSI and stub element types
    index/       stub indices: labels, screens, images, characters, transforms, styles, store vars
    resolve/     references for jump/call/show/use/at/with/style/say-who
    python/      Python injection, store-name resolve, type provider
    sdk/         Ren'Py SDK model, registry, downloader, detection, Python SDK bridge
    project/     project detection, new-project wizard, module setup
    run/         run configurations (Run, Warp, Lint, Distribute), console filters
    debug/       .rpy breakpoint types, remote pydevd session, hook file management
    completion/  contributors per context
    inspection/  inspections and quick fixes
    editor/      highlighting, folding, structure view, commenter, Enter/Backspace handlers, spell checking
    tools/       story-flow tool window, dialogue statistics
  src/main/python/
    renpy_ide_debug.py       loaded by the game's debug hook: pydevd connect + statement breakpoints (section 6)
```

## 4. Language

### 4.1 Lexer

- JFlex lexer wrapped in a layer that emits `INDENT` / `DEDENT` / `NEWLINE` and suppresses them inside brackets and line continuations, like PyCharm's `PythonIndentingLexer`.
- Keywords are lexed as identifiers and remapped by the parser. Ren'Py keywords are contextual, and creator-defined statements (`renpy.register_statement`) add new ones.
- Strings keep their delimiters, so the text-tag sub-lexer and the Python injector can find content ranges.
- Python regions (`$ …` to end of line, `python:` block bodies) are one opaque `PYTHON_CODE` token, which becomes a clean injection host.

### 4.2 Parser

The parser is hand-written on `PsiBuilder`, not Grammar-Kit:
- Which statement a line is depends on its first word and on the block it is in (script, ATL, screen, menu, translate).
- Error recovery is per line: one broken line must not poison the rest of the file.
- Unknown statements (creator-defined) become a generic `UserStatement` with an optional block, not an error.

The PSI is block-structured: `RenpyFile` → statements → `Block` → statements. Every statement implements `RenpyStatement`, so structure view, folding and the unreachable-code check stay generic.

### 4.3 Stubs and indices

| Index | Source | Notes |
|---|---|---|
| `RenpyLabelIndex` | `label x:` | local labels `.foo` are stored by their full name `parent.foo` |
| `RenpyScreenIndex` | `screen x(...)` | parameters kept for completion and use-site checks |
| `RenpyImageIndex` | `image a b c = …` | tag is the first word, attributes are the rest |
| `RenpyCharacterIndex` | `define e = Character(...)` | detected by callee: `Character`, `DynamicCharacter`, `NVLCharacter`, or a call on an existing character |
| `RenpyTransformIndex` | `transform x:`, `define x = Transform(...)` | |
| `RenpyStyleIndex` | `style x:`, `style x is y` | |
| `RenpyStoreVarIndex` | `define`, `default`, top-level names in `init python` | namespaced: `define audio.x`, `init python in mystore` |

Auto images come from the files under `game/images/**`, using Ren'Py's own naming rule (8.6 `_scan_images_directory` in `renpy/common/00images.rpy`): the file's base name, lowercased, extension dropped and any `@` oversampling suffix removed; folders are ignored and `_` stays as it is. Extensions: jpg, jpeg, png, webp, avif, svg. So `show eileen happy` resolves to `images/eileen happy.png` (or `images/chars/Eileen Happy@2.png`).

The SDK's `renpy/common/*.rpy` files are indexed as library sources, so builtins such as `dissolve`, `narrator`, the default screens and the default styles resolve the same way as the game's own declarations.

### 4.4 References

| Site | Resolves to |
|---|---|
| `jump x`, `call x`, `Jump("x")`, `Call("x")`, `renpy.jump("x")` | label |
| `jump expression …` | not resolved, no warning |
| `show/scene/hide tag attrs` | image declaration or image file; attributes resolve as a set |
| say who (`e "Hello"`) | character `define` |
| `use x`, `show/call/hide screen x`, `Show("x")`, `renpy.show_screen("x")` | screen |
| `at x`, transform names in ATL | transform |
| `with x` | transition (store var or SDK builtin) |
| `style x`, `style_prefix`, `style "x"` | style |
| `[name]` in dialogue | store variable |

Rename covers labels, screens, characters, transforms and styles, including the string forms in Python calls.

- **As built (labels, screens and images in strings).** The first argument of these calls is a reference (`RenpyNameCalls`):
  - labels: `Jump`, `Call`, `Start`, `Replay`, `renpy.jump`, `renpy.call`, `renpy.call_in_new_context`, `renpy.jump_out_of_context`, `renpy.call_replay`, `ui.jumps`/`ui.callsinnewcontext`/`ui.jumpsoutofcontext`; and, only asking about one, `renpy.has_label`, `renpy.seen_label`, `renpy.mark_label_seen`/`unseen`;
  - screens: `Show`, `ToggleScreen`, `ShowTransient`, `renpy.show_screen`, `renpy.call_screen`, `renpy.predict_screen`, `renpy.start_predict_screen`; and, taking a tag or only asking, `Hide`, `ShowMenu` (falls back to a label `<name>_screen`), `renpy.hide_screen`, `renpy.get_screen`, `renpy.has_screen`, `renpy.stop_predict_screen`, `renpy.get_displayable`, `renpy.set_focus`;
  - images: `renpy.show`; and, taking a tag (`renpy.hide`, `renpy.get_attributes`, `renpy.check_image_attributes`: any image of the tag) or only asking, `renpy.showing`, `renpy.has_image`, `renpy.seen_image`, `renpy.can_show`. An image string resolves as a `show` statement does: the image with exactly those attributes, else every image of the tag that has them all.

  In Ren'Py code (screen actions) the parser wraps the string as `LABEL_STRING`, `SCREEN_STRING` or `IMAGE_STRING` (`RenpyNameString`); in Python (injected into Ren'Py files, or a game's `.py` modules) a reference contributor adds the reference to the string literal. A references-search executor looks for the name in strings, so find usages and rename reach them. A name that does not exist is reported for the calls that need it ("Undefined label, screen or image in Jump(), Call(), Show() and the like"), never for those that take a tag or only ask; an image only with an SDK and as a weak warning, as for `show` (Ren'Py shows a placeholder, and images can be made in Python). Find usages of an image searches strings for its tag. Images are not renamed (as in `show`). Not yet: transforms in strings.

### 4.5 Python

- **Injection.** A `MultiHostInjector` injects Python into `PYTHON_CODE` hosts, expression hosts and relevant string arguments. All fragments in one file form one virtual Python document, so names flow from one `python:` block to the next.
- **Cross-file store.** Ren'Py's `store` is one namespace spread over all files. A custom resolve provider (`Pythonid.pyReferenceResolveProvider`) falls back to `RenpyStoreVarIndex` for names unresolved inside injected fragments, and a `PyTypeProvider` gives `define`/`default` names the type of their right-hand side. **This is the part with the most risk; prototype it early.** If the extension points are not enough, the fallback is to suppress "unresolved reference" in injected fragments and provide our own completion.
- **Interpreter.** The Python SDK of the project is the Python bundled inside the Ren'Py SDK (section 5.4). Stdlib, `renpy.*` and the exact language version then resolve with no extra setup. Compiled modules (`.so`) are covered by PyCharm's own skeletons, which the plugin makes work on that interpreter (section 9, "PyCharm skeletons"); separate `.pyi` stubs are not needed.
- **As built (v0.3).** One injection per file covers every `python:` block and `$` line (`RenpyPythonInjector`); each block's indentation is removed. `RenpyStoreResolveProvider` resolves names a fragment does not define to store declarations from any file (a Python name of another file resolves to its Python element) and then to `renpy/defaultstore.py`. Not yet: injection into `define`/`default` values and other expressions, and types for `define`/`default` names.
- **As built (v0.5).** A `define`/`default` value is a `PYTHON_CODE` host too, injected with its name as a prefix (`e = Character(...)`, `x += 1`), so the value is checked as Python and the name gets the value's type: a `define` or `default` of another file resolves to that assignment's target. The resolver also knows names that screen language binds (the screen's parameters, its `default`s and enclosing `for` variables), store namespaces (`gui`, `build`) and names Ren'Py assigns into the store at runtime (`renpy.store._test = ...` in the SDK's `renpy` package). Because a file's Python is one document over many hosts, the host of a name is found from its offset, not from `getInjectionHost`, which names only the first.

### 4.6 Editor, completion, inspections

- **Editor:** lexer highlighting plus an annotator for semantic colors. Folding of blocks and dialogue runs ("fold all dialogue" shows a skeleton of the story). Structure view. Enter / Backspace handlers that follow Ren'Py's indentation. Commenter, brace and quote matching, and spell checking limited to dialogue and menu choices. No full formatter in v1: a formatter for an indentation-sensitive language is high risk for little gain. "Normalize indentation" is an action instead.
- **Enter and Backspace as built.** Enter keeps the previous non-blank line's indentation and adds four spaces after a line ending in `:` (a `:` in a comment does not count). Backspace in a line's indentation (spaces only, before the caret) goes back to the indentation of the block holding the line: the nearest non-blank line above indented less than the caret.
- **Normalize indentation as built.** Code | Normalize Ren'Py Indentation (`RenpyIndentation`) re-indents a script to four spaces a block in one undoable step. Lines are read as `list_logical_lines` and `group_logical_lines` do: a block is a run of statements at one indentation, a dedent must return to an enclosing block's (otherwise, or with an indented first statement or a string or bracket never closed, the file is left alone and the caret goes to the line). Continuation lines inside brackets or after `\` move with their statement; lines that start inside a string are not touched; comment lines take the indentation of the statement after them when they are at its column, else of the block they are at; tabs count to stops of eight; whitespace-only lines become empty. Checked against Ren'Py: the tutorial and The Question, re-indented to three spaces a block, give the same `translate` output (every dialogue line and string) and the same lint report.
- **Spell checking as built.** `RenpySpellcheckingStrategy` gives words to the IDE's spell checker (Grazie in 2026.1) only from what the player reads: a say statement's text (not a speaker given as a string, nor strings in its arguments), menu choices and captions, plus comments. Text tags, `[interpolations]` and escapes are left out of the words (`{{` and `[[` are literal). Names, image and file names and screen code are not checked. Python lines follow PyCharm's own Python rules.
- **Completion by context:** labels after `jump`/`call`, image tags and then valid attributes after `show`/`scene`, transitions after `with`, transforms after `at`, screens after `use`, characters at statement start, displayables and properties inside `screen`, ATL properties, text tags after `{`, store names after `[`.
- **Completion as built (v0.5).** Declared names (labels, screens, images, ...) are completed by their references. Everything else comes from `RenpyCompletionContributor`, which works out the block's context the way the parser does (script, screen, ATL, style), and from a vocabulary listed from the project's SDK itself: `renpy_vocabulary.py` runs on the SDK's Python, imports Ren'Py and reads its registries (the statement trie and `register_statement` calls, screen language parsers and their properties, style prefixes, ATL properties, warpers and keywords, text tags). The result is cached per SDK version; a copy for 8.6.2 is bundled for when no SDK is set. Image attributes come from the images index and image files with the same tag, and from `layeredimage` attributes.
- **Inspections:**
  - undefined label, screen, transform or character → error, with "create" quick fixes
  - undefined image (no declaration and no file) → warning
  - duplicate label or screen → error
  - unused label → weak warning, off by default
  - unreachable statements after `jump`/`return` → warning
  - `define`d name reassigned at runtime → warning, quick fix: change to `default`
  - inconsistent indentation → error
  - malformed or unclosed text tags → warning
  - missing translations → weak warning
  - results of a background `lint` run → opt-in external annotator
- **Inspections as built (v0.9).** Each follows what Ren'Py itself does, and is tested against it:
  - *Unreachable statement* (`RenpyUnreachableStatementInspection`) mirrors lint's `check_unreachables` and the nodes' `get_reachable`: every label is reachable; `jump` and `return` end the flow; a `menu` always continues; an `if` stops it only with an `else` (or a `True` branch) whose branches all leave; `while True:` never continues; `return`, init-time statements (`define`, `default`, `image`, `screen`, `transform`, `style`, `init`, `python early`), translations and test cases are never reported. Statements a game registers itself can define their own reachability, so they are not judged. Only the outermost unreachable statement is marked (greyed), with a fix that removes it. Checked against `lint --all-problems` (lint lists only four lines a file without it) on crafted cases and on the tutorial.
  - *Text tags* (`RenpyTextTagInspection`) is `renpy.text.extras.check_text_tags` over `textsupport.tokenize`, word for word, on dialogue and menu choices: unknown tags, closing tags out of order, a `{` without `}`, an empty `{}`. Known tags are the SDK's `text_tags` plus the game's `config.custom_text_tags["x"] = …`; when a game fills those otherwise, unknown tags are not reported. Tags left open (lint only reports them with `--check-unclosed-tags`) are a weak warning. Checked against Ren'Py's own function on the SDK.
  - *Define changed at runtime* (`RenpyDefineChangedInspection`, on the injected Python) marks store assignments in `$` lines and `python:` blocks (also `python in x:`, `store.x = …`, `x += …`) to a name declared only with `define`; not `init python`, `python early`, `python hide`, screens or functions' locals. Fix: declare it with `default` (for plain `define x = …`).
  - *Indentation*: the parser already reports what Ren'Py's `group_logical_lines` rejects (a deeper line where no block may start, an unindent to no outer level); it now also reports indentation on a file's first line, and an annotator marks tab characters outside strings and comments, which Ren'Py refuses, with a fix that replaces them (four spaces a tab when the indentation is tabs only, tab stops of eight otherwise).
  - *Ren'Py lint in the editor* (`RenpyLintService`, `RenpyLintAnnotator`): after a game script is saved, added, removed or changed on disk (and when the project opens), the SDK's `lint` runs in the background, one run at a time; its per-line messages and parse errors show on their lines, prefixed "Ren'Py lint:", while the file has no unsaved changes. Messages the plugin's own checks already show are left out: text tags and missing labels always, and an undefined image, character, transform or transition (`'x' is not an image.`, `Could not evaluate 'x'…`) on a line where the undefined-reference inspection, when enabled, already marks that name. `errors.txt`, `traceback.txt` and `log.txt` that a run leaves are removed unless they were there. On by default; a setting turns it off.
  - PyCharm's "Redeclared … without usage" is suppressed for store-level names in Ren'Py's Python (`default money = 0` then `$ money = 5` is not a redeclaration); it still applies inside functions.

### 4.7 Translations (v0.6)

- **Identifiers.** Ren'Py finds a line's translation by an identifier such as `start_915cb944`: the md5 of the say statement's canonical code (`Say.get_code()`: speaker, attributes, the string after `Lexer.string()` and `encode_say_string`, `nointeract`, `id`, arguments, `with`), prefixed by the last label. `RenpyTranslationIds` mirrors `renpy.translation.Restructurer`: statement lists walked in order with nested blocks first, `voice` and `nvl clear` waiting for the next say, a menu's say line with a speaker parsed as `nointeract` (a narrator line is the menu's caption, a string), `menu name:` acting as a label, hidden and `_` labels keeping the current label, `_1` suffixes for repeats and explicit `id` clauses taken first. It is checked against Ren'Py itself: running the SDK's `translate` command on The Question produces exactly the computed identifiers, and all 894 identifiers of the sample games' current translation files (The Question in French, the tutorial in piglatin) are found.
- **Monologue strings.** A triple-quoted say string is split by `Lexer.triple_string` into paragraphs, each its own say statement with its own identifier: at blank lines by default, or as the last `rpy monologue double|single|none` before it in its block (or an enclosing one) says, with `{clear}` paragraphs becoming `nvl clear` statements and raw strings kept whole. `SayCode.parseAll` gives the paragraphs and their lines, so a say statement maps to a list of identifiers; it is reported untranslated until every paragraph is translated. Checked against Ren'Py with `src/test/resources/monologue/script.rpy`, which covers every mode, `{clear}`, escapes, a raw string, `id`, repeats, a menu and nested blocks: `translate` writes the same 22 identifiers at the same lines.
- **Index.** `RenpyTranslationIndex` (file-based, from text) maps identifiers to `translate <language> <id>:` blocks and lists languages. Dialogue gets a gutter icon to its translations, a translation block one back to its line.
- **Inspections.** Dialogue missing one of the project's languages (weak warning, only once translations exist; quick fix: generate). A translation whose identifier no dialogue has, which Ren'Py ignores (quick fix: remove it with its comment).
- **Generation.** Tools | Generate Ren'Py Translations runs `<sdk renpy> <game base> translate <language> [--empty] [--strings-only]`, as the launcher does, and refreshes `game/tl`.
- **Parsing.** A block of a statement the parser does not know (a creator-defined statement such as the tutorial's `example:`, registered with `block="script"`) is read as script, so its labels and dialogue count; `testcase`/`testsuite` blocks keep their own language.
- **String translations (v0.10).** `RenpyStrings` finds the strings `translate <language> strings:` blocks translate as Ren'Py's `scanstrings` does: menu choices and menu captions (Lexer strings, `%%` read as `%`), and the arguments of `_()`, `__()`, `___()` and `_p()` found by its `STRING_RE` in each file with comments left out, read as Python literals (`PyStringLiteral`; `_p` reflows paragraphs as `renpy.minstore._p`). `old` lines are read as Python literals too, as Ren'Py's `literal_eval` does. The file index `renpy.strings` keeps, by text, where each string is (the game and `renpy/common`), every string literal's meaning, and the `old` lines by language. Checked against Ren'Py: `translate` into a new language writes exactly the strings found here (The Question 427, the tutorial 559, with `renpy/common` minus what it ranks above priority 299), and `translate <language> --count` reports exactly as many missing as found here (The Question: French 85, Czech 52, Japanese 29).
  - Gutter icons link a string to its `old` lines and back.
  - "Menu choice or _() string not translated" (weak warning) on the game's own strings, with the generate fix.
  - "Translation of a string no script has" (weak warning, greyed) on `old` lines no script of the game or of the SDK has, read either as Ren'Py or as Python; any literal counts, as the text displayable translates every string it shows. The fix removes the `old`/`new` pair and the comment above it. The Question's translations carry 361 such strings, from older Ren'Py versions.
- Not yet: `translate python` and `translate style` blocks beyond parsing.

### 4.8 Story graph (v0.7)

- **Model** (`RenpyFlowGraph`, cached until PSI changes). Nodes: the game's labels (not `call x from y` or `menu name:` labels, which only mark a statement; not translation files or the SDK) with their dialogue lines and words, and screens that send the player to a label. Edges: `jump`, `call`, a menu choice's jump or call (with the choice's text), the end of a label running on into the next label (unless its block ends in `jump`/`return` or a menu or if/else whose every way does), and `Jump("x")`, `Call("x")`, `Start("x")`, `renpy.jump("x")`, ... in screens and Python. Edges inside `if`/`while` are marked conditional. A label nothing leads to is "not reached", unless Ren'Py enters it itself (`start`, `splashscreen`, `after_load`, ...) or its name appears in a string (`call expression` with a name from data), which is shown as "from Python".
- **Layout** (`RenpyFlowLayout`): back edges found by depth-first search from the entry labels, layers by longest path, sources one layer above their first target, order by barycenter sweeps; nodes with no edges in rows under the story.
- **Tool window** "Ren'Py Story": zoom (Ctrl+wheel, buttons, fit), tooltips with counts, double-click opens the label, the selected node's edges highlighted, menu choices' text above their target, rebuilt a moment after scripts change. "Show in Story Graph" in the editor's context menu selects the label at the caret. The graph can be copied as Graphviz DOT.
- **Inspection** "Label nothing leads to" (off by default).

### 4.9 Dialogue statistics (v0.8)

- **Counting** (`RenpyDialogueStats`) follows `renpy.lint.Count`: a block is a say statement (each paragraph of a monologue string), words are `len(what.split())` with Python's notion of whitespace (Unicode spaces included) on the text as Ren'Py reads it, text tags included, and characters are code points. A menu's line without a speaker is its caption, not dialogue. Say statements in `translate <language> <id>:` blocks count for that language. The story graph uses the same word count.
- **Checked against Ren'Py**: for The Question with its twelve translations, every total, every language and every speaker equals what `lint --by-character` reports.
- **Statistics tab** of the Ren'Py Story tool window (also Tools | Ren'Py Dialogue Statistics): totals, menus and a reading-time estimate (200 words a minute); sortable tables of speakers (with the Character's display name), labels, files and translations (lines translated, unused blocks); double-click navigates; Copy as CSV.

### 4.10 Assets (v0.11)

- **"Ren'Py Assets" tool window** (`RenpyAssets`, `RenpyAssetsToolWindow`), two tabs with a filter, refreshed when files change:
  - *Images*: every `image` statement of the game (with the file it names, when it names one, looked for under `game/` and then `game/images/` as Ren'Py does) and every automatic image of `game/images`, with a thumbnail fitted into 96×48 (formats `ImageIO` reads), its name and where it comes from. Double-click or Enter goes to the statement or opens the file; the toolbar copies `show <name>`.
  - *Audio*: every `.wav`, `.mp2`, `.mp3`, `.ogg`, `.opus` and `.flac` file of the game, with its path from `game/` and, for files under `game/audio`, the `audio.` name Ren'Py gives it (`_scan_audio_directory` in `renpy/common/00audio.rpy`: the base name lowercased, the first file in `renpy.list_files` order keeping a name). Double-click selects the file in the Project view; the toolbar copies `play music <name>` (the `audio.` name when it is an identifier, else the quoted path).
- **Checked against Ren'Py**: for a game with sounds in nested folders, upper-case extensions, a name used twice and a name with a space, the `audio.` names Ren'Py makes (written out by an `init 1999` block during lint) are the plugin's.

### 4.11 Decompiled scripts (v0.12)

A game, or a library used by one, can come with scripts only in compiled form: `.rpyc`/`.rpymc` with no `.rpy`, or inside `.rpa` archives. They are decompiled so that they can be read, navigated, indexed and stepped through, the way the platform shows decompiled `.class` files.

- **Decompiler** (`renpy/decompiler/renpy_decompile.py`), run with the project SDK's own Python and engine, so it reads the compiled format of exactly that Ren'Py version. It reads slot 1 of a `.rpyc`, which is the parser's own output (statement trees before Ren'Py's static transforms), and writes Ren'Py source:
  - Every statement goes on the line it had: nodes keep `linenumber`, screen and ATL statements keep their `location`, and Python keeps its lines (blank lines included) plus the margin Ren'Py removed (`PyCode.col_offset`). Statements that share a line (`show x with dissolve` is three nodes, `call a from b` three) are written as the one statement they came from. Comments and formatting inside a line are not kept.
  - Screen keywords and style properties go on the lines their values were on. Custom statements keep their raw lines (`UserStatement.line` and `.block`).
  - Not decompiled: `testcase`/`testsuite` (Ren'Py's test runner only), which are left as a comment.
- **Safety**: compiled scripts are pickles, and a game can come from anyone. The unpickler loads only Ren'Py's AST classes (`renpy.ast`, `atl`, `sl2.slast`, `parameter`, `lexer`, …) and a few builtins; displayable classes and screen functions they refer to by name, and classes of the game's store, become inert stand-ins; anything else, and any dotted name, is refused. An archive's index is unpickled as plain data only.
- **Archives**: RPA-3.0 and RPA-2.0, read as Ren'Py's loader reads them. A script on disk wins over the archive's, as in Ren'Py. When an archive has the source next to the compiled script, the source is shown as it is.
- **Where they go** (`RenpyDecompiledScripts`): `<system>/renpy-support/decompiled/<game>-<hash>/src/`, at the path Ren'Py gives the script (`game/script.rpy`), read-only, with a `manifest.json` that maps them. Unchanged compiled files are not decompiled again. They run in the background after the project is configured, when the SDK changes, and when a compiled script, an archive or a source file comes or goes in a `game/` folder (`RenpyDecompiledFilesListener`; recompiling a script that has its source changes nothing).
- **In the IDE**: the folders are a library ("Ren'Py decompiled scripts") in the index scope, so labels, screens and images declared only in compiled scripts resolve. A banner says a file is decompiled and read-only (`RenpyDecompiledNotificationProvider`). Opening a `.rpyc` opens its decompiled script (`RenpyCompiledEditorProvider`).
- **Debugger**: Ren'Py names a compiled script's statements, and pydevd its Python frames, by the file the script was compiled from (`game/script.rpy`, absolute against the game's base), or by the `.rpyc`'s own path when the file was moved (`Script.finish_load`). `RenpyPositionConverter` maps those names that do not exist on disk to the decompiled copy and back, so stepping, stack frames and both kinds of breakpoints work in it.
- **Checked against Ren'Py**: every compiled script of the 8.6.2 SDK (621: engine, launcher, tutorial, The Question and their translations) is decompiled and the text parsed again with Ren'Py's own parser; 609 give the same statement trees on the same lines. The rest are `testcase` files, Ren'Py 6 files under `renpy/common/_layout` and `_compat`, one screen statement a game registers at init, and one `use` whose arguments span lines (they come back on one line). The parser needs, for that check, the screen-language statements and stand-ins for creator-defined statements and ATL warpers, which a game registers while it starts.

### 4.12 Standard library sources (v0.12)

Ren'Py's Python has its standard library as `.pyc` only (`<sdk>/lib/python3.12/`), compiled with
relative names (`lib/python3.12/json/__init__.py`), so pydevd reports those frames as
`<game base>/lib/python3.12/…`, a file that does not exist.

- `RenpyStdlibSources` asks the SDK's interpreter its version (`3.12.8`) and, once the user
  agrees (a notification when a debug session starts, or Settings | Ren'Py | Download Python
  Standard Library Sources), downloads `https://www.python.org/ftp/python/<v>/Python-<v>.tgz`
  to `<system>/renpy-support/stdlib-sources/` (kept for every SDK with that Python).
- `renpy_stdlib_sources.py`, run with the SDK's Python (`-I -B`), reads from the tarball only the
  members named after one of the SDK's `.pyc` files, compiles each and keeps it only if the code
  is identical to the `.pyc` or has the same line table. Nothing from the tarball is executed or
  extracted under its own name. The result mirrors the SDK (`<mirror>/lib/python3.12/…`,
  read-only) with a `manifest.json`. For 8.6.2: 448 kept (409 identical bytecode), `ssl` and
  `sysconfig` left out (Ren'Py patched them), 350 without source (bundled third-party packages).
- `RenpyPositionConverter` maps a missing `<base>/lib/python3.X/…` (or `<sdk>/lib/…`) frame to
  the mirror and the mirror back, so stepping and breakpoints work there; an editor banner says
  where the file comes from.
- Tested: `RenpyStdlibSourcesTest` (a fake SDK library and tarball: kept, changed and missing
  modules, the mapping both ways; with `RENPY_CPYTHON_TGZ`, the real 8.6.2 library) and the UI
  test `tv_debuggerStepsIntoTheStandardLibrary` (Step Into `json.dumps` from a game script, a
  breakpoint in `json/encoder.py`).

### 4.13 Screen designer, phase 1: preview (v0.13)

A script that defines screens (`screen name` on some line) opens in a `TextEditorWithPreview`
(`RenpyScreenDesignerProvider`): the editor alone at first, "Design" or split from the editor's
toolbar. The Design view (`RenpyScreenDesigner`) shows the screen the caret is in, as the project's
Ren'Py renders it; the code stays the only source of truth.

- **Rendering** (`RenpyScreenPreview`, one process per game folder): the SDK's launcher runs the
  game with the command `ide_screen_preview`, which `zz_ide_screen_preview.rpy` adds (written to
  `<system>/renpy-support/designer/hook/`, on the search path through `RENPY_SEARCHPATH`). It loads
  the game as Ren'Py does; then, as the first interaction would, starts the display, applies the
  deferred `style` statements and the language (`change_language`), and prepares the screens.
  `SDL_MAC_BACKGROUND_APP=1` keeps it out of the way (no window in front, no focus);
  `--savedir` and `RENPY_LOG_BASE` keep its saves, persistent data and logs in the system folder.
  It answers JSON lines on a loopback socket: `screens` (name, file, line, parameters) and `render`.
- **Render**: a `ScreenDisplayable` of the screen with the arguments (Python keyword arguments;
  parameters left out get samples: `who`, `what`, `items` = `_ide_menu_items(...)`, `message`, …;
  `say` gets the default character's widget properties, as a character passes them), rendered
  with Ren'Py's renderer and returned as the surface's raw pixels (a full-screen PNG takes
  seconds to encode) plus every widget's box from the render tree with its `_location`, the
  `(file, line)` that SL2 puts on each displayable it creates.
- **Unsaved edits**: each render sends the editor's text; the hook parses it (`renpy.parser.parse`),
  defines its screens again, drops their entries in the SL2 analysis cache (keyed by name and
  location, so an edit below the `screen` line would otherwise reuse the old analysis), and
  analyzes and prepares only those. A render then takes 50–350 ms. Other changes on disk
  (scripts, images, fonts) start the process again on the next render (2–4 s).
- **View**: hover outlines the widget under the mouse (tooltip: statement and line); a click puts
  the caret on the widget's line (or opens another file's); the widgets of the caret's line are
  highlighted. The view follows the caret to another screen only when the caret's line is not
  drawn by the screen shown (a click on a `use`d screen's widget keeps the screen). Errors show
  below the image with a link to their line.
- **Gotchas found**: in the store `renpy` is the scripting API and `list` is Ren'Py's revertable
  list (compare node types by name); `renpy.pygame` has no `tostring` (use `get_buffer()`).
- Tested: `RenpyScreenPreviewTest` (The Question: screens and parameters, the Start button's line,
  samples for `say`, unsaved edits, parse and runtime errors, a restart after a file changes,
  which files get the designer) and the UI test `tu_screenDesignerShowsTheScreenAtTheCaret`.

### 4.14 Screen designer, phase 2: structure and properties (v0.13)

Below the preview, the Design view has the screen's statements as a tree and the selected
statement's properties as a table (`RenpyScreenStructure`).

- **Tree**: the hook's render reply carries `tree`, built from the screen's SL2 AST (the one just
  defined from the editor's text): each statement's kind (`textbutton`, `vbox`, …), label (with its
  positional arguments), file, line and keyword properties, each with the line its value is on
  (`PyExpr.linenumber`). An `if` gives its branches side by side; a `use` of an SL2 screen holds that
  screen's statements (guarded against loops); `python` and `pass` are left out.
- **Sync**: selecting a statement puts the caret on it; the caret selects the statement that starts
  on its line or has a property there (and the preview highlights that statement's widgets); a click
  in the preview moves the caret, so the tree follows. After a render the selection is cleared and
  found again by line, so a table never edits with stale lines.
- **Edits** (`RenpyScreenEdits`, one `WriteCommandAction` each, so one undo step): set replaces only
  the value, found as `name <old value>` in the code of the value's line (not inside a string or a
  comment, not as part of a longer name); add puts `name value` on a new line at the top of the
  statement's block (with the block's indentation) or at the end of the statement's line before a
  comment; remove deletes `name value`, or the line when nothing else is on it. Anything it cannot
  do safely (a value over several lines, text not where Ren'Py said) is refused with a message.
  The add list comes from Ren'Py's own parser (`slparser.statements[name].keyword`, without the
  `hover_`/`idle_`/… copies).
- **Saving**: a file open in a designer no longer restarts the preview when saved: its screens and
  now also its `style` statements are applied again from its text with every render (a property
  removed from a style stays until Refresh, which loads the game again).
- Tested: `RenpyScreenEditsTest`, the tree and property list in `RenpyScreenPreviewTest`, and the UI
  test `tub_screenDesignerTreeEditsProperties` (select in the tree, add, change, remove).

### 4.15 Screen designer, phase 3: palette, drag and resize (v0.13)

- **Palette** (`RenpyScreenPalette`): text, text button, image (a grey `Solid`), input, bar,
  space, frame, vbox, hbox, fixed, viewport, each a statement template. Dragging one onto the
  preview inserts it; double-clicking adds it to the selected statement when that holds others
  (vbox, hbox, fixed, frame, window, viewport, the screen, an if or for block), else right after it.
- **Where a drop goes** (`RenpyScreenLayout.drop`): into the innermost container drawn under the
  point. In a vbox or hbox it goes before the first child whose middle is past the point, so the
  order on screen is the order in the script. In another container it goes last, with
  `pos (x, y)` at the point. `if`/`for` children are found through the widgets they draw; an
  `elif`/`else` line is never a place to insert before. Grids and `side` are not drop targets,
  because their number of children is fixed.
- **Inserting** (`RenpyScreenEdits.insertChild`): the template, at the indentation of the
  container's block, before the given child or after the block's last line (blank lines and
  comments after it stay where they are). A container written without a block gets its `:` before
  any comment. `has vbox` takes the rest of its parent's block at its own indentation.
- **Moving** (`RenpyScreenLayout.move`): dragging a widget of the selected statement changes, for
  each axis, the first of `xpos`/`pos`, `xalign`/`align`, `xcenter`, `xoffset`/`offset` whose
  value is a plain number. An int moves by pixels; a float stays a fraction of the parent; an
  align moves by the room the widget has in its parent. Otherwise an `xoffset`/`yoffset` is added,
  which works whatever positions the widget (its style, an expression). Along the axis a vbox or
  hbox lays out, only an offset is changed or added.
- **Resizing**: a handle on the selected widget's bottom-right corner. It changes `xsize`,
  `xysize`, `width` (on `null`) or `xmaximum`, the first that is a plain number, else adds
  `xsize`/`ysize`; never below a pixel.
- Every change, even of several properties, is one command: one undo step. A change that cannot
  be made safely is refused with a message.
- Tested: `RenpyScreenLayoutTest` (move, resize, drop, insert) and the UI test
  `tuc_screenDesignerDragDropAndResize`, which drags with real mouse events on the canvas, drops
  between two buttons of a used screen, adds with double-click and resizes with the handle.

### 4.16 Screen designer, phase 4: devices and languages (v0.13)

- **Device** picker: Desktop (Ren'Py's own choice, `large pc`), Android phone, Android tablet,
  Television, iPhone, iPad, with the variants the launcher's emulator uses
  (`small phone touch android mobile`, …). Ren'Py reads them from `RENPY_VARIANT` at startup,
  before the game's init code, which is what makes `gui.rpy`'s `if renpy.variant("small")`
  settings and `variant "touch"` screens and styles apply. So each device is a preview process of
  its own: the service keys processes by game and device, and keeps at most two alive (the one
  used longest ago is stopped). The status line shows the variants rendered for.
- When the caret is in a screen definition for a variant the device does not have (The Question's
  touch `quick_menu` on the desktop), the status line says which definition is drawn instead and
  which devices show the caret's.
- **Language** picker: the game's own and its translations (`renpy.known_languages()`, sent on the
  hook's ready line). The language is a property of each render: when it differs, the hook sets the
  preference and calls `change_language(force=True)` (translations, language styles and fonts)
  before it defines the edited file's screens and styles again.
- Both are remembered per project.
- The hook now also runs the game's `default` statements at start, as a new game and Ren'Py's lint
  do, so screens that read defaulted variables (`quick_menu`) render.
- The toolbar wraps when the preview is narrow, and the Design view has a small minimum size, so
  the editor beside it keeps its room.
- Tested: `RenpyScreenPreviewTest.testDevicesAndLanguages` (variants, the touch quick menu's lines
  on a phone, French pixels differ and English returns exactly) and the UI test
  `tud_screenDesignerDevicesAndLanguages`.

### 4.17 Screen preview on Linux: no window (v0.13)

On macOS `SDL_MAC_BACKGROUND_APP` keeps the preview's Ren'Py from showing a window or taking the
focus. Linux has no such hint: there the preview opened a visible window of the game's size on the
desktop (checked under X11, which KDE's Wayland session also gives SDL through XWayland).

- On Linux the preview runs with `SDL_VIDEODRIVER=offscreen`: SDL renders through EGL without
  any window, and needs no display at all (so the preview also works over SSH and in CI).
- SDL's offscreen "screen" is 1024x768, and Ren'Py fits its window inside the screen, so it
  rendered at 922x518. The hook, under that driver only, reports a screen the game fits in
  before the display starts (`renpy.pygame.display.get_display_bounds` and the cached
  `renpy.display.info`), so it renders at the game's size.
- Where the offscreen driver cannot start (no EGL), the service starts the preview again with a
  window, logs it, and keeps to that for the session.
- Checked in the Kubuntu VM (arm64, Mesa virgl): the designer's unit tests pass with no `DISPLAY`;
  its UI tests pass under Xvfb while a watcher (`xwininfo`, checked to see a windowed preview)
  sees no game window.
- Windows: not checked yet; SDL's offscreen driver needs EGL, which Windows usually lacks.

### 4.18 Assets view: playing music and sounds (v0.13)

The Audio tab plays the game's sounds: double-click, Enter or Space plays the selected one, Space
again pauses and resumes, the toolbar has Play/Pause and Stop, and under the list a bar shows the
track, its position and length and seeks with a slider. The playing row is marked.

- **Decoding with Ren'Py itself.** Java plays only WAV; games ship Opus, Ogg Vorbis, MP3, FLAC.
  Rather than bundle four decoders, the plugin plays through the SDK's Ren'Py, so every format the
  game can play is heard as in the game, with no new libraries.
- Ren'Py's sound module (`renpy.audio.renpysound`) imports from the SDK's Python, but driven
  alone it ends every track at once (state "ended", no error): it needs setup only a running Ren'Py
  does. So the player is a Ren'Py command, `ide_audio_player`, in a tiny game of the plugin's own
  (`renpy/audio/player`, copied to the IDE's system directory). It never starts the display (no
  window; `SDL_MAC_BACKGROUND_APP`, and on Linux `SDL_VIDEODRIVER=offscreen`, as for the
  preview) and loads nothing of the user's game. It starts in about 1.7 s.
- Inside it: an execution context (music cannot play during the init phase),
  `renpy.audio.audio.init()`, and the `music` channel. A file is played as
  `AudioData(bytes, path)`, because Ren'Py's loader only finds files inside the game it runs.
  Its loop calls `renpy.audio.audio.periodic()` about 20 times a second, as Ren'Py's interaction
  loop does; seeking uses `renpysound.seek` on the channel.
- The service `RenpyAudioPlayer` talks to it as the preview does (JSON lines over a loopback
  socket, since stdout is not reliable on Windows), one process per project, started on first use,
  stopped after 10 minutes with nothing playing and with the project. The view polls the state four
  times a second while something plays.
- Tests are silent: the build gives the unit tests and the UI-test IDE `SDL_AUDIODRIVER=dummy`,
  with which Ren'Py still decodes and advances. `RenpyAudioPlayerTest` (play, position, duration,
  pause, seek, Ogg, stop, a missing file, a track that ends) and the UI test
  `tga_assetsAudioPlays`.

### 4.19 Outline: init order and labels (v0.13)

The "Ren'Py Outline" tool window (left, below the Project view) has two tabs.

- **Init Order**: every statement that runs while the game starts, grouped by priority, in the
  order Ren'Py runs it; `python early` blocks first. Double-click or Enter goes to the statement.
  A toggle adds Ren'Py's own scripts (`renpy/common`), which run before and between the game's.
- **Labels**: each script's labels, local labels under their global one, scripts in load order.
- **The order is Ren'Py's own** (`renpy/script.py`, `renpy/parser.py`): scripts sort by
  `game_key` (a path that starts before "A", such as `00init`, first; `libs/` and `mods/` handled),
  Ren'Py's own before the game's; init code is then stably sorted by priority, so ties run in
  script order, then line order. Priorities: `init N` (default 0), `define`/`default`/`transform N`
  (0), `image` 500, `screen` -500 (a number after `screen` is the screen-language version),
  `style`, `layeredimage` and `translate x strings` 0, all plus the file's `init offset`.
  `translate x python`/`style` run when the language changes and `init label` is a label, so
  neither is listed. `_ren.py` files: the statements of their `"""renpy` blocks.
- Checked against Ren'Py 8.6.2: for The Question, the list of all 429 game init statements, and
  the 621 with Ren'Py's own, is the one `renpy.game.script.initcode` holds in the running game, in
  the same order. Tests: `RenpyOutlineTest`.

### 4.20 Documentation on hover (v0.13)

Hover (or Quick Documentation) shows Ren'Py's manual, read from the SDK's own `doc/` pages, so it
is the manual of the game's Ren'Py version and works offline. `RenpyManual` reads the Sphinx HTML
once per SDK: documented objects by id (`config.name`, `renpy.pause`, `Character`,
`style-property-xalign`, `transform-property-zoom`, `screen-property-modal`) and sections by anchor
(`show-statement`, `vbox`, ATL's `repeat-statement`, `warpers`). Links open the SDK's pages.

- **In a script**, the word under the mouse by where it is: a statement's first word is the
  statement (`show`, `jump`, `$`, `init python`, `menu`); in a screen's block it is a
  screen-language statement (`vbox`, `textbutton`) or a property; in ATL (`transform`, `image` or
  `show` blocks) an ATL statement, a warper or a transform property; in a `style` block a style
  property. `define config.name` / `define gui.text_size` show the variable's entry.
- **Names of the game's own** labels, screens, images, transforms and `define`s show their line,
  the `##` comment above them and where they are.
- **In Python** in Ren'Py files (and `_ren.py`), Ren'Py's API (`renpy.pause`, `Character`,
  `config.name`): the manual's entry, ahead of PyCharm's (most of the API has no docstring); the
  rest is PyCharm's. Tests: `RenpyDocumentationTest`.

### 4.21 Project view: a script and its compiled file as one node (v0.13)

`script.rpyc` folds under `script.rpy` (and `.rpymc` under `.rpym`) through the platform's file
nesting, as `.js.map` under `.js`: one node, expandable. A `.rpyc` without its source still
shows by itself. File nesting is on by default (Project view options, "File Nesting...").

### 4.22 Scene designer (v0.13)

A script with `scene`/`show` statements (and no screens, which have the screen designer) opens
with a "Scene" view beside the editor (hidden at first). It shows the scene at the caret as the
project's Ren'Py draws it.

- **Which statements** (`RenpyScenePlan`): the `scene`, `show`, `hide` and `camera` statements
  up to the caret's line, from the last `scene`, after the `camera` statements before it (a
  `scene` clears the layer and its `show layer` list, not the camera list:
  `SceneLists.clear` leaves `camera_list`). `show layer` is a `show` and comes along. Only the path to the caret counts: a statement inside a
  block (an `if` or `menu` branch) is taken only when that block holds the caret, but labels'
  own blocks are read in order, as the story falls through them. `show screen`/`hide screen` are
  left out. Each is sent dedented, its ATL block included, with its line.
- **Definitions.** The file's `image`, `layeredimage` and `transform` statements (top level or in
  `init` blocks) are sent too, as the editor has them, and run first in the init phase (the
  parser wraps them in `init` nodes; `layeredimage` is a creator-defined statement, run by its
  `execute`). So a layered image edited and not saved shows as edited. The ATL window sends the
  same definitions in scene mode; on a `layeredimage` it shows that image (`show name`, or
  `show name attr` with the caret on an `attribute attr` line).
- **Rendering** (the preview hook's `scene` request): in a new context (menu flags off, as the
  game's start leaves them) each statement is parsed with `renpy.parser.parse` and only its
  Show/Scene/Hide/ShowLayer/Camera nodes run; then `interface.compute_scene` composes the layers, which are
  rendered and saved like a screen. Each shown image reports the box it was drawn in (the first
  render made of its displayable), its position point (`get_placement()`, resolved to pixels)
  and the index of the statement that last showed its tag.
- **Through the camera.** The walk over the render tree carries a matrix to the screen: a child
  at offset (x, y) of a render with a `reverse` matrix is drawn by parent · offset(x, y) ·
  reverse (checked against the pixels with a camera that zooms, zooms and moves, and turns 90°:
  the offset is outside the reverse, not inside). An image's box is its corners through that,
  and its `matrix` maps its layer's pixels (where its position is) to the screen; a drag is
  turned back into the layer by the matrix's inverse.
- **Click** an image: the caret goes to its statement. The caret's statement's image is outlined.
- **Drag** an image (not the background): its statement gets `xpos X ypos Y` (fractions of the
  screen, three decimals) in its ATL block, which Ren'Py applies over the `at` list, so it wins
  over `at left`. A block line that sets only the position is replaced; otherwise the line goes
  first in the block, which is made if missing (after any `with` clause). One undo step.
- **Block edits** (`RenpyScenePlan.withProperty`): only the block's opening lines are read, those
  made of transform properties alone, up to the first line that is not (`linear …`, a warper:
  what follows is the animation). Of those, what the edit sets goes, with what it implied kept
  (`xalign 1.0` keeps `xanchor 1.0`, `align (a, b)` keeps `anchor (a, b)`), and the new value takes
  the first such line's place, else goes first. So the position, zoom or turn the block starts
  with is the one written, and nothing later in its opening overrides it.
- **Handles.** The caret's statement's image (not the `scene`'s) has a zoom handle on its box's
  bottom-right corner and a rotate handle above its top. Zooming is about its position point:
  the factor is the ratio of the distances from it, times the `zoom` its block had (the hook
  reports the block's own `zoom` and `rotate`: the block is the outermost transform, and without
  a block they are 1 and 0, since a new block wraps the `at` list). Turning is about the box's
  centre, in whole degrees, clockwise as Ren'Py turns. Handles stay inside the drawn scene when the
  box goes past its edge. A ghost of the image shows the change while dragging.

### 4.23 ATL preview (v0.13)

The "Ren'Py ATL" tool window (bottom) plays the animation at the caret of the script being
edited, as the project's Ren'Py draws it (`RenpyAtlPlan`):

- in a `transform`: the transform on an image, `show <image> at <name>` (the image is picked by
  name in the tool window; by default Ren'Py's own `Placeholder` silhouette, `ide_atl_sample`), on
  a plain background (`ide_atl_background`);
- in an `image` with an ATL block: `show <name>`;
- elsewhere in a label: the scene there, with the statements of the scene designer (4.22).

The definition is sent as the editor has it: the hook runs its `transform`/`image` node (in the
init phase, as at load; the parser wraps both in an `init` node), so edits show without saving.

**Frames** (the hook's `atl` request): the scene is set up as for the scene designer, and its
root rendered at t = 0, 1/20, 2/20 … s with `interface.interact_time` fixed and
`interface.frame_time` = that time plus t (the layers give each image its time from these), then
scaled to 480 pixels wide. While a frame renders, `renpy.display.render.redraw` is replaced by
a recorder: when nothing asks to be drawn again, nothing moves any more, and the animation ends
there. Frames come a second at a time (a request with the same key that starts where the last
ended goes on with the same displayables) and play as they come, up to 8 seconds (`repeat`
goes on for ever). A timeline scrubs; Loop starts again after a second. Clicking the picture
goes to the line the animation comes from.

**Transitions.** With the caret on a `with` statement, or on a `scene`/`show`/`hide` with a
`with` clause, the transition plays: the hook builds the old scene and the new one and renders
`expr(old_widget=old, new_widget=new)`, as the `with` statement does (a dict of layers plays its
`master`). The old scene is as Ren'Py has it: for a clause, the scene just before the statement
(Ren'Py runs `with None` first); for a `with` statement, the scene when the game last waited for
the player (dialogue, a menu, `pause`, `call screen`) or last played a transition. The plan then
starts at the last `scene` before that point, so `scene bg uni` / `with fade` after dialogue
fades from the scene before. `with None` plays nothing. Elsewhere (a later line) the scene is
shown as it is once the transition is over.

**Stepping.** ◀ and ▶ put the caret on the label's previous or next `scene`, `show`, `hide`
or `with` statement, which then plays: a label can be read scene by scene, its transitions
included.

### 4.24 Imagemap hotspots (v0.13)

In the screen designer, with an `imagemap` selected, a drag in it draws a new hotspot:
`hotspot (x, y, w, h) action NullAction()` is added to its block, the rectangle in the
imagemap's own pixels. A selected `hotspot` or `hotbar` dragged moves its rectangle, and its
corner handle resizes it: the tuple is rewritten in place (only when written as four whole
numbers; otherwise the editor is the place to change it).

### 4.25 Breakpoints in ATL (v0.13)

ATL runs game code (`function f`, expressions), so its lines take statement breakpoints. The
game side wraps the `execute` method of every ATL statement class (`renpy.atl`): a statement
starts when it is executed with no state, and when a breakpoint is on its line (`loc`) the game
suspends there as at a Ren'Py statement, with the store as globals plus `atl_time` (seconds into
its block) and `atl_transform` (the transform's properties that are set). A block and its first
statement start together: one stop. It stops each time the statement starts (each `repeat`),
not every frame. Python breakpoints in functions ATL calls stop as anywhere else.

## 5. SDK management ("Tomcat-like")

### 5.1 Model

A **Ren'Py SDK** is an application-level entity like a Tomcat installation: one registry per IDE, shared by all projects, managed in *Settings → Languages & Frameworks → Ren'Py → SDKs*. Each entry has:

- `home`, the SDK root: the directory containing `renpy.py`, `renpy.sh`, `renpy/`, `lib/`, `launcher/`, `gui/`
- `version`, read from `renpy/vc_version.py` or from `renpy.version_tuple` by running the bundled Python once
- `source`: downloaded (owned by the plugin, can be deleted from the UI) or external (user-supplied path, never deleted)
- derived data: the path to the bundled Python for this host OS, plus the Python SDK and library entries generated from it (5.4)

Each project or module selects one SDK. That selection lives in the project settings, as a name rather than a path, so the project stays portable between machines.

### 5.2 Download

*Settings → Ren'Py → SDKs → Download…* opens a version picker:

- **Versions** come from the plain directory index at `https://www.renpy.org/dl/`. Keep entries that look like versions (`8.6.2/`), sort them numerically (the index is not in numeric order), and show 8.x by default with a "show older" toggle. The current stable version is preselected; `https://www.renpy.org/latest.html` gives it.
- **Artifact:** `renpy-<v>-sdk.zip`, the all-platforms archive. One format on every host, no `.dmg` mounting and no `.7z.exe`. Linux ARM hosts use `renpy-<v>-sdkarm.tar.bz2` instead.
- **Integrity:** each version directory has a PGP-signed `checksums.txt` with md5, sha1 and sha256 sections. Download it and verify the archive's SHA-256 before extracting (section 9).
- **Install location:** `~/.renpy-sdks/<version>/` by default, configurable. Extraction is a background task with progress and cancel. Afterwards, set the executable bits on `renpy.sh` and the binaries in `lib/py3-*/`. Java's zip APIs drop them.
- **Updates:** a notification when a newer stable release than any installed one appears in the index, checked at most once a day.

The same picker appears inline in the new-project wizard and in the "No Ren'Py SDK configured" editor banner.

### 5.3 Locate existing

*Add…* takes a folder and validates that `renpy.py` and `renpy/` are present. Auto-detection suggests SDKs it finds in the usual places: `~/renpy-*-sdk`, `/Applications/renpy-*-sdk`, `C:\Program Files\renpy-*`, `~/Downloads/renpy-*-sdk`. It also finds the SDK that the launcher's own preferences point at, if those can be read.

### 5.4 Python SDK bridge

When an SDK is registered, the plugin creates (or reuses) a PyCharm Python SDK named `Ren'Py <version>`:

- interpreter: `lib/py3-<platform>/python` (`python.exe` on Windows), which is Python 3.12 in 8.6. Its stdlib is `.pyc` only, so stdlib code insight comes from PyCharm's typeshed stubs.
- extra paths: the SDK root, so `renpy.*` resolves, plus the generated stub directory
- flagged as Ren'Py-owned, so it is hidden from the general interpreter list or labeled there, and removed together with the Ren'Py SDK

The module that holds a Ren'Py project uses this Python SDK automatically. Users never configure an interpreter by hand.

### 5.5 Projects

- **Detection:** a directory containing `game/` with `.rpy` or `.rpyc` files. When such a project is opened, the plugin offers to bind it to an SDK: the newest installed, or download one.
- **New project wizard:** choose an SDK (or download one), a resolution and the GUI colours, in File | New Project ("Ren'Py game", a `directoryProjectGenerator`). The game is made by the launcher's own command `generate_gui <dir> --start --width … --height … --accent … --boring … [--light] --template <sdk>/gui`, the code behind the launcher's "Create New Project" (section 9), so it matches the SDK version exactly and is named after the folder. The IDE has already made the folder, and `generate_gui` refuses an existing folder without `game/`, so an empty `game/` is created first. Once the project files have loaded, the bundled Python is set up, a "Run game" configuration is added and `script.rpy` opens.
- **Excluded from indexing:** `game/cache/`, `game/saves/`, `*.rpyc`, `*-dists/`, `log.txt`, `traceback.txt`, `errors.txt`.

## 6. Run and debug

Debugging follows rpydb's launch model. The game is started the ordinary way, and a drop-in `python early` hook turns it into a debuggee. The hook is loaded from an IDE-owned directory through `RENPY_SEARCHPATH`, so nothing is written into `game/`. Nothing wraps or replaces Ren'Py's entry point, so a debug session runs exactly the same startup as a normal run, the launcher's, or a player's.

### 6.0 Why a hook: the two ways to get a debugger in

A Python debugger has to be inside the process from early on. There are only two ways to get it there:

1. **The IDE starts Python itself.** PyCharm normally debugs by running `python pydevd.py --file <script>`. For Ren'Py that means running the SDK's bundled Python on `renpy.py` directly. Nothing goes into `game/`, but the IDE takes over Ren'Py's entry point. That raises three questions. Does `renpy.py` still find its base directory when it is run under pydevd? What environment does `renpy.sh` set that the IDE would have to reproduce? Statement breakpoints still need code inside Ren'Py, so a wrapper script around `renpy.py` would be needed anyway. This is what draft 2 proposed. It will probably work, but it is a reimplementation of the launch.
2. **The game pulls the debugger in.** This is rpydb's way: a `python early` file calls `settrace` from inside the game. It is the only way that works when Python is started by something the IDE does not control, such as `renpy.sh`, `renpy.exe`, the launcher GUI, or a game started on another machine. PyCharm's "attach to process" injects with gdb or lldb, which is fragile and blocked by macOS SIP, so it is not an alternative.

Debugging the game exactly as it normally starts therefore needs option 2. This design uses option 2. It does not touch Ren'Py's startup, the same hook gives "attach to a running game" for free (6.5), and the hook does not even need to be in `game/` (6.2). Option 1 remains possible, but no longer has an advantage. The debugger side (6.3, 6.4) is the same for both.

### 6.1 Launching

All configurations start the SDK's own launcher script directly, without the launcher GUI:

```
<sdk>/renpy.sh <project-base> <command> [args]      (macOS / Linux)
<sdk>/renpy.exe <project-base> <command> [args]     (Windows)
```

| Configuration | Command | Extras |
|---|---|---|
| **Run** | `run` | optional `--warp` |
| **Debug** | `run` + hook (6.2) | same configuration as Run, started with the Debug button |
| **Warp here** | `run --warp file:line` | gutter and context action on any statement line; also debuggable |
| **Lint** | `lint` | output parsed into a console with file:line hyperlinks, plus a "Problems" view |
| **Compile** | `compile` | quick check without running the game |
| **Distribute** | launcher `distribute` | choose packages; output folder shown in a notification |

Console filters turn Ren'Py tracebacks (`File "game/script.rpy", line 12`) and `traceback.txt` / `errors.txt` into hyperlinks. After a crash, `traceback.txt` opens automatically.

### 6.2 The debug hook

The hook is the descendant of rpydb's `0000_debugger.rpy`: one file, `0000_ide_debug.rpy`. **It is not placed in `game/`.** It lives in an IDE-owned directory, which the Debug runner adds to Ren'Py's script search path with the `RENPY_SEARCHPATH` environment variable. Ren'Py scans every search-path directory for scripts, so the file runs exactly as if it were in `game/`. Verified on 8.6.2.

```renpy
python early:
    import os
    if os.environ.get("RENPY_IDE_DEBUG"):
        import sys, json
        _cfg = json.loads(os.environ["RENPY_IDE_DEBUG"])
        sys.path[0:0] = _cfg["paths"]
        import renpy_ide_debug
        renpy_ide_debug.attach(_cfg)
```

- `0000_` plus `python early` makes it run before any other script code, so breakpoints in `init` blocks and `define`s are hit, as in rpydb.
- **All logic is in a real module** (`renpy_ide_debug.py`), never in the store. Ren'Py wipes and restores the store at game start (`clean_stores`). A tracer defined in a `python early` block lost its own global halfway through that wipe and crashed the game in testing.
- `_cfg["paths"]` puts three directories on `sys.path`: the plugin's helper directory, PyCharm's pydevd helpers, and a **stdlib shim**. Ren'Py's embedded Python 3.12 has a trimmed standard library, and pydevd needs `xmlrpc`, which is missing. `bdb` is missing too. The plugin ships pure-Python copies of the missing modules from CPython 3.12. With them, `import pydevd, pydevd_pycharm` works inside the game. Verified.
- `renpy_ide_debug.attach()` connects to the IDE with `pydevd_pycharm.settrace(host, port, suspend=…)` and installs the statement hook (6.4). A tracer installed this way in `python early` is still active once the story runs (`label start`). Verified.
- **Wait for the debugger** is rpydb's default and stays the default here: `settrace` blocks until the IDE accepts, so no early breakpoint is missed. "Suspend on start" is an extra checkbox.
- The hook directory belongs to the IDE, so Ren'Py's `.rpyc` for the hook is written there and not into the project.

**Direction.** In rpydb the game listened on port 14711 and the debugger connected. Here the IDE listens and the game connects, because that is pydevd's native "remote debug server" model. The IDE knows the port before it launches the game, two games cannot collide on a port, and nothing in a running game listens on the network.

### 6.3 IDE side

- The Debug runner opens a server socket on a free port and creates a PyCharm `PyRemoteDebugProcess` (the class behind PyCharm's "Python Debug Server"; confirm it is reachable from the Community codebase). It then starts `renpy.sh` with `RENPY_SEARCHPATH=<hook dir>` and `RENPY_IDE_DEBUG={"host":…,"port":…,"paths":[…],"mode":…}`. If the user already has a `RENPY_SEARCHPATH`, the hook directory is appended with Ren'Py's `::` separator.
- Path mapping: `co_filename` for game scripts is **relative to the project base** (`game/script.rpy`). That holds even when the process's working directory is somewhere else. The SDK's own scripts appear as `renpy/common/00start.rpy`, and files from extra search-path directories appear as absolute paths. The plugin either sets the working directory to the project base, so pydevd's absolute-path normalization lines up, or registers explicit path mappings: `game/` → project, `renpy/` → SDK home. Verified on 8.6.2.
- Python breakpoints in `.py` files work unchanged. For `.rpy` files, `RenpyPythonLineBreakpoint` (allowed only on lines inside Python regions) is handed to pydevd through a `PyBreakpointHandlerFactory`, exactly like a Python line breakpoint. Ren'Py compiles `$` lines and `python:` blocks with the `.rpy` file name and real line numbers.
- Stopping, stepping, variables, watches, evaluate and conditional breakpoints all come from PyCharm. A "show only game frames" toggle hides Ren'Py's own frames.
- **Threads.** Ren'Py runs a preloader, a periodic thread and file-scan threads next to the main thread. With suspend policy "all", those stop too, and a resume must release every thread. In testing, resuming only the main thread left the game unable to exit.
- **Stop.** A suspended game ignores SIGTERM, because the loop that would handle it is frozen. The Stop action detaches the debugger first and then kills the process hard (SIGKILL / `TerminateProcess`). It never waits for a polite shutdown.
- **Store frames.** A `python:` block's frame has the whole Ren'Py store as its locals: hundreds of builtins such as `Alpha`, `Dissolve`, `Any`. The variables view needs a "game variables only" filter that hides names present in the clean store.

### 6.4 Statement breakpoints

pydevd stops only on Python lines. Most of a story is not Python: `say`, `show`, `jump`, `menu`. For those there is `RenpyStatementBreakpoint`, which can be placed on any statement line:

- `renpy_ide_debug` appends a callback to `renpy.config.statement_callbacks`. Ren'Py calls it with the statement kind before every statement. The callback looks up `renpy.game.script.namemap[renpy.game.context().current]` to get the node, which carries `filename` and `linenumber`. Verified on 8.6.2: a callback added in `python early` survives into the game and reports `('label', 'game/script.rpy', 7)`, `('python', 'game/script.rpy', 8)` and so on, with correct line numbers. It also sees the SDK's own statements (`renpy/common/00start.rpy`), so a "game files only" filter is needed.
- On a match it calls `pydevd.settrace(suspend=True)`, which suspends inside the callback. Verified: the IDE receives a normal suspend with the helper's frame on top, whose locals carry the statement (`renpy_statement = 'scene game/script.rpy:7'`). The plugin hides that helper frame. PyCharm shows the stack with a synthetic top frame "`label start` · game/script.rpy:42", and a **Ren'Py** variables tab: the current label, the label call stack (`return_stack`), the shown images per layer, the active screens, and the store variables changed since the last stop.
- Statement breakpoints travel over pydevd's own breakpoint commands. PyCharm sends every line breakpoint as `CMD_SET_BREAK` / `CMD_REMOVE_BREAK` with the breakpoint type's ID as pydevd's breakpoint type. Before connecting, `renpy_ide_debug` wraps pydevd's `process_net_command` (the reader thread looks it up when it starts): `renpy-statement` breakpoints are kept by the helper and never reach pydevd, and `renpy-python-line` breakpoints are renamed to `python-line`. No side channel is needed, and adding or removing breakpoints while the game runs works.
- **Where the stop shows.** On a hit, the helper runs a one-line code object compiled with the statement's `.rpy` file name and line number, with the store as its globals, and suspends there. The top frame is therefore the statement itself: the editor highlights the right line, and the variables view shows the store plus `renpy_statement`, `renpy_label`, `renpy_call_stack` and `renpy_showing` (tags shown per layer). These locals stand in for a separate Ren'Py tab. Conditions on statement breakpoints are ignored.
- **The game's variables.** Two more locals at a statement stop, `renpy_variables` and `renpy_persistent`, list what Ren'Py's Variable Viewer and Persistent Viewer (Shift+D) list, built the same way: from `renpy.python.store_dicts`, only names in `ever_been_changed` (so `default`s and anything set while playing, not `define`s), named stores as `store_name.var`, `store._*`, `_` names, `__00` names and `nvl_list` left out; a deleted variable shows `<deleted>`. Unlike the viewers, the values are live objects that expand. At a Python breakpoint the frame is real, so the same views are a watch away: `renpy_ide_debug.variables()` and `renpy_ide_debug.persistent()` (the helper puts `renpy_ide_debug` in `builtins` for debug runs). If the IDE goes away while the game is stopped on a statement, the game carries on instead of failing.
- **Step over statement** is a one-shot "break on the next node".

### 6.5 Attach to a running game

The game can also be started outside the IDE (the launcher, a terminal, a build), and the same mechanism still works. The IDE's **Ren'Py Debug Server** configuration (Debug only) listens on a fixed port, 5677 by default, through a `PyRemoteDebugProcess`, and its console shows the two environment variables to set before starting the game. By default it also starts the SDK's Ren'Py launcher with them set, so every game started from the launcher connects. The hook skips the launcher itself. A game connects as soon as it starts, and the server keeps listening after it exits. Nothing in the project changes.

- **Working directory.** In attach mode (`"attach": true` in `RENPY_IDE_DEBUG`) the helper changes to the game's base folder before connecting. Ren'Py names game scripts relative to it, and pydevd makes them absolute against the working directory.
- **Stop.** The IDE did not start the game, so it cannot kill it. Stop resumes a paused game before disconnecting; otherwise the game stays frozen and cannot even answer its own quit dialog.

A game whose start command cannot be given environment variables (for example a packaged build started by double-click) would need the hook copied into its `game/`. That is a manual "Install debug hook" action, never automatic. The file stays inert without `RENPY_IDE_DEBUG`, and it declares `build.classify("game/0000_ide_debug.rpy*", None)` so `distribute` never ships it.

### 6.6 What rpydb contributes

- **Kept:** the launch model (a drop-in `python early` script, an untouched game startup, wait for the debugger before story code runs), `.rpy` breakpoints via `co_filename`, and the single-thread view of the game.
- **Improved:** the drop-in no longer has to be copied into `game/` and removed afterwards, because `RENPY_SEARCHPATH` loads it from outside the project.
- **Replaced:** the Python 2 `sys.settrace` tracer and the hand-written DAP server (its `librpydb` submodule is not checked out locally anyway). pydevd does the same job on Ren'Py 8's Python 3.12 and gives PyCharm's full debugger UI for free.

## 7. Phases

**v0.1 — SDK and run**
SDK registry, download, locate, Python SDK bridge, project detection, Run / Warp / Lint configurations, traceback hyperlinks, `.rpy` file type with basic lexer highlighting.

**v0.2 — the language**
Parser, structure view, folding, Enter handler, labels / screens / images / characters / transforms / styles indexed and resolvable, completion, the undefined and duplicate inspections.

**v0.3 — Python and debugging**
Python injection, store resolve, generated stubs, Debug with `.rpy` Python breakpoints, statement breakpoints, the Ren'Py variables tab.

**v0.4 — create, attach, ship**
New-project wizard (5.5), Ren'Py Debug Server and attach (6.5), Distribute as a Run configuration command, with a notification that links to the output folder.

**v0.5 — completion**
Statements, screen language, ATL, style properties, image attributes, text tags and `[variables]` from a vocabulary listed from the SDK; Python in `define`/`default` values, with their types.

**v0.6 — translations**
Translation identifiers computed as Ren'Py does, dialogue and translations linked, untranslated and unused translations reported, generation through the SDK.

**v0.7 — story graph**
The Ren'Py Story tool window, DOT export, the unreached-label inspection.

**v0.8 — dialogue statistics**
Lint-exact counts by speaker, label, file and translation in a Statistics tab.

**v0.9 — inspections**
Unreachable statements, text tags, `define` changed at runtime, tabs and first-line indentation, and Ren'Py's lint shown in the editor; all checked against Ren'Py.

**v0.10 — string translations**
Menu choices and `_()` strings linked to their `translate strings` blocks, untranslated and unused ones reported; matching Ren'Py's own `translate` and `--count`.

**Later**
Image and audio asset views, a formatter for indentation-safe cleanups.

v0.1 puts the SDK and run work first. It is what you envisioned, it is independently useful, and it validates the riskiest platform assumptions early: the bundled interpreter for code insight, launching from the SDK, and pydevd inside Ren'Py.

## 8. Testing

- Lexer and parser: `ParsingTestCase` golden files. The SDK's `renpy/common/*.rpy`, *The Question* and *Tutorial* must all parse with zero error elements.
- Resolve, completion, inspections: `BasePlatformTestCase` with small multi-file projects.
- SDK: the version-index parser is tested against a saved copy of `/dl/`. The downloader is tested against a local HTTP fixture. One manual or nightly end-to-end test downloads 8.6.2, launches `lint` and checks the exit code.
- UI tests (`./gradlew runIdeForUiTests` + `uiTest`) drive a real sandbox IDE through the Robot Server plugin. On macOS the IDE runs with `-Dapple.awt.UIElement=true` and the games it starts with `SDL_MAC_BACKGROUND_APP=1`, so neither takes the focus from the desktop (checked by recording the frontmost app every second through a whole round); `-PuiBackground=false` turns that off.
- Debug: an integration test launches a tiny game with the hook on `RENPY_SEARCHPATH` and a statement breakpoint, asserts that it suspends, and checks that the project directory is unchanged afterwards.

## 9. Checked against Ren'Py 8.6.2 (2026-12-10)

These checks used the macOS SDK from `renpy-8.6.2-sdk.zip` and a three-file test game.

| Question | Finding |
|---|---|
| Archive integrity | `checksums.txt` is a PGP-signed text file with `# md5`, `# sha1` and `# sha256` sections, in `<hash> <filename>` lines. The zip's SHA-256 matched. Verifying the PGP signature needs Ren'Py's signing key, which is still to find; until then, check SHA-256 over HTTPS. |
| SDK layout | Root has `renpy.py`, `renpy.sh`, `renpy.exe`, `renpy.app`, `renpy/`, `lib/`, `launcher/`, `gui/`, `the_question/`, `tutorial/`, `doc/`. `renpy/vc_version.py` has `version = '8.6.2.26112614'`. |
| Bundled Python | Python 3.12.8. `lib/py3-mac-universal/python`, `lib/py3-linux-x86_64/python`, `lib/py3-windows-x86_64/python.exe`, all sharing the stdlib in `lib/python3.12/`. The stdlib is **`.pyc` only**: PyCharm resolves it through its bundled typeshed stubs, not sources. `renpy/` ships `.py` sources. `unzip` kept the executable bits; Java-side extraction must set them itself. |
| Trimmed stdlib | `bdb`, `pdb`, `unittest` and `xmlrpc` are missing. pydevd needs `xmlrpc`. With a stdlib shim (6.2), PyCharm 2026.1.2's `pydevd` and `pydevd_pycharm` import fine. |
| What `renpy.sh` does | Only picks `lib/py3-<platform>/` (`RENPY_PLATFORM` overrides it) and runs the `renpy` binary there. It sets no other environment, so the IDE can start that binary directly with no setup. |
| Hook outside `game/` | `RENPY_SEARCHPATH=<dir>` adds the directory to `config.searchpath`, and `.rpy` files in it load as game scripts. The hook ran from there, and its `.rpyc` was written there. |
| Tracer survival | A `sys.settrace` tracer installed in `python early` was still active in `label start`, with 28 events from `game/script.rpy`. |
| `co_filename` | `game/script.rpy`, relative to the base directory, even with a different working directory. SDK files appear as `renpy/common/…`, and search-path files as absolute paths. |
| Statement callbacks | `config.statement_callbacks` appended in `python early` persist. The node lookup gives the correct file and line for each statement. |
| Store pitfall | Code defined in the store during `python early` can break during `clean_stores` at game start. Keep debugger code in modules. |
| Launcher commands | `run`, `lint`, `compile`, `distribute`, `add_from`, `update_old_game`, `rmpersistent`, `set_project`, `get_projects_directory`, and `generate_gui` (registered in `launcher/game/gui7/__init__.py`). `generate_gui <dir> --start` creates a new game exactly as the launcher's "Create New Project" does, in about 1.5 s. `distribute <game> --package pc --destination <dir>` built The Question's pc zip in about 4 s; its progress lines end in `\r`. |

| **Debugger round trip** | A small test server speaking pydevd's own wire protocol (tab-separated lines; `CMD_VERSION`, `CMD_SET_BREAK` with `python-line`, `CMD_RUN`, `CMD_THREAD_SUSPEND`, `CMD_GET_FRAME`, `CMD_EVALUATE_EXPRESSION`, `CMD_THREAD_RUN`) launched the game through `renpy.sh` with the hook on `RENPY_SEARCHPATH`. The game connected 0.3 s after launch. It stopped at **(1)** a statement breakpoint on `scene` (`game/script.rpy:7`), **(2)** a Python breakpoint inside a `python:` block (`script.rpy:10`, evaluate `counter` → `20`), and **(3)** a Python breakpoint inside a function defined in `init python` (`script.rpy:3`, local `n = 20`, called from the frame at `script.rpy:10`). After a resume of all threads the game exited with code 0. With the working directory set to the project base, `.rpy` frames came back as absolute paths that matched the breakpoint paths with no mapping. |
| PyCharm skeletons | PyCharm's skeleton generator (`helpers/generator3`) fails on the bundled Python: it needs `multiprocessing.Pipe`/`Process` (no `_multiprocessing` or `_posixshmem`) and vendored pyparsing needs `unittest`. PyCharm then reports an IDE error. The interpreter also ignores `PYTHONPATH`, but the generator appends the SDK's roots to `sys.path`. So the plugin adds a folder with a stand-in `_multiprocessing.py` (`RenpyGeneratorShim`) to the Python SDK. It switches multiprocessing to `fork` (workers inherit it), registers a minimal `unittest` in the generator process only (PyCharm's typeshed `unittest/` would otherwise import as an empty namespace package), and skips `renpy.*` skeletons. The skeletons root comes before the SDK folder (an added path), so an empty skeleton `renpy/__init__.py` would hide the real package. Result: about 1,600 skeletons (`_renpy`, `_renpybidi`, …), no IDE error, `import renpy` resolves to the sources. |
| Debugger side effects | pydevd prints `Unable to set tracing for existing threads. Result: 501`: threads that Ren'Py started before `settrace` are not traced. Only Ren'Py's own background threads are affected; game code runs on the main thread. |

| **Debugging from PyCharm (v0.3)** | `RenpyDebugRunner` opens a local server socket and attaches PyCharm's own `PyDebugProcess` (not `PyRemoteDebugProcess`: there is a real process). `.rpy` breakpoints use two `XLineBreakpointType`s handed to it through `Pythonid.breakpointHandler`. A Python breakpoint in an `init python` block of *The Question*'s `gui.rpy` stopped during startup; after resume, a statement breakpoint on the warp target stopped at `script.rpy:110` with `book` (a `default`) readable. Frames of game scripts came back as absolute paths that matched the editor with the working directory at the project base. Nothing was written into `game/`. |

Still open:
1. Step over a statement (break on the next node) and a "game frames only" filter.
2. Windows and Linux: same layout expected, not run.

## 10. Release

- **Version and change notes.** `pluginVersion` in `gradle.properties`; `CHANGELOG.md` has a section per version, and the build turns the current version's section into the plugin's change notes.
- **Waiting for the project model.** A project can open from PyCharm's cached project model; a few seconds later a startup activity (`DelayedProjectSynchronizer`) reloads the model from `.idea` and replaces it, dropping changes made in between. The plugin's setup (excluding `game/cache`, `game/saves` and `game/tl/None`, the new game's bundled Python, Run configuration and open script) therefore runs in `RenpyProjectConfigured.whenConfigured`: a coroutine of a project service that waits for `Observation.awaitConfiguration`. That returns once startup activities (`StartupActivityTracker`), the tracked reload, scanning and indexing are done: 3–9 s on The Question on the Mac, up to 16 s on the Linux VM. The wait never runs inside a startup activity, which is itself tracked and would wait for itself. UI tests `tx` (a game made through `AbstractNewProjectStep.doGenerateProject`) and `ty` (a project reopened from the cache with an exclusion missing from its `.iml`) check the setup is there and still there 15 s later; with the wait removed, both fail as the setup is lost.
- **Verifier.** `./gradlew verifyPlugin` checks the plugin against the local PyCharm named in `local.properties` (or the recommended releases without one). As of 0.11.0 it is compatible with PyCharm 2026.1.2 and uses no internal API; internal API fails the build. `JpsProjectLoadingManager.jpsProjectLoaded` was replaced by waiting with the public `Observation.awaitConfiguration` (see "Waiting for the project model" below). `SdkConfigurationUtil.setupSdk` (now its public overload), `PythonSdkAdditionalData.getAddedPathFiles` (now read from the data's saved form) and `IElementType.getDebugName` (now `toString()`) were replaced.
- **Signing and publishing.** `signPlugin` and `publishPlugin` read `CERTIFICATE_CHAIN`, `PRIVATE_KEY`, `PRIVATE_KEY_PASSWORD` and `PUBLISH_TOKEN` from the environment; nothing secret is in the repository.
- **CI.** `.github/workflows/build.yml` builds, runs the unit tests with a downloaded Ren'Py SDK and runs the verifier. The UI tests need a desktop session and stay local. Not yet run: the repository has no remote, and the SDK tests have only run on macOS.
