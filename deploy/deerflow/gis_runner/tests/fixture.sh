# All samples are synthetic. No external resources or database connections.
test "$(gis-ds-env 8 --format gdal)" = PG:mock
test "$(id -u)" = 1000
qgis_process list >intermediate/algorithms.txt
grep -q 'native:buffer' intermediate/algorithms.txt
grep -q 'gdal:warpreproject' intermediate/algorithms.txt
python - <<'PY'
import hashlib
import json
import math
import subprocess
from pathlib import Path

import fiona
import geopandas
import numpy as np
import rasterio
from rasterio.transform import from_origin
from qgis.core import QgsApplication, QgsMapSettings, QgsMapRendererParallelJob, QgsVectorLayer
from qgis.PyQt.QtCore import QSize
from qgis.PyQt.QtGui import QFont, QFontMetrics, QPainter, QPdfWriter, QImage

source = b'{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"id":1},"geometry":{"type":"Point","coordinates":[1,1]}},{"type":"Feature","properties":{"id":2},"geometry":{"type":"Point","coordinates":[2,2]}}]}'
pixels = bytes([1, 2, 3, 255])
checksum = hashlib.sha256(source + pixels).hexdigest()
assert checksum == "00b0609cbdd70ca9ffb6690fcf00a958d673a2fad2d7404c73aa86ef83286be0"
Path("intermediate/sites.geojson").write_bytes(source)
subprocess.run(["ogr2ogr", "-f", "ESRI Shapefile", "intermediate/sites.shp",
                "intermediate/sites.geojson", "-a_srs", "EPSG:4326"], check=True)
subprocess.run(["ogr2ogr", "-f", "GPKG", "results/sites.gpkg", "intermediate/sites.shp",
                "-t_srs", "EPSG:3857"], check=True)
layer = geopandas.read_file("results/sites.gpkg")
assert len(layer) == 2 and layer.crs.to_epsg() == 3857 and (layer.geom_type == "Point").all()
point = layer.geometry.iloc[0]
assert math.dist((point.x, point.y), (111319.490793, 111325.142866)) < 0.01

with rasterio.open("intermediate/classes.tif", "w", driver="GTiff", width=2, height=2, count=1,
                   crs="EPSG:4326", transform=from_origin(0, 2, 1, 1), dtype="uint8", nodata=255) as ds:
    ds.write(np.frombuffer(pixels, dtype="uint8").reshape(2, 2), 1)
subprocess.run(["gdalwarp", "-t_srs", "EPSG:3857", "-ts", "4", "4", "-r", "near",
                "-te", "0", "0", "222638.982", "222684.209",
                "intermediate/classes.tif", "results/classes.tif"], check=True)
with rasterio.open("results/classes.tif") as ds:
    assert ds.crs.to_epsg() == 3857 and ds.nodata == 255
    assert np.allclose(ds.bounds, [0, 0, 222638.982, 222684.209], atol=0.001, rtol=0)
    assert ds.read(1).tolist() == [[1, 1, 2, 2]] * 2 + [[3, 3, 255, 255]] * 2

app = QgsApplication([], False)
app.initQgis()
vector = QgsVectorLayer(str(Path("results/sites.gpkg").absolute()), "站点", "ogr")
assert vector.isValid() and vector.featureCount() == 2
settings = QgsMapSettings()
settings.setLayers([vector])
extent = vector.extent()
extent.scale(1.6)
settings.setExtent(extent)
settings.setOutputSize(QSize(800, 600))
renderer = QgsMapRendererParallelJob(settings)
renderer.start()
renderer.waitForFinished()
image = renderer.renderedImage()
assert not image.isNull() and len(set(image.pixel(x, y) for x in range(800) for y in range(600))) > 1
title = "测试站点分布图"
font = QFont("Noto Sans CJK SC", 20)
assert all(QFontMetrics(font).inFont(ch) for ch in title)
painter = QPainter(image)
painter.setFont(font)
painter.drawText(30, 52, title)
painter.end()
assert image.save("results/map.png")
assert QImage("results/map.png").size() == QSize(800, 600)
pdf = QPdfWriter("results/map.pdf")
painter = QPainter(pdf)
painter.drawImage(0, 0, image.scaledToWidth(pdf.width()))
painter.end()
del pdf
assert Path("results/map.pdf").read_bytes().startswith(b"%PDF")
del renderer, settings, vector
app.exitQgis()
Path("results/report.json").write_text(json.dumps({
    "validationPassed": True, "sourceSha256": checksum, "features": 2,
    "controlPoint": [point.x, point.y], "crs": 3857, "classes": [1, 2, 3], "noData": 255,
    "title": title}, ensure_ascii=False))
Path("results/probe.txt").write_text("gis-ok")
PY
