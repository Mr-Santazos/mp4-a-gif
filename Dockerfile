# App + servidor para extraer vídeos de enlaces
FROM python:3.13-slim
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY server/requirements.txt server/
RUN pip install --no-cache-dir -r server/requirements.txt
COPY index.html manifest.webmanifest sw.js ./
COPY icons icons
COPY server/server.py server/
RUN useradd app
USER app
ENV HOST=0.0.0.0 PORT=8000
EXPOSE 8000
CMD ["python", "server/server.py"]
