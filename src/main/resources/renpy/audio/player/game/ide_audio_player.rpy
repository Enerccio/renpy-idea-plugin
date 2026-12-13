# The IDE's audio player: plays a game's music and sounds with Ren'Py's own audio code, so every
# format the game can play is heard as in the game. The IDE runs this tiny game (nothing else is
# in it) with the command `ide_audio_player`; it shows no window and loads no other game.
#
# It serves the IDE on 127.0.0.1:$RENPY_IDE_AUDIO_PORT, one JSON object per line each way. Every
# request is answered with the state: {"file", "pos", "duration", "paused"} (file null if nothing
# plays), or {"error": message}.
#
#   {"op": "play", "file": "/abs/theme.ogg"}   plays it from the start (replacing what played)
#   {"op": "stop"} {"op": "pause"} {"op": "resume"} {"op": "seek", "pos": seconds}
#   {"op": "state"}
#   {"op": "quit"}

init python:

    def _ide_audio_player():
        import json
        import os
        import socket

        renpy.config.debug_sound = True
        renpy.game.contexts = [renpy.execution.Context(True)]
        renpy.audio.audio.init()

        CHANNEL = "music"
        channel = renpy.audio.audio.get_channel(CHANNEL)
        current = [None]

        def state():
            playing = renpy.audio.music.get_playing(CHANNEL)
            if playing is None:
                current[0] = None
            if current[0] is None:
                return {"file": None, "pos": 0.0, "duration": 0.0, "paused": False}
            return {
                "file": current[0],
                "pos": renpy.audio.music.get_pos(CHANNEL) or 0.0,
                "duration": renpy.audio.music.get_duration(CHANNEL) or 0.0,
                "paused": bool(renpy.audio.music.get_pause(CHANNEL)),
            }

        def handle(req):
            op = req.get("op")
            if op == "play":
                path = req["file"]
                with open(path, "rb") as f:
                    data = f.read()
                # Any file, wherever it is: Ren'Py's loader only looks in the game.
                renpy.audio.music.play(renpy.audio.audio.AudioData(data, path), channel=CHANNEL, loop=False)
                renpy.audio.music.set_pause(False, channel=CHANNEL)
                current[0] = path
            elif op == "stop":
                renpy.audio.music.stop(channel=CHANNEL)
                current[0] = None
            elif op == "pause":
                renpy.audio.music.set_pause(True, channel=CHANNEL)
            elif op == "resume":
                renpy.audio.music.set_pause(False, channel=CHANNEL)
            elif op == "seek":
                renpy.audio.renpysound.seek(channel.number, float(req["pos"]))
            elif op != "state":
                return {"error": "unknown op %r" % op}
            # Let the channel pick up what was asked before answering.
            renpy.audio.audio.periodic()
            return state()

        sock = socket.create_connection(("127.0.0.1", int(os.environ["RENPY_IDE_AUDIO_PORT"])))
        sock.settimeout(0.05)
        writer = sock.makefile("w", encoding="utf-8")
        buffer = b""

        def reply(obj):
            writer.write(json.dumps(obj) + "\n")
            writer.flush()

        reply({"ready": True, "version": renpy.version_only})
        while True:
            # Ren'Py's audio runs from its periodic call, about 20 times a second.
            renpy.audio.audio.periodic()
            try:
                chunk = sock.recv(65536)
            except socket.timeout:
                continue
            if not chunk:
                break
            buffer += chunk
            quit = False
            while b"\n" in buffer:
                line, buffer = buffer.split(b"\n", 1)
                if not line.strip():
                    continue
                req = json.loads(line.decode("utf-8"))
                if req.get("op") == "quit":
                    quit = True
                    break
                try:
                    rv = handle(req)
                except Exception as e:
                    rv = {"error": "%s: %s" % (type(e).__name__, e)}
                rv["id"] = req.get("id")
                reply(rv)
            if quit:
                break
        renpy.audio.music.stop(channel=CHANNEL)
        renpy.audio.audio.quit()
        sock.close()
        return False

    renpy.arguments.register_command("ide_audio_player", _ide_audio_player, False)
