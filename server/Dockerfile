# Immagine Django per lo stack di sviluppo con il codice e le dipendenze MySQL richieste.
FROM python:3.13-slim-trixie
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends build-essential pkg-config default-libmysqlclient-dev \
    && rm -rf /var/lib/apt/lists/*
COPY requirements*.txt ./
RUN pip install --no-cache-dir -r requirements-container.txt
COPY . .
RUN useradd --uid 10001 --create-home camperok
USER camperok
CMD ["python", "manage.py", "runserver", "0.0.0.0:8000", "--noreload"]
