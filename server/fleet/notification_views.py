# Gestisce la pagina con preferenze, soglie di presenza, destinatari e nomi dei dispositivi.
import uuid
import re
from django import forms
from django.contrib import messages
from django.contrib.auth.decorators import login_required
from django.core.validators import validate_email
from django.db import transaction
from django.forms import modelformset_factory
from django.shortcuts import get_object_or_404, redirect, render
from django.utils import timezone
from .models import Device, NotificationPolicy, NotificationTarget, NotificationPresence, NotificationJob, WebPushSubscription
from .notifications import LIVE_STATUSES


# Converte la durata in un’etichetta leggibile nel selettore dei tempi.
def duration_label(seconds):
    if seconds % 3600 == 0:
        hours = seconds // 3600
        return "1 ora" if hours == 1 else f"{hours} ore"
    if seconds >= 60:
        minutes, rest = divmod(seconds, 60)
        return f"{minutes} min" + (f" {rest} s" if rest else "")
    return f"{seconds} s"


# Widget che propone durate comuni mantenendo visibile un valore personalizzato già salvato.
class DurationSelect(forms.Select):
    """Preset durations; a stored value outside the presets stays selectable."""
    # Inizializza le dipendenze e lo stato necessario a questa istanza.
    def __init__(self, presets):
        super().__init__()
        self.presets = presets

    # Aggiunge al widget le durate predefinite preservando l’eventuale valore salvato fuori elenco.
    def get_context(self, name, value, attrs):
        current = int(value) if str(value or "").isdigit() else None
        values = sorted(set(self.presets) | ({current} if current else set()))
        self.choices = [(v, duration_label(v)) for v in values]
        return super().get_context(name, value, attrs)


OFFLINE_PRESETS = (60, 90, 120, 180, 300, 600, 900, 1800, 3600, 7200, 21600, 43200, 86400)


# Convalida i nomi del camper e del telefono con i vincoli del modello.
class DeviceNamesForm(forms.ModelForm):
    # Configura il modello Django e i campi esposti dal modulo.
    class Meta:
        model = Device
        fields = ("name", "phone_name")
        labels = {"name": "Nome del camper", "phone_name": "Nome del telefono"}


# Convalida regole degli avvisi, abilitazione e tempi di presenza.
class PolicyForm(forms.ModelForm):
    offline_seconds = forms.IntegerField(min_value=60, max_value=86400, widget=DurationSelect(OFFLINE_PRESETS),
        label="Offline a sistema NON ATTIVO", help_text="Avvisa se il telefono non si collega per questo tempo.")
    armed_offline_seconds = forms.IntegerField(min_value=60, max_value=86400, widget=DurationSelect(OFFLINE_PRESETS),
        label="Offline a sistema ATTIVO", help_text="Tienilo basso: un ladro può spegnere il telefono.")
    recovery_seconds = forms.IntegerField(min_value=15, max_value=300, widget=DurationSelect((15, 30, 60, 120, 300)),
        label="Ritorno online", help_text="Collegamento stabile richiesto prima dell’avviso di ritorno.")

    # Configura il modello Django e i campi esposti dal modulo.
    class Meta:
        model = NotificationPolicy
        fields = ("enabled", "movement", "arming", "presence", "phone_power", "service_battery", "gps_watch", "armed_offline_seconds", "offline_seconds", "recovery_seconds")
        labels = {"enabled": "Notifiche abilitate", "movement": "Allarme spostamento",
                  "arming": "Attivazione e disattivazione", "presence": "Telefono offline e di nuovo online", "phone_power": "Alimentazione e batteria del telefono",
                  "service_battery": "Batteria servizi sotto soglia", "gps_watch": "Sorveglianza GPS (solo a sistema ATTIVO)"}
        help_texts = {"enabled": "Disattivale durante il rimessaggio: alla riattivazione lo storico non viene inviato."}

    # Inizializza le dipendenze e lo stato necessario a questa istanza.
    def __init__(self, *args, **kwargs):
        kwargs.setdefault("label_suffix", "")
        super().__init__(*args, **kwargs)


# Controlla che recapito e canale siano coerenti prima di salvare il destinatario.
class TargetForm(forms.ModelForm):
    channel = forms.ChoiceField(choices=[("email", "Email"), ("telegram", "Telegram")], label="Canale")
    # Configura il modello Django e i campi esposti dal modulo.
    class Meta:
        model = NotificationTarget
        fields = ("channel", "address", "enabled")
        labels = {"channel": "Canale", "address": "Indirizzo email o ID chat Telegram", "enabled": "Abilitato"}

    # Inizializza le dipendenze e lo stato necessario a questa istanza.
    def __init__(self, *args, **kwargs):
        kwargs.setdefault("label_suffix", "")
        super().__init__(*args, **kwargs)

    # Convalida i valori del form e restituisce quelli normalizzati al chiamante.
    def clean(self):
        data = super().clean()
        address = data.get("address", "").strip()
        if data.get("channel") == "email" and address:
            try:
                validate_email(address)
            except forms.ValidationError:
                self.add_error("address", "Indirizzo email non valido.")
        if data.get("channel") == "telegram" and address:
            if not re.fullmatch(r"-?[1-9][0-9]{0,19}", address):
                self.add_error("address", "Usare l’ID numerico della chat autorizzata.")
        data["address"] = address
        return data


Targets = modelformset_factory(NotificationTarget, form=TargetForm, extra=1, max_num=20, validate_max=True)
SECTIONS = ("names", "policy", "targets")
SAVED = {"names": "Nomi salvati.", "policy": "Regole di notifica salvate. Gli eventi precedenti all’abilitazione non vengono inviati.",
         "targets": "Destinatari salvati.", None: "Impostazioni salvate. Gli eventi precedenti all’abilitazione non vengono inviati."}


# Coordina le sezioni della pagina notifiche e salva solo quella inviata dall’utente.
@login_required
def settings_view(request, device_id):
    device = get_object_or_404(Device, pk=device_id, enabled=True)
    policy = NotificationPolicy.objects.filter(device=device).first() or NotificationPolicy(device=device)
    queryset = NotificationTarget.objects.filter(policy=policy).exclude(channel="webpush") if policy.pk else NotificationTarget.objects.none()
    # Each card posts its own section; a POST without one updates everything (scripts, older pages).
    section = request.POST.get("section") if request.method == "POST" else None
    if section not in SECTIONS:
        section = None
    # Prepara i dati della sezione corrente escludendo gli input destinati agli altri moduli.
    def data(name):
        return request.POST if request.method == "POST" and section in (None, name) else None
    names = DeviceNamesForm(data("names"), instance=device, prefix="device")
    form = PolicyForm(data("policy"), instance=policy)
    targets = Targets(data("targets"), queryset=queryset, prefix="targets")
    bound = [f for f, name in ((names, "names"), (form, "policy"), (targets, "targets")) if section in (None, name)]
    if request.method == "POST" and all([f.is_valid() for f in bound]):
        uses_policy, uses_targets = section in (None, "policy"), section in (None, "targets")
        enabled = form.cleaned_data["enabled"] if uses_policy else bool(policy.pk and policy.enabled)
        if uses_targets:
            addresses = [(f.cleaned_data.get("channel"), f.cleaned_data.get("address", "").casefold()) for f in targets if f.cleaned_data.get("address")]
            recipients = any(f.cleaned_data.get("address") and f.cleaned_data.get("enabled") for f in targets)
        else:
            addresses = []
            recipients = queryset.filter(enabled=True).exists()
        push = NotificationTarget.objects.filter(policy__device=device, channel="webpush", enabled=True, address__in=[str(pk) for pk in WebPushSubscription.objects.filter(enabled=True, user__is_active=True).values_list("id", flat=True)]).exists()
        # Associa al modulo l’errore che impedisce di salvare una configurazione incompleta.
        def refuse(message):
            # Show the error on the card that was submitted.
            if uses_policy:
                form.add_error(None, message)
            else:
                targets.non_form_errors().append(message)
        if len(addresses) != len(set(addresses)):
            refuse("Destinatario duplicato.")
        elif (uses_policy or uses_targets) and enabled and not push and not recipients:
            refuse("Indicare almeno un destinatario abilitato o attivare le notifiche push.")
        else:
            with transaction.atomic():
                if section in (None, "names"):
                    locked_device = Device.objects.select_for_update().get(pk=device.pk)
                    locked_device.name = names.cleaned_data["name"]
                    locked_device.phone_name = names.cleaned_data["phone_name"]
                    locked_device.save(update_fields=["name", "phone_name"])
                saved = NotificationPolicy.objects.filter(device=device).first()
                if uses_policy:
                    previous = saved
                    changed_activation = previous is None or previous.enabled != form.cleaned_data["enabled"]
                    saved = form.save(commit=False)
                    if previous:
                        saved.generation, saved.activated_at = previous.generation, previous.activated_at
                    if changed_activation:
                        saved.generation = uuid.uuid4()
                        saved.activated_at = timezone.now() if saved.enabled else None
                    saved.save()
                    if not saved.enabled or changed_activation:
                        NotificationJob.objects.filter(target__policy=saved, status__in=LIVE_STATUSES).update(status="cancelled", error_code="policy_changed")
                if uses_targets:
                    if saved is None:
                        saved = NotificationPolicy.objects.create(device=device)  # Disabled by default.
                    for target in targets.save(commit=False):
                        target.policy = saved
                        target.save()
            messages.success(request, SAVED[section])
            return redirect("device-notifications", device_id=device.pk)
    jobs = NotificationJob.objects.filter(target__policy__device=device).select_related("target").order_by("-created_at")[:50]
    return render(request, "notifications.html", {"device": device, "names": names, "form": form, "targets": targets, "jobs": jobs})
