# Native AIO 1.11.0, linux/amd64. Keep the upstream entrypoint, command and Python.
FROM enterprise-public-cn-beijing.cr.volces.com/vefaas-public/all-in-one-sandbox@sha256:6328d7fd2f0ff0b4c147c3d05b3df1ce331f4a482eb6e550ecd64ed1fcf906e7
USER root
ARG UBUNTU_MIRROR=https://archive.ubuntu.com/ubuntu
COPY gis-tools/ubuntu.lock gis-tools/download_ubuntu.py /opt/gis-build/
RUN --mount=type=cache,target=/tmp/gis-debs,sharing=locked \
    cd /tmp/gis-debs && python3 /opt/gis-build/download_ubuntu.py && \
    awk -F/ '{print "/tmp/gis-debs/" $NF}' /opt/gis-build/ubuntu.lock | \
    xargs env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends
COPY gis-tools/requirements.lock /opt/gis-build/
RUN /usr/bin/python3 -m venv --without-pip /opt/gis && \
    site=/opt/gis/lib/python3.10/site-packages && \
    /usr/bin/python3 -m pip install --no-cache-dir --require-hashes --only-binary=:all: \
      --target "$site" -r /opt/gis-build/requirements.lock && \
    echo /usr/lib/python3/dist-packages > "$site/ubuntu.pth" && \
    /opt/gis/bin/python -c "import qgis.core, osgeo.gdal, geopandas, rasterio, fiona, pyproj, psycopg, sqlalchemy, matplotlib, requests"
COPY gis-tools/gis-* /usr/local/bin/
COPY gis-tools/gis_job.py /opt/gis/lib/python3.10/site-packages/
RUN chmod 755 /usr/local/bin/gis-*
# Jammy's wrapper passes the desktop-only --noversioncheck option to the CLI.
RUN ln -s /usr/bin/qgis_process.bin /usr/local/bin/qgis_process && \
    QT_QPA_PLATFORM=offscreen qgis_process list >/tmp/gis-algorithms && \
    grep -q 'native:buffer' /tmp/gis-algorithms && grep -q 'gdal:warpreproject' /tmp/gis-algorithms
