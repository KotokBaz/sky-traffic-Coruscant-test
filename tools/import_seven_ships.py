#!/usr/bin/env python3
"""Download the seven repository Axiom blueprints and convert them to Sky Traffic JSON assets."""
from __future__ import annotations

import json
import re
import subprocess
import sys
import urllib.request
from pathlib import Path
from urllib.parse import quote

ROOT = Path(__file__).resolve().parents[1]
CONVERTER = ROOT / "tools" / "bp_to_model.py"
SOURCE_DIR = ROOT / "кораблики"
RESOURCE_MODELS = ROOT / "src" / "main" / "resources" / "models"
RESOURCE_CONFIG = ROOT / "src" / "main" / "resources" / "traffic.json"
LOCAL_CONFIG = ROOT / "config" / "traffic.json"
RAW_BASE = "https://raw.githubusercontent.com/KotokBaz/sky-traffic-Coruscant-test/main/"
RELEASE_VERSION = "0.1.29"


def download_blueprint(index: int, target: Path) -> None:
    relative = f"кораблики/пример_{index}.bp"
    url = RAW_BASE + quote(relative, safe="/")
    request = urllib.request.Request(url, headers={"User-Agent": "SkyTraffic-model-import/1.0"})
    with urllib.request.urlopen(request, timeout=60) as response:
        data = response.read()
    if len(data) < 12 or data[:4] != bytes.fromhex("0ae5bb36"):
        raise RuntimeError(f"{relative}: response is not a valid Axiom .bp file")
    target.write_bytes(data)
    print(f"Downloaded {relative}: {len(data)} bytes")


def update_config(path: Path, definitions: list[dict]) -> None:
    config = json.loads(path.read_text(encoding="utf-8"))
    config["models"] = definitions
    path.write_text(json.dumps(config, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main() -> None:
    RESOURCE_MODELS.mkdir(parents=True, exist_ok=True)
    temp_dir = ROOT / "build" / "ship-blueprints"
    temp_dir.mkdir(parents=True, exist_ok=True)
    definitions = []

    for index in range(1, 8):
        blueprint = temp_dir / f"example_{index}.bp"
        output = RESOURCE_MODELS / f"ship_{index:02d}.json"
        download_blueprint(index, blueprint)
        subprocess.run(
            [sys.executable, "-I", str(CONVERTER), str(blueprint), str(output)],
            check=True,
            cwd=ROOT,
        )
        model = json.loads(output.read_text(encoding="utf-8"))
        # These two craft have a wider wingspan than fuselage length. Their
        # forward axis is Z, so the bounding-box longest-axis heuristic would
        # incorrectly turn them broadside to the traffic lane.
        if index in {4, 5}:
            model["rotationDegrees"] = 0.0
        else:
            model["rotationDegrees"] = -90.0 if model.get("lengthAxis") == "x" else 0.0
        output.write_text(json.dumps(model, separators=(",", ":")), encoding="utf-8")
        if model.get("format") != "skytraffic-model-1" or not model.get("cubes"):
            raise RuntimeError(f"Converted model {index} is empty or has an unsupported format")
        if not model.get("blockInstances"):
            raise RuntimeError(f"Converted model {index} has no source block instances")
        if any(block.get("block") == "minecraft:light" for block in model.get("blockInstances", [])):
            raise RuntimeError(f"Converted model {index} still contains a minecraft:light block")
        definitions.append({
            "id": f"ship_{index:02d}",
            "file": f"models/ship_{index:02d}.json",
            "weight": 1,
        })

    update_config(RESOURCE_CONFIG, definitions)
    update_config(LOCAL_CONFIG, definitions)

    properties = ROOT / "gradle.properties"
    content = properties.read_text(encoding="utf-8")
    match = re.search(r"(?m)^mod_version=(.+)$", content)
    if not match:
        raise RuntimeError("mod_version is missing from gradle.properties")
    current = match.group(1).strip()
    if current not in {"0.1.28", RELEASE_VERSION}:
        raise RuntimeError(f"Unexpected mod_version {current}; refusing to overwrite a newer release")
    if current != RELEASE_VERSION:
        content = re.sub(r"(?m)^mod_version=.+$", f"mod_version={RELEASE_VERSION}", content)
        properties.write_text(content, encoding="utf-8")

    print(f"Prepared {len(definitions)} ship models for Sky Traffic {RELEASE_VERSION}")


if __name__ == "__main__":
    main()
