label fc_start:
    "a"
    jump fc_two
    "unreached 1"
    "unreached 2"
    define fc_d = 1
    "unreached 3"
label fc_two:
    "b"
    return
    "after return"
    $ fc_x = 1
label fc_three:
    menu:
        "One":
            jump fc_start
        "Two":
            return
    "after all-jump menu reached"
    if fc_x:
        jump fc_start
    else:
        return
    "after if-else all jump"
    if fc_x:
        jump fc_start
    "after if without else"
    while True:
        "loop"
    "after while true"
label fc_four:
    call fc_two
    "after call"
    jump fc_two
    call fc_two from fc_four_from
    "after call from"
    jump fc_two
    menu fc_named:
        "X":
            pass
    "after named menu"
    jump fc_two
    $ fc_w = 1
label fc_five:
    if True:
        jump fc_start
    elif fc_x:
        "elif after if True"
    "after if True"
    if fc_x:
        "x"
        jump fc_start
        "after jump in block"
    "after if with jumping block"
"top level dialogue"
label fc_six:
    jump fc_start
    menu:
        "Y":
            "inside unreached menu"
    "after unreached menu"
    while fc_x:
        jump fc_start
    "after while"
label fc_seven:
    jump fc_two
init python:
    fc_y = 2
"after init python"
python early:
    fc_z = 3
"after python early"
label fc_eight:
    jump fc_two
    show eileen happy
    scene black with dissolve
    pause 1.0
    play music "x.ogg"
    window hide
    python:
        fc_v = 1
