Pure-Python standard library modules that Ren'Py's trimmed Python 3.12 leaves out and PyCharm's
debugger (pydevd) needs: bdb and xmlrpc. Copied unchanged from CPython (3.14 standard library),
which is licensed under the Python Software Foundation License; see LICENSE-PSF.txt. They are put
on sys.path only inside a game started for debugging.
