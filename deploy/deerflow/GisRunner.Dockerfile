FROM docker:29-cli AS cli
FROM gateway
COPY --from=cli /usr/local/bin/docker /usr/local/bin/docker
COPY gis_runner /app/backend/gis_runner
EXPOSE 8090
CMD ["python", "-m", "gis_runner"]
