#!/usr/bin/env python3
"""Seed dim_place_category_v2 (679 GeoNames codes) & dim_osm_tag_rule_v2 (OSM tag rules) into dc-postgres."""
import json
import subprocess
import sys

sys.path.insert(0, "/opt/workspace/continew/place-service")
from importers.governance_v2 import config_v2, GEONAMES_STATUS

GROUP_CN = {
    "administrative": "行政地名",
    "settlement": "居民地",
    "locality": "未细分命名地点",
    "terrain": "陆地地形与海岸地貌",
    "natural_water": "自然水文",
    "artificial_water": "人工水系",
    "undersea": "水下地形",
    "vegetation": "植被与农业",
    "region_reserve": "区域与保护地",
    "transport": "交通网络与设施",
    "industry_utility": "工业与公用设施",
    "public_civic": "公共与生活设施",
    "building_cultural": "建筑与文化地标",
}


def display_tier_for(raw_code: str, cat_code: str) -> int:
    c = cat_code.replace("v2:", "")
    if raw_code in ("A.PCLI", "A.PCL", "A.PCLF", "A.PCLS") or c == "country":
        return 1
    if raw_code in ("A.ADM1", "P.PPLC", "P.PPLG") or c in ("ocean", "sea", "continent"):
        return 2
    if raw_code in ("A.ADM2", "P.PPLA") or c in ("city", "mountain_range", "desert", "plateau"):
        return 3
    if raw_code in ("A.ADM3", "P.PPLA2") or c in ("administrative_area", "lake", "island", "river_stream", "airport", "port"):
        return 4
    if raw_code in ("A.ADM4", "P.PPLA3") or c in ("town", "bay", "strait", "peninsula", "park", "university"):
        return 5
    return 6


def match_dist_for(group_key: str, cat_code: str) -> float:
    c = cat_code.replace("v2:", "")
    if group_key in ("building_cultural", "public_civic", "industry_utility") and c not in ("park", "nature_reserve"):
        return 300.0
    if group_key in ("transport", "settlement", "administrative") or c in ("park", "port", "airport"):
        return 1000.0
    return 2000.0


def sql_str(v):
    if v is None:
        return "NULL"
    return "'" + str(v).replace("'", "''") + "'"


def main():
    cfg = config_v2()
    code_to_meta = {}
    for grp_key, entries in cfg["categories"].items():
        grp_cn = GROUP_CN.get(grp_key, grp_key)
        for cat_code, cat_name in entries.items():
            code_to_meta[cat_code] = (grp_key, grp_cn, cat_name)

    lines = ["BEGIN;"]
    lines.append("TRUNCATE TABLE dim_place_category_v2, dim_osm_tag_rule_v2 RESTART IDENTITY;")

    for raw_code, cat_code in sorted(cfg["geonames"].items()):
        grp_key, grp_cn, cat_name = code_to_meta[cat_code]
        status = GEONAMES_STATUS.get(raw_code, "active")
        tier = display_tier_for(raw_code, cat_code)
        dist = match_dist_for(grp_key, cat_code)
        extra = "historical_capital" if raw_code == "P.PPLCH" else None
        lines.append(
            f"INSERT INTO dim_place_category_v2 (source_scheme, raw_code, category_group, category_code, category_name, default_status, display_tier, extra_role, match_max_dist_m) "
            f"VALUES ('GEONAMES', {sql_str(raw_code)}, {sql_str(grp_cn)}, {sql_str(cat_code)}, {sql_str(cat_name)}, {sql_str(status)}, {tier}, {sql_str(extra)}, {dist});"
        )

    # Sort OSM rules: compound (2 tags) first = lower priority number = higher precedence
    osm_rules = sorted(cfg["osm"], key=lambda r: (-len(r[0]), sorted(r[0].items())))
    for idx, (tags, cat_code, _geoms) in enumerate(osm_rules, start=1):
        grp_key, grp_cn, cat_name = code_to_meta[cat_code]
        items = sorted(tags.items())
        k1, v1 = items[0]
        k2, v2 = items[1] if len(items) > 1 else (None, None)
        tier = display_tier_for("", cat_code)
        dist = match_dist_for(grp_key, cat_code)
        lines.append(
            f"INSERT INTO dim_osm_tag_rule_v2 (priority, tag_key_1, tag_val_1, tag_key_2, tag_val_2, category_group, category_code, category_name, default_status, display_tier, match_max_dist_m) "
            f"VALUES ({idx}, {sql_str(k1)}, {sql_str(v1)}, {sql_str(k2)}, {sql_str(v2)}, {sql_str(grp_cn)}, {sql_str(cat_code)}, {sql_str(cat_name)}, 'active', {tier}, {dist});"
        )

    lines.append("COMMIT;")
    sql_payload = "\n".join(lines)

    proc = subprocess.run(
        ["docker", "exec", "-i", "dc-postgres", "psql", "-v", "ON_ERROR_STOP=1", "-U", "dcadmin", "-d", "datacollect"],
        input=sql_payload,
        text=True,
        capture_output=True,
    )
    if proc.returncode != 0:
        print(proc.stderr, file=sys.stderr)
        sys.exit(proc.returncode)
    print(f"Seeded {len(cfg['geonames'])} GeoNames rules & {len(osm_rules)} OSM tag rules successfully.")


if __name__ == "__main__":
    main()
