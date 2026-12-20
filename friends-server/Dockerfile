FROM python:3.12-slim
RUN groupadd --gid 10001 nexus && useradd --uid 10001 --gid nexus --no-create-home nexus \
    && mkdir -p /app /data && chown nexus:nexus /data
WORKDIR /app
COPY server.py /app/server.py
ENV PYTHONUNBUFFERED=1 NEXUS_BIND=0.0.0.0 NEXUS_FRIENDS_DATA=/data PORT=8765
USER nexus
EXPOSE 8765
CMD ["python", "server.py"]
