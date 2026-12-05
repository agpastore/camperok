# Configura Django, archivi, broker e integrazioni usando l’ambiente dell’istanza.
"""Normal runtime uses MySQL. SQLite is confined to test_settings."""
import os
from pathlib import Path
from urllib.parse import urlsplit

WEB_VERSION = os.environ.get("CAMPEROK_RELEASE", "sviluppo")
# Collega la pagina di licenza al sorgente della release in esecuzione.
SOURCE_CODE_URL = os.environ.get("CAMPEROK_SOURCE_URL", "").strip()
if SOURCE_CODE_URL:
    source_url = urlsplit(SOURCE_CODE_URL)
    if source_url.scheme not in {"http", "https"} or not source_url.hostname or source_url.username is not None:
        raise ValueError("CAMPEROK_SOURCE_URL deve essere un URL HTTP(S) assoluto senza credenziali")

BASE_DIR = Path(__file__).resolve().parent.parent
SECRET_KEY = os.environ["DJANGO_SECRET_KEY"]
DEBUG = os.environ.get("DJANGO_DEBUG", "0") == "1"
PUBLIC_BASE_URL = os.environ.get("PUBLIC_BASE_URL", "http://127.0.0.1:8000")
default_allowed_hosts = urlsplit(PUBLIC_BASE_URL).hostname if "PUBLIC_BASE_URL" in os.environ else "localhost,127.0.0.1"
ALLOWED_HOSTS = os.environ.get("DJANGO_ALLOWED_HOSTS", default_allowed_hosts or "").split(",")
INSTALLED_APPS = [
    "django.contrib.admin", "django.contrib.auth", "django.contrib.contenttypes",
    "django.contrib.sessions", "django.contrib.messages", "django.contrib.staticfiles", "fleet",
]
MIDDLEWARE = [
    "django.middleware.security.SecurityMiddleware", "django.contrib.sessions.middleware.SessionMiddleware",
    "django.middleware.common.CommonMiddleware", "django.middleware.csrf.CsrfViewMiddleware",
    "django.contrib.auth.middleware.AuthenticationMiddleware", "django.contrib.messages.middleware.MessageMiddleware",
    "django.middleware.clickjacking.XFrameOptionsMiddleware",
]
ROOT_URLCONF = "camperok.urls"
TEMPLATES = [{
    "BACKEND": "django.template.backends.django.DjangoTemplates",
    "DIRS": [BASE_DIR / "templates"], "APP_DIRS": True,
    "OPTIONS": {"context_processors": ["django.template.context_processors.request",
        "django.contrib.auth.context_processors.auth", "django.contrib.messages.context_processors.messages", "camperok.context_processors.release", "camperok.context_processors.tab_device"]},
}]
WSGI_APPLICATION = "camperok.wsgi.application"
DATABASES = {"default": {
    "ENGINE": "django.db.backends.mysql", "NAME": os.environ.get("MYSQL_DATABASE", "camperok"),
    "USER": os.environ.get("MYSQL_USER", "camperok"), "PASSWORD": os.environ.get("MYSQL_PASSWORD", ""),
    "HOST": os.environ.get("MYSQL_HOST", "127.0.0.1"), "PORT": os.environ.get("MYSQL_PORT", "3306"),
    "OPTIONS": {"charset": "utf8mb4", "init_command": "SET sql_mode='STRICT_TRANS_TABLES'"},
}}
LANGUAGE_CODE = "it-it"
TIME_ZONE = "UTC"
USE_TZ = True
STATIC_URL = "static/"
STATIC_ROOT = BASE_DIR / "staticfiles"
DEFAULT_AUTO_FIELD = "django.db.models.BigAutoField"
AUTH_USER_MODEL = "fleet.User"
LOGIN_URL = "/accounts/login/"
LOGIN_REDIRECT_URL = "/"
LOGOUT_REDIRECT_URL = LOGIN_URL
SESSION_COOKIE_HTTPONLY = True
SESSION_COOKIE_SECURE = not DEBUG
CSRF_COOKIE_SECURE = not DEBUG
SECURE_CONTENT_TYPE_NOSNIFF = True
X_FRAME_OPTIONS = "DENY"
# Enable only behind the trusted nginx proxy, which replaces these headers.
# Production binds Gunicorn to host loopback through Docker, never publicly.
if os.environ.get("DJANGO_BEHIND_PROXY", "0") == "1":
    SECURE_PROXY_SSL_HEADER = ("HTTP_X_FORWARDED_PROTO", "https")
    SECURE_SSL_REDIRECT = True
    SECURE_HSTS_SECONDS = 3600
    SECURE_HSTS_INCLUDE_SUBDOMAINS = False
    SECURE_HSTS_PRELOAD = False
CSRF_TRUSTED_ORIGINS = [v for v in os.environ.get("DJANGO_CSRF_TRUSTED_ORIGINS", "").split(",") if v]
AUTH_PASSWORD_VALIDATORS = [
    {"NAME": "django.contrib.auth.password_validation.UserAttributeSimilarityValidator"},
    {"NAME": "django.contrib.auth.password_validation.MinimumLengthValidator"},
    {"NAME": "django.contrib.auth.password_validation.CommonPasswordValidator"},
    {"NAME": "django.contrib.auth.password_validation.NumericPasswordValidator"},
]
MQTT_HOST = os.environ.get("MQTT_HOST", "broker")
MQTT_PORT = int(os.environ.get("MQTT_PORT", "1883"))
MQTT_USER = "worker"
MQTT_PASSWORD = os.environ.get("MQTT_WORKER_PASSWORD", "")
CLICKHOUSE_URL = os.environ.get("CLICKHOUSE_URL", "http://clickhouse:8123")
CLICKHOUSE_USER = os.environ.get("CLICKHOUSE_USER", "camperok")
CLICKHOUSE_PASSWORD = os.environ.get("CLICKHOUSE_PASSWORD", "")

# Provider secrets are configured only on the notification worker.
NOTIFICATION_EMAIL_ENABLED = os.environ.get("NOTIFICATION_EMAIL_ENABLED", "0") == "1"
EMAIL_HOST = os.environ.get("EMAIL_HOST", "localhost")
EMAIL_PORT = int(os.environ.get("EMAIL_PORT", "587"))
EMAIL_HOST_USER = os.environ.get("EMAIL_HOST_USER", "")
EMAIL_HOST_PASSWORD = os.environ.get("EMAIL_HOST_PASSWORD", "")
EMAIL_USE_TLS = os.environ.get("EMAIL_USE_TLS", "1") == "1"
EMAIL_USE_SSL = os.environ.get("EMAIL_USE_SSL", "0") == "1"
EMAIL_TIMEOUT = 10
DEFAULT_FROM_EMAIL = os.environ.get("DEFAULT_FROM_EMAIL", "camperok@localhost")
TELEGRAM_BOT_TOKEN = os.environ.get("TELEGRAM_BOT_TOKEN", "")
TELEGRAM_API_BASE = "https://api.telegram.org"
NOTIFICATION_ALLOW_LOCAL_MOCK = False
NOTIFICATION_HTTP_TIMEOUT = 10

# Browser key, restricted by HTTP referrer + Maps JavaScript API in Google Cloud.
GOOGLE_MAPS_WEB_KEY = os.environ.get("GOOGLE_MAPS_WEB_API_KEY", "")

NOTIFICATION_TEMPLATE_DIR = os.environ.get("NOTIFICATION_TEMPLATE_DIR", "")
GOOGLE_GEOCODING_API_KEY = os.environ.get("GOOGLE_GEOCODING_API_KEY", "")
GOOGLE_GEOCODING_URL = "https://maps.googleapis.com/maps/api/geocode/json"

# Optional public OTA catalog; mount read-only, activate releases explicitly.
ANDROID_UPDATE_DIR = os.environ.get("ANDROID_UPDATE_DIR", "/android-updates")

# Stable VAPID identity; keep the private key on the notification worker only.
WEB_PUSH_PUBLIC_KEY = os.environ.get("WEB_PUSH_PUBLIC_KEY", "")
WEB_PUSH_PRIVATE_KEY = os.environ.get("WEB_PUSH_PRIVATE_KEY", "")
WEB_PUSH_SUBJECT = os.environ.get("WEB_PUSH_SUBJECT", PUBLIC_BASE_URL)
WEB_PUSH_ALLOW_LOCAL_MOCK = False

# Hash-only broker credentials published by the single MQTT worker.
MQTT_AUTH_DIRECTORY = os.environ.get("MQTT_AUTH_DIRECTORY", "")
MQTT_AUTH_SEED = os.environ.get("MQTT_AUTH_SEED", "/bootstrap/passwords")
