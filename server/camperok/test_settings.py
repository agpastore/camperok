# Isola i test Django usando SQLite in memoria e impostazioni indipendenti dalla produzione.
import os

os.environ.setdefault("DJANGO_SECRET_KEY", "test-only-key-not-used-by-normal-settings")
from .settings import *  # noqa: F403

DATABASES = {"default": {"ENGINE": "django.db.backends.sqlite3", "NAME": ":memory:"}}
PASSWORD_HASHERS = ["django.contrib.auth.hashers.MD5PasswordHasher"]
ALLOWED_HOSTS = ["testserver", "localhost"]
PUBLIC_BASE_URL = "https://camperok.example.org"
WEB_PUSH_SUBJECT = PUBLIC_BASE_URL
SESSION_COOKIE_SECURE = False
CSRF_COOKIE_SECURE = False
