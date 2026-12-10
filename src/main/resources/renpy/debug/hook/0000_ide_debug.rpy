# Loaded from the IDE's own folder through RENPY_SEARCHPATH when a game is started for debugging.
# It does nothing unless RENPY_IDE_DEBUG is set, and is never part of the game.
python early:
    import os
    if os.environ.get("RENPY_IDE_DEBUG"):
        import sys, json
        _renpy_ide_cfg = json.loads(os.environ["RENPY_IDE_DEBUG"])
        sys.path[0:0] = _renpy_ide_cfg["paths"]
        import renpy_ide_debug
        renpy_ide_debug.attach(_renpy_ide_cfg)
        del _renpy_ide_cfg
