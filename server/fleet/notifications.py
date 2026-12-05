# Valuta le regole, mantiene lo stato della presenza e consegna dalla coda persistente delle notifiche.
"""Durable rules and outbox. No provider calls in ingestion or DB transactions."""
from datetime import timedelta
from uuid import uuid4
from zoneinfo import ZoneInfo
from django.db import transaction
from django.db.models import Q
from django.utils import timezone
from django.utils.dateparse import parse_datetime
from .models import (Device, OperationalEvent, NotificationPolicy, NotificationPresence,
                     NotificationJob)

CONTACT_TIMEOUT = 45
LIVE_STATUSES = ("pending", "retry", "sending")


# Converte il timestamp nella rappresentazione temporale richiesta dal chiamante.
def stamp(value):
    return value.astimezone(ZoneInfo("Europe/Rome")).strftime("%d/%m/%Y %H:%M:%S %Z")


# Accoda una sola notifica per la combinazione di evento e destinatario prevista dalla policy.
def enqueue(policy, key, kind, title, detail, occurred, now, event=None):
    from .event_history import record
    from .notification_templates import render
    if event is None:
        event_kind = kind
        if kind == 'arming': event_kind = 'armed' if title == 'Sistema ATTIVO' else 'disarmed'
        if kind == 'movement': event_kind = 'movement_ended' if 'chiuso' in title else 'movement_started'
        event = record(policy.device_id, 'notification:'+key, event_kind, occurred, {'description':detail}, now)
    for target in policy.targets.filter(enabled=True):
        if target.channel == "webpush":
            from .webpush import active_subscription
            if not active_subscription(target.address) or (target.push_enabled_at and occurred < target.push_enabled_at):
                continue
        subject, body, warning = render(event, target.channel, now)
        NotificationJob.objects.get_or_create(target=target, generation=policy.generation, key=key,
            defaults=dict(kind=kind, channel=target.channel, destination=target.address, subject=subject, body=body,
                          event=event, template_warning=warning, occurred_at=occurred, next_attempt_at=now))


# Applica le regole agli eventi in attesa e registra gli invii nella coda persistente.
def process_events(limit=100, now=None):
    now = now or timezone.now()
    ids = list(OperationalEvent.objects.filter(rules_pending=True).order_by("pk").values_list("pk", flat=True)[:limit])
    for pk in ids:
        with transaction.atomic():
            event = OperationalEvent.objects.select_for_update().select_related("identity").get(pk=pk)
            if not event.rules_pending:
                continue
            policy = NotificationPolicy.objects.select_related("device").filter(device_id=event.identity.device_id).first()
            from .event_history import operational
            history = operational(event)
            observed = parse_datetime(event.payload["observed_at"])
            if (policy and policy.enabled and policy.device.enabled and policy.activated_at
                    and event.recorded_at >= policy.activated_at and observed >= policy.activated_at):
                data = event.payload["payload"]
                if event.kind == "movement_alarm" and policy.movement:
                    start = data["phase"] == "started"
                    enqueue(policy, f"movement:{data['episode_id']}:{data['phase']}", "movement",
                        "Allarme spostamento" if start else "Allarme spostamento chiuso",
                        (f"Distanza GPS dal riferimento allo scatto: {data['distance_m']:.0f} m; raggio configurato {data['radius_m']} m."
                         if start else "Episodio chiuso dal disarmo. I messaggi possono arrivare in ordine diverso se la rete era assente."), observed, now, event=history)
                elif event.kind == "phone_power_alarm" and policy.phone_power:
                    enqueue(policy, f"phone_power:{data['episode_id']}:{data['phase']}", "phone_power",
                        history.title, "", observed, now, event=history)
                elif event.kind == "service_battery_low" and policy.service_battery:
                    enqueue(policy, f"service_battery:{event.identity.event_id}", "service_battery",
                        history.title, "", observed, now, event=history)
                elif event.kind == "gps_watch_alarm" and policy.gps_watch and data['phase'] != 'closed':
                    enqueue(policy, f"gps_watch:{data['episode_id']}:{data['phase']}", "gps_watch",
                        history.title, "", observed, now, event=history)
                elif event.kind == "arming_changed" and policy.arming:
                    enqueue(policy, f"arming:{data['state_version']}", "arming",
                        "Sistema ATTIVO" if data["armed"] else "Sistema NON ATTIVO",
                        f"Cambio confermato dal telefono, origine {data['origin']}, versione {data['state_version']}.", observed, now, event=history)
            # Old history is deliberately consumed, never mass-replayed on activation.
            event.rules_pending = False
            event.save(update_fields=["rules_pending"])
    return len(ids)


# Registra il contatto ricevuto e annulla gli avvisi offline che non devono più essere inviati.
def contact(device, now):
    """Called only for an accepted fresh snapshot, with Device already locked."""
    presence, _ = NotificationPresence.objects.get_or_create(device=device)
    if presence.last_contact_at is None or (now - presence.last_contact_at).total_seconds() > CONTACT_TIMEOUT:
        if presence.established and presence.loss_at is None:
            presence.loss_at = presence.last_contact_at + timedelta(seconds=CONTACT_TIMEOUT)
            presence.episode_id = uuid4()
            # The last confirmed state before this gap, not a command requested while offline.
            presence.loss_armed = presence.last_armed
        presence.recovery_since = now
    presence.last_contact_at = now
    presence.last_armed = device.armed
    presence.save()


# Determina se è trascorso il tempo offline o se la ripresa è stabile, quindi accoda gli avvisi pertinenti.
def evaluate_presence(device_id, now=None):
    now = now or timezone.now()
    with transaction.atomic():
        device = Device.objects.select_for_update().get(pk=device_id)
        policy = NotificationPolicy.objects.filter(device=device).first() or NotificationPolicy(device=device)
        if not device.enabled:
            return
        presence = NotificationPresence.objects.filter(device=device).first()
        if not presence or not presence.last_contact_at:
            return  # Never seen after activation: do not invent an offline transition.
        fresh = (now - presence.last_contact_at).total_seconds() <= CONTACT_TIMEOUT
        stable = fresh and presence.recovery_since and (presence.last_contact_at - presence.recovery_since).total_seconds() >= policy.recovery_seconds
        if not presence.established:
            if stable:
                presence.established = True  # Initial online baseline is silent.
        elif stable and presence.loss_at:
            episode = str(presence.episode_id)
            from .event_history import record
            # Record recovery only for an outage that reached the configured threshold.
            offline = device.history.filter(source_key='presence:offline:'+episode).first()
            if offline:
                history = record(device.pk,'presence:online:'+episode,'online',now,
                    {'episode_id':episode,'recovery_seconds':policy.recovery_seconds},now)
                if policy.enabled and policy.presence and policy.activated_at and history.occurred_at >= policy.activated_at:
                    enqueue(policy, f"online:{episode}", "online", "Collegamento ripristinato",
                        "Collegamento stabile.", now, now, event=history)
            presence.recovered_episode_id = presence.episode_id
            presence.loss_at, presence.episode_id = None, None
            presence.loss_armed = None
        elif not fresh and presence.loss_at is None:
            presence.loss_at = presence.last_contact_at + timedelta(seconds=CONTACT_TIMEOUT)
            presence.episode_id = uuid4()
            presence.recovery_since = None
            presence.loss_armed = presence.last_armed
        if presence.loss_at and not stable:
            offline_seconds = policy.armed_offline_seconds if presence.loss_armed is True else policy.offline_seconds
            due = presence.loss_at + timedelta(seconds=offline_seconds - CONTACT_TIMEOUT)
            if now >= due:
                from .event_history import record
                history = record(device.pk,'presence:offline:'+str(presence.episode_id),'offline',presence.loss_at,
                    {'episode_id':str(presence.episode_id),'last_contact_at':presence.last_contact_at.isoformat(),
                     'offline_seconds':offline_seconds,'armed_at_loss':presence.loss_armed,
                     'description':'Contatto assente; non indica necessariamente un furto.'},now)
                if policy.enabled and policy.presence and policy.activated_at and history.occurred_at >= policy.activated_at:
                    enqueue(policy, f"offline:{presence.episode_id}", "offline", "Telefono non raggiungibile",
                            "Contatto assente.", presence.loss_at, now, event=history)
        presence.save()


# Controlla che regola, destinatario ed episodio siano ancora validi al momento dell’invio.
def job_allowed(job, now):
    target = job.target
    policy = target.policy
    if not (target.enabled and policy.enabled and policy.device.enabled and job.generation == policy.generation
            and job.channel == target.channel and job.destination == target.address):
        return False
    if job.channel == 'webpush':
        from .webpush import active_subscription
        if not active_subscription(target.address):
            return False
    if job.kind == 'gps_watch':
        if not policy.gps_watch or not job.event_id: return False
        data = job.event.details
        episode = data['episode_id']
        history = policy.device.history
        # A known disarm cancels even a delayed/retried alarm. Never replay old armed sessions.
        if policy.device.state_version is not None and policy.device.state_version >= data['armed_state_version']:
            if policy.device.armed is not True or policy.device.state_version != data['armed_state_version']: return False
        if history.filter(kind__in=['armed','disarmed'],details__state_version__gt=data['armed_state_version']).exists(): return False
        if history.filter(kind='gps_watch_closed',details__episode_id=episode).exists(): return False
        if data['phase'] in ('started', 'escalated'):
            if history.filter(kind='gps_watch_restored',details__episode_id=episode).exists(): return False
            if data.get('severity') == 'moderate':
                if history.filter(kind='gps_watch_escalated',details__episode_id=episode).exists(): return False
                cooldown = data.get('moderate_cooldown_seconds', 0) or 0
                # Durable, per-recipient suppression across app/server restarts. Severe escalation bypasses it.
                if cooldown and NotificationJob.objects.filter(target=target,generation=job.generation,
                        kind='gps_watch',status='sent',event__details__severity='moderate',
                        event__details__phase='started',
                        sent_at__gt=now-timedelta(seconds=cooldown)).exclude(pk=job.pk).exists():
                    job.suppression_reason = 'gps_moderate_cooldown'
                    return False
            return True
        # Legacy APKs keep their recovery behavior. New APKs notify only recovery from severe loss.
        if data.get('severity') is not None and (data['severity'] != 'severe' or not data.get('notify_recovery')):
            job.suppression_reason = 'gps_recovery_history_only'
            return False
        delivered = NotificationJob.objects.filter(target=target,generation=job.generation,status='sent',
            key__in=[f'gps_watch:{episode}:started', f'gps_watch:{episode}:escalated'])
        if data.get('severity') is not None: delivered = delivered.filter(event__details__severity='severe')
        return delivered.exists()
    if job.kind in ("offline", "online"):
        if not policy.presence:
            return False
        p = NotificationPresence.objects.filter(device=policy.device).first()
        if not p:
            return False
        stable = (p.last_contact_at and p.recovery_since and
                  (now - p.last_contact_at).total_seconds() <= CONTACT_TIMEOUT and
                  (p.last_contact_at - p.recovery_since).total_seconds() >= policy.recovery_seconds)
        if job.kind == "offline":
            return not stable and p.loss_at is not None and job.key == f"offline:{p.episode_id}"
        if not stable or p.loss_at is not None or job.key != f"online:{p.recovered_episode_id}":
            return False
        # Only recipients whose offline warning was accepted receive recovery.
        return NotificationJob.objects.filter(target=target, generation=job.generation,
            key=job.key.replace("online:", "offline:", 1), status="sent").exists()
    return ((job.kind == "movement" and policy.movement) or (job.kind == "arming" and policy.arming)
            or (job.kind == "phone_power" and policy.phone_power)
            or (job.kind == "service_battery" and policy.service_battery) or job.kind == "test")


# Prende in carico un invio, ne gestisce l’esito e conserva la pianificazione dei tentativi sul database.
def dispatch_one(now=None):
    from .notification_transport import deliver, DeliveryError
    now = now or timezone.now()
    # Il lock assegna il prossimo lavoro a un solo worker. La scadenza consente di riprenderlo se il worker si arresta.
    with transaction.atomic():
        due = Q(status__in=("pending", "retry"), next_attempt_at__lte=now) | Q(status="sending", lease_until__lte=now)
        job = (NotificationJob.objects.select_for_update(skip_locked=True).select_related("target__policy__device")
               .filter(due).order_by("next_attempt_at", "created_at").first())
        if job is None:
            return False
        if not job_allowed(job, now):
            job.status, job.error_code = "cancelled", getattr(job, "suppression_reason", "superseded_or_disabled")
            job.save(update_fields=["status", "error_code"])
            return True
        if job.attempts >= 8:
            job.status, job.error_code = "failed", "attempts_exhausted"
            job.save(update_fields=["status", "error_code"])
            return True
        job.status, job.lease_id = "sending", uuid4()
        job.lease_until = now + timedelta(seconds=60)
        job.attempts += 1
        job.save()
    # La chiamata al provider avviene fuori dalla transazione. Evita di riportare URL ed eccezioni che possono contenere il token Telegram.
    error = None
    try:
        if job.event_id and job.rendered_at is None:
            from .notification_templates import render
            from .event_location import enrich
            event = job.event
            if event.latitude is None and event.position_attempts == 0:
                event = enrich(event, now)
            job.subject, job.body, job.template_warning = render(event, job.channel, now, allow_geocode=True)
            job.rendered_at = now
            job.save(update_fields=['subject','body','template_warning','rendered_at'])
        deliver(job)
    except DeliveryError as exc:
        error = exc
    except Exception:
        error = DeliveryError("transport_error", retry=True)
    done = timezone.now()
    values = dict(lease_id=None, lease_until=None)
    if error is None:
        values.update(status="sent", sent_at=done, error_code="")
    else:
        retry = error.retry and job.attempts < 8
        delay = max(min(3600, 30 * 2 ** (job.attempts - 1)), error.retry_after or 0)
        values.update(status="retry" if retry else "failed", error_code=error.code,
                      next_attempt_at=done + timedelta(seconds=delay))
    # Aggiorna l’esito soltanto se il lavoro è ancora assegnato a questo tentativo.
    NotificationJob.objects.filter(pk=job.pk, lease_id=job.lease_id).update(**values)
    return True
