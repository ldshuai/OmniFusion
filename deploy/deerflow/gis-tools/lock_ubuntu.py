"""Regenerate ubuntu.lock inside the pinned AIO base after apt-get update."""
import subprocess
import apt

packages = """qgis qgis-providers python3-qgis fonts-noto-cjk gdal-bin python3-gdal
proj-bin python3-rasterio python3-fiona python3-geopandas python3-matplotlib
python3-requests python3-shapely python3-pyproj""".split()
plan = subprocess.check_output(
    ["apt-get", "-s", "--no-install-recommends", "install", *packages], text=True)
cache = apt.Cache()
for line in plan.splitlines():
    if line.startswith("Remv "):
        raise RuntimeError(line)
    if line.startswith("Inst "):
        pkg = cache[line.split()[1]].candidate
        assert pkg.version in line, line
        print(pkg.record["SHA256"], pkg.filename)
