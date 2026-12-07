FROM python:3.12.13-slim-bookworm@sha256:4766d8b510c428e595d74b9cc5bbb2fae8e26316fffb4adc89908d79aacd58a2
WORKDIR /app
COPY receipts/requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY usage_events.py receipts/receipt_app.py ./
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
USER 65532:65532
EXPOSE 8080
CMD ["gunicorn", "--bind=0.0.0.0:8080", "--workers=2", "--threads=4", "--worker-connections=16", "--backlog=64", "--timeout=30", "--no-control-socket", "receipt_app:create_app()"]
