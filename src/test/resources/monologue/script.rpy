define e = Character("Eileen")
define n = Character(None, kind=nvl)

label start:
    e """
    This is the first paragraph,
    which goes on   over two lines.

    This is the second one.



    And the third, after   several blank lines.
    """

    """One paragraph only, on a single line."""

    e "Ordinary dialogue between monologues."

    n """
    An NVL paragraph.

    {clear}

    After the clear.
    """

    e '''Single quotes work too.

    With \"escapes\", a \{brace\} and a \n newline.'''

    e r"""A raw string
    is kept as it is.

    Even with blank lines."""

    e """Only one paragraph, with an id.""" id mono_custom

    e """
    Repeated.

    Repeated.
    """

    menu:
        e """A menu's say line, in a monologue string."""
        "Choose":
            e """
            Inside a choice.

            Still inside.
            """

    jump single

label single:
    rpy monologue single

    e """
    Every line
    is a paragraph
    here.
    """

    if True:
        e """
        Nested blocks
        follow it too.
        """

    rpy monologue none

    e """
    Nothing splits

    this one.
    """

    return
