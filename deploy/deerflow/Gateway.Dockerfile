FROM docker:29-cli AS cli
FROM python:3.12-slim
ENV PYTHONUTF8=1 UV_HTTP_TIMEOUT=120 UV_LINK_MODE=copy UV_PYTHON_DOWNLOADS=never
WORKDIR /app/backend
RUN pip install --no-cache-dir uv==0.11.1
COPY --from=cli /usr/local/bin/docker /usr/local/bin/docker
COPY backend/ ./
RUN --mount=type=cache,target=/root/.cache/uv uv sync --locked --no-dev --python /usr/local/bin/python
ENV PATH="/app/backend/.venv/bin:$PATH" PYTHONPATH="/app/backend:/opt"
EXPOSE 8001
CMD ["python","-m","uvicorn","app.gateway.app:app","--host","0.0.0.0","--port","8001"]
