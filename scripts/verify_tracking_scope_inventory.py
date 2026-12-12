#!/usr/bin/env python3
"""Bind docs/migration/tracking-scope.json to the build, distribution and reference surfaces.

The inventory classifies every Gradle project and included build, records which distribution
channels each project currently reaches, and, for each out-of-scope candidate, lists every tracked
file that still references it. This script fails when the inventory and the repository disagree:

- a project in `settings.gradle.kts` that the inventory does not classify, or the reverse;
- a duplicate inventory entry or an unknown classification, disposition or surface;
- a mismatch with the root `publishableModules`, POM descriptions or Dokka aggregation, the BOM
  constraints, a module's declared `XCFramework(...)`, the XCFramework publish matrix, the Swift
  manifest generator's canonical order or the committed `Package.swift` products;
- a recorded project dependency that differs from the module's build file;
- a retained module that depends on an out-of-scope candidate;
- a tracked file that references a candidate's artifact, package or framework name without being
  covered by that candidate's inbound-reference checklist, or a checklist entry that no longer
  covers any reference;
- a removed module (`removedModules`) that is still included, still has tracked files in its directory,
  is still named by a tracked file outside its explicit `historicalReferences`, or carries a stale
  historical reference;
- a protected contract whose source file is missing, or that nothing in the inventory references;
- a classification table, removed-module table or protected-contract list in
  docs/migration/tracking-only.md that disagrees with the inventory.

It changes nothing. A clean run means the inventory matches the files it reads; it does not mean
any module is unused outside this repository. See docs/migration/tracking-only.md.
"""

from __future__ import annotations

import ast
import json
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
INVENTORY_PATH = "docs/migration/tracking-scope.json"
SCHEMA = "facelink-tracking-scope/1"

CLASSIFICATIONS = frozenset(
    {
        "core-tracking",
        "tracking-adjacent",
        "internal-measurement",
        "out-of-scope-candidate",
        "distribution",
        "sample",
        "tooling",
    }
)
DISPOSITIONS = frozenset({"retain", "removal-approved"})
SURFACES = frozenset({"build", "distribution", "ci", "sample", "source", "docs", "tooling"})
# Classifications that ship to consumers through Maven, the BOM or SwiftPM must never depend on a
# removal candidate, otherwise deleting the candidate breaks a retained artifact.
RETAINED_LIBRARY_CLASSIFICATIONS = frozenset(
    {"core-tracking", "tracking-adjacent", "internal-measurement"}
)
NEVER_PUBLISHED = frozenset({"internal-measurement", "sample", "tooling"})

# Files every check reads, relative to the repository root. Module build files are added per project.
SETTINGS = "settings.gradle.kts"
ROOT_BUILD = "build.gradle.kts"
BOM_BUILD = "kmp-facelink-bom/build.gradle.kts"
PUBLISH_WORKFLOW = ".github/workflows/publish-github-packages.yml"
SWIFT_GENERATOR = "scripts/generate-package-swift.py"
SWIFT_MANIFEST = "Package.swift"
MIGRATION_DOC = "docs/migration/tracking-only.md"

MAX_SCANNED_BYTES = 2 * 1024 * 1024


# --------------------------------------------------------------------------------------------------
# Source parsers. Each one fails loudly when its anchor is missing, so a refactor of the parsed file
# cannot turn a check into a silent pass over an empty list.
# --------------------------------------------------------------------------------------------------


def _strip_kotlin_comments(text: str) -> str:
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.DOTALL)
    return re.sub(r"(?m)//.*$", "", text)


def parse_includes(settings: str) -> list[str]:
    """Project paths from every `include(...)` call, in declaration order."""
    code = _strip_kotlin_comments(settings)
    paths: list[str] = []
    for arguments in re.findall(r"(?m)^\s*include\s*\(([^)]*)\)", code):
        paths.extend(re.findall(r'"(:[^"]+)"', arguments))
    if not paths:
        raise ValueError(f"{SETTINGS} declares no include(...) projects")
    return paths


def parse_included_builds(settings: str) -> list[str]:
    return re.findall(r'includeBuild\s*\(\s*"([^"]+)"\s*\)', _strip_kotlin_comments(settings))


def _set_of_strings(build: str, name: str) -> list[str]:
    match = re.search(rf"val {re.escape(name)} = setOf\((.*?)\n\)", build, re.DOTALL)
    if match is None:
        raise ValueError(f"{ROOT_BUILD} does not define {name} = setOf(...)")
    return re.findall(r'"([^"]+)"', _strip_kotlin_comments(match.group(1)))


def parse_publishable(build: str) -> list[str]:
    return _set_of_strings(build, "publishableModules")


def parse_pom_descriptions(build: str) -> list[str]:
    match = re.search(r"val pomDescriptions = mapOf\((.*?)\n\)", build, re.DOTALL)
    if match is None:
        raise ValueError(f"{ROOT_BUILD} does not define pomDescriptions = mapOf(...)")
    return re.findall(r'"([^"]+)"\s+to\s+"', match.group(1))


def parse_dokka(build: str) -> list[str]:
    return re.findall(r'(?m)^\s*dokka\(project\("(:[^"]+)"\)\)', _strip_kotlin_comments(build))


def parse_bom(bom: str) -> list[str]:
    match = re.search(r"constraints\s*\{(.*?)\n\s*\}", bom, re.DOTALL)
    if match is None:
        raise ValueError(f"{BOM_BUILD} has no constraints block")
    return re.findall(r'api\(project\("(:[^"]+)"\)\)', _strip_kotlin_comments(match.group(1)))


def parse_xcframework_declarations(module_build: str) -> list[str]:
    return re.findall(r'XCFramework\(\s*"([^"]+)"\s*\)', _strip_kotlin_comments(module_build))


def parse_project_dependencies(module_build: str) -> list[str]:
    return sorted(set(re.findall(r'project\(\s*"(:[^"]+)"\s*\)', _strip_kotlin_comments(module_build))))


def parse_publish_matrix(workflow: str) -> list[tuple[str, str]]:
    """(module, framework) pairs from the build-xcframeworks job's matrix."""
    job = re.search(r"(?ms)^  build-xcframeworks:\n(.*?)(?=^  [A-Za-z0-9_-]+:\n|\Z)", workflow)
    if job is None:
        raise ValueError(f"{PUBLISH_WORKFLOW} has no build-xcframeworks job")
    matrix = re.search(r"(?ms)^\s*matrix:\s*\n\s*module:\s*\n(.*?)(?=^\s*steps:)", job.group(1))
    if matrix is None:
        raise ValueError(f"{PUBLISH_WORKFLOW} build-xcframeworks has no matrix.module list")
    pairs = re.findall(r"-\s*name:\s*(\S+)\s*\n\s*framework:\s*(\S+)", matrix.group(1))
    if not pairs:
        raise ValueError(f"{PUBLISH_WORKFLOW} matrix.module list is empty")
    return pairs


def parse_canonical_order(generator: str) -> list[str]:
    tree = ast.parse(generator)
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(
            isinstance(target, ast.Name) and target.id == "CANONICAL_ORDER" for target in node.targets
        ):
            value = ast.literal_eval(node.value)
            if not isinstance(value, list) or not all(isinstance(item, str) for item in value):
                raise ValueError(f"{SWIFT_GENERATOR} CANONICAL_ORDER is not a list of strings")
            return value
    raise ValueError(f"{SWIFT_GENERATOR} does not define CANONICAL_ORDER")


def parse_swift_products(manifest: str) -> list[str]:
    products = re.findall(r'\.library\(\s*name:\s*"([^"]+)"', manifest)
    if not products:
        raise ValueError(f"{SWIFT_MANIFEST} declares no .library products")
    return products


def module_build_path(project_path: str) -> str:
    return f"{project_path.lstrip(':').replace(':', '/')}/build.gradle.kts"


def artifact_name(project_path: str) -> str:
    return project_path.rsplit(":", 1)[-1]


# --------------------------------------------------------------------------------------------------
# Checks.
# --------------------------------------------------------------------------------------------------


def _duplicates(items: list[str]) -> list[str]:
    seen: set[str] = set()
    repeated: list[str] = []
    for item in items:
        if item in seen and item not in repeated:
            repeated.append(item)
        seen.add(item)
    return repeated


def _compare(label: str, expected: list[str] | set[str], actual: list[str] | set[str]) -> list[str]:
    violations = [f"{label}: duplicate entry {item!r}" for item in _duplicates(list(actual))]
    missing = sorted(set(expected) - set(actual))
    extra = sorted(set(actual) - set(expected))
    if missing:
        violations.append(f"{label}: inventory expects {missing} but the source does not declare them")
    if extra:
        violations.append(f"{label}: source declares {extra} but the inventory does not record them")
    return violations


def reference_pattern(project: dict) -> re.Pattern[str]:
    """Spellings that name a candidate: artifact/Gradle path, Kotlin package and Swift framework."""
    artifact = artifact_name(project["path"])
    alternatives = [rf"(?<![\w-]){re.escape(artifact)}(?![\w-])"]
    for package in project.get("packages", []):
        alternatives.append(rf"(?<![\w.]){re.escape(package)}(?![\w])")
    framework = project.get("xcframework")
    if framework:
        alternatives.append(rf"(?<![\w]){re.escape(framework)}(?![\w])")
    return re.compile("|".join(alternatives))


def _schema_violations(inventory: dict) -> list[str]:
    violations: list[str] = []
    if inventory.get("schema") != SCHEMA:
        violations.append(f"inventory schema must be {SCHEMA!r}")
    baseline = inventory.get("baseline", {})
    if not re.fullmatch(r"[0-9a-f]{40}", str(baseline.get("commit", ""))):
        violations.append("baseline.commit must be a full 40-hex commit SHA")
    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", str(baseline.get("date", ""))):
        violations.append("baseline.date must be YYYY-MM-DD")

    paths = [project.get("path", "") for project in inventory.get("gradleProjects", [])]
    violations += [f"gradleProjects: duplicate entry {path!r}" for path in _duplicates(paths)]
    contract_ids = [contract.get("id", "") for contract in inventory.get("protectedContracts", [])]
    violations += [f"protectedContracts: duplicate id {cid!r}" for cid in _duplicates(contract_ids)]

    removed_paths = [module.get("path", "") for module in inventory.get("removedModules", [])]
    violations += [f"removedModules: duplicate entry {path!r}" for path in _duplicates(removed_paths)]
    for path in sorted(set(removed_paths) & set(paths)):
        violations.append(f"{path}: listed both as a Gradle project and as a removed module")
    for module in inventory.get("removedModules", []):
        path = module.get("path", "<missing path>")
        for key in ("removedBy", "replacement"):
            if not str(module.get(key, "")).strip():
                violations.append(f"{path}: removed module needs a non-empty {key}")
        refs = module.get("historicalReferences", [])
        violations += [
            f"{path}: duplicate historical reference {ref!r}"
            for ref in _duplicates([entry.get("path", "") for entry in refs])
        ]
        for entry in refs:
            if not str(entry.get("reason", "")).strip():
                violations.append(f"{path}: historical reference {entry.get('path')!r} needs a reason")

    for project in inventory.get("gradleProjects", []):
        path = project.get("path", "<missing path>")
        classification = project.get("classification")
        if classification not in CLASSIFICATIONS:
            violations.append(f"{path}: unknown classification {classification!r}")
        disposition = project.get("disposition")
        if disposition not in DISPOSITIONS:
            violations.append(f"{path}: unknown disposition {disposition!r}")
        candidate = classification == "out-of-scope-candidate"
        if candidate != (disposition == "removal-approved"):
            violations.append(f"{path}: only out-of-scope candidates carry the removal-approved disposition")
        for key in ("maven", "bom", "dokka", "xcframeworkPublished", "swiftProduct"):
            if type(project.get(key)) is not bool:
                violations.append(f"{path}: {key} must be true or false")
        if classification in NEVER_PUBLISHED and any(
            project.get(key) for key in ("maven", "bom", "xcframeworkPublished", "swiftProduct")
        ):
            violations.append(f"{path}: a {classification} project must not be published")
        if project.get("xcframeworkPublished") and not project.get("xcframework"):
            violations.append(f"{path}: xcframeworkPublished requires a declared xcframework")
        for cid in project.get("protectedContracts", []):
            if cid not in contract_ids:
                violations.append(f"{path}: unknown protected contract {cid!r}")
        removal = project.get("removal")
        if candidate:
            if not isinstance(removal, dict):
                violations.append(f"{path}: an out-of-scope candidate needs a removal checklist")
                continue
            if not removal.get("inboundReferences"):
                violations.append(f"{path}: removal.inboundReferences must not be empty")
            if not removal.get("ownedSurfaces"):
                violations.append(f"{path}: removal.ownedSurfaces must not be empty")
            for entry in removal.get("inboundReferences", []):
                if entry.get("surface") not in SURFACES:
                    violations.append(
                        f"{path}: inbound reference {entry.get('path')!r} has unknown surface "
                        f"{entry.get('surface')!r}"
                    )
            refs = [entry.get("path", "") for entry in removal.get("inboundReferences", [])]
            violations += [f"{path}: duplicate inbound reference {ref!r}" for ref in _duplicates(refs)]
        elif removal is not None:
            violations.append(f"{path}: only out-of-scope candidates carry a removal checklist")
    return violations


def _removal_order_violations(projects: dict[str, dict], removed: set[str]) -> list[str]:
    violations: list[str] = []
    candidates = {
        path for path, project in projects.items()
        if project.get("classification") == "out-of-scope-candidate"
    }
    for path in sorted(candidates):
        after = projects[path]["removal"].get("removeAfter", [])
        for other in after:
            if other not in candidates and other not in removed:
                violations.append(
                    f"{path}: removeAfter names {other!r}, which is neither a candidate nor removed"
                )
        # A candidate that another candidate depends on can only go after its dependents.
        for dependent in sorted(candidates):
            if path in projects[dependent].get("dependsOn", []) and dependent not in after:
                violations.append(
                    f"{path}: {dependent} depends on it, so removeAfter must include {dependent}"
                )

    # removeAfter must be acyclic, otherwise no deletion order exists.
    state: dict[str, int] = {}

    def visit(node: str, trail: list[str]) -> None:
        if state.get(node) == 1:
            violations.append(f"removeAfter cycle: {' -> '.join(trail + [node])}")
            return
        if state.get(node) == 2:
            return
        state[node] = 1
        for nxt in projects[node].get("removal", {}).get("removeAfter", []):
            if nxt in candidates:
                visit(nxt, trail + [node])
        state[node] = 2

    for path in sorted(candidates):
        visit(path, [])
    return violations


def removal_order(inventory: dict) -> list[str]:
    """A deletion order that satisfies every removeAfter constraint (stable, by inventory order)."""
    projects = [
        project for project in inventory["gradleProjects"]
        if project["classification"] == "out-of-scope-candidate"
    ]
    remaining = [project["path"] for project in projects]
    pending = set(remaining)
    after = {
        project["path"]: set(project["removal"].get("removeAfter", [])) & pending for project in projects
    }
    order: list[str] = []
    while remaining:
        ready = [path for path in remaining if after[path] <= set(order)]
        if not ready:
            raise ValueError("removeAfter constraints are cyclic")
        order.append(ready[0])
        remaining.remove(ready[0])
    return order


def _excluded(inventory: dict, file_path: str) -> bool:
    return any(
        file_path == rule or (rule.endswith("/") and file_path.startswith(rule))
        for rule in inventory.get("referenceScanExclusions", [])
    )


def _references(inventory: dict, entry: dict, tracked: dict[str, str]) -> list[str]:
    """Tracked files outside the module's directory and the scan exclusions that name it."""
    own_directory = module_build_path(entry["path"]).rsplit("/", 1)[0] + "/"
    pattern = reference_pattern(entry)
    # Plain substring tests first: the anchored pattern only runs on files that can match.
    needles = [artifact_name(entry["path"]), *entry.get("packages", [])]
    if entry.get("xcframework"):
        needles.append(entry["xcframework"])
    return sorted(
        file_path for file_path, text in tracked.items()
        if not file_path.startswith(own_directory) and not _excluded(inventory, file_path)
        and any(needle in text for needle in needles) and pattern.search(text)
    )


def _checklist_violations(
    label: str, referencing: list[str], entries: list[str], unlisted: str, stale: str
) -> list[str]:
    def covers(entry: str, file_path: str) -> bool:
        return file_path == entry or (entry.endswith("/") and file_path.startswith(entry))

    violations = [
        f"{label}: {file_path} {unlisted}"
        for file_path in referencing
        if not any(covers(entry, file_path) for entry in entries)
    ]
    violations += [
        f"{label}: {stale.format(entry=entry)}"
        for entry in entries
        if not any(covers(entry, file_path) for file_path in referencing)
    ]
    return violations


def reference_violations(inventory: dict, tracked: dict[str, str]) -> list[str]:
    """Every tracked file naming a candidate is on its checklist, and every entry is still live."""
    violations: list[str] = []
    for project in inventory["gradleProjects"]:
        if project.get("classification") != "out-of-scope-candidate":
            continue
        violations += _checklist_violations(
            project["path"],
            _references(inventory, project, tracked),
            [entry["path"] for entry in project["removal"].get("inboundReferences", [])],
            "references it but is not on its inbound-reference checklist",
            "inbound reference {entry!r} no longer references it; remove the stale checklist entry",
        )
    return violations


def removed_module_violations(inventory: dict, settings: str, tracked: dict[str, str]) -> list[str]:
    """A removed module is gone from the build and named only by explicit historical references."""
    violations: list[str] = []
    included = set(parse_includes(settings))
    for module in inventory.get("removedModules", []):
        path = module["path"]
        if path in included:
            violations.append(f"{path}: removed module is still included in {SETTINGS}")
        own_directory = module_build_path(path).rsplit("/", 1)[0] + "/"
        leftovers = sorted(file_path for file_path in tracked if file_path.startswith(own_directory))
        if leftovers:
            violations.append(f"{path}: removed module still has tracked files, e.g. {leftovers[0]}")
        violations += _checklist_violations(
            path,
            _references(inventory, module, tracked),
            [entry["path"] for entry in module.get("historicalReferences", [])],
            "names the removed module but is not an explicit historical reference",
            "historical reference {entry!r} no longer names it; remove the stale entry",
        )
    return violations


def inventory_violations(inventory: dict, sources: dict[str, str], tracked: dict[str, str]) -> list[str]:
    """All disagreements between the inventory, the build/distribution sources and tracked files.

    `sources` maps the fixed files above plus each project's build file to their text; `tracked`
    maps every tracked text file to its text and is used for path existence and reference scans.
    """
    violations = _schema_violations(inventory)
    if violations:
        return violations

    projects = {project["path"]: project for project in inventory["gradleProjects"]}
    settings = sources[SETTINGS]
    root_build = sources[ROOT_BUILD]

    violations += _compare("settings.gradle.kts include()", list(projects), parse_includes(settings))
    violations += _compare(
        "settings.gradle.kts includeBuild()",
        [build["path"] for build in inventory.get("includedBuilds", [])],
        parse_included_builds(settings),
    )
    for build in inventory.get("includedBuilds", []):
        if build.get("classification") not in CLASSIFICATIONS:
            violations.append(f"included build {build.get('path')}: unknown classification")

    maven = [artifact_name(path) for path, project in projects.items() if project["maven"]]
    violations += _compare("build.gradle.kts publishableModules", maven, parse_publishable(root_build))
    violations += _compare("build.gradle.kts pomDescriptions", maven, parse_pom_descriptions(root_build))
    violations += _compare(
        "build.gradle.kts dokka(project(...))",
        [path for path, project in projects.items() if project["dokka"]],
        parse_dokka(root_build),
    )
    violations += _compare(
        "kmp-facelink-bom constraints",
        [path for path, project in projects.items() if project["bom"]],
        parse_bom(sources[BOM_BUILD]),
    )

    for path, project in projects.items():
        build_file = module_build_path(path)
        if build_file not in sources:
            violations.append(f"{path}: build file {build_file} is missing")
            continue
        declared = parse_xcframework_declarations(sources[build_file])
        expected = [project["xcframework"]] if project.get("xcframework") else []
        violations += _compare(f"{build_file} XCFramework(...)", expected, declared)
        violations += _compare(
            f"{build_file} project dependencies",
            project.get("dependsOn", []),
            parse_project_dependencies(sources[build_file]),
        )
        for dependency in project.get("dependsOn", []):
            if dependency not in projects:
                violations.append(f"{path}: depends on unknown project {dependency}")
            elif (
                project["classification"] in RETAINED_LIBRARY_CLASSIFICATIONS
                and projects[dependency]["classification"] == "out-of-scope-candidate"
            ):
                violations.append(f"{path}: retained module depends on candidate {dependency}")

    published_xcf = [
        (artifact_name(path), project["xcframework"])
        for path, project in projects.items() if project["xcframeworkPublished"]
    ]
    matrix = parse_publish_matrix(sources[PUBLISH_WORKFLOW])
    violations += _compare(
        "publish-github-packages.yml XCFramework matrix",
        [f"{name}/{framework}" for name, framework in published_xcf],
        [f"{name}/{framework}" for name, framework in matrix],
    )
    violations += _compare(
        "generate-package-swift.py CANONICAL_ORDER",
        [framework for _, framework in published_xcf],
        parse_canonical_order(sources[SWIFT_GENERATOR]),
    )
    violations += swift_manifest_violations(inventory, parse_swift_products(sources[SWIFT_MANIFEST]))

    violations += _removal_order_violations(
        projects, {module["path"] for module in inventory.get("removedModules", [])}
    )
    violations += removed_module_violations(inventory, settings, tracked)

    referenced_contracts: set[str] = set()
    for project in projects.values():
        referenced_contracts.update(project.get("protectedContracts", []))
    for component in inventory.get("nonGradleComponents", []):
        if component.get("classification") not in CLASSIFICATIONS:
            violations.append(f"component {component.get('path')}: unknown classification")
        if not any(
            file_path == component["path"] or file_path.startswith(component["path"].rstrip("/") + "/")
            for file_path in tracked
        ):
            violations.append(f"component {component['path']}: no tracked file at this path")
        for cid in component.get("protectedContracts", []):
            if cid not in {contract["id"] for contract in inventory["protectedContracts"]}:
                violations.append(f"component {component['path']}: unknown protected contract {cid!r}")
        referenced_contracts.update(component.get("protectedContracts", []))
    for contract in inventory.get("protectedContracts", []):
        if contract["id"] not in referenced_contracts:
            violations.append(f"protected contract {contract['id']!r} is not referenced by any entry")
        if not contract.get("sources"):
            violations.append(f"protected contract {contract['id']!r} lists no sources")
        for source in contract.get("sources", []):
            if source not in tracked:
                violations.append(f"protected contract {contract['id']!r}: source {source} is not tracked")

    violations += migration_doc_violations(inventory, sources[MIGRATION_DOC])
    violations += reference_violations(inventory, tracked)
    return violations


def swift_manifest_violations(inventory: dict, products: list[str]) -> list[str]:
    """The committed Package.swift is the last release's manifest, regenerated only by a release.

    Every project marked `swiftProduct` must be in it. A published XCFramework that has not been
    released yet (`xcframeworkPublished` without `swiftProduct`) may appear once a release ships it,
    and a removed module's framework may stay until the next release drops it; anything else is drift.
    """
    label = "Package.swift products"
    projects = inventory["gradleProjects"]
    required = {project["xcframework"] for project in projects if project["swiftProduct"]}
    allowed = required | {
        project["xcframework"] for project in projects if project["xcframeworkPublished"]
    }
    allowed |= {
        module["xcframework"] for module in inventory.get("removedModules", []) if module.get("xcframework")
    }
    violations = [f"{label}: duplicate entry {item!r}" for item in _duplicates(products)]
    missing = sorted(required - set(products))
    extra = sorted(set(products) - allowed)
    if missing:
        violations.append(f"{label}: inventory expects {missing} but the source does not declare them")
    if extra:
        violations.append(f"{label}: source declares {extra} but the inventory does not record them")
    return violations


def migration_doc_violations(inventory: dict, document: str) -> list[str]:
    """The human-readable tables in the migration guide restate the inventory, never diverge."""
    violations: list[str] = []
    rows = re.findall(r"(?m)^\| `(:[^`]+)` \| `([a-z-]+)` \|", document)
    expected = {project["path"]: project["classification"] for project in inventory["gradleProjects"]}
    violations += _compare(
        f"{MIGRATION_DOC} classification table", list(expected), [path for path, _ in rows]
    )
    for path, classification in rows:
        if path in expected and expected[path] != classification:
            violations.append(
                f"{MIGRATION_DOC}: {path} is `{classification}` in the table but "
                f"`{expected[path]}` in the inventory"
            )
    removed_rows = re.findall(r"(?m)^\| `(kmp-facelink[a-z-]*)` \| (#\d+ S\d+) \|", document)
    violations += _compare(
        f"{MIGRATION_DOC} removed-module table",
        [artifact_name(module["path"]) for module in inventory.get("removedModules", [])],
        [artifact for artifact, _ in removed_rows],
    )
    removed_by = {
        artifact_name(module["path"]): module["removedBy"] for module in inventory.get("removedModules", [])
    }
    for artifact, step in removed_rows:
        if artifact in removed_by and not removed_by[artifact].startswith(step):
            violations.append(
                f"{MIGRATION_DOC}: {artifact} is removed by {step} in the table but "
                f"{removed_by[artifact]!r} in the inventory"
            )
    for contract in inventory["protectedContracts"]:
        if f"`{contract['id']}`" not in document:
            violations.append(f"{MIGRATION_DOC}: protected contract `{contract['id']}` is not listed")
    return violations


# --------------------------------------------------------------------------------------------------
# Entry point.
# --------------------------------------------------------------------------------------------------


def tracked_text_files(root: Path) -> dict[str, str]:
    listing = subprocess.run(
        ["git", "ls-files", "-z"], cwd=root, check=True, capture_output=True
    ).stdout.decode("utf-8")
    files: dict[str, str] = {}
    for relative in filter(None, listing.split("\0")):
        path = root / relative
        if not path.is_file() or path.stat().st_size > MAX_SCANNED_BYTES:
            continue
        data = path.read_bytes()
        if b"\0" in data:
            continue
        try:
            files[relative] = data.decode("utf-8")
        except UnicodeDecodeError:
            continue
    return files


def load_sources(root: Path, inventory: dict) -> dict[str, str]:
    names = {
        SETTINGS, ROOT_BUILD, BOM_BUILD, PUBLISH_WORKFLOW, SWIFT_GENERATOR, SWIFT_MANIFEST, MIGRATION_DOC,
    }
    names.update(module_build_path(project["path"]) for project in inventory.get("gradleProjects", []))
    return {name: (root / name).read_text(encoding="utf-8") for name in names if (root / name).is_file()}


def main() -> int:
    try:
        inventory = json.loads((ROOT / INVENTORY_PATH).read_text(encoding="utf-8"))
        sources = load_sources(ROOT, inventory)
        tracked = tracked_text_files(ROOT)
        violations = inventory_violations(inventory, sources, tracked)
    except (OSError, ValueError, KeyError, subprocess.CalledProcessError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1
    if violations:
        for violation in violations:
            print(f"FAIL: {violation}", file=sys.stderr)
        return 1
    order = " -> ".join(removal_order(inventory))
    print(
        f"PASS: {len(inventory['gradleProjects'])} Gradle projects classified; "
        f"{len(inventory.get('removedModules', []))} removed modules referenced only historically; "
        f"candidate removal order: {order or 'none'}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
