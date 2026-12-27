"""Card name recipes for the arcade games with a built-in IC card (Dragon Ball Zenkai Battle, Gundam Extreme Vs.
Full Boost), with no game data in them.

The card name editor comes from cAmSX3 by Psy3d (https://github.com/Psy3d/cAmSX3). Its recipe file
(assets/arcade/player_names.json, made by its tools/camsx3/gen_player_names.py) stores, for every name length, the
bytes of the game file's changing region. Those are the game's own bytes, which ARMSX3 never ships. This turns that
file into operations on the player's own game file:

    [dst, src, len]           copy len bytes of the shipped file from src to dst (the data after the name moves)
    [dst, src, n, delta]      the n-byte big-endian number at src in the shipped file, plus delta, written at dst
                              (offsets, sizes and the name's length, which move with it)

plus where the name copies go and the CRC-32C fixups, as before. Bytes before the first LOAD segment (the SELF
header's segment sizes) are left out: the patch never writes them. Every layout is rebuilt from the operations and
checked byte for byte against cAmSX3's recipe before anything is written.

    python3 -I make_card_name_recipes.py <out card_names.json> <romset>=<player_names.json> ...

One input per cAm romset (2.0=... 3.0=...), whose game files differ; a game gets one recipe for each.
"""
import json
import sys

MIN_COPY = 4
SHIFT = range(-64, 65)


def shipped_bytes(g):
    """The shipped file's bytes in the changing region: the PLAYER layout with PLAYER written in (cAmSX3's
    generator checks that applying PLAYER gives back the shipped file). The CRC bytes are left unknown."""
    name = ('ＰＬＡＹＥＲ' if g['fullwidth'] else 'PLAYER').encode()
    lay = g['layouts'][str(len(name))]
    base = {}
    for (s, _), hx in zip(g['runs'], lay['runs']):
        for i, b in enumerate(bytes.fromhex(hx)):
            base[s + i] = b
    for o in lay['names']:
        for i, b in enumerate(name):
            base[o + i] = b
    for c in lay['crc32c']:
        for j in range(4):
            base.pop(c[0] + j, None)
    return base


def encode_layout(g, base, L, lay, first):
    skip = {o + i for o in lay['names'] for i in range(L)} | {c[0] + j for c in lay['crc32c'] for j in range(4)}
    ops = []
    for (s, e), hx in zip(g['runs'], lay['runs']):
        data = bytes.fromhex(hx)
        i = 0
        while i < len(data):
            o = s + i
            if o in skip or o < first or base.get(o) == data[i]:
                i += 1
                continue
            best, best_len = None, 0
            for sh in SHIFT:
                n = 0
                while i + n < len(data) and (o + n) not in skip and base.get(o + n - sh) == data[i + n]:
                    n += 1
                if n > best_len:
                    best, best_len = sh, n
            if best_len >= MIN_COPY:
                ops.append([o, o - best, best_len])
                i += best_len
                continue
            done = False
            for w in (4, 2, 1):
                n = w - (o % w)
                if o + n > e or any((o + k) in skip for k in range(n)):
                    continue
                new = int.from_bytes(data[i:i + n], 'big')
                for sh in [0] + [x for x in SHIFT if x]:
                    old = [base.get(o - sh + k) for k in range(n)]
                    if None in old:
                        continue
                    dv = (new - int.from_bytes(bytes(old), 'big')) % (1 << 8 * n)
                    if dv >= 1 << (8 * n - 1):
                        dv -= 1 << (8 * n)
                    if abs(dv) <= 512:
                        ops.append([o, o - sh, n, dv])
                        i += n
                        done = True
                        break
                if done:
                    break
            if not done:
                raise SystemExit('%s L%d: byte at 0x%x is neither moved nor adjusted' % (g['id'], L, o))
    return ops


def apply_ops(base, ops):
    out = {}
    for op in ops:
        if len(op) == 3:
            dst, src, n = op
            for k in range(n):
                out[dst + k] = base[src + k]
        else:
            dst, src, n, dv = op
            v = (int.from_bytes(bytes(base[src + k] for k in range(n)), 'big') + dv) % (1 << 8 * n)
            for k, b in enumerate(v.to_bytes(n, 'big')):
                out[dst + k] = b
    return out


def main():
    out = {'version': 2, 'games': {}}
    inputs = [a.split('=', 1) for a in sys.argv[2:]]
    for romset, gid, g in ((r, i, g) for r, f in inputs for i, g in json.load(open(f, encoding='utf-8'))['games'].items()):
        g = dict(g, id=gid)
        first = min(s[0] for s in g['segs'])
        base = shipped_bytes(g)
        layouts = {}
        for L, lay in g['layouts'].items():
            L = int(L)
            ops = encode_layout(g, base, L, lay, first)
            # Check: the operations rebuild the layout exactly (outside the name, CRCs and header).
            got = apply_ops(base, ops)
            skip = {o + i for o in lay['names'] for i in range(L)} | {c[0] + j for c in lay['crc32c'] for j in range(4)}
            for (s, e), hx in zip(g['runs'], lay['runs']):
                for i, b in enumerate(bytes.fromhex(hx)):
                    o = s + i
                    if o in skip or o < first:
                        continue
                    if got.get(o, base.get(o)) != b:
                        raise SystemExit('%s L%d: rebuild differs at 0x%x' % (gid, L, o))
            layouts[str(L)] = {'ops': ops, 'names': lay['names'], 'crc32c': lay['crc32c']}
        out['games'].setdefault(gid, []).append({
            'romset': romset, 'file': g['file'], 'size': g['size'], 'md5': g['md5'], 'ppuHash': g['ppuHash'],
            'fullwidth': g['fullwidth'], 'runs': [r for r in g['runs'] if r[1] > first], 'segs': g['segs'],
            'layouts': layouts,
        })
        print(romset, gid, 'layouts', len(layouts), 'ops', sum(len(v['ops']) for v in layouts.values()))
    with open(sys.argv[1], 'w', encoding='utf-8', newline='\n') as f:
        json.dump(out, f, separators=(',', ':'))
        f.write('\n')


if __name__ == '__main__':
    main()
