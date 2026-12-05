#!/usr/bin/env python3
"""Render the ChoTenFun UI item pack with Pillow; no deployment is performed.

Usage: python tools/generate_ui_icons.py [--output PACK_ROOT] [--preview PNG]
All texture coordinates are authored at 16x16. Only the preview is enlarged.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

from PIL import Image, ImageDraw, ImageFilter, ImageFont

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_OUTPUT = ROOT / "project/common/src/main/resources/craftengine/kangelicon"
PALETTE = {
    "cyan": (0, 255, 255, 255),
    "red": (255, 50, 50, 255),
    "yellow": (255, 255, 0, 255),
    "green": (50, 220, 100, 255),
    "dark": (20, 20, 20, 255),
    "gray": (128, 128, 128, 255),
    "white": (255, 255, 255, 255),
    "blue": (50, 120, 255, 255),
}
NAMES = tuple("""panel divider info book category search storage craft blueprint
    template template_selected close back prev next prev_disabled next_disabled
    refresh pause play redstone output_on output_off energy progress status_idle
    status_running status_no_power status_no_input status_output_full status_blocked
    status_error direction_north direction_south direction_east direction_west
    direction_up direction_down compass input output disabled quantity quantity_mode
    limit scope order cycle self link route clear wireless""".split())
NAMES += tuple(f"direction_{direction}_{state}"
               for direction in ("north", "south", "east", "west", "up", "down")
               for state in ("disabled", "input", "output"))
NAMES += ("cycle_on", "cycle_off", "self_on", "self_off")


class Pixel:
    def __init__(self):
        self.image = Image.new("RGBA", (16, 16))
        self.draw = ImageDraw.Draw(self.image)

    def rect(self, box, color):
        self.draw.rectangle(box, fill=PALETTE[color])

    def poly(self, points, color):
        self.draw.polygon(points, fill=PALETTE[color])

    def line(self, points, color, width=1):
        self.draw.line(points, fill=PALETTE[color], width=width)

    def point(self, xy, color):
        self.draw.point(xy, fill=PALETTE[color])

    def finish(self):
        # An exact one-pixel Chebyshev outline, including diagonal corners.
        mask = self.image.getchannel("A").filter(ImageFilter.MaxFilter(3))
        result = Image.new("RGBA", (16, 16))
        result.paste(PALETTE["dark"], (0, 0, 16, 16), mask)
        result.alpha_composite(self.image)
        return result


def arrow(p, direction="right", color="cyan", compact=False):
    points = [(2, 6), (8, 6), (8, 3), (13, 8), (8, 12), (8, 9), (2, 9)]
    if compact:
        points = [(4, 6), (8, 6), (8, 4), (11, 7), (8, 10), (8, 8), (4, 8)]
    turns = {"right": 0, "down": 1, "left": 2, "up": 3}[direction]
    for _ in range(turns):
        points = [(15 - y, x) for x, y in points]
    p.poly(points, color)


def bolt(p, color="yellow"):
    p.poly([(8, 2), (12, 2), (9, 6), (12, 6), (5, 13),
            (7, 8), (4, 8)], color)
    p.line([(8, 3), (6, 6)], "white")


def cross(p, color="red"):
    p.line([(4, 4), (11, 11)], color, 2)
    p.line([(11, 4), (4, 11)], color, 2)


def tray(p, color="gray"):
    p.poly([(2, 9), (4, 9), (4, 11), (11, 11), (11, 9),
            (13, 9), (13, 13), (2, 13)], color)
    p.line([(3, 12), (11, 12)], "white")


def page(p, color="white"):
    p.poly([(4, 2), (9, 2), (12, 5), (12, 13), (4, 13)], color)
    p.line([(9, 2), (9, 5), (12, 5)], "dark")


def gear(p, color="cyan"):
    p.poly([(6, 2), (9, 2), (9, 4), (11, 4), (11, 6),
            (13, 6), (13, 9), (11, 9), (11, 11), (9, 11),
            (9, 13), (6, 13), (6, 11), (4, 11), (4, 9),
            (2, 9), (2, 6), (4, 6), (4, 4), (6, 4)], color)
    p.rect((6, 6, 9, 9), "dark")
    p.point((6, 3), "white")
    p.point((3, 6), "white")


def cycle(p, color="cyan"):
    p.line([(3, 6), (3, 4), (5, 2), (10, 2), (12, 4)], color, 2)
    p.poly([(10, 3), (13, 3), (13, 7), (9, 7)], color)
    p.line([(12, 9), (12, 11), (10, 13), (5, 13), (3, 11)], color, 2)
    p.poly([(2, 8), (6, 8), (2, 12)], color)
    p.point((5, 2), "white")


def pixels(image):
    # Pillow 12.1 renamed getdata; keep the generator usable with older Pillow too.
    method = getattr(image, "get_flattened_data", None)
    return method() if method is not None else image.getdata()


def recolor(image, color):
    result = image.copy()
    target = PALETTE[color]
    keep = {PALETTE["dark"], PALETTE["white"], (0, 0, 0, 0)}
    result.putdata([pixel if pixel in keep else target for pixel in pixels(image)])
    return result


def render(name):
    # State variants preserve their silhouette; only the exact status color changes.
    if name.startswith("direction_") and name.rsplit("_", 1)[-1] in ("disabled", "input", "output"):
        base, state = name.rsplit("_", 1)
        return recolor(render(base), {"disabled": "gray", "input": "cyan", "output": "green"}[state])
    if name in ("cycle_on", "cycle_off", "self_on", "self_off"):
        base, state = name.rsplit("_", 1)
        return recolor(render(base), "green" if state == "on" else "gray")
    p = Pixel()
    if name == "panel":
        p.rect((2, 2, 13, 13), "gray")
        p.rect((3, 3, 12, 12), "dark")
        p.line([(3, 12), (3, 3), (12, 3)], "cyan")
        p.point((4, 4), "white")
    elif name == "divider":
        p.rect((7, 2, 8, 13), "gray")
        p.rect((7, 5, 8, 10), "cyan")
        p.point((7, 2), "white")
    elif name == "info":
        p.poly([(5, 2), (10, 2), (13, 5), (13, 10), (10, 13),
                (5, 13), (2, 10), (2, 5)], "blue")
        p.rect((7, 4, 8, 5), "white")
        p.rect((7, 7, 8, 10), "white")
        p.rect((6, 11, 9, 11), "white")
        p.point((4, 4), "cyan")
    elif name == "book":
        p.poly([(2, 3), (6, 3), (8, 5), (10, 3), (13, 3),
                (13, 12), (10, 12), (8, 13), (6, 12), (2, 12)], "white")
        p.line([(8, 5), (8, 12)], "blue")
        p.line([(3, 6), (5, 6)], "gray")
        p.line([(3, 8), (5, 8)], "gray")
        p.line([(10, 6), (12, 6)], "cyan")
        p.line([(10, 8), (12, 8)], "cyan")
    elif name == "category":
        for x, y, color in [(2, 2, "cyan"), (9, 2, "yellow"),
                            (2, 9, "green"), (9, 9, "blue")]:
            p.rect((x, y, x + 4, y + 4), color)
            p.point((x, y), "white")
    elif name == "search":
        p.poly([(5, 2), (8, 2), (11, 5), (11, 8), (8, 11),
                (5, 11), (2, 8), (2, 5)], "cyan")
        p.rect((5, 5, 8, 8), "dark")
        p.line([(10, 10), (13, 13)], "white", 2)
        p.point((4, 4), "white")
    elif name == "storage":
        p.rect((2, 3, 13, 12), "blue")
        p.rect((2, 3, 13, 5), "cyan")
        p.line([(2, 7), (13, 7)], "dark")
        p.rect((7, 6, 8, 9), "yellow")
        p.line([(3, 4), (6, 4)], "white")
        p.line([(3, 9), (3, 11), (5, 11)], "cyan")
    elif name == "craft":
        # Diagonal hammer: broad head, bright striking face, narrow handle.
        p.poly([(3, 2), (7, 2), (10, 5), (7, 8), (3, 4)], "cyan")
        p.poly([(7, 7), (9, 6), (13, 11), (11, 13)], "yellow")
        p.line([(3, 2), (6, 2), (8, 4)], "white")
    elif name == "blueprint":
        page(p, "blue")
        p.line([(5, 6), (10, 6), (10, 10), (5, 10), (5, 6)], "cyan")
        p.line([(7, 5), (7, 11)], "white")
        p.line([(5, 8), (10, 8)], "white")
    elif name in ("template", "template_selected"):
        page(p, "gray")
        p.rect((6, 6, 9, 9), "dark")
        p.point((5, 3), "white")
        if name == "template_selected":
            p.line([(4, 13), (4, 2), (9, 2), (12, 5), (12, 13), (4, 13)], "cyan")
            p.line([(8, 11), (10, 13), (14, 9)], "dark", 3)
            p.line([(8, 11), (10, 13), (14, 9)], "green", 1)
        else:
            p.line([(6, 11), (10, 11)], "white")
    elif name == "close":
        cross(p)
        p.point((4, 4), "white")
    elif name == "back":
        p.poly([(2, 7), (6, 3), (6, 6), (10, 6), (13, 9),
                (13, 13), (10, 13), (10, 10), (9, 9), (6, 9), (6, 12)], "cyan")
        p.point((4, 7), "white")
    elif name in ("prev", "next", "prev_disabled", "next_disabled"):
        disabled = name.endswith("disabled")
        arrow(p, "left" if name.startswith("prev") else "right",
              "gray" if disabled else "cyan")
        if not disabled:
            p.point((7, 7), "white")
    elif name == "refresh":
        cycle(p)
        p.rect((7, 7, 8, 8), "white")
    elif name == "pause":
        p.rect((4, 3, 6, 12), "yellow")
        p.rect((10, 3, 12, 12), "yellow")
        p.line([(4, 3), (4, 5)], "white")
        p.line([(10, 3), (10, 5)], "white")
    elif name == "play":
        p.poly([(4, 2), (13, 8), (4, 13)], "green")
        p.line([(5, 4), (8, 6)], "white")
    elif name == "redstone":
        p.poly([(4, 3), (8, 2), (12, 5), (13, 9), (10, 12),
                (5, 13), (2, 10), (2, 6)], "red")
        p.line([(4, 5), (6, 4), (8, 4)], "white")
        p.line([(5, 10), (8, 8), (11, 8)], "dark")
    elif name in ("output_on", "output_off"):
        color = "green" if name == "output_on" else "gray"
        p.poly([(4, 3), (4, 6), (2, 6), (2, 11), (5, 13),
                (10, 13), (13, 10), (13, 6), (11, 6), (11, 3),
                (9, 3), (9, 8), (6, 8), (6, 3)], color)
        p.rect((7, 2, 8, 6), "white" if name == "output_on" else "red")
        p.point((3, 9), "white")
    elif name == "energy":
        bolt(p)
    elif name == "progress":
        p.rect((2, 5, 13, 10), "gray")
        p.rect((3, 6, 12, 9), "dark")
        p.rect((3, 6, 5, 9), "green")
        p.rect((7, 6, 9, 9), "green")
        p.line([(3, 6), (5, 6)], "white")
        p.point((11, 7), "cyan")
    elif name == "status_idle":
        p.rect((4, 2, 11, 3), "gray")
        p.rect((4, 12, 11, 13), "gray")
        p.poly([(5, 4), (10, 4), (8, 7), (8, 8), (10, 11),
                (5, 11), (7, 8), (7, 7)], "yellow")
        p.line([(5, 2), (9, 2)], "white")
    elif name == "status_running":
        gear(p, "green")
        p.poly([(7, 6), (10, 8), (7, 10)], "white")
    elif name == "status_no_power":
        bolt(p, "gray")
        p.line([(3, 12), (12, 3)], "dark", 3)
        p.line([(3, 12), (12, 3)], "red")
    elif name == "status_no_input":
        tray(p)
        p.line([(6, 2), (10, 6)], "red")
        p.line([(10, 2), (6, 6)], "red")
        p.point((3, 10), "cyan")
    elif name == "status_output_full":
        tray(p, "yellow")
        p.rect((3, 5, 6, 8), "yellow")
        p.rect((9, 5, 12, 8), "yellow")
        p.rect((6, 2, 9, 3), "red")
        p.point((3, 5), "white")
        p.point((9, 5), "white")
    elif name == "status_blocked":
        p.rect((2, 4, 13, 10), "yellow")
        for x in (3, 7, 11):
            p.line([(x, 4), (x - 1, 10)], "dark", 2)
        p.rect((3, 11, 4, 13), "gray")
        p.rect((11, 11, 12, 13), "gray")
        p.point((2, 4), "white")
    elif name == "status_error":
        p.poly([(7, 2), (8, 2), (14, 13), (1, 13)], "red")
        p.rect((7, 5, 8, 8), "white")
        p.rect((7, 10, 8, 11), "white")
    elif name.startswith("direction_"):
        direction = name.removeprefix("direction_")
        if direction in ("up", "down"):
            p.poly([(3, 8), (7, 3), (8, 3), (12, 8), (10, 8),
                    (8, 6), (7, 6), (5, 8)], "yellow")
            p.poly([(3, 13), (7, 8), (8, 8), (12, 13), (10, 13),
                    (8, 11), (7, 11), (5, 13)], "yellow")
            p.point((7, 3), "white")
            if direction == "down":
                p.image = p.image.transpose(Image.Transpose.FLIP_TOP_BOTTOM)
        else:
            arrow(p, {"north": "up", "south": "down", "east": "right",
                      "west": "left"}[direction], "blue")
            p.rect((7, 7, 8, 8), "white")
    elif name == "compass":
        p.poly([(6, 2), (9, 2), (13, 6), (13, 9), (9, 13),
                (6, 13), (2, 9), (2, 6)], "gray")
        p.poly([(8, 3), (11, 11), (7, 8), (4, 4)], "red")
        p.poly([(7, 8), (11, 11), (4, 12), (4, 4)], "blue")
        p.point((7, 7), "white")
        p.point((5, 3), "white")
    elif name in ("input", "output"):
        tray(p, "blue")
        if name == "input":
            p.poly([(6, 2), (9, 2), (9, 5), (12, 5), (8, 9),
                    (3, 5), (6, 5)], "green")
            p.point((6, 2), "white")
        else:
            p.poly([(8, 2), (12, 6), (9, 6), (9, 9), (6, 9),
                    (6, 6), (3, 6)], "cyan")
            p.point((8, 3), "white")
    elif name == "disabled":
        p.poly([(5, 2), (10, 2), (13, 5), (13, 10), (10, 13),
                (5, 13), (2, 10), (2, 5)], "gray")
        p.poly([(5, 4), (10, 4), (11, 5), (11, 10), (10, 11),
                (5, 11), (4, 10), (4, 5)], "dark")
        p.line([(4, 11), (11, 4)], "red", 2)
        p.point((4, 4), "white")
    elif name == "quantity":
        for x, y, color in [(2, 3, "blue"), (5, 6, "cyan"), (8, 9, "green")]:
            p.rect((x, y, x + 5, y + 4), "dark")
            p.rect((x + 1, y + 1, x + 4, y + 3), color)
            p.point((x + 1, y + 1), "white")
    elif name == "quantity_mode":
        p.line([(6, 2), (4, 13)], "cyan", 2)
        p.line([(11, 2), (9, 13)], "cyan", 2)
        p.line([(2, 6), (13, 6)], "cyan", 2)
        p.line([(2, 10), (13, 10)], "cyan", 2)
        p.point((6, 2), "white")
    elif name == "limit":
        p.rect((3, 3, 12, 4), "red")
        p.poly([(7, 6), (8, 6), (12, 10), (9, 10), (9, 13),
                (6, 13), (6, 10), (3, 10)], "yellow")
        p.line([(4, 3), (7, 3)], "white")
    elif name == "scope":
        p.poly([(5, 3), (10, 3), (12, 5), (12, 10), (10, 12),
                (5, 12), (3, 10), (3, 5)], "cyan")
        p.rect((5, 5, 10, 10), "dark")
        p.line([(7, 2), (7, 5)], "white")
        p.line([(7, 10), (7, 13)], "white")
        p.line([(2, 7), (5, 7)], "white")
        p.line([(10, 7), (13, 7)], "white")
        p.point((7, 7), "red")
    elif name == "order":
        p.rect((3, 3, 6, 4), "cyan")
        p.rect((3, 7, 8, 8), "cyan")
        p.rect((3, 11, 10, 12), "cyan")
        p.rect((12, 2, 13, 9), "yellow")
        p.poly([(10, 8), (14, 8), (12, 11)], "yellow")
        p.point((3, 3), "white")
    elif name == "cycle":
        cycle(p, "yellow")
        p.line([(7, 6), (9, 8), (7, 10)], "white")
    elif name == "self":
        p.poly([(6, 2), (9, 2), (10, 3), (10, 6), (9, 7),
                (6, 7), (5, 6), (5, 3)], "cyan")
        p.poly([(5, 9), (10, 9), (12, 11), (12, 13), (3, 13), (3, 11)], "blue")
        p.point((6, 3), "white")
        p.line([(5, 10), (8, 10)], "cyan")
    elif name == "link":
        p.poly([(3, 2), (7, 2), (9, 4), (9, 7), (7, 9),
                (3, 9), (2, 7), (2, 4)], "cyan")
        p.rect((4, 4, 6, 6), "dark")
        p.poly([(8, 7), (12, 7), (13, 9), (13, 12), (11, 13),
                (8, 13), (6, 11), (6, 9)], "blue")
        p.rect((9, 9, 11, 11), "dark")
        p.line([(5, 5), (10, 10)], "white")
    elif name == "route":
        p.line([(3, 12), (3, 6), (11, 6), (11, 3)], "cyan", 2)
        p.rect((2, 10, 5, 13), "green")
        p.poly([(8, 4), (11, 1), (14, 4)], "yellow")
        p.point((3, 11), "white")
        p.point((6, 6), "white")
    elif name == "clear":
        p.rect((5, 5, 11, 13), "gray")
        p.rect((3, 3, 13, 4), "red")
        p.rect((6, 2, 10, 2), "red")
        p.line([(7, 7), (7, 11)], "dark")
        p.line([(9, 7), (9, 11)], "dark")
        p.line([(4, 3), (6, 3)], "white")
    elif name == "wireless":
        p.line([(2, 5), (4, 3), (11, 3), (13, 5)], "cyan", 2)
        p.line([(4, 8), (6, 6), (9, 6), (11, 8)], "cyan", 2)
        p.line([(6, 10), (7, 9), (8, 9), (9, 10)], "cyan")
        p.rect((7, 12, 8, 13), "white")
        p.point((5, 3), "white")
    else:
        raise ValueError(f"Missing icon renderer: {name}")
    return p.finish()


def make_preview(icons, target):
    columns, cell_w, cell_h, scale = 7, 152, 122, 5
    sheet = Image.new("RGB", (columns * cell_w,
                              ((len(icons) + columns - 1) // columns) * cell_h), (20, 20, 20))
    draw = ImageDraw.Draw(sheet)
    font = ImageFont.load_default(size=12)
    for index, (name, image) in enumerate(icons.items()):
        x, y = index % columns * cell_w, index // columns * cell_h
        # Checkerboard makes transparency and dark edge pixels inspectable.
        for sy in range(0, 80, 10):
            for sx in range(0, 80, 10):
                shade = 55 if (sx // 10 + sy // 10) % 2 else 70
                draw.rectangle((x + 36 + sx, y + 8 + sy, x + 45 + sx, y + 17 + sy),
                               fill=(shade, shade, shade))
        enlarged = image.resize((16 * scale, 16 * scale), Image.Resampling.NEAREST)
        sheet.paste(enlarged, (x + 36, y + 8), enlarged)
        # Long semantic labels wrap at underscores without clipping.
        words = name.split("_")
        lines, line = [], ""
        for word in words:
            candidate = f"{line}_{word}" if line else word
            if draw.textlength(candidate, font=font) > cell_w - 8:
                lines.append(line)
                line = word
            else:
                line = candidate
        lines.append(line)
        for n, label in enumerate(lines):
            width = draw.textlength(label, font=font)
            draw.text((x + (cell_w - width) / 2, y + 93 + n * 13), label,
                      font=font, fill=(255, 255, 255))
    target.parent.mkdir(parents=True, exist_ok=True)
    sheet.save(target)


def validate(output, icons):
    allowed = set(PALETTE.values()) | {(0, 0, 0, 0)}
    hashes = {}
    for name, expected in icons.items():
        relative = f"gui/chotenfun/{name}"
        model_id = f"kangelicon:{relative}"
        assets = output / "resourcepack/assets/kangelicon"
        with Image.open(assets / f"textures/{relative}.png") as image:
            if image.size != (16, 16) or image.mode != "RGBA":
                raise ValueError(f"Invalid texture dimensions/mode: {name}")
            if not set(pixels(image)) <= allowed:
                raise ValueError(f"Unexpected palette or partial alpha: {name}")
            if image.getchannel("A").getextrema() != (0, 255):
                raise ValueError(f"Missing transparency or opaque pixels: {name}")
            if image.tobytes() != expected.tobytes():
                raise ValueError(f"PNG does not match rendered texture: {name}")
            digest = hashlib.sha256(image.tobytes()).hexdigest()
            if digest in hashes:
                raise ValueError(f"Duplicate icon artwork: {name}, {hashes[digest]}")
            hashes[digest] = name
        model = json.loads((assets / f"models/{relative}.json").read_text(encoding="utf-8"))
        if model != {"parent": "minecraft:item/generated", "textures": {"layer0": model_id}}:
            raise ValueError(f"Invalid generated item model: {name}")
        item = json.loads((assets / f"items/{relative}.json").read_text(encoding="utf-8"))
        if item != {"model": {"type": "minecraft:model", "model": model_id}}:
            raise ValueError(f"Invalid modern item definition: {name}")
    config = (output / "configuration/chotenfun_ui.yml").read_text(encoding="utf-8")
    expected_config = configuration()
    if config != expected_config or len(set(NAMES)) != len(NAMES):
        raise ValueError("Invalid CraftEngine item configuration or duplicate names")


def configuration():
    lines = ["# Generated by tools/generate_ui_icons.py; item-model IDs match model paths.", "items:"]
    for name in NAMES:
        lines.extend((f"  kangelicon:ctf_ui_{name}:", "    material: paper",
                      f"    model: kangelicon:gui/chotenfun/{name}"))
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT, help="CraftEngine pack root")
    parser.add_argument("--preview", type=Path, default=ROOT / "build/ui-icons-preview.png")
    args = parser.parse_args()
    output = args.output.resolve()
    preview = args.preview.resolve()
    if preview.is_relative_to(output / "resourcepack"):
        parser.error("The contact sheet must be outside the resourcepack directory")
    icons = {name: render(name) for name in NAMES}
    assets = output / "resourcepack/assets/kangelicon"
    for name, image in icons.items():
        relative = f"gui/chotenfun/{name}"
        model_id = f"kangelicon:{relative}"
        texture = assets / f"textures/{relative}.png"
        texture.parent.mkdir(parents=True, exist_ok=True)
        image.save(texture, optimize=False, compress_level=9)
        documents = {
            f"models/{relative}.json": {"parent": "minecraft:item/generated", "textures": {"layer0": model_id}},
            f"items/{relative}.json": {"model": {"type": "minecraft:model", "model": model_id}},
        }
        for path, document in documents.items():
            target = assets / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(json.dumps(document, indent=2) + "\n", encoding="utf-8")
    config = output / "configuration/chotenfun_ui.yml"
    config.parent.mkdir(parents=True, exist_ok=True)
    config.write_text(configuration(), encoding="utf-8")
    make_preview(icons, preview)
    validate(output, icons)
    print(f"Validated {len(icons)} unique RGBA 16x16 icons, models, item definitions, and CE entries.")
    print(f"Pack: {output}")
    print(f"Preview: {preview}")
    print("Names: " + ", ".join(NAMES))


if __name__ == "__main__":
    main()
