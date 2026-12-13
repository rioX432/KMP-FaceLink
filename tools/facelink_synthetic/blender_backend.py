"""`blender-rig/1`: the photoreal rig backend. BLOCKED; it never renders and never reports success.

Rendering human-like rigs (for example MPFB2/MakeHuman, FLAME or Microsoft FaceSynthetics assets)
needs an owner decision on the code, model, texture, rig and derivative licences of each asset.
That decision has not been made, so this repository vendors no face asset, installs no Blender and
imports no `bpy`. This module only checks that a recipe declares a rights-approved asset manifest,
without opening any asset file (authorization is checked before data is opened), and then refuses.

When the decision exists, the asset manifest format below is the gate the real backend must keep.
"""

from __future__ import annotations

import re
from pathlib import Path
from typing import Any, Mapping

from tools.facelink_synthetic.sequence_contract import (
    SyntheticFixtureError,
    array,
    constant,
    fail,
    load_json,
    obj,
    string,
)

ASSET_MANIFEST_SCHEMA = "facelink-synthetic-asset-manifest/1"
ASSET_KEYS = (
    "asset_id", "kind", "source_url", "sha256", "license_id", "license_verified_by", "rights_approval_ref",
    "identifiable_person", "approved_for_product_qa",
)
ASSET_KINDS = ("rig", "texture", "hdri", "accessory")
_SHA256 = re.compile(r"^[0-9a-f]{64}$")
_ID = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{0,63}$")


class GenerationBlocked(Exception):
    """The backend cannot run here. Never a success; the CLI exits with the BLOCKED code."""


def validate_asset_manifest(value: Any) -> Mapping[str, Any]:
    item = obj(value, "asset_manifest", ("schema_version", "assets"))
    constant(item["schema_version"], "asset_manifest.schema_version", ASSET_MANIFEST_SCHEMA)
    for index, entry in enumerate(array(item["assets"], "asset_manifest.assets")):
        path = f"asset_manifest.assets[{index}]"
        asset = obj(entry, path, ASSET_KEYS)
        string(asset["asset_id"], f"{path}.asset_id", _ID)
        if asset["kind"] not in ASSET_KINDS:
            raise fail("rights", f"{path}.kind: {asset['kind']!r} is not one of {list(ASSET_KINDS)}")
        string(asset["source_url"], f"{path}.source_url")
        string(asset["sha256"], f"{path}.sha256", _SHA256)
        for key in ("license_id", "license_verified_by", "rights_approval_ref"):
            string(asset[key], f"{path}.{key}")
        if asset["identifiable_person"] is not False:
            raise fail("rights", f"{path}.identifiable_person: no identifiable person's likeness without permission")
        if asset["approved_for_product_qa"] is not True:
            raise fail("rights", f"{path}.approved_for_product_qa: the asset is not approved for product QA")
    return item


def run(recipe: Mapping[str, Any], recipe_directory: Path) -> dict[str, bytes]:
    reference = recipe["asset_manifest"]
    if reference is None:
        raise GenerationBlocked(
            "blender-rig/1 needs a declared, rights-approved asset manifest (recipe.asset_manifest); none is declared. "
            "Asset and derivative licences for human-like rigs await an owner decision."
        )
    path = (recipe_directory / reference).resolve()
    if not path.is_file():
        raise GenerationBlocked(f"blender-rig/1: asset manifest {reference!r} does not exist")
    try:
        validate_asset_manifest(load_json(path.read_bytes(), "asset manifest"))
    except SyntheticFixtureError as error:
        raise GenerationBlocked(f"blender-rig/1: asset manifest rejected: {error.reason}") from error
    raise GenerationBlocked(
        "blender-rig/1 is not implemented in this repository: no Blender, bpy or face asset is installed or "
        "vendored. See tools/facelink_synthetic/README.md for what the backend must emit."
    )
