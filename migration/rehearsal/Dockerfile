FROM python:3.11-slim

RUN pip install --no-cache-dir redis==6.4.0
WORKDIR /rehearsal
COPY migrate.py .
ENTRYPOINT ["python", "migrate.py"]
