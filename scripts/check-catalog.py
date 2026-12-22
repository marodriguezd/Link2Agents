#!/usr/bin/env python3
"""Chequeo de deriva del catálogo de operaciones (diseño PR #23).

La lista cerrada vive en tres superficies que deben coincidir con
ops/catalog.json: el ejecutor Kotlin (KNOWN_OPS + ping), el cliente
Python (las operaciones que su app falsa de tests implementa, que es
su espejo del protocolo) y el SDK TypeScript (ops/ts/src/ops.ts).
Si alguna difiere, sale 1 y el guantelete falla.
"""

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def catalog_ops() -> set[str]:
    data = json.loads((ROOT / "ops" / "catalog.json").read_text())
    return {op["name"] for op in data["ops"]}


def catalog_bridges() -> set[str]:
    data = json.loads((ROOT / "ops" / "catalog.json").read_text())
    return {bridge["name"] for bridge in data.get("bridges", [])}


def kotlin_bridges() -> set[str]:
    path = ROOT / "app/src/main/java/com/marodriguezd/enlace/executor/BridgeManager.kt"
    if not path.exists():
        return set()
    return set(re.findall(r'const val USE_\w+ = "(\w+)"', path.read_text()))


def python_bridges() -> set[str]:
    fake = (ROOT / "server/tests/test_device.py").read_text()
    declared = re.search(r"KNOWN_BRIDGES = \{([^}]*)\}", fake)
    return set(re.findall(r'"(\w+)"', declared.group(1))) if declared else set()


def ts_bridges() -> set[str] | None:
    path = ROOT / "ops" / "ts" / "src" / "bridges.ts"
    if not path.exists():
        return None
    text = path.read_text()
    block = re.search(r"BRIDGE_BUILDERS = \{(.*?)\} as const", text, re.DOTALL)
    if not block:
        return set()
    return set(re.findall(r'"(\w+)":', block.group(1)))


def kotlin_ops() -> set[str]:
    text = (ROOT / "app/src/main/java/com/marodriguezd/enlace/executor/Executor.kt").read_text()
    ops = set(re.findall(r'const val OP_\w+ = "(\w+)"', text))
    return ops


def python_ops() -> set[str]:
    fake = (ROOT / "server/tests/test_device.py").read_text()
    declared = re.search(r"KNOWN_OPS = \{([^}]*)\}", fake)
    ops = set(re.findall(r'"(\w+)"', declared.group(1))) if declared else set()
    return ops | set(re.findall(r'op == "(\w+)"', fake))


def ts_ops() -> set[str] | None:
    path = ROOT / "ops" / "ts" / "src" / "ops.ts"
    if not path.exists():
        return None  # el SDK aún no existe: se avisa, no se falla
    return set(re.findall(r'op: "(\w+)"', path.read_text())) | \
        set(re.findall(r'"(\w+)": \{', path.read_text()))


def main() -> int:
    expected = catalog_ops()
    surfaces = {
        "ejecutor Kotlin": kotlin_ops(),
        "cliente Python (app falsa)": python_ops(),
        "SDK TypeScript": ts_ops(),
    }
    failed = False
    for name, ops in surfaces.items():
        if ops is None:
            print(f"aviso: {name}: aún no existe, chequeo omitido")
            continue
        if not ops:
            print(f"DERIVA: {name}: no se encontraron operaciones (¿ruta cambiada?)")
            failed = True
            continue
        missing = expected - ops
        extra = ops - expected
        if missing or extra:
            print(f"DERIVA: {name}: faltan {sorted(missing)}, sobran {sorted(extra)}")
            failed = True
        else:
            print(f"catálogo ≡ {name} ({len(ops)} operaciones)")
    expected_bridges = catalog_bridges()
    bridge_surfaces = {
        "puentes Kotlin": kotlin_bridges(),
        "puentes Python (app falsa)": python_bridges(),
        "puentes TypeScript": ts_bridges(),
    }
    for name, uses in bridge_surfaces.items():
        if uses is None:
            print(f"aviso: {name}: aún no existe, chequeo omitido")
            continue
        missing = expected_bridges - uses
        extra = uses - expected_bridges
        if missing or extra:
            print(f"DERIVA: {name}: faltan {sorted(missing)}, sobran {sorted(extra)}")
            failed = True
        else:
            print(f"catálogo ≡ {name} ({len(uses)} puentes)")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
