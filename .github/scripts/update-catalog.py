"""Upsert an app release entry in docs/apps.json from `gh release view --json` output."""
import argparse
import json
import re
from datetime import datetime, timezone
from pathlib import Path

META_FIELDS = ("loaderKey", "loader", "icon", "kind", "java", "mcLabel", "mcFamilies", "target")


def version_key(version: str):
    parts = re.split(r"[.\-+]", version)
    key = []
    for part in parts:
        if part.isdigit():
            key.append((0, int(part), ""))
        else:
            key.append((1, 0, part))
    return key


def match_meta(asset_name: str, version: str, meta: dict) -> tuple[int, dict]:
    stem = Path(asset_name).stem
    suffix = f"-{version}"
    if stem.endswith(suffix):
        stem = stem[: -len(suffix)]

    ordered_keys = list(meta.keys())
    for key in sorted(ordered_keys, key=len, reverse=True):
        if stem == key or stem.endswith("-" + key):
            return ordered_keys.index(key), meta[key]
    return len(ordered_keys), {}


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--catalog", required=True)
    parser.add_argument("--repo", required=True)
    parser.add_argument("--app-id", required=True)
    parser.add_argument("--category", required=True)
    parser.add_argument("--slug", required=True)
    parser.add_argument("--name", required=True)
    parser.add_argument("--summary", required=True)
    parser.add_argument("--tag-prefix", required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--tag", required=True)
    parser.add_argument("--gh-release-json", required=True)
    parser.add_argument("--metadata")
    args = parser.parse_args()

    catalog_path = Path(args.catalog)
    if catalog_path.exists():
        catalog = json.loads(catalog_path.read_text(encoding="utf-8"))
    else:
        catalog = {"repository": args.repo, "updatedAt": None, "sections": [], "apps": []}

    gh_release = json.loads(Path(args.gh_release_json).read_text(encoding="utf-8"))
    meta = json.loads(Path(args.metadata).read_text(encoding="utf-8")) if args.metadata else {}

    artifacts_with_order = []
    for asset in gh_release.get("assets", []):
        order, info = match_meta(asset["name"], args.version, meta)
        entry = {
            "name": asset["name"],
            "size": asset.get("size"),
            "url": asset["url"],
        }
        for field in META_FIELDS:
            if info.get(field) is not None:
                entry[field] = info[field]
        artifacts_with_order.append((order, asset["name"], entry))

    artifacts_with_order.sort(key=lambda item: (item[0], item[1]))
    release_entry = {
        "version": args.version,
        "tag": args.tag,
        "publishedAt": gh_release.get("publishedAt") or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "releaseUrl": gh_release.get("url"),
        "artifacts": [item[2] for item in artifacts_with_order],
    }

    apps = catalog.setdefault("apps", [])
    app = next((item for item in apps if item.get("id") == args.app_id), None)
    if app is None:
        app = {"id": args.app_id}
        apps.append(app)

    app["category"] = args.category
    app["slug"] = args.slug
    app["name"] = args.name
    app["summary"] = args.summary
    app["tagPrefix"] = args.tag_prefix
    if meta:
        app["platforms"] = list(meta.values())

    releases = [r for r in app.get("releases", []) if r.get("version") != args.version]
    releases.append(release_entry)
    releases.sort(key=lambda r: version_key(r["version"]), reverse=True)
    app["releases"] = releases
    app["latest"] = releases[0]["version"] if releases else None

    apps.sort(key=lambda item: (item.get("category", ""), item.get("slug", "")))
    catalog["repository"] = args.repo
    catalog["updatedAt"] = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    catalog_path.parent.mkdir(parents=True, exist_ok=True)
    catalog_path.write_text(json.dumps(catalog, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
