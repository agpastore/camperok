# Verifiche operative per la coda e gli adattatori SMTP e Telegram di prova.
"""Run real notification adapters against loopback Telegram/SMTP stand-ins only.
Start postman/simulations/notifications.sim.yaml on port 4917 first.
"""
import os
import sys
from pathlib import Path
import socketserver
import threading
import unittest
from datetime import timedelta

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'server'))
os.environ['DJANGO_SETTINGS_MODULE'] = 'camperok.test_settings'
import django
django.setup()
from django.test import TestCase, override_settings
from django.test.runner import DiscoverRunner
from django.utils import timezone
from fleet.models import Device, NotificationPolicy, NotificationTarget, NotificationJob
from fleet.notifications import enqueue, dispatch_one


# Raggruppa stato e operazioni per regole e consegna degli avvisi.
class SMTPSink(socketserver.StreamRequestHandler):
    messages = []
    # Verifiche operative per la coda e gli adattatori SMTP e Telegram di prova.
    def handle(self):
        self.wfile.write(b'220 localhost test SMTP\r\n')
        while True:
            line = self.rfile.readline()
            if not line: return
            cmd = line.upper()
            if cmd.startswith((b'EHLO', b'HELO')):
                self.wfile.write(b'250 localhost\r\n')
            elif cmd.startswith(b'DATA'):
                self.wfile.write(b'354 End with dot\r\n')
                data = []
                while True:
                    part = self.rfile.readline()
                    if part in (b'.\r\n', b''): break
                    data.append(part)
                self.messages.append(b''.join(data))
                self.wfile.write(b'250 Accepted\r\n')
            elif cmd.startswith(b'QUIT'):
                self.wfile.write(b'221 Bye\r\n'); return
            else:
                self.wfile.write(b'250 OK\r\n')


# Suite di regressione dedicata a esiti delle dipendenze simulate.
@override_settings(TELEGRAM_BOT_TOKEN='TEST_ONLY', TELEGRAM_API_BASE='http://127.0.0.1:4917/telegram',
                   NOTIFICATION_ALLOW_LOCAL_MOCK=True, NOTIFICATION_HTTP_TIMEOUT=0.3)
class SimulationTests(TestCase):
    # Predispone fixture e stato iniziale isolati per ciascuna prova.
    def setUp(self):
        self.now=timezone.now()
        d=Device.objects.create(name='Synthetic notification test')
        self.policy=NotificationPolicy.objects.create(device=d,enabled=True,activated_at=self.now)

    # Prepara o legge i dati sintetici necessari al confronto con il risultato atteso per esiti delle dipendenze simulate.
    def job(self, channel, address):
        target=NotificationTarget.objects.create(policy=self.policy,channel=channel,address=address)
        enqueue(self.policy,'test','test','Prova simulata','No real recipients',self.now,self.now)
        return NotificationJob.objects.get(target=target)

    # Verifica la gestione di scadenze, durata e freschezza dei dati e il rifiuto di input errati o di operazioni fuori dalle condizioni ammesse.
    def test_real_http_success_rate_limit_permanent_html_redirect_invalid_timeout(self):
        for address,status,code in [('123','sent',''),('429','retry','telegram_rate_limit'),
                ('403','failed','telegram_rejected'),('500','retry','telegram_server_error'),
                ('302','failed','telegram_rejected'),('2000','retry','telegram_invalid_response'),
                ('408','retry','telegram_unavailable')]:
            with self.subTest(address=address):
                job=self.job('telegram',address)
                dispatch_one(now=self.now)
                job.refresh_from_db()
                self.assertEqual(job.status,status)
                self.assertEqual(job.error_code,code)
                if address=='429': self.assertGreaterEqual((job.next_attempt_at-self.now).total_seconds(),120)

    # Verifica la conservazione dei dati e dello stato già registrati e l’idempotenza quando la stessa operazione viene ripetuta o riconsegnata.
    @override_settings(TELEGRAM_API_BASE='http://127.0.0.1:1/telegram')
    def test_unreachable_provider_keeps_durable_retry(self):
        job=self.job('telegram','123')
        dispatch_one(now=self.now); job.refresh_from_db()
        self.assertEqual(job.status,'retry'); self.assertEqual(job.error_code,'telegram_unavailable')

    # Verifica le transizioni in caso di interruzione e successiva ripresa del collegamento e le risposte del trasporto e gli esiti prodotti per il chiamante.
    def test_real_smtp_connection_and_message(self):
        server=socketserver.TCPServer(('127.0.0.1',0),SMTPSink)
        thread=threading.Thread(target=server.serve_forever,daemon=True); thread.start()
        try:
            with override_settings(NOTIFICATION_EMAIL_ENABLED=True, EMAIL_HOST='127.0.0.1',
                    EMAIL_PORT=server.server_address[1], EMAIL_USE_TLS=False, EMAIL_USE_SSL=False,
                    EMAIL_HOST_USER='', EMAIL_HOST_PASSWORD='',
                    EMAIL_BACKEND='django.core.mail.backends.smtp.EmailBackend',
                    DEFAULT_FROM_EMAIL='sender@example.invalid'):
                job=self.job('email','recipient@example.invalid')
                dispatch_one(now=self.now); job.refresh_from_db()
                self.assertEqual(job.status,'sent')
                self.assertEqual(len(SMTPSink.messages),1)
                self.assertIn(str(job.pk).encode(),SMTPSink.messages[0])
        finally:
            server.shutdown(); server.server_close(); thread.join(timeout=2)


if __name__=='__main__':
    runner=DiscoverRunner(verbosity=2)
    failures=runner.run_tests(['__main__.SimulationTests'])
    sys.exit(bool(failures))
