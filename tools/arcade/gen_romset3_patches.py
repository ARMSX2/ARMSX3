r"""Make the cAm romset 3.0 patches in canary_patches.yml, and check them against the user's own games.

  py -I gen_romset3_patches.py <romset 3.0 game folder> [canary_patches.yml]

Romset 3.0 has the controls inside the programs. Seven games use L3 = Coin, Back = TEST, like romset 2.0 in
cAmSX3; the four Tekkens have the two the other way round. Tekken 6 and Bloodline also freeze when TEST is
left: their TEST program turned one import (stop the watchdog) into "start another program", but the code
that runs at exit still calls it, now without a program to start. On the board that code lets the watchdog
restart the machine, so here it starts the game's EBOOT.BIN again.

Only addresses, our own instructions and our own text are written: nothing is copied from a game.
Without the second argument it only checks and prints. With it, the block between the two marker lines is replaced.
"""
import hashlib
import struct
import sys

BUTTONS = "Arcade: L3 = Coin, Back = TEST (romset 3.0)"
EXIT = "Arcade: leaving TEST restarts the game (romset 3.0)"
BEGIN, END = "# --- cAm romset 3.0 (gen_romset3_patches.py) ---\n", "# --- end of cAm romset 3.0 ---\n"
SELECT, L3 = 0x100, 0x200

# (title ID, name, program, PPU hash, coin tests, TEST tests, TEST program parts)
GAMES = [
    ("T6AR00000", "Tekken 6", "GAME_113.SELF", "0a2f16b80db7689cf2b91470134bece46fc91028",
     (0x6FA7AC, 0x6FA7B4, 0x6FB00C, 0x6FB014), (0x6FA8E4,), None),
    ("T6AR00000", "Tekken 6", "TEST_111.SELF", "0b25292db82fa4934ea211b6f16777a08a8874c8", (), (0x1DE858,),
     dict(select_service=0x1DE8C0, at_exit=0x1062C, other=0x43D34, spawn=0x1B2484, room=0x1DE868, text=0x1DE8E8)),
    ("T6BR00000", "Tekken 6 Bloodline Rebellion", "GAME_208.SELF", "3ca3dba00961439b05bd52a4c8d41bdff783ba0e",
     (0x6B8EAC, 0x6B8EB4, 0x6B980C, 0x6B9814), (0x6B8FE4,), None),
    ("T6BR00000", "Tekken 6 Bloodline Rebellion", "TEST_204.SELF", "243d55fa74b61045ab77584a55329f7236f57790", (), (0x20C158,),
     dict(select_service=0x20C1C0, at_exit=0x10684, other=0x2547C, spawn=0x1C55B4, room=0x20C168, text=0x20C1E8)),
    ("TTT2A0000", "Tekken Tag Tournament 2", "GAME0150.SELF", "c83cd614439bcf49c4b2da5eab236de9ce2bba4c",
     (0x1009C1C,), (0x1009C3C,), None),
    ("TTT2U0000", "Tekken Tag Tournament 2 Unlimited", "GAME0180.SELF", "9e631a703acbba371a3c4639d71086bd9cb7fb82",
     (0x1021C1C,), (0x1021C3C,), None),
]


def bl(at, to):
    return 0x48000001 | (to - at) & 0x3FFFFFC


def load(path):
    """(segments, hash) the way RPCS3 sees them; the changed 3.0 programs are plain ELF files."""
    d = open(path, "rb").read()
    assert d[:4] == b"\x7fELF", path + " is not a romset 3.0 program"
    ph, n, h, seg = struct.unpack_from(">Q", d, 0x20)[0], struct.unpack_from(">H", d, 0x38)[0], hashlib.sha1(), []
    for i in range(n):
        t, fl, off, va, _, fs, ms, _ = struct.unpack_from(">IIQQQQQQ", d, ph + i * 56)
        h.update(struct.pack(">II", t, fl))
        if t == 1 and ms:
            h.update(struct.pack(">QQ", va, ms) + d[off:off + fs])
            seg.append((va, d[off:off + fs]))
    return seg, h.hexdigest()


def word(seg, at, fmt=">I"):
    for va, b in seg:
        if va <= at < va + len(b):
            return struct.unpack_from(fmt, b, at - va)[0]
    raise ValueError(hex(at))


def exit_patch(tid, seg, p):
    room, text, path = p["room"], p["text"], b"/dev_hdd0/game/%s/USRDIR/EBOOT.BIN\0" % tid.encode()
    code = [0x7C0802A6, 0xF8010010, 0xF821FF81,                          # mflr r0 / std r0,16(r1) / stdu r1,-128(r1)
            0x3C600000 | text >> 16, 0x60630000 | text & 0xFFFF,         # r3 = the text below
            0x38800000, 0x38A00000, 0x38C00000, 0x38E00000,              # no arguments, environment or data
            0x390003E9, 0x39200020]                                      # priority 1001, flags 0x20
    code.append(bl(room + len(code) * 4, p["spawn"]))
    code += [0xE8410028, 0x38210080, 0xE8010010, 0x7C0803A6, 0x4E800020]  # back out, if it ever returns
    # The room: the pack's own exit function, which nothing calls, up to its button table.
    assert word(seg, room) == 0x7C0802A6 and len(code) * 4 <= p["select_service"] - 0x10 - room
    for va, b in seg:
        for i in range(0, len(b) - 3, 4):
            w = struct.unpack_from(">I", b, i)[0]
            if w >> 26 == 18 and not w & 2:
                to = va + i + ((w & 0x3FFFFFC) - ((w & 0x2000000) << 1))
                assert not room <= to < room + len(code) * 4, "called from " + hex(va + i)
    for at in (p["at_exit"], p["other"]):
        assert word(seg, at) == bl(at, p["spawn"]) and word(seg, at + 4) == 0xE8410028
    out = [("be32", p["at_exit"], bl(p["at_exit"], room)), ("be32", p["at_exit"] + 4, 0x60000000)]
    out += [("be32", p["other"] + n, 0x60000000) for n in (0, 4)]
    out += [("be32", room + n * 4, w) for n, w in enumerate(code)]
    full = len(path) & ~3
    out += [("be32", text + n, struct.unpack_from(">I", path, n)[0]) for n in range(0, full, 4)]
    return out + [("byte", text + n, path[n]) for n in range(full, len(path))]


def main():
    folder, blocks = sys.argv[1], []
    for tid, name, prog, want, coin, test, extra in GAMES:
        seg, got = load("%s/%s/USRDIR/%s" % (folder, tid, prog))
        assert got == want, (tid, prog, got)
        rows = []
        for sites, old, new in ((coin, SELECT, L3), (test, L3, SELECT)):
            for at in sites:
                w = word(seg, at)
                assert w >> 26 == 28 and w & 0xFFFF == old, (tid, hex(at), hex(w))  # andi.
                rows.append(("be16", at + 2, new))
        if extra:
            assert word(seg, extra["select_service"], ">H") == 0x4000
            rows.append(("be16", extra["select_service"], 0))  # Select is no longer a second Service button in TEST
        patches = [(BUTTONS, "Coin and TEST on the same buttons as every other game.", rows)]
        if extra:
            patches.append((EXIT, "Without it the emulator stops when TEST is left.", exit_patch(tid, seg, extra)))
        t = "PPU-%s:\n" % want
        for title, note, rows in patches:
            t += '  "%s":\n    Games:\n      "%s":\n        %s: [ All ]\n' % (title, name, tid)
            t += '    Author: "Psy3d"\n    Notes: "%s"\n    Patch Version: 1.0\n    Patch:\n' % note
            size = {"be32": 10, "be16": 6, "byte": 4}
            t += "".join("      - [ %s, 0x%08x, 0x%0*x ]\n" % (k, at, size[k] - 2, v) for k, at, v in rows)
        blocks.append(t)
        print(tid, prog, "OK", [len(p[2]) for p in patches])
    text = BEGIN + "\n".join(blocks) + END
    if len(sys.argv) < 3:
        print(text)
        return
    old = open(sys.argv[2], encoding="utf-8", newline="").read()
    if BEGIN in old:
        a, b = old.index(BEGIN), old.index(END) + len(END)
        new = old[:a] + text + old[b:]
    else:
        new = old.rstrip("\n") + "\n\n" + text
    open(sys.argv[2], "w", encoding="utf-8", newline="").write(new)


main()
