"""Read-only CV27 regression checks for the local shared workspace."""
from collections import Counter, defaultdict
from datetime import datetime
import json
from urllib.request import Request, urlopen


def read(table):
    url = "http://127.0.0.1:18080/api/datasources/1/query"
    body = json.dumps({"tableName": table, "page": 1, "size": 100}).encode()
    with urlopen(Request(url, body, {"Content-Type": "application/json"}), timeout=15) as response:
        result = json.load(response)
    assert result["code"] == 0, result["message"]
    data = result["data"]
    assert len(data["records"]) == data["total"], f"{table} 结果不完整"
    return data["records"]


def normalized(raw):
    first = raw.split(";")[0].strip()
    if first[0].isdigit():
        return datetime.strptime(first, "%d %B %Y").strftime("%Y-%m-%d")
    fmt = "%b %Y" if len(first.split()[0]) == 3 else "%B %Y"
    return datetime.strptime(first, fmt).strftime("%Y-%m")


def main():
    yorktown = read("ods_cv27_yorktown")
    essex = read("ods_cv27_essex")
    archive = read("dwd_cv27_archive")
    assert (len(yorktown), len(essex), len(archive)) == (3, 26, 27)
    raw = {row["hull_number"]: row for row in yorktown + essex}
    assert len(raw) == 29
    assert len({row["equipment_id"] for row in archive}) == 27
    assert set(raw) - {row["hull_number"] for row in archive} == {"CV-35", "CV-46"}
    assert len({row["builder"] for row in yorktown}) == 1
    assert raw["CV-6"]["laid_down"] == "16 July 1934"
    assert raw["CV-8"]["laid_down"] == "25 September 1939"
    names = defaultdict(set)
    for row in archive:
        hull = row["hull_number"]
        source = raw[hull]
        assert row["equipment_id"] == "US-" + hull
        assert row["equipment_name"] == source["ship_name"]
        assert row["commissioned_raw"] == source["commissioned_raw"]
        assert row["detail_url"].startswith("https://en.wikipedia.org/wiki/")
        assert all(str(row[k] or "").strip() for k in ("equipment_name", "ship_class", "builder", "source_url"))
        names[row["equipment_name"]].add(hull)
        for src, dest in [("laid_down", "laid_down_date"), ("launched", "launched_date"),
                          ("commissioned_raw", "commissioned_date")]:
            assert normalized(source[src]) == row[dest], (hull, dest)
        assert row["laid_down_date"] <= row["launched_date"] <= row["commissioned_date"], hull
    assert names["Hornet"] == {"CV-8", "CV-12"}
    assert names["Yorktown"] == {"CV-5", "CV-10"}
    assert sum(";" in row["commissioned_raw"] for row in archive) == 18
    assert Counter(row["ship_class"] for row in archive) == {"Yorktown": 3, "Essex": 24}
    print("CV27 OK: 29 raw, 27 distinct ships, 18 with multiple commissions")
    for key in ("ship_class", "commissioned_decade", "builder", "historical_status"):
        print(key, dict(Counter(row[key] for row in archive)))


if __name__ == "__main__":
    main()
