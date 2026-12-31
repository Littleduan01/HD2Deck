"""Read the pinned R3.1 world and verify the five consoles, approach and camera.

Run with Python 3.10+ from any working directory. No extracted save, editor files,
external art, NBT module or live server is needed. --check leaves the tree untouched.
"""

import argparse
from collections import Counter, deque
from dataclasses import dataclass
import hashlib
import io
import itertools
import json
import math
from pathlib import Path
import struct
from xml.sax.saxutils import escape
from zipfile import ZipFile
import zlib

DECK = Path(__file__).resolve().parents[1]
ARCHIVE = DECK.parents[1] / "maps/expedition-deck/R3.1/Eclipse-R3.1-World.zip"
OUTPUT = DECK / "results/starmap"
EXPECTED = "52754e65a86edfd787a692d0c20e90e9bb873c0fd2f48a040d7d085ae68233ba"
TAGS = {"eclipse_r3", "map", "map_rigid"}
PLATES = (32156, 32158, 32159, 32161, 32163)
UP = (0, 1, 0)
BALL = (42.5, 75.55, 26.5)
RADIUS, ENVELOPE = 1.48, 3.05
HIT_HALF = (.61, .115, .32)  # local X (tangent), Y (normal), Z (slope)
LIFT = .25
LOOK_AT = (42.5, 74.9, 26.5)
ASPECTS = (16/9, 4/3, 21/9)
SCALE = 1.50
WIDTH, HEIGHT, EYE = (.60*SCALE, 1.80*SCALE, 1.62*SCALE)
REACH = 3.10


def require(condition, message):
    if not condition:
        raise ValueError(message)


def decode(raw):
    """NBT reader for this Java 1.21.1 world. This input contains ASCII tag names."""
    stream = io.BytesIO(raw)

    def number(fmt):
        return struct.unpack(">" + fmt, stream.read(struct.calcsize(">" + fmt)))[0]

    def string():
        return stream.read(number("H")).decode()

    def value(tag):
        if 1 <= tag <= 6:
            return number("bhiqfd"[tag - 1])
        if tag == 7:
            return stream.read(number("i"))
        if tag == 8:
            return string()
        if tag == 9:
            element = number("B")
            return [value(element) for _ in range(number("i"))]
        if tag == 10:
            obj = {}
            while item := number("B"):
                key = string()
                obj[key] = value(item)
            return obj
        if tag in (11, 12):
            n = number("i")
            return struct.unpack(f">{n}{'i' if tag == 11 else 'Q'}", stream.read(n * (4 if tag == 11 else 8)))
        raise ValueError(f"Unexpected tag {tag}")

    require(number("B") == 10, "Invalid root compound")
    string()
    root = value(10)
    require(not stream.read(1) and root["DataVersion"] == 3955, "Expected MC 1.21.1")
    return root


def chunks(region):
    for pos in range(0, 4096, 4):
        offset = (int.from_bytes(region[pos:pos+4], "big") >> 8) * 4096
        if offset:
            size, kind = struct.unpack_from(">IB", region, offset)
            require(kind == 2, "Expected zlib")
            yield decode(zlib.decompress(region[offset+5:offset+4+size]))


def read_blocks(region, stairs):
    blocks = {}
    for chunk in chunks(region):
        for section in chunk["sections"]:
            states = section["block_states"]
            palette = [b["Name"].removeprefix("minecraft:") for b in states["palette"]]
            bits = max(4, (len(palette) - 1).bit_length())
            stride = 64 // bits
            for i in range(4096):
                index = 0 if len(palette) == 1 else states["data"][i//stride] >> (i % stride * bits)
                index &= (1 << bits) - 1
                kind = palette[index]
                if kind != "air":
                    xyz = (chunk["xPos"] * 16 + i % 16, section["Y"] * 16 + i // 256,
                           chunk["zPos"] * 16 + (i // 16) % 16)
                    blocks[xyz] = kind
                    if kind.endswith("_stairs"):
                        props = states["palette"][index]["Properties"]
                        if props["half"] == "bottom":
                            require(props["shape"] == "straight", "Only straight stairs supported")
                            stairs[xyz] = props["facing"]
    return blocks


def add(a, b):
    return tuple(x + y for x, y in zip(a, b))


def sub(a, b):
    return tuple(x - y for x, y in zip(a, b))


def scale(a, s):
    return tuple(x * s for x in a)


def unit(a):
    return scale(a, 1 / math.hypot(*a))


def dot(a, b):
    return sum(x * y for x, y in zip(a, b))


def cross(a, b):
    return tuple(a[i-2]*b[i-1] - a[i-1]*b[i-2] for i in range(3))


def rotate(q, v):
    t = scale(cross(q[:3], v), 2)
    return add(v, add(scale(t, q[3]), cross(q[:3], t)))


def horizontal(v):
    return (v[0], 0, v[2])


@dataclass
class Box:
    model: int
    index: int
    centre: tuple
    axes: tuple
    half: tuple

    def point(self, xyz):
        result = self.centre
        for axis, value in zip(self.axes, xyz):
            result = add(result, scale(axis, value))
        return result

    def corners(self):
        return [self.point(tuple(sign * h for sign, h in zip(signs, self.half)))
                for signs in itertools.product((-1, 1), repeat=3)]


def geometry(items, pack):
    paper = json.loads(pack.read("assets/minecraft/models/item/paper.json"))
    overrides = {o["predicate"]["custom_model_data"]: o["model"] for o in paper["overrides"]}
    parts = []
    for entity in items:
        require(entity["id"] == "minecraft:item_display"
                and entity["item"]["id"] == "minecraft:paper" and entity["item_display"] == "none"
                and entity["billboard"] == "fixed" and entity["Rotation"] == [0, 0], "Invalid map carrier")
        model = entity["item"]["components"]["minecraft:custom_model_data"]
        namespace, path = overrides[model].split(":")
        elements = json.loads(pack.read(f"assets/{namespace}/models/{path}.json"))["elements"]
        transform = entity["transformation"]
        r, l = transform["right_rotation"], transform["left_rotation"]
        offset = add(entity["Pos"], transform["translation"])
        # ItemDisplay.NONE includes the vanilla item basis (Y rotation by pi).
        # Apply both display quaternions, non-normalized model scale and translation.
        basis = ((-1, 0, 0), UP, (0, 0, -1))
        axes = tuple(rotate(l, tuple(k*s for k, s in zip(rotate(r, v), transform["scale"]))) for v in basis)
        for i, element in enumerate(elements):
            require("rotation" not in element, "Unexpected per-element rotation")
            lo, hi = element["from"], element["to"]
            mid = offset
            for a, x, y in zip(axes, lo, hi):
                mid = add(mid, scale(a, (x + y - 16) / 32))
            half = tuple((y-x) * math.hypot(*a) / 32 for a, x, y in zip(axes, lo, hi))
            parts.append(Box(model, i, mid, tuple(map(unit, axes)), half))
    return sorted(parts, key=lambda p: (p.model, p.index))


def read_geometry(entities, pack):
    table = [e for e in entities if TAGS == set(e.get("Tags", []))]
    require(len(table) == 37, "Expected 37 map displays")
    centre = tuple(table[0]["Pos"])
    require(centre == (42.5, 72.2, 26.5) and all(tuple(e["Pos"]) == centre for e in table),
            "Unexpected table anchor")
    parts = geometry(table, pack)
    require(len(parts) == 188 and {p.model for p in parts} == set(range(32138, 32175)),
            "Unexpected table geometry")
    return centre, parts


def intersect(origin, delta, lo, hi):
    """First intersection with a closed AABB on the segment t=0..1."""
    t0, t1 = 0., 1.
    for p, d, low, high in zip(origin, delta, lo, hi):
        if abs(d) < 1.e-10:
            if not low <= p <= high:
                return None
        else:
            a, b = (low - p) / d, (high - p) / d
            t0, t1 = max(t0, min(a, b)), min(t1, max(a, b))
            if t0 > t1:
                return None
    return t0


def obstruction(start, end, blocks, pad=0.):
    ranges = [range(math.floor(min(a, b) - pad), math.floor(max(a, b) + pad) + 1)
              for a, b in zip(start, end)]
    delta = sub(end, start)
    for xyz in itertools.product(*ranges):
        if blocks.get(xyz) in (None, "light"):
            continue
        if intersect(start, delta, tuple(x-pad for x in xyz), tuple(x+1+pad for x in xyz)) is not None:
            return xyz
    return None


def ray(eye, aim, panel, blocks):
    local = tuple(dot(sub(eye, panel.centre), v) for v in panel.axes)
    delta = tuple(dot(sub(aim, eye), v) for v in panel.axes)
    t = intersect(local, delta, scale(HIT_HALF, -1), HIT_HALF)
    require(t is not None, "Panel missed")
    hit = add(eye, scale(sub(aim, eye), t))
    return hit, obstruction(eye, hit, blocks)


def clearance(point, blocks):
    return min(math.sqrt(sum(max(v-p, p-1-v, 0.)**2 for v, p in zip(xyz, point)))
               for xyz, kind in blocks.items() if kind != "light" and math.dist(point, xyz) < 5)


def camera(eye, aspect=16/9):
    back = unit(horizontal(sub(eye, BALL)))
    right = cross(UP, back)
    side = 1.10 * max(.45, min(1., aspect / (16/9)))
    return add(add(eye, scale(back, 1.60)), add(scale(right, side), (0, LIFT, 0)))


def project(eye, target, aspect, fov):
    forward = unit(sub(target, eye))
    right = unit(cross(forward, UP))
    up = cross(right, forward)
    focal = .5 / math.tan(math.radians(fov * .5))

    def screen(point):
        relative = sub(point, eye)
        depth = dot(relative, forward)
        return (.5 + dot(relative, right)*focal/(depth*aspect), .5 - dot(relative, up)*focal/depth, depth)
    return screen


def camera_fov(cam):
    d = math.dist(cam, BALL)
    tangent = RADIUS / (.55 * math.sqrt(max(.1, d*d - RADIUS*RADIUS)))
    return max(36., min(54., 2*math.degrees(math.atan(tangent))))


def composition(eye, aspect):
    at = camera(eye, aspect)
    fov = camera_fov(at)
    screen = project(at, LOOK_AT, aspect, fov)
    tilt = math.acos(dot(unit(sub(BALL, at)), unit(sub(LOOK_AT, at))))
    half = math.asin(RADIUS / math.dist(at, BALL))
    top, bottom = [.5 - .5*math.tan(t)/math.tan(math.radians(fov/2)) for t in (tilt+half, tilt-half)]
    require(0 < top < bottom < 1 and 0 < screen(eye)[0] < .5 and 0 < screen(eye)[1] < 1,
            "Clipped frame")
    return {
        "fov": fov, "head_top_uv": screen(add(eye, (0, HEIGHT-EYE, 0)))[:2],
        "eye_uv": screen(eye)[:2], "centre_uv": screen(BALL)[:2], "globe_vertical_interval": [top, bottom]
    }


def sightline(parts):
    # Check a lower bound on the clearance of *every* ray to the sphere.
    # Above the bottom of the globe, any line to it remains above the lower
    # of the two heights. Below it, use the tangent slope and at least d-r
    # horizontal travel. A box reaches max(height + slope * r) at a vertex.
    fixed = [p for p in parts if p.model < 32164 and not (p.model == 32154 and p.index >= 5)]
    points = [(p.model, math.hypot(*horizontal(sub(v, BALL))), v[1]) for p in fixed for v in p.corners()]
    minimum = float("inf")
    coverage, fovs = [], []
    for i, aspect in itertools.product(range(50), ASPECTS):
        eye = (42.5, 72+EYE, 26.5+3.95+i*.05)
        at = camera(eye, aspect)
        d = math.hypot(*horizontal(sub(at, BALL)))
        slope = math.tan(math.atan2(BALL[1]-at[1], d) - math.asin(RADIUS/math.dist(at, BALL)))
        if slope > 0:
            margin, carrier = min((at[1] + slope*(d-r) - y, cmd) for cmd, r, y in points)
        else:
            margin, carrier = min((BALL[1] - RADIUS - y, cmd) for cmd, _, y in points)
        if margin < minimum:
            minimum = margin
            nearest = dict(model=carrier, standing_radius=3.95+i*.05, aspect=aspect)
        shot = composition(eye, aspect)
        top, bottom = shot["globe_vertical_interval"]
        fovs.append(shot["fov"])
        coverage.append(bottom-top)
    require(minimum > 0, "A console can clip the selected globe")
    return {"samples": len(coverage), "min_clearance_above_static_table": minimum, "worst_case": nearest,
            "diameter_fraction": [min(coverage), max(coverage)], "vertical_fov": [min(fovs), max(fovs)]}


def measure(panel, blocks):
    radial = unit(horizontal(sub(panel.centre, BALL)))
    tangent = cross(UP, radial)
    angle = math.degrees(math.atan2(radial[0], radial[2]))
    require(abs(dot(panel.axes[0], tangent)-1) < 1.e-5, "Wrong console orientation")
    require(abs(dot(panel.axes[1], UP)-math.cos(math.radians(24))) < 1.e-5, "Console angle")
    require(math.dist(panel.half, (.578125, .078125, .28125)) < 1.e-5, "Console bounds")

    def standing(r, side):
        return add((42.5, 72., 26.5), add(scale(radial, math.sqrt(r*r-side*side)), scale(tangent, side)))

    feet = standing(5., 0.)
    eye = add(feet, (0., EYE, 0.))
    cam = camera(eye)
    hit, block = ray(eye, panel.centre, panel, blocks)
    require(block is None, f"Obstructed centre on {panel.model}")
    yaw = math.degrees(math.atan2(radial[0], -radial[2]))
    pitch = math.degrees(math.atan2(eye[1]-panel.centre[1], math.hypot(*horizontal(sub(eye, panel.centre)))))
    coords = {str(round(a, 4)): composition(eye, a) for a in ASPECTS}
    # Sample the real inclined top (not an axis-aligned outline on the barrier).
    obstructed, embedded, edge_blocks = Counter(), Counter(), Counter()
    edge_eyes = [add(standing(r, side), (0., EYE, 0.))
                 for r, side in itertools.product((3.95, 4.55, 5.35, 6.40), (-1.65, 0., 1.65))]
    for u, v in itertools.product(range(-10, 11), repeat=2):
        aim = panel.point((u * panel.half[0] / 10, panel.half[1], v * panel.half[2] / 10))
        xyz = tuple(map(math.floor, aim))
        if blocks.get(xyz) == "barrier":
            embedded[str(xyz)] += 1
        _, cube = ray(eye, aim, panel, blocks)
        if cube is not None:
            obstructed[str(cube)] += 1
        for other in edge_eyes:
            edge_hit, cube = ray(other, aim, panel, blocks)
            if cube is not None and math.dist(edge_hit, other) <= REACH:
                edge_blocks[str(cube)] += 1
    grid = Counter()
    witnesses, blocked, distant = {}, [], []
    for i, j in itertools.product(range(50), range(-11, 12)):
        pos = standing(3.95 + .05*i, .15*j)
        origin = add(pos, (0, EYE, 0))
        distance = math.dist(origin, panel.centre)
        if distance > REACH:
            grid["out_of_reach"] += 1
            distant.append(dict(feet=pos, radius=3.95 + .05*i, lateral=.15*j, centre_distance=distance))
            continue
        wall = obstruction(add(pos, (0, WIDTH/2+.001, 0)), add(pos, (0, HEIGHT-WIDTH/2-.001, 0)),
                           blocks, WIDTH/2)
        if wall:
            grid["blocked_body"] += 1
            blocked.append(dict(feet=pos, radius=3.95 + .05*i, lateral=.15*j, wall=wall,
                                type=blocks[wall]))
            continue
        if (math.floor(pos[0]), 71, math.floor(pos[2])) not in blocks:
            grid["no_deck"] += 1
            continue
        _, wall = ray(origin, panel.centre, panel, blocks)
        if wall:
            grid["blocked_aim"] += 1
            witnesses.setdefault("blocked_aim", dict(feet=pos, wall=wall))
            continue
        candidate = camera(origin)
        wall = obstruction(origin, candidate, blocks, .15)
        if wall:
            grid["shorten_camera"] += 1
            witnesses.setdefault("shorten_camera", dict(feet=pos, wall=wall))
        else:
            grid["clear"] += 1
    require(obstruction(eye, cam, blocks, .15) is None, "Blocked camera motion")
    require(obstruction(cam, BALL, blocks) is None, "Blocked globe centre")
    return {
        "cmd": panel.model, "azimuth_from_positive_z": angle, "centre": panel.centre,
        "normal": panel.axes[1], "top_face": panel.point((0., panel.half[1], 0.)),
        "feet": feet, "eye": eye, "yaw_pitch": [yaw, pitch], "hit": hit,
        "floor": blocks[(math.floor(feet[0]), 71, math.floor(feet[2]))],
        "camera_16_9": cam, "camera_clearance": clearance(cam, blocks), "screen": coords,
        "embedded_top_samples_of_441": dict(embedded),
        "occluded_top_rays_of_441": sum(obstructed.values()), "occluders": dict(obstructed),
        "occluded_in_range_obb_rays_of_5292": dict(edge_blocks),
        "stance_grid": dict(grid), "blocked_stance_samples": blocked,
        "out_of_reach_samples": distant, "examples": witnesses
    }


# Floor blocks in world coordinates. These are the original 24 R3 checkpoints
# shifted by the map placement offset, plus the approach cells for the five faces.
CHECKPOINTS = {
    "lower_hangar": (50, 65, 113), "folded_craft": (42, 65, 121), "shuttle": (42, 65, 147),
    "landing_left": (33, 70, 95), "landing_right": (51, 70, 95), "lobby": (42, 72, 77),
    "landing": (42, 72, 86), "console_room": (13, 72, 75), "cryo": (62, 70, 100),
    "armory": (38, 72, 59), "communications": (46, 72, 59), "catwalk": (42, 72, 43),
    "table_near": (42, 71, 32), "table_far": (42, 71, 21), "port_side": (36, 71, 26),
    "starboard_side": (48, 71, 26), "maintenance": (29, 68, 40),
    "starboard_pit": (54, 68, 36), "operators": (51, 68, 46),
    "pod_A": (32, 73, 20), "pod_B": (38, 73, 16), "pod_C": (46, 73, 16),
    "pod_D": (52, 73, 20), "bow": (42, 72, 6),
}
DECK_MATERIALS = set("""
polished_andesite smooth_stone iron_block sea_lantern gray_wool ochre_froglight
polished_deepslate polished_basalt cyan_terracotta light_gray_concrete gray_concrete
waxed_weathered_copper_bulb black_concrete red_concrete white_concrete yellow_terracotta
yellow_concrete polished_blackstone netherite_block lodestone polished_tuff deepslate_bricks
deepslate_tiles
""".split())
DIRECTIONS = {(0, 1): "south", (0, -1): "north", (1, 0): "east", (-1, 0): "west"}


def routes(blocks, stairs, entities, consoles):
    """Conservative cardinal walk graph, without jumping, crouching or lift motion."""
    pods = []
    for entity in entities:
        if entity["id"] != "minecraft:item_display":
            continue
        if entity["item"]["components"]["minecraft:custom_model_data"] == 32100:
            forward = rotate(entity["transformation"]["left_rotation"], (0, 0, -1))
            pods.append((entity["Pos"], forward, cross(UP, forward)))
    require(len(pods) == 4, "Cannot identify the four drop-bay footprints")

    def floor(p):
        x, y, z = p
        if not (64 <= y <= 73 and 1 <= x <= 83 and 3 <= z < 177):
            return False
        if (x-42)**2 + (z-26)**2 < 4.35**2:
            return False
        for pos, forward, tangent in pods:
            rel = (x+.5-pos[0], 0, z+.5-pos[2])
            if abs(dot(rel, tangent)) < 3.25 and -5.0 < dot(rel, forward) < 3.1:
                return False
        if blocks[p] == "barrier":  # only the stationary return lift is a floor
            return y == 72 and 38 <= x <= 46 and 87 <= z <= 93
        return p in stairs or blocks[p] in DECK_MATERIALS

    def air(*xyz):
        return blocks.get(xyz) in (None, "light")

    floors = [p for p in blocks if floor(p)]

    def flood(width, height):
        # Both widths stay within one cell on a centred cardinal walk. Use the
        # higher floor's full head clearance on both sides of each stair edge.
        require(width < 1, "Width exceeds single-cell corridor model")
        cells = math.ceil(height)
        clear = {(x, y, z) for x, y, z in floors if all(air(x, y+h, z) for h in range(1, cells+1))}
        start = CHECKPOINTS["cryo"]
        require(start in clear, "Blocked cryopod exit")
        seen, todo = {start: 0}, deque([start])
        while todo:
            cur = x, y, z = todo.popleft()
            for (dx, dz), forward in DIRECTIONS.items():
                back = DIRECTIONS[-dx, -dz]
                for dy in (0, 1, -1):
                    nxt = (x+dx, y+dy, z+dz)
                    if nxt not in clear or nxt in seen:
                        continue
                    if dy == 0 and (stairs.get(cur) == back or stairs.get(nxt) == forward):
                        continue
                    if dy == 1 and (stairs.get(nxt) != forward or not air(x, y+cells+1, z)):
                        continue
                    if dy == -1 and (stairs.get(cur) != back or not air(x+dx, y+cells, z+dz)):
                        continue
                    seen[nxt] = seen[cur] + 1
                    todo.append(nxt)
        return seen

    checkpoints = CHECKPOINTS.copy()
    for d in consoles:
        x, y, z = d["feet"]
        cell = math.floor(x), int(y)-1, math.floor(z)
        # The short walk from that cell centre must reach the exact standing
        # point without touching any physical block at scaled body height.
        for h in (WIDTH/2 + .001, HEIGHT - WIDTH/2 - .001):
            require(obstruction((cell[0]+.5, y+h, cell[2]+.5), (x, y+h, z), blocks, WIDTH/2) is None,
                    f"Approach blocked at console {d['cmd']}")
        checkpoints[f"face_{d['cmd']}"] = cell
    vanilla, scaled = flood(.6, 1.8), flood(WIDTH, HEIGHT)
    require(len(checkpoints) == 29 and all(p in vanilla and p in scaled for p in checkpoints.values()),
            "At least one deck checkpoint became unreachable")
    lost = sorted(vanilla.keys() - scaled.keys())
    low = Counter(blocks.get((x, y+3, z), "disconnected") for x, y, z in lost)
    return {
        "method": "Four neighbours. Centred paths only. Walkable deck cells 64..73 plus straight bottom stairs "
                  "by facing. Closed doors, jumping, crouching and moving lift not simulated. Lift parked. "
                  "Conservative exclusions around the table and all four pod displays. Solid cells approximate "
                  "stairs above the head. Counts below are graph reachability, not a player traversal.",
        "units": "Floor block coordinates. Distances count grid edges, not seconds. Start is cryo exit.",
        "reachable_1x": len(vanilla), "reachable_scaled": len(scaled), "lost_cells": len(lost),
        "lost_by_third_cell": dict(sorted(low.items())), "examples": lost[:5],
        "checkpoints": {name: dict(floor=pos, steps_1x=vanilla[pos], steps_scaled=scaled[pos])
                        for name, pos in checkpoints.items()}
    }


def exit_check(blocks, entities, pack):
    """Straight sweep of the real cryo3 release, including the opened display leaves."""
    carriers = [e for e in entities if {"cryo3", "gate"}.intersection(e.get("Tags", []))]
    parts = geometry(carriers, pack)
    left, right, rear = [], [], []
    for p in parts:
        if p.model == 32189:
            left.extend(q[2] - .70 for q in p.corners())
        elif p.model == 32190:
            right.extend(q[2] + .70 for q in p.corners())
        elif p.model == 32186 and p.index == 1:
            rear.extend(q[0] for q in p.corners())
    gap = min(right) - max(left)
    start, end = (66.53, 71., 100.5), (62.38, 71., 100.5)
    for x in range(math.floor(end[0]-WIDTH/2), math.floor(start[0]+WIDTH/2)+1):
        require(blocks.get((x, 70, 100)) in DECK_MATERIALS, "Cryopod floor gap")
        for h in range(math.ceil(HEIGHT)):
            require(blocks.get((x, 71+h, 100)) in (None, "light"), "Obstructed cryopod path")
    clearance_each = min(100.5-max(left), min(right)-100.5) - WIDTH/2
    require(clearance_each > 0 and len(carriers) == 7, "Check open cryopod dimensions")
    return {"start": start, "exit": end, "lateral_door_offset": .70, "open_width": gap,
            "minimum_side_clearance": clearance_each, "block_corridor": "clear",
            "initial_bounds_overlap_backrest_x": max(0., start[0]+WIDTH/2-min(rear)),
            "limitations": "Door edges measured after opening. Rear seat and raised foot trim are "
                           "non-colliding display details. Body bounds do not establish player mesh clipping."}


def survey():
    require(hashlib.sha256(ARCHIVE.read_bytes()).hexdigest() == EXPECTED, "R3.1 source changed")
    with ZipFile(ARCHIVE) as world:
        root = "Eclipse-R3.1/"
        region = world.read(root + "region/r.0.0.mca")
        displays = world.read(root + "entities/r.0.0.mca")
        resources = world.read(root + "resources.zip")
    stairs = {}
    blocks = read_blocks(region, stairs)
    entities = [e for chunk in chunks(displays) for e in chunk["Entities"]]
    with ZipFile(io.BytesIO(resources)) as pack:
        centre, parts = read_geometry(entities, pack)
        release = exit_check(blocks, entities, pack)
    require(len(entities) == 558 and len(blocks) == 45866, "R3.1 fixture counts changed")
    require(not any(math.dist(e["Pos"], centre) < 7 and "map" not in e["Tags"] for e in entities),
            "Other display at table")
    rim = [p for p in parts if p.model < 32154 and p.index == 5]
    glass = [p for p in parts if p.model == 32154 and p.index < 5]
    old = [p for p in parts if p.model >= 32164 or p.model == 32154 and p.index >= 5]
    require(len(rim) == 16 and len(glass) == 5 and len(old) == 77, "Unexpected hologram split")
    radius = min(math.hypot(*horizontal(sub(p.centre, centre))) - p.half[2] for p in rim)
    require(radius > ENVELOPE, "Projection crosses the metal rim")
    column = [(xyz, kind) for xyz, kind in blocks.items()
              if math.hypot(xyz[0]-42, xyz[2]-26) <= ENVELOPE and kind != "light"]
    lower = max(xyz[1] for xyz, _ in column if xyz[1] < BALL[1]) + 1
    upper = min(xyz[1] for xyz, _ in column if xyz[1] >= BALL[1])
    require(lower < BALL[1]-RADIUS and upper > BALL[1]+RADIUS, "Globe obstructed")
    consoles = [measure(p, blocks) for p in parts if p.model in PLATES]
    require(tuple(p["cmd"] for p in consoles) == PLATES, "Not all consoles found")
    totals = Counter()
    for p in consoles:
        grid = p["stance_grid"]
        require(sum(grid.values()) == 50 * 23 and grid.get("clear", 0) > 0, "Incomplete face sweep")
        require(grid.get("blocked_body", 0) == len(p["blocked_stance_samples"]), "Missing obstruction evidence")
        require(grid.get("out_of_reach", 0) == len(p["out_of_reach_samples"]), "Missing distance evidence")
        totals.update(grid)
    require(all(p["embedded_top_samples_of_441"] for p in consoles), "Unexpected barrier layout")
    require(all(p["occluded_top_rays_of_441"] < 441 for p in consoles), "Completely obscured console")
    report = {
        "status": "SOURCE + SIM VERIFIED",
        "limitations": "Offline decoded geometry, not gameplay. Opaque full cells approximate slabs and rods. "
                       "No light-block or display collision. Stand and camera sweep use conservative padded segments. "
                       "No check of animation, resource load, GUI or live player meshes.",
        "source": {"path": ARCHIVE.relative_to(DECK.parents[1]).as_posix(), "sha256": EXPECTED,
                   "region_sha256": hashlib.sha256(region).hexdigest(),
                   "entities_sha256": hashlib.sha256(displays).hexdigest(),
                   "pack_sha256": hashlib.sha256(resources).hexdigest(),
                   "non_air": len(blocks), "displays": dict(Counter(e["id"] for e in entities))},
        "anchor": {"position": centre, "tags": sorted(TAGS), "carrier": "minecraft:paper",
                   "model_range_inclusive": [32138, 32174], "count": 37, "elements": len(parts),
                   "glass_y": max(q[1] for p in glass for q in p.corners()),
                   "rim_y": max(q[1] for p in rim for q in p.corners()), "rim_inner_radius": radius,
                   "static_globe": {"element_count": len(old), "highest_y": max(v[1] for p in old for v in p.corners()),
                                    "models": "32154 elements 5..15 and 32164..32174. Glass is 32154 elements 0..4."},
                   "floor_y": 72., "barrier_top": lower, "ceiling_base": upper},
        "calibration": {"projection_radius": ENVELOPE, "globe_centre": BALL, "globe_radius": RADIUS,
                        "globe_bottom_clearance": BALL[1]-RADIUS-lower, "globe_top_clearance": upper-BALL[1]-RADIUS,
                        "physical_half_xyz": [.578125, .078125, .28125], "hit_half_xyz": HIT_HALF,
                        "tilt_degrees": 24, "eye_height": EYE, "aim_range": REACH, "standard_standing_radius": 5,
                        "scale": SCALE, "standing_width": WIDTH, "standing_height": HEIGHT,
                        "camera": {"back": 1.6, "right": 1.1, "right_multiplier": "clamp(aspect/(16/9),0.45,1)",
                                   "up": LIFT, "vertical_fov_limits": [36, 54], "target_fraction": .55, "look_at": LOOK_AT,
                                   "silhouette_checks": sightline(parts)}},
        "method": {"stance_grid": "Per face, r=3.95..6.40 step 0.05, lateral=-1.65..1.65 step 0.15. "
                                  f"Fixed Y=72. Body width {WIDTH:.3f} height {HEIGHT:.3f}. "
                                  f"Eye to centre range {REACH:.2f}. Camera path padding 0.15.",
                   "top_samples": "21 by 21 inclusive physical top grid. Test obstruction up to first padded "
                                  "OBB contact, not to the terminal centre. Edge grid uses the same 441 targets "
                                  "from 4 radii [3.95,4.55,5.35,6.40] and 3 lateral offsets [-1.65,0,1.65].",
                   "angles": "MC yaw and pitch, degrees. Console azimuth from +Z toward +X.",
                   "screen": "Camera centred on globe minus 0.65 Y. UV from top left in a pinhole projection."},
        "stance_totals": {"samples": sum(totals.values()), **dict(totals)},
        "consoles": consoles, "arrival": release, "walk": routes(blocks, stairs, entities, consoles)
    }
    return blocks, parts, report


# Vector evidence, with all map coordinates originating in the decoded template.
INK, MUTED, CYAN, GOLD, WHITE = "#0a1520", "#a7bfcb", "#4cddcd", "#ffce63", "#edf5f8"
FLOOR = {"netherite_block": "#142635", "cyan_terracotta": "#344f57", "polished_andesite": "#3a5364",
         "polished_deepslate": "#203449", "gray_concrete": "#273c4c", "sea_lantern": "#87cbc9",
         "end_rod": "#cde6f1", "iron_bars": "#6788a0", "light_blue_stained_glass": "#5aadc5"}


class Drawing:
    def __init__(self, number, title, note):
        self.data = ['<svg xmlns="http://www.w3.org/2000/svg" width="1520" height="980" viewBox="0 0 1520 980">',
                     '<g font-family="Microsoft YaHei, Noto Sans CJK SC, Arial, sans-serif">']
        self.rect(0, 0, 1520, 980, INK)
        self.text(44, 46, "ECLIPSE   /   R3.1      +      –A     /     " + number, 17, CYAN, True)
        self.text(44, 101, title, 35, WHITE, True)
        self.text(1476, 47, "SIM VERIFIED     /     离线几何标定", 17, GOLD, True, end=True)
        self.text(1476, 98, note, 19, MUTED, end=True)
        self.line((44, 125), (1476, 125), "#385062")
        self.line((44, 914), (1476, 914), "#385062")
        self.text(44, 950, "SOURCE    Eclipse-R3.1-World.zip     /     SHA-256   " + EXPECTED[:16] + "…", 16, MUTED)
        self.text(1476, 950, "单位为格      ·      图形按存档几何绘制，未实机截图", 16, MUTED, end=True)

    def rect(self, x, y, w, h, fill, stroke="none"):
        self.data.append(f'<rect x="{x:.2f}" y="{y:.2f}" width="{w:.2f}" height="{h:.2f}" '
                         f'fill="{fill}" stroke="{stroke}"/>')

    def text(self, x, y, label, size=18, fill=WHITE, bold=False, end=False):
        self.data.append(f'<text x="{x:.2f}" y="{y:.2f}" font-size="{size}" fill="{fill}" '
                         f'font-weight="{700 if bold else 400}" text-anchor="{"end" if end else "start"}">'
                         f'{escape(label)}</text>')

    def line(self, a, b, colour, width=1):
        self.data.append(f'<line x1="{a[0]:.2f}" y1="{a[1]:.2f}" x2="{b[0]:.2f}" y2="{b[1]:.2f}" '
                         f'stroke="{colour}" stroke-width="{width}"/>')

    def dot(self, xy, radius, fill, stroke="none", width=1):
        self.data.append(f'<circle cx="{xy[0]:.2f}" cy="{xy[1]:.2f}" r="{radius:.2f}" '
                         f'fill="{fill}" stroke="{stroke}" stroke-width="{width}"/>')

    def poly(self, coords, fill, stroke="none", width=1):
        points = " ".join(f"{x:.2f},{y:.2f}" for x, y in coords)
        self.data.append(f'<polygon points="{points}" fill="{fill}" stroke="{stroke}" stroke-width="{width}"/>')

    def output(self):
        return "\n".join(self.data + ["</g>", "</svg>", ""])


def top(blocks, parts, report):
    img = Drawing("01", "舰首圆桌与五处操作面", "俯视    ·    上方为舰首 −Z，右方为 +X")
    ref, anchor, totals = report["consoles"][2], report["anchor"], report["stance_totals"]
    step = 44

    def plan(q):
        return 465 + step*(q[0]-42.5), 476 + step*(q[2]-26.5)

    for x, z in itertools.product(range(33, 52), range(19, 36)):
        px, pz = plan((x, 0, z))
        solid = next((blocks[x, y, z] for y in range(74, 70, -1)
                      if blocks.get((x, y, z)) not in (None, "light")), "void")
        img.rect(px, pz, step, step, FLOOR.get(solid, "#182b3a"), "#0d202e")
        if blocks.get((x, 73, z)) == "barrier":
            img.line((px+5, pz+39), (px+39, pz+5), "#6b5a41", 2)
            img.line((px+5, pz+19), (px+19, pz+5), "#6b5a41", 2)
            img.line((px+25, pz+39), (px+39, pz+25), "#6b5a41", 2)
    centre = plan(BALL)
    for p in parts:
        if p.model < 32154 and p.index == 5 or p.model in PLATES:
            polygon = [plan(p.point((i*p.half[0], p.half[1], j*p.half[2])))
                       for i, j in ((-1, -1), (1, -1), (1, 1), (-1, 1))]
            img.poly(polygon, GOLD if p.model in PLATES else "#6a7f8e", INK, 1.5)
    img.dot(centre, ENVELOPE * step, "none", CYAN, 2)
    img.dot(centre, RADIUS * step, "#18434e", CYAN, 2)
    img.line((446, 476), (484, 476), WHITE, 1.5)
    img.line((465, 457), (465, 495), WHITE, 1.5)
    img.text(420, 511, f"R   {RADIUS:.2f}", 21, WHITE, True)
    img.line((465, 409), (465, 342), CYAN, 1.5)
    img.text(476, 380, f"{ENVELOPE:.2f}", 18, CYAN, True)
    for i, d in enumerate(report["consoles"], 1):
        pt, foot, cam = map(plan, (d["centre"], d["feet"], d["camera_16_9"]))
        img.line(cam, foot, "#a5d3d9", 2)
        img.line(foot, pt, GOLD, 2)
        img.dot(foot, 16, WHITE, INK, 2)
        img.text(foot[0]-6, foot[1]+7, str(i), 19, INK, True)
        img.rect(cam[0]-6, cam[1]-6, 12, 12, CYAN, INK)
    img.rect(65, 167, 171, 40, INK)
    img.line((80, 187), (168, 187), WHITE, 3)
    img.text(177, 193, "2 格", 16, WHITE)
    img.text(945, 181, "模型定位", 24, WHITE, True)
    img.text(945, 221, f"{anchor['count']} 个物品展示共用一个锚点", 19, MUTED)
    img.text(945, 259, "(%.2f, %.2f, %.2f)" % anchor["position"], 26, CYAN, True)
    img.text(945, 298, "方块展示终端不参与命中。黄色为斜面实体。", 18, MUTED)
    img.line((945, 326), (1476, 326), "#385062")
    labels = ("面", "模型编号", "站位 X / Z", "朝向")
    for x, label in zip((945, 1005, 1130, 1380), labels):
        img.text(x, 371, label, 17, MUTED)
    for i, d in enumerate(report["consoles"], 1):
        y = 372 + i*47
        img.text(945, y, str(i), 20, WHITE, True)
        img.text(1005, y, str(d["cmd"]), 20, GOLD, True)
        img.text(1130, y, f'{d["feet"][0]:.3f}   /   {d["feet"][2]:.3f}', 19)
        img.text(1380, y, f'{d["yaw_pitch"][0]:.0f}°', 20)
    img.line((945, 644), (1476, 644), "#385062")
    img.dot((954, 690), 8, WHITE)
    img.text(978, 696, f"脚底 Y {ref['feet'][1]:.2f}，眼高 {EYE:g}，俯仰 {ref['yaw_pitch'][1]:+.2f}°", 18)
    img.rect(946, 727, 16, 16, CYAN)
    img.text(978, 742, f"右肩机位    后 1.60   右 1.10   上 {LIFT:.2f}", 18)
    img.line((946, 788), (962, 772), "#cc9c50", 3)
    img.text(978, 789, f"屏障顶 Y {anchor['barrier_top']:.2f}，内缘须做遮挡检测", 18)
    img.text(945, 838, f"玩家 {SCALE:.2f} 倍    ·    通过 {totals['clear']:,}    受阻 {totals.get('blocked_body', 0):,}"
                      f"    超距 {totals.get('out_of_reach', 0):,}", 18, CYAN, True)
    img.text(945, 876, f"{len(report['walk']['checkpoints'])} 个通行检查点均从休眠舱出口可达", 18, MUTED)
    return img.output()


def crop(polygon, bounds):
    for axis, limit, sign in ((0, bounds[0], 1), (1, bounds[1], 1), (0, bounds[2], -1), (1, bounds[3], -1)):
        clipped = []
        for a, b in zip(polygon, polygon[1:] + polygon[:1]):
            inside = sign * (a[axis] - limit) >= 0
            if inside:
                clipped.append(a)
            if inside != (sign * (b[axis] - limit) >= 0):
                clipped.append(add(a, scale(sub(b, a), (limit - a[axis]) / (b[axis] - a[axis]))))
        polygon = clipped
    return polygon


def player_view(blocks, parts, report):
    ref = report["consoles"][2]
    img = Drawing("02", "玩家视角与右肩构图", "3 号控制面    ·    脚底  (%.2f, %.2f, %.2f)" % ref["feet"])
    eye, target = ref["eye"], ref["centre"]
    x0, y0, w, h = 44, 152, 952, 736
    bounds = x0, y0, x0+w, y0+h
    img.rect(x0, y0, w, h, "#102334")
    # Widen the diagnostic diagram enough to show the sphere while the precise
    # crosshair stays on the console. This never affects the in-game FOV.
    yaw, pitch = ref["yaw_pitch"]
    top_angle = math.degrees(math.atan2(BALL[1]-eye[1], math.hypot(*horizontal(sub(BALL, eye))))
                             + math.asin(RADIUS / math.dist(BALL, eye)))
    diagram_fov = max(78, math.ceil(2*(top_angle + pitch + 4)))
    screen = project(eye, target, w/h, diagram_fov)

    def pixel(point):
        u, v, _ = screen(point)
        return x0+w*u, y0+h*v

    def faces(box, paint, edge):
        for fixed, sign in itertools.product(range(3), (-1, 1)):
            if dot(sub(eye, box.centre), box.axes[fixed]) * sign < box.half[fixed]:
                continue
            vertices = []
            for ia, ib in ((-1, -1), (1, -1), (1, 1), (-1, 1)):
                signs = [sign] * 3
                signs[(fixed+1) % 3], signs[(fixed+2) % 3] = ia, ib
                vertices.append(box.point([u*s for u, s in zip(box.half, signs)]))
            if min(screen(p)[2] for p in vertices) <= .05:
                continue
            polygon = crop(list(map(pixel, vertices)), bounds)
            if len(polygon) >= 3:
                depth = sum(screen(p)[2] for p in vertices)/4
                yield depth, polygon, paint[fixed], edge

    background = []
    for (x, y, z), block in blocks.items():
        if not (29 <= x <= 55 and 71 <= y < 82 and 17 <= z <= 30) or block in ("barrier", "light"):
            continue
        cell = Box(0, 0, (x+.5, y+.5, z+.5), ((1, 0, 0), UP, (0, 0, 1)), (.5, .5, .5))
        fill = FLOOR.get(block, "#162a38")
        background.extend(faces(cell, (fill, fill, fill), "#132533"))
    for _, polygon, fill, edge in sorted(background, reverse=True):
        img.poly(polygon, fill, edge)
    items = []
    for p in parts:
        if p.model >= 32164 or p.model == 32154 and p.index >= 5:
            continue  # isolate the glass, bezel and controls under the old hemisphere
        if p.model in PLATES:
            paint = ("#a0793e", GOLD, "#d0983c")
        elif p.model == 32154:
            paint = ("#368299", "#295f74", "#39869b")
        elif p.index == 5:
            paint = ("#77828c", "#95a7ad", "#687581")
        elif p.index == 4:
            paint = ("#43576a", "#577282", "#32495a")
        else:
            paint = ("#243643", "#48637a", "#1d3143")
        items.extend(faces(p, paint, "#0b1b26"))
    def draw_items(near):
        for depth, polygon, fill, edge in sorted(items, reverse=True):
            if (depth < 3.5) == near:
                img.poly(polygon, fill, edge, 1.5)
    draw_items(False)

    # The projected sphere outline is its true silhouette cone, not a screen circle.
    dist = math.dist(eye, BALL)
    axis = unit(sub(eye, BALL))
    right = unit(cross(UP, axis))
    above = cross(axis, right)
    cap = add(BALL, scale(axis, RADIUS*RADIUS/dist))
    radius = RADIUS*math.sqrt(1-(RADIUS/dist)**2)
    ring = [pixel(add(cap, add(scale(right, radius*math.cos(t/60*math.pi)),
                               scale(above, radius*math.sin(t/60*math.pi))))) for t in range(120)]
    img.poly(ring, "#143c4f", CYAN, 2)
    for k in (-.75, -.5, -.25, 0, .25, .5, .75):
        for a, b in ((above, right), (right, above)):
            path = []
            for i in range(49):
                t = (i/48-.5)*math.pi
                point = add(BALL, add(scale(a, k*RADIUS),
                                        scale(add(scale(b, math.sin(t)), scale(axis, math.cos(t))),
                                              RADIUS * math.sqrt(1-k*k))))
                if dot(sub(point, BALL), sub(eye, point)) >= 0:
                    path.append(pixel(point))
            for start, end in zip(path, path[1:]):
                img.line(start, end, "#358898")
    draw_items(True)
    origin = pixel(BALL)
    img.dot(origin, 5, WHITE)
    img.line(origin, (775, origin[1]), CYAN, 2)
    img.rect(741, origin[1]-30, 221, 60, INK)
    img.text(759, origin[1]+6, f"选中球心   Y {BALL[1]:.2f}", 19, CYAN, True)
    hit = pixel(target)
    img.dot(hit, 19, "none", WHITE, 2)
    img.dot(hit, 3, WHITE)
    img.line((hit[0]+19, hit[1]), (753, hit[1]), WHITE, 2)
    img.rect(705, hit[1]-28, 257, 56, INK)
    img.text(723, hit[1]+7, f"准星   /   操作面 {ref['cmd']}", 18, GOLD, True)
    img.rect(70, 180, 273, 46, INK)
    img.text(87, 210, f"第一人称标定图     FOV {diagram_fov}°", 17, WHITE, True)
    img.rect(70, 777, 900, 83, INK)
    img.text(89, 810, "面心  (%.3f, %.3f, %.3f)" % target
             + f"      朝向 {yaw:.0f}°      俯仰 {pitch:+.2f}°      玩家 {SCALE:.2f} 倍", 20, WHITE, True)
    img.text(89, 840, "青色线框为标定参考球。隐藏原静态半球以检查下方结构。方块与展示采用示意色。", 17, MUTED)

    img.text(1040, 183, "立面净空", 23, WHITE, True)
    anchor = report["anchor"]
    for i, (key, value) in enumerate((("天花板底部", anchor["ceiling_base"]), ("参考球顶", BALL[1]+RADIUS),
                                       ("参考球底", BALL[1]-RADIUS), ("屏障顶部", anchor["barrier_top"]),
                                       ("金属沿上表面", anchor["rim_y"]), ("玻璃盘上表面", anchor["glass_y"]))):
        y = 225 + 37*i
        img.text(1040, y, key, 18, MUTED)
        img.text(1476, y, f"{value:.3f}", 20, CYAN if i in (1, 2) else WHITE, True, end=True)
    img.line((1040, 448), (1476, 448), "#385062")
    img.text(1040, 492, "右肩机位", 23, WHITE, True)
    uv = ref["screen"]["1.7778"]
    img.text(1476, 491, f"16∶9    /    FOV {uv['fov']:.1f}°", 17, CYAN, True, end=True)
    left, upper, width = 1040, 520, 436
    height = width*9/16
    img.rect(left, upper, width, height, "#12293b", "#3a596b")
    gx, gy = uv["centre_uv"]
    lo, hi = uv["globe_vertical_interval"]
    img.dot((left+gx*width, upper+(lo+hi)*height*.5), (hi-lo)*height*.5, "#214e62", CYAN, 2)
    img.dot((left+gx*width, upper+gy*height), 3, WHITE)
    hx, hy = uv["eye_uv"]
    visible = height * (1-uv["head_top_uv"][1])
    img.rect(left+width*hx-34, upper+height-visible, 68, min(68, visible), "#6f8790")
    if visible > 68:
        img.rect(left+width*hx-51, upper+height-visible+68, 102, visible-68, "#4e6474")
    img.dot((left+width*hx, upper+height*hy), 4, GOLD)
    img.text(1054, 544, "人物头部示意", 15, MUTED)
    img.text(1040, 803, "镜头  (%.2f, %.3f, %.2f)" % ref["camera_16_9"], 18, WHITE, True)
    img.text(1040, 839, f"视线指向球心下方 {BALL[1]-LOOK_AT[1]:.2f} 格", 18, MUTED)
    img.text(1040, 875, f"球体占屏高 {100*(hi-lo):.2f}%，头部进入画面左侧", 18, CYAN)
    return img.output()


def rounded(obj):
    if isinstance(obj, float):
        return round(obj, 6) or 0.
    if isinstance(obj, dict):
        return {key: rounded(v) for key, v in obj.items()}
    if isinstance(obj, (list, tuple)):
        return [rounded(v) for v in obj]
    return obj


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="compare all three outputs byte for byte")
    args = parser.parse_args()
    blocks, parts, report = survey()
    outputs = {
        "calibration.json": json.dumps(rounded(report), indent=2, ensure_ascii=False) + "\n",
        "top.svg": top(blocks, parts, report),
        "player.svg": player_view(blocks, parts, report),
    }
    if not args.check:
        OUTPUT.mkdir(parents=True, exist_ok=True)
    for name, content in outputs.items():
        target = OUTPUT / name
        payload = content.encode("utf-8")
        if args.check:
            require(target.read_bytes() == payload, f"Stale evidence {target}")
        else:
            target.write_bytes(payload)
        print(name, hashlib.sha256(payload).hexdigest())
    totals, count = report["stance_totals"], len(report["walk"]["checkpoints"])
    print(f"SIM VERIFIED | {report['anchor']['count']} displays, {len(parts)} elements, "
          f"{len(report['consoles'])} tilted consoles, {totals['clear']}/{totals['samples']} clear samples, "
          f"{totals.get('blocked_body', 0)} stands blocked by the rim, {totals.get('out_of_reach', 0)} out of range, "
          f"{count}/{count} walking targets reachable at 1x and {SCALE:.2f}x")


if __name__ == "__main__":
    main()
