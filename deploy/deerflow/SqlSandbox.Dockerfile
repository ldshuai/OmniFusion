# Read-only SQL Data Analysis Sandbox based on AIO 1.11.0 (linux/amd64).
# No database credentials or direct DB client scripts are installed here:
# all SQL executes through backend-core's read-only SQL MCP proxy.
FROM enterprise-public-cn-beijing.cr.volces.com/vefaas-public/all-in-one-sandbox@sha256:6328d7fd2f0ff0b4c147c3d05b3df1ce331f4a482eb6e550ecd64ed1fcf906e7
USER root

RUN env DEBIAN_FRONTEND=noninteractive apt-get update && \
    env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
      fonts-noto-cjk \
      fontconfig && \
    fc-cache -fv && \
    rm -rf /var/lib/apt/lists/*

RUN python3 -m pip install --no-cache-dir \
      pandas==2.2.3 \
      numpy==1.26.4 \
      matplotlib==3.9.2 \
      seaborn==0.13.2 \
      scipy==1.14.1 \
      duckdb==1.1.3 \
      openpyxl==3.1.5 \
      pyarrow==17.0.0 && \
    mkdir -p /etc/matplotlib && \
    printf "font.family: sans-serif\nfont.sans-serif: Noto Sans CJK SC, Noto Sans CJK JP, DejaVu Sans\naxes.unicode_minus: False\n" > /etc/matplotlib/matplotlibrc && \
    python3 -c "import pandas, numpy, matplotlib, seaborn, scipy, duckdb, openpyxl, pyarrow"
