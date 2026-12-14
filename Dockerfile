FROM python:3.11-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    NASSTREAM_HOST=0.0.0.0 \
    NASSTREAM_PORT=18888 \
    NASSTREAM_DATA_DIR=/data \
    NASSTREAM_MEDIA_DIR=/media

RUN apt-get update && \
    apt-get install -y --no-install-recommends ffmpeg ca-certificates && \
    rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY server/requirements.txt /app/server/requirements.txt
RUN pip install --no-cache-dir -r /app/server/requirements.txt

COPY server/ /app/server/
COPY config.example.yaml /app/config.example.yaml

RUN mkdir -p /data /media

EXPOSE 18888

VOLUME ["/media", "/data"]

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD python3 -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:' + __import__('os').environ.get('NASSTREAM_PORT', '18888') + '/api/config', timeout=3)" || exit 1

CMD ["python3", "/app/server/web_player.py"]
