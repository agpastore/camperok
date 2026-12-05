# Definisce il modello relazionale del cloud, separato dalle serie temporali in ClickHouse.
import uuid
from django.contrib.auth.models import AbstractUser
from django.db import models, transaction
from django.core.exceptions import ValidationError
from django.utils import timezone


# Account del gestore globale con identità stabile e stato di rimozione logica.
class User(AbstractUser):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    deleted_at = models.DateTimeField(null=True, editable=False)

    # Restituisce il nome del gestore da mostrare con il ripiego previsto per i profili incompleti.
    @property
    def display_label(self):
        return "Utente eliminato" if self.deleted_at else (self.get_full_name() or self.username)

    # Fornisce un’etichetta leggibile per la visualizzazione del record.
    def __str__(self):
        return "Utente eliminato" if self.deleted_at else self.username

    # Applica le regole del modello alla persistenza di un profilo utente con stato modificato.
    def save(self, *args, **kwargs):
        # A single management role, including the Django development admin.
        # Deleted identities remain only for immutable history and offline PIN events.
        self.is_staff = True
        self.is_superuser = True
        if self._state.adding:
            return super().save(*args, **kwargs)
        # Serialize profile changes, including changes through Django admin.
        # Password/last_login updates do not alter phone access policy.
        fields = kwargs.get("update_fields")
        with transaction.atomic():
            users = list(type(self).objects.select_for_update().order_by("id"))
            before = next((u for u in users if u.pk == self.pk), None)
            if before and before.deleted_at:
                raise ValidationError("Questo utente è stato eliminato e non può essere ripristinato.")
            if fields is not None and not set(fields) & {"is_active", "username", "first_name", "last_name"}:
                return super().save(*args, **kwargs)
            if before and before.is_active and not self.is_active and sum(u.is_active for u in users) <= 1:
                raise ValidationError("Deve rimanere almeno un gestore attivo.")
            super().save(*args, **kwargs)
            if before:
                from .access import user_profile_changed
                user_profile_changed(before, type(self).objects.get(pk=self.pk))


# Registrazione del telefono, con il nome del camper, credenziali, preferenze e stato sincronizzato.
class Device(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    name = models.CharField(max_length=120)
    phone_name = models.CharField(max_length=120, blank=True, default="")
    # Unknown until the device confirms; never infer "disarmed" from a missing message.
    armed = models.BooleanField(null=True, editable=False)
    state_version = models.PositiveBigIntegerField(null=True, editable=False)
    last_seen_at = models.DateTimeField(null=True, editable=False)
    created_at = models.DateTimeField(auto_now_add=True)
    enabled = models.BooleanField(default=True)
    command_revision = models.PositiveBigIntegerField(default=0, editable=False)
    config_version = models.PositiveBigIntegerField(null=True, editable=False)
    tracking_active = models.BooleanField(default=False, editable=False)
    tracking_state_version = models.PositiveBigIntegerField(null=True, editable=False)
    queue_count = models.PositiveIntegerField(default=0, editable=False)
    movement_status = models.JSONField(null=True, editable=False)
    phone_power_status = models.JSONField(null=True, editable=False)
    session_id = models.UUIDField(null=True, editable=False)
    session_started_at = models.DateTimeField(null=True, editable=False)
    state_sequence = models.PositiveBigIntegerField(default=0, editable=False)
    legacy_mqtt_revoked = models.BooleanField(default=False, editable=False)
    access_token_hash = models.CharField(max_length=64, blank=True, editable=False, db_index=True)
    access_revision = models.PositiveBigIntegerField(default=0, editable=False)
    access_applied_revision = models.PositiveBigIntegerField(default=0, editable=False)
    access_seen_at = models.DateTimeField(null=True, editable=False)
    access_failures = models.PositiveIntegerField(default=0, editable=False)
    access_blocked_until = models.DateTimeField(null=True, editable=False)

    # Determina il nome leggibile del dispositivo usando i dati effettivamente configurati.
    @property
    def display_name(self):
        return f"{self.name} · {self.phone_name}" if self.phone_name else self.name

    # Fornisce un’etichetta leggibile per la visualizzazione del record.
    def __str__(self):
        return self.display_name


# Abilitazione PIN per un utente e un dispositivo, con revisioni di attribuzione e revoca.
class PinGrant(models.Model):
    """Cloud association only. PINs, salts and verifiers never reach the server."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    device = models.ForeignKey(Device, on_delete=models.PROTECT, related_name="pin_grants")
    user = models.ForeignKey(User, on_delete=models.PROTECT, related_name="pin_grants")
    created_revision = models.PositiveBigIntegerField()
    revoked_revision = models.PositiveBigIntegerField(null=True)
    created_at = models.DateTimeField(auto_now_add=True)
    revoked_at = models.DateTimeField(null=True)
    installed = models.BooleanField(default=False)


# Evento persistente che registra chi ha modificato gli accessi e su quale oggetto.
class AccessAudit(models.Model):
    actor = models.ForeignKey(User, on_delete=models.PROTECT, related_name="access_actions", null=True)
    target_user = models.ForeignKey(User, on_delete=models.PROTECT, related_name="access_changes", null=True)
    device = models.ForeignKey(Device, on_delete=models.PROTECT, null=True)
    grant = models.ForeignKey(PinGrant, on_delete=models.PROTECT, null=True)
    action = models.CharField(max_length=40)
    created_at = models.DateTimeField(auto_now_add=True)


# Codice di attivazione conservato come impronta, con durata e identità del riscatto.
class PinActivation(models.Model):
    grant = models.OneToOneField(PinGrant, on_delete=models.PROTECT)
    code_hash = models.CharField(max_length=64)
    expires_at = models.DateTimeField()
    request_id = models.UUIDField(null=True)
    used_at = models.DateTimeField(null=True)


# Stato di ingestione di un batch con riferimento e impronta usati per gestire i retry.
class IngestBatch(models.Model):
    id = models.UUIDField(primary_key=True)
    device = models.ForeignKey(Device, on_delete=models.PROTECT)
    lane = models.CharField(max_length=16)
    digest = models.CharField(max_length=64)
    status = models.CharField(max_length=20, default="pending")
    created_at = models.DateTimeField(auto_now_add=True)
    stored_at = models.DateTimeField(null=True)


# Le chiavi univoche usate per riconoscere una riconsegna dello stesso evento.
class EventIdentity(models.Model):
    """Immutable fingerprint, never GPS coordinates. Protects retries across CH merges."""
    device = models.ForeignKey(Device, on_delete=models.PROTECT)
    event_id = models.UUIDField()
    digest = models.CharField(max_length=64)

    # Impostazioni Django che definiscono associazioni, ordinamento o vincoli propri di questo modello.
    class Meta:
        constraints = [models.UniqueConstraint(fields=["device", "event_id"], name="unique_device_event")]


# Evento operativo da valutare per storico, allarmi e notifiche.
class OperationalEvent(models.Model):
    identity = models.OneToOneField(EventIdentity, on_delete=models.PROTECT)
    kind = models.CharField(max_length=32)
    payload = models.JSONField()
    recorded_at = models.DateTimeField(auto_now_add=True)
    # Durable handoff consumed transactionally by the notification worker.
    rules_pending = models.BooleanField(default=True)


# Comando remoto persistente con stato atteso, validità, richiesta ed esito del telefono.
class RemoteCommand(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    device = models.ForeignKey(Device, on_delete=models.PROTECT, related_name="commands")
    actor = models.ForeignKey(User, on_delete=models.PROTECT)
    revision = models.PositiveBigIntegerField()
    expected_state_version = models.PositiveBigIntegerField()
    armed = models.BooleanField()
    issued_at = models.DateTimeField()
    expires_at = models.DateTimeField()
    status = models.CharField(max_length=20, default="queued")
    last_published_at = models.DateTimeField(null=True)
    result = models.JSONField(null=True)

    # Impostazioni Django che definiscono associazioni, ordinamento o vincoli propri di questo modello.
    class Meta:
        constraints = [models.UniqueConstraint(fields=["device", "revision"], name="unique_device_revision")]


# Preferenze per gli invii e tempi di rilevamento online/offline del dispositivo.
class NotificationPolicy(models.Model):
    device = models.OneToOneField(Device, on_delete=models.PROTECT, related_name="notification_policy")
    enabled = models.BooleanField(default=False)
    activated_at = models.DateTimeField(null=True, editable=False)
    generation = models.UUIDField(default=uuid.uuid4, editable=False)
    movement = models.BooleanField(default=True)
    arming = models.BooleanField(default=True)
    presence = models.BooleanField(default=True)
    phone_power = models.BooleanField(default=True)
    service_battery = models.BooleanField(default=True)
    gps_watch = models.BooleanField(default=True)
    armed_offline_seconds = models.PositiveIntegerField(default=90)
    offline_seconds = models.PositiveIntegerField(default=180)
    recovery_seconds = models.PositiveIntegerField(default=30)


# Destinazione configurata per un canale di notifica e per una sola regola.
class NotificationTarget(models.Model):
    policy = models.ForeignKey(NotificationPolicy, on_delete=models.PROTECT, related_name="targets")
    channel = models.CharField(max_length=12, choices=[("telegram", "Telegram"), ("email", "Email"), ("webpush", "Push")])
    address = models.CharField(max_length=254)
    push_enabled_at = models.DateTimeField(null=True)
    enabled = models.BooleanField(default=True)

    # Impostazioni Django che definiscono associazioni, ordinamento o vincoli propri di questo modello.
    class Meta:
        constraints = [models.UniqueConstraint(fields=["policy", "channel", "address"], name="unique_notification_target")]


# Sottoscrizione Web Push del browser attribuita a un account e al dispositivo associato.
class WebPushSubscription(models.Model):
    """Browser credentials: never include endpoint/keys in logs or public responses."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    user = models.ForeignKey(User, on_delete=models.PROTECT)
    label = models.CharField(max_length=80)
    endpoint = models.TextField()
    endpoint_hash = models.CharField(max_length=64, unique=True)
    p256dh = models.CharField(max_length=100)
    auth = models.CharField(max_length=32)
    enabled = models.BooleanField(default=True)
    created_at = models.DateTimeField(auto_now_add=True)
    updated_at = models.DateTimeField(auto_now=True)
    last_test_at = models.DateTimeField(null=True)


# Stato del riconoscimento di assenza e recupero per gli avvisi di presenza.
class NotificationPresence(models.Model):
    device = models.OneToOneField(Device, on_delete=models.PROTECT)
    last_contact_at = models.DateTimeField(null=True)
    recovery_since = models.DateTimeField(null=True)
    established = models.BooleanField(default=False)
    loss_at = models.DateTimeField(null=True)
    episode_id = models.UUIDField(null=True)
    recovered_episode_id = models.UUIDField(null=True)
    loss_armed = models.BooleanField(null=True)
    last_armed = models.BooleanField(null=True)


# Lavoro di notifica persistente con tentativi, stato ed eventuale messaggio già preparato.
class NotificationJob(models.Model):
    event = models.ForeignKey("EventLog", null=True, on_delete=models.PROTECT, related_name="notifications")
    rendered_at = models.DateTimeField(null=True)
    template_warning = models.CharField(max_length=80, blank=True)
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    target = models.ForeignKey(NotificationTarget, on_delete=models.PROTECT, related_name="jobs")
    generation = models.UUIDField()
    key = models.CharField(max_length=100)
    kind = models.CharField(max_length=24)
    channel = models.CharField(max_length=12)
    destination = models.CharField(max_length=254)
    subject = models.CharField(max_length=200)
    body = models.TextField()
    occurred_at = models.DateTimeField()
    created_at = models.DateTimeField(auto_now_add=True)
    status = models.CharField(max_length=12, default="pending")
    attempts = models.PositiveIntegerField(default=0)
    next_attempt_at = models.DateTimeField()
    lease_id = models.UUIDField(null=True)
    lease_until = models.DateTimeField(null=True)
    sent_at = models.DateTimeField(null=True)
    error_code = models.CharField(max_length=64, blank=True)

    # Impostazioni Django che definiscono associazioni, ordinamento o vincoli propri di questo modello.
    class Meta:
        constraints = [models.UniqueConstraint(fields=["target", "generation", "key"], name="unique_notification_job")]
        indexes = [models.Index(fields=["status", "next_attempt_at"], name="notification_due")]


# Riga dello storico operativo del dispositivo, con posizione associata quando disponibile.
class EventLog(models.Model):
    """Append-only operational history, independent of notification delivery/retention."""
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    device = models.ForeignKey(Device, on_delete=models.PROTECT, related_name='history')
    source_key = models.CharField(max_length=180)
    kind = models.CharField(max_length=32)
    title = models.CharField(max_length=160)
    occurred_at = models.DateTimeField()
    recorded_at = models.DateTimeField(default=timezone.now)
    details = models.JSONField(default=dict)
    latitude = models.FloatField(null=True)
    longitude = models.FloatField(null=True)
    position_at = models.DateTimeField(null=True)
    accuracy_m = models.FloatField(null=True)
    position_status = models.CharField(max_length=24, default='pending')
    position_attempts = models.PositiveIntegerField(default=0)
    position_next_attempt = models.DateTimeField(null=True)

    # Impostazioni Django che definiscono associazioni, ordinamento o vincoli propri di questo modello.
    class Meta:
        constraints = [models.UniqueConstraint(fields=['device','source_key'], name='unique_history_source')]
        indexes = [models.Index(fields=['device','occurred_at'],name='history_device_time'),
                   models.Index(fields=['device','kind','occurred_at'],name='history_device_kind_time')]


# Credenziale MQTT e HTTPS con ciclo di attivazione e revoca per un telefono.
class DeviceCredential(models.Model):
    id = models.UUIDField(primary_key=True, default=uuid.uuid4, editable=False)
    device = models.ForeignKey(Device, on_delete=models.PROTECT)
    mqtt_username = models.CharField(max_length=80, unique=True)
    mqtt_password_hash = models.CharField(max_length=256)
    access_token_hash = models.CharField(max_length=64, unique=True)
    config_cipher = models.TextField(blank=True)
    created_at = models.DateTimeField(auto_now_add=True)
    expires_at = models.DateTimeField()
    activated_at = models.DateTimeField(null=True)
    revoked_at = models.DateTimeField(null=True)


# Ticket di associazione con approvazione, scadenza e stato della conferma del telefono.
class DeviceEnrollment(models.Model):
    id = models.UUIDField(primary_key=True)
    device_id = models.UUIDField()
    secret_hash = models.CharField(max_length=64)
    code_hash = models.CharField(max_length=64, unique=True)
    code_cipher = models.TextField(blank=True)
    source_hash = models.CharField(max_length=64, db_index=True)
    created_at = models.DateTimeField(auto_now_add=True, db_index=True)
    expires_at = models.DateTimeField()
    approved_by = models.ForeignKey(User, null=True, on_delete=models.PROTECT)
    credential = models.OneToOneField(DeviceCredential, null=True, on_delete=models.PROTECT)
    committed_at = models.DateTimeField(null=True)
    cancelled_at = models.DateTimeField(null=True)
