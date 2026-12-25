"""Read-only regression against the retained CV27 reference tables."""
from verify_cv27 import read


def indexed(table, expected):
    rows = read(table)
    by_hull = {row["hull_number"]: row for row in rows}
    assert len(rows) == len(by_hull) == expected, (table, len(rows), len(by_hull))
    return by_hull


def compare(reference, table, columns):
    actual = indexed(table, len(reference))
    assert reference.keys() == actual.keys(), (table, reference.keys() ^ actual.keys())
    for hull, row in reference.items():
        for src, dest in columns.items():
            assert row[src] == actual[hull][dest], (table, hull, dest, row[src], actual[hull][dest])
    print(f"{table} OK ({len(reference)} rows, {len(columns)} fields per row)")


def main():
    fields = ("ship_name", "hull_number", "builder", "laid_down", "launched",
              "commissioned_raw", "decommissioned_raw", "fate", "detail_url")
    for ship_class, count in (("yorktown", 3), ("essex", 26)):
        compare(indexed("ods_cv27_" + ship_class, count), "ods_cv28_" + ship_class,
                {key: key for key in fields})

    baseline = indexed("dwd_cv27_archive", 27)
    columns = dict(equipment_name="ship_name", laid_down_date="laid_down",
                   launched_date="launched", commissioned_date="commissioned",
                   commissioned_raw="commissioned_raw", historical_status="history_status",
                   commissioned_decade="service_decade", ship_class_cn="ship_class_cn",
                   builder_raw="builder", fate="fate", detail_url="detail_url")
    compare(baseline, "dwd_cv28_archive", columns)
    compare(baseline, "dwd_cv28_replay", columns)


if __name__ == "__main__":
    main()
