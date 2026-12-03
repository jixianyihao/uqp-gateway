FROM python:3.12.13-slim-bookworm@sha256:4766d8b510c428e595d74b9cc5bbb2fae8e26316fffb4adc89908d79aacd58a2

WORKDIR /app
COPY requirements.txt /app/
RUN pip install --no-cache-dir --require-hashes -r requirements.txt
COPY app.py /app/

# Workers: one per CPU of the pod limit (override per deployment).
ENV WEB_CONCURRENCY=2 PYTHONDONTWRITEBYTECODE=1
USER 65534:65534
EXPOSE 8090
CMD ["gunicorn", "--worker-class", "sync", "--timeout", "5", "--max-requests", "10000", "--max-requests-jitter", "1000", "--worker-tmp-dir", "/dev/shm", "--bind", "0.0.0.0:8090", "app:application"]
