r"""Make the Sailor Zombie patches in canary_patches.yml, and check them against the user's own games.

  py -I gen_szakb_patches.py <canary_patches.yml or -> <SZAKB0000 USRDIR folder> [more folders]

Two things, both found with the game running on a real PS3 (2026-12-25):

QUEUES  The game creates its SPURS job queues with busy waiting on (li r4,1 before each of the 4 calls of
        cellSpursJobQueueAttributeSetDoBusyWaiting). Idle SPUs then poll without end: free on a PS3, a CPU
        core's work here. li r4,0 lets the SPURS library put them to sleep and wake them on a push.
PACE    It is a 30 fps game (swap interval 2). It waits (interval - 1.5) refreshes after a flip and leaves the
        rest to the flip itself, which on a PS3 waits for the vblank. Frame limit Auto does not wait there,
        so the game ran at double speed. 1.5 -> 0.6 makes the game wait for both refreshes itself.
        With PS3 Native the flip does wait: there the word must be 1.5, or it would run at 20 fps.
NATIVE  Romset 3.0 programs from 2026-12-25 on have both changes inside. This puts 1.5 back in them, for PS3 Native.

com.armsx3.SailorZombiePace picks PACE or NATIVE at boot. Every program below must be found in the folders
given, with the expected words, or nothing is written.
"""
import glob
import hashlib
import os
import struct
import sys

QUEUES = "Arcade: idle SPUs sleep (job queues without busy waiting)"
PACE = "Arcade: the game's own 30 fps with Frame Limit Auto"
NATIVE = "Arcade: the game's own 30 fps with PS3 Native"
BEGIN, END = "# --- Sailor Zombie (gen_szakb_patches.py) ---\n", "# --- end of Sailor Zombie ---\n"
CALLS, WAIT = (0x18834, 0x18E3C, 0x4C85C, 0x4CD94), 0xC989F8
BUSY, IDLE, F1_5, F0_6 = 0x38800001, 0x38800000, 0x3FC00000, 0x3F19999A

OLD = {  # as the game shipped
    "c96ab67147fe37d736bc1c08b11f2a5cdd37bb5a": "2.0 EBOOT",
    "e580c9109fa424baba6c92c2fcba0d364ee1fcde": "2.0 EBOOT_CrosshairHoldHack",
    "6430e85aa719a293fdac47a8fbcb38ed878d961b": "3.0 EBOOT, before 2026-12-25",
    "af53d92c66b78a7819a5c67d664be5fa6deb3cc7": "3.0 EBOOT_1P_Mouse_2P_Pad, before 2026-12-25",
    "b0754e4d6eb34d3b09504e1e90355e7dd0859e9c": "3.0 EBOOT_2P_2Pads, before 2026-12-25",
    "739736da6156a7f702795ab860fc782f06b4bfae": "3.0 EBOOT_2P_Mouse, before 2026-12-25",
    "f408ade54655854ea1da7ccc78708543bfcfa139": "3.0 EBOOT_NoCrosshairResetHack, before 2026-12-25",
}
NEW = {  # both changes inside
    "9c9c39c7393fc42af35ab2b6a5aa0952da00d327": "3.0 EBOOT",
    "1f40d543cdd3257dfd537f828646c0a850259aea": "3.0 EBOOT_1P_Mouse_2P_Pad",
    "3a06abcc6f4cf99f1c9b63007daa6e04325152a1": "3.0 EBOOT_2P_2Pads",
    "e11a0f4455f926e95ab3efc69d2facdd84471f6b": "3.0 EBOOT_2P_Mouse",
    "c7e731bc7f9ff9562d50dafab318f5f87b1242b5": "3.0 EBOOT_NoCrosshairResetHack",
}


def load(path):
    """(hash the way RPCS3 makes it, the 5 words), or None when it is not a plain ELF file."""
    d = open(path, "rb").read()
    if d[:4] != b"\x7fELF":
        return None
    ph, n, h, seg = struct.unpack_from(">Q", d, 0x20)[0], struct.unpack_from(">H", d, 0x38)[0], hashlib.sha1(), []
    for i in range(n):
        t, fl, off, va, _, fs, ms, _ = struct.unpack_from(">IIQQQQQQ", d, ph + i * 56)
        h.update(struct.pack(">II", t, fl))
        if t == 1 and ms:
            h.update(struct.pack(">QQ", va, ms) + d[off:off + fs])
            seg.append((va, off, fs))
    words = [next(struct.unpack_from(">I", d, off + at - va)[0] for va, off, fs in seg if va <= at < va + fs)
             for at in CALLS + (WAIT,)]
    return h.hexdigest(), words


def block(title, note, rows):
    return ('  "%s":\n    Games:\n      "Sailor Zombie":\n        SZAKB0000: [ All ]\n    Author: "Psy3d"\n'
            '    Notes: "%s"\n    Patch Version: 1.0\n    Patch:\n' % (title, note)
            + "".join("      - [ be32, 0x%08x, 0x%08x ]\n" % r for r in rows))


def main():
    found = {}
    for folder in sys.argv[2:]:
        for path in glob.glob(os.path.join(folder, "EBOOT*.BIN")):
            got = load(path)
            if got:
                found[got[0]] = got[1]
    for table, call, wait in ((OLD, BUSY, F1_5), (NEW, IDLE, F0_6)):
        for h, name in table.items():
            assert found.get(h) == [call] * 4 + [wait], (name, h, found.get(h))
            print("OK", h, name)
    out = []
    for h, name in OLD.items():
        out.append("# %s\nPPU-%s:\n" % (name, h)
                   + block(QUEUES, "Less heat: SPUs with nothing to do sleep.", [(a, IDLE) for a in CALLS])
                   + block(PACE, "Switched by the app: on, unless Frame Limit is PS3 Native.", [(WAIT, F0_6)]))
    for h, name in NEW.items():
        out.append("# %s\nPPU-%s:\n" % (name, h)
                   + block(NATIVE, "Switched by the app: off, unless Frame Limit is PS3 Native.", [(WAIT, F1_5)]))
    text = BEGIN + "\n".join(out) + END
    if sys.argv[1] == "-":
        print(text)
        return
    old = open(sys.argv[1], encoding="utf-8", newline="").read()
    if BEGIN in old:
        a, b = old.index(BEGIN), old.index(END) + len(END)
        new = old[:a] + text + old[b:]
    else:
        new = old.rstrip("\n") + "\n\n" + text
    open(sys.argv[1], "w", encoding="utf-8", newline="").write(new)


main()
