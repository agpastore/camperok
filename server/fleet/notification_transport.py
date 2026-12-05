# Instrada gli invii fra SMTP, Telegram e Web Push con esiti adatti ai nuovi tentativi.
"""SMTP and Telegram adapters. Errors are fixed codes, never provider text."""
import json
import smtplib
from urllib.error import HTTPError, URLError
from urllib.parse import urlparse
from urllib.request import Request, build_opener, HTTPRedirectHandler
from django.conf import settings
from django.core.mail import EmailMessage


# Errore di consegna classificato con possibilità di nuovo tentativo e ritardo eventualmente richiesto.
class DeliveryError(Exception):
    # Inizializza le dipendenze e lo stato necessario a questa istanza.
    def __init__(self, code, retry=False, retry_after=None):
        self.code, self.retry, self.retry_after = code, retry, retry_after
        super().__init__(code)


# Interrompe l’inoltro HTTP per mantenere la richiesta sull’origine configurata.
class NoRedirect(HTTPRedirectHandler):
    # Rifiuta un reindirizzamento del provider e impedisce il riutilizzo della richiesta sulla nuova URL.
    def redirect_request(self, *args, **kwargs):
        return None


# Sceglie il trasporto della destinazione e interpreta la risposta del provider.
def deliver(job):
    from django.utils import timezone
    from .notifications import stamp
    if job.channel == "webpush":
        from .webpush import send
        return send(job)
    body = job.body
    if job.channel == "email":
        if not settings.NOTIFICATION_EMAIL_ENABLED:
            raise DeliveryError("email_not_configured")
        instance_host = urlparse(settings.PUBLIC_BASE_URL).hostname or "localhost"
        try:
            result = EmailMessage(job.subject, body, settings.DEFAULT_FROM_EMAIL,
                [job.destination], headers={"Message-ID": f"<{job.id}@{instance_host}>"}).send(fail_silently=False)
        except smtplib.SMTPResponseException as exc:
            raise DeliveryError("smtp_rejected", retry=400 <= exc.smtp_code < 500) from None
        except smtplib.SMTPRecipientsRefused as exc:
            transient = any(400 <= v[0] < 500 for v in exc.recipients.values())
            raise DeliveryError("smtp_recipient_rejected", retry=transient) from None
        except (OSError, smtplib.SMTPException):
            raise DeliveryError("smtp_unavailable", retry=True) from None
        if result != 1:
            raise DeliveryError("smtp_not_accepted", retry=True)
        return
    if job.channel != "telegram":
        raise DeliveryError("unsupported_channel")
    token = settings.TELEGRAM_BOT_TOKEN
    if not token:
        raise DeliveryError("telegram_not_configured")
    base = settings.TELEGRAM_API_BASE.rstrip("/")
    parsed = urlparse(base)
    local_mock = settings.NOTIFICATION_ALLOW_LOCAL_MOCK and parsed.scheme == "http" and parsed.hostname in ("127.0.0.1", "localhost")
    if base != "https://api.telegram.org" and not local_mock:
        raise DeliveryError("telegram_endpoint_invalid")
    request = Request(f"{base}/bot{token}/sendMessage", method="POST",
        data=json.dumps({"chat_id": job.destination, "text": body[:4000],
                         "link_preview_options": {"is_disabled": True}}).encode(),
        headers={"Content-Type": "application/json"})
    status = 200
    try:
        with build_opener(NoRedirect).open(request, timeout=settings.NOTIFICATION_HTTP_TIMEOUT) as response:
            raw = response.read(65537)
    except HTTPError as exc:
        status = exc.code
        raw = exc.read(65537)
        exc.close()
    except (OSError, URLError):
        raise DeliveryError("telegram_unavailable", retry=True) from None
    try:
        payload = json.loads(raw) if len(raw) <= 65536 else None
    except (ValueError, UnicodeError):
        payload = None
    if isinstance(payload, dict) and status == 200 and payload.get("ok") is True and isinstance(payload.get("result"), dict) and isinstance(payload["result"].get("message_id"), int):
        return
    code = payload.get("error_code", status) if isinstance(payload, dict) else status
    if code == 429 or status == 429:
        params = payload.get("parameters", {}) if isinstance(payload, dict) else {}
        retry_after = params.get("retry_after") if isinstance(params, dict) else None
        if type(retry_after) is not int or not 1 <= retry_after <= 604800:
            retry_after = 60
        raise DeliveryError("telegram_rate_limit", retry=True, retry_after=retry_after)
    if status >= 500 or (type(code) is int and code >= 500):
        raise DeliveryError("telegram_server_error", retry=True)
    if status == 200 and not isinstance(payload, dict):
        raise DeliveryError("telegram_invalid_response", retry=True)
    raise DeliveryError("telegram_rejected")
