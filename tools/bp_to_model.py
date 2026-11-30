#!/usr/bin/env python3
"""
Конвертер Axiom blueprint (.bp) -> JSON-модель корабля для мода Sky Traffic.

Использует ТЕ ЖЕ текстуры блоков (minecraft:block/...), поэтому PBR (_n/_s) берётся из
ресурспака автоматически. Соседние одинаковые полные блоки склеиваются в крупные кубы,
скрытые грани не пишутся.

Запуск:  python3 -I bp_to_model.py in.bp out.json
"""
import gzip, json, math, struct, sys, collections

# ---------- чтение .bp ----------
def read_bp(path):
    d = open(path, 'rb').read()
    assert struct.unpack('>I', d[:4])[0] == 0x0AE5BB36, "не Axiom .bp"
    hl = struct.unpack('>I', d[4:8])[0]
    i = 8 + hl
    tl = struct.unpack('>I', d[i:i + 4])[0]
    j = i + 4 + tl
    r = d[j:]
    raw = gzip.decompress(r[4:])
    return parse_nbt(raw)

def parse_nbt(b):
    def rd(p, f):
        s = struct.calcsize(f); return struct.unpack_from(f, b, p)[0], p + s
    def nm(p):
        l, p = rd(p, '>H'); return b[p:p + l].decode('utf8', 'replace'), p + l
    def pl(p, t):
        if t == 1: return rd(p, '>b')
        if t == 2: return rd(p, '>h')
        if t == 3: return rd(p, '>i')
        if t == 4: return rd(p, '>q')
        if t == 5: return rd(p, '>f')
        if t == 6: return rd(p, '>d')
        if t == 7:
            l, p = rd(p, '>i'); return b[p:p + l], p + l
        if t == 8:
            l, p = rd(p, '>H'); return b[p:p + l].decode('utf8', 'replace'), p + l
        if t == 9:
            et, p = rd(p, '>b'); l, p = rd(p, '>i'); out = []
            for _ in range(l):
                v, p = pl(p, et); out.append(v)
            return out, p
        if t == 10:
            out = {}
            while True:
                tt, p = rd(p, '>b')
                if tt == 0: break
                n, p = nm(p); v, p = pl(p, tt); out[n] = v
            return out, p
        if t == 11:
            l, p = rd(p, '>i'); return list(struct.unpack_from('>%di' % l, b, p)), p + 4 * l
        if t == 12:
            l, p = rd(p, '>i'); return list(struct.unpack_from('>%dq' % l, b, p)), p + 8 * l
        raise ValueError(t)
    t, p = rd(0, '>b'); _, p = nm(p)
    return pl(p, t)[0]

def load_blocks(root):
    """-> dict (x,y,z) -> (name, props)"""
    blocks = {}
    for reg in root['BlockRegion']:
        bs = reg['BlockStates']; pal = bs['palette']; data = bs.get('data', [])
        ents = []
        for e in pal:
            if isinstance(e, str):
                ents.append((e, {}))
            else:
                ents.append((e.get('id') or e.get(''), e.get('properties') or {}))
        bits = max(4, math.ceil(math.log2(max(len(pal), 2))))
        per = 64 // bits; mask = (1 << bits) - 1
        for i in range(4096):
            idx = 0
            if data:
                w = data[i // per] & 0xFFFFFFFFFFFFFFFF
                idx = (w >> ((i % per) * bits)) & mask
            name, props = ents[idx]
            block_id = name if ':' in name else 'minecraft:' + name
            # Axiom light blocks are editor helpers, not visible ship geometry.
            if name.endswith('air') or block_id == 'minecraft:light': continue
            blocks[(reg['X'] * 16 + (i & 15), reg['Y'] * 16 + (i >> 8) & 15, reg['Z'] * 16 + ((i >> 4) & 15))] = (name.split(':')[-1], props, block_id)
    return blocks

# ---------- геометрия блоков ----------
FACING = {'north': (0, -1), 'south': (0, 1), 'west': (-1, 0), 'east': (1, 0)}
LEFT = {'north': (-1, 0), 'south': (1, 0), 'east': (0, -1), 'west': (0, 1)}

def base_material(name):
    for suf in ('_stairs', '_slab', '_wall'):
        if name.endswith(suf): return name[:-len(suf)]
    return name

def boxes_for(name, props):
    """Список (x0,y0,z0,x1,y1,z1) внутри ячейки 0..1."""
    if name.endswith('_slab'):
        t = props.get('type', 'bottom')
        return [(0, 0, 0, 1, 1, 1)] if t == 'double' else [(0, .5, 0, 1, 1, 1)] if t == 'top' else [(0, 0, 0, 1, .5, 1)]
    if name.endswith('_stairs'):
        top = props.get('half') == 'top'
        f = props.get('facing', 'north'); shape = props.get('shape', 'straight')
        y0, y1 = (.5, 1) if top else (0, .5)       # базовая плита
        sy0, sy1 = (0, .5) if top else (.5, 1)     # ступень
        out = [(0, y0, 0, 1, y1, 1)]
        fx, fz = FACING[f]; lx, lz = LEFT[f]
        def quarter(front, left):  # front: +1 фронт / -1 тыл, left: +1 лево / -1 право
            cx = .5 + .25 * (fx * front + lx * left); cz = .5 + .25 * (fz * front + lz * left)
            return (cx - .25, sy0, cz - .25, cx + .25, sy1, cz + .25)
        q = {'straight': [(1, 1), (1, -1)], 'outer_left': [(1, 1)], 'outer_right': [(1, -1)],
             'inner_left': [(1, 1), (1, -1), (-1, 1)], 'inner_right': [(1, 1), (1, -1), (-1, -1)]}[shape]
        return out + [quarter(a, b) for a, b in q]
    if name.endswith('_wall'):
        out = [(.25, 0, .25, .75, 1, .75)]
        arms = {'north': (.3125, 0, 0, .6875, 0, .5), 'south': (.3125, 0, .5, .6875, 0, 1),
                'west': (0, 0, .3125, .5, 0, .6875), 'east': (.5, 0, .3125, 1, 0, .6875)}
        for k, (x0, _, z0, x1, _, z1) in arms.items():
            v = props.get(k, 'none')
            if v != 'none': out.append((x0, 0, z0, x1, .875 if v == 'low' else 1, z1))
        return out
    return [(0, 0, 0, 1, 1, 1)]

def is_full(name, props):
    return boxes_for(name, props) == [(0, 0, 0, 1, 1, 1)]

TRANSLUCENT = ('glass',)
EMISSIVE = ('sea_lantern', 'glowstone', 'shroomlight', 'froglight', 'lantern')

WOODS = ('oak', 'spruce', 'birch', 'jungle', 'acacia', 'dark_oak', 'mangrove', 'cherry',
         'pale_oak', 'bamboo', 'crimson', 'warped')

def tex_of(name, block_id=None):
    namespace = block_id.split(':', 1)[0] if block_id and ':' in block_id else 'minecraft'
    b = base_material(name)
    if b in WOODS: b += '_planks'   # warped_slab -> warped_planks
    return namespace + ':block/' + b

# ---------- сборка кубов ----------
def build(blocks):
    mn = [min(k[a] for k in blocks) for a in range(3)]
    mx = [max(k[a] for k in blocks) for a in range(3)]
    full = {k: v for k, v in blocks.items() if is_full(v[0], v[1])}
    cubes = []
    # 1) частичные блоки (плиты, ступени, стены) по одному
    for k, (name, props, block_id) in blocks.items():
        if k in full: continue
        for b in boxes_for(name, props):
            cubes.append({'from': [k[0] + b[0], k[1] + b[1], k[2] + b[2]],
                          'to': [k[0] + b[3], k[1] + b[4], k[2] + b[5]],
                          'name': name, 'block': block_id, 'properties': props})
    # 2) полные блоки: жадное объединение в параллелепипеды по материалу
    seen = set()
    for k in sorted(full, key=lambda c: (c[1], c[2], c[0])):
        if k in seen: continue
        m = full[k]; x, y, z = k
        x1 = x
        while full.get((x1 + 1, y, z)) == m and (x1 + 1, y, z) not in seen: x1 += 1
        z1 = z
        def row_ok(zz):
            return all(full.get((xx, y, zz)) == m and (xx, y, zz) not in seen for xx in range(x, x1 + 1))
        while row_ok(z1 + 1): z1 += 1
        y1 = y
        def layer_ok(yy):
            return all(full.get((xx, yy, zz)) == m and (xx, yy, zz) not in seen
                       for xx in range(x, x1 + 1) for zz in range(z, z1 + 1))
        while layer_ok(y1 + 1): y1 += 1
        for xx in range(x, x1 + 1):
            for yy in range(y, y1 + 1):
                for zz in range(z, z1 + 1): seen.add((xx, yy, zz))
        cubes.append({'from': [x, y, z], 'to': [x1 + 1, y1 + 1, z1 + 1],
                      'name': m[0], 'block': m[2], 'properties': m[1]})
    # 2b) общее слияние: одинаковые по сечению и материалу кубы, касающиеся гранью
    cubes = merge_touching(cubes)
    # 3) скрытые грани и атрибуты
    def covered(c, axis, side):
        a, b = [i for i in range(3) if i != axis]
        pos = int(round(c['to'][axis])) if side > 0 else int(round(c['from'][axis])) - 1
        if abs((c['to'][axis] if side > 0 else c['from'][axis]) - round(c['to'][axis] if side > 0 else c['from'][axis])) > 1e-9:
            return False
        for u in range(int(math.floor(c['from'][a])), int(math.ceil(c['to'][a]))):
            for v in range(int(math.floor(c['from'][b])), int(math.ceil(c['to'][b]))):
                cell = [0, 0, 0]; cell[axis] = pos; cell[a] = u; cell[b] = v
                n = full.get(tuple(cell))
                if n is None: return False
                if any(t in c['name'] for t in TRANSLUCENT) and n[0] != c['name']: return False
        return True
    FN = [('west', 0, -1), ('east', 0, 1), ('down', 1, -1), ('up', 1, 1), ('north', 2, -1), ('south', 2, 1)]
    out = []
    for c in cubes:
        faces = [n for n, ax, sd in FN if not covered(c, ax, sd)]
        if not faces: continue
        e = {'from': [round(v - mn[i], 4) for i, v in enumerate(c['from'])],
             'to': [round(v - mn[i], 4) for i, v in enumerate(c['to'])],
             'tex': tex_of(c['name'], c.get('block')), 'faces': faces,
             'block': c.get('block', 'minecraft:' + c['name']),
             'properties': c.get('properties', {})}
        if any(t in c['name'] for t in TRANSLUCENT): e['translucent'] = True
        if any(t in c['name'] for t in EMISSIVE): e['emissive'] = True
        out.append(e)
    size = [mx[i] - mn[i] + 1 for i in range(3)]
    return out, size, mn

def merge_touching(cubes):
    changed = True
    while changed:
        changed = False
        for ax in range(3):
            o = [i for i in range(3) if i != ax]
            groups = collections.defaultdict(list)
            for c in cubes:
                key = (c.get('block', c['name']), json.dumps(c.get('properties', {}), sort_keys=True),
                       tuple(round(c['from'][i], 4) for i in o), tuple(round(c['to'][i], 4) for i in o))
                groups[key].append(c)
            res = []
            for g in groups.values():
                g.sort(key=lambda c: c['from'][ax])
                cur = dict(g[0], **{'from': list(g[0]['from']), 'to': list(g[0]['to'])})
                for c in g[1:]:
                    if abs(c['from'][ax] - cur['to'][ax]) < 1e-9:
                        cur['to'][ax] = c['to'][ax]; changed = True
                    else:
                        res.append(cur); cur = dict(c, **{'from': list(c['from']), 'to': list(c['to'])})
                res.append(cur)
            cubes = res
    return cubes

def main(src, dst):
    root = read_bp(src)
    blocks = load_blocks(root)
    cubes, size, mn = build(blocks)
    axis = max(range(3), key=lambda i: size[i] if i != 1 else -1)
    inventory = collections.Counter(
        (block_id, json.dumps(props, sort_keys=True))
        for _, props, block_id in blocks.values()
    )
    block_inventory = [
        {'block': block_id, 'properties': json.loads(properties), 'count': count}
        for (block_id, properties), count in sorted(inventory.items())
    ]
    # Keep every original block instance and its full state. The client now asks
    # Minecraft's own model baker for the real geometry and face sprites.
    block_instances = [
        {
            'at': [round(k[i] - mn[i], 4) for i in range(3)],
            'block': block_id,
            'properties': props,
        }
        for k, (_, props, block_id) in sorted(blocks.items())
    ]
    model = {
        'format': 'skytraffic-model-1', 'source': src.split('/')[-1],
        'size': size, 'lengthAxis': 'xyz'[axis], 'blockCount': len(blocks),
        'blockInventory': block_inventory, 'blockInstances': block_instances, 'cubes': cubes,
    }
    json.dump(model, open(dst, 'w'), separators=(',', ':'))
    faces = sum(len(c['faces']) for c in cubes)
    mats = collections.Counter(c['tex'] for c in cubes)
    print(f"{src.split('/')[-1]}: размер {size[0]}x{size[1]}x{size[2]} блоков, длинная ось {'xyz'[axis]}, "
          f"блоков {len(blocks)} -> кубов {len(cubes)}, граней {faces} "
          f"(без оптимизации ~{len(blocks) * 6} граней)")
    print("  текстуры:", ', '.join(f"{k.split('/')[-1]}:{v}" for k, v in mats.most_common()))

if __name__ == '__main__':
    main(sys.argv[1], sys.argv[2])
