# Form e pagine per profili utente, PIN, codici temporanei e revoche.
from django import forms
from django.contrib import messages
from django.contrib.auth.decorators import login_required
from django.contrib.auth.forms import UserCreationForm, SetPasswordForm
from django.contrib.auth import update_session_auth_hash
from django.core.exceptions import ValidationError
from django.db import transaction
from django.shortcuts import get_object_or_404, redirect, render
from django.views.decorators.http import require_POST, require_http_methods
from .models import User, Device, PinGrant, AccessAudit
from .access import grant_pin, revoke_pin, activation_code, delete_user


# Form per creare un account di gestione con credenziali valide per l’istanza.
class CreateManager(UserCreationForm):
    # Configura il modello Django e i campi esposti dal modulo.
    class Meta(UserCreationForm.Meta):
        model = User
        fields = ("username", "first_name", "last_name", "email")


# Campi modificabili dell’account e stato di abilitazione del profilo.
class ProfileForm(forms.ModelForm):
    # Configura il modello Django e i campi esposti dal modulo.
    class Meta:
        model = User
        fields = ("first_name", "last_name", "email", "is_active")
        help_texts = {"is_active": "Disabilitando l’utente vengono revocati anche i suoi PIN. Riabilitarlo non ripristina i PIN revocati."}


# Form di conferma della disabilitazione e rimozione dei dati del profilo.
class DeleteUserForm(forms.Form):
    confirm = forms.BooleanField(label="Confermo l’eliminazione definitiva di questo utente.")


# Mostra gli utenti gestibili e tratta la creazione di un nuovo account.
@login_required
def users(request):
    form = CreateManager(request.POST or None)
    if request.method == "POST" and form.is_valid():
        with transaction.atomic():
            created = form.save()
            AccessAudit.objects.create(actor=request.user, target_user=created, action="user_created")
        messages.success(request, "Utente creato. Puoi abilitarlo su un telefono dalla pagina Utenti e PIN.")
        return redirect("access-users")
    return render(request, "access/users.html", {"managers": User.objects.filter(deleted_at__isnull=True).order_by("username"), "form": form})


# Modifica il profilo e applica le conseguenze per le concessioni PIN in caso di disabilitazione.
@login_required
def user_edit(request, user_id):
    target = get_object_or_404(User, id=user_id, deleted_at__isnull=True)
    profile = ProfileForm(request.POST if request.method == "POST" and request.POST.get("action") == "profile" else None, instance=target)
    password = SetPasswordForm(target, request.POST if request.method == "POST" and request.POST.get("action") == "password" else None)
    if request.method == "POST":
        if request.POST.get("action") == "profile" and profile.is_valid():
            if target.pk == request.user.pk and not profile.cleaned_data["is_active"]:
                profile.add_error("is_active", "Non puoi disabilitare il tuo accesso corrente.")
            else:
                try:
                    with transaction.atomic():
                        profile.save()
                        AccessAudit.objects.create(actor=request.user, target_user=target, action="user_updated")
                    messages.success(request, "Profilo aggiornato. Le revoche raggiungono i telefoni alla sincronizzazione.")
                    return redirect("access-users")
                except ValidationError as exc:
                    profile.add_error(None, exc)
        elif request.POST.get("action") == "password" and password.is_valid():
            try:
                with transaction.atomic():
                    password.save()
                    AccessAudit.objects.create(actor=request.user, target_user=target, action="password_changed")
                if request.user.pk == target.pk:
                    update_session_auth_hash(request, target)
                messages.success(request, "Password web aggiornata. Il PIN del telefono resta separato.")
                return redirect("access-users")
            except ValidationError as exc:
                password.add_error(None, exc)
    return render(request, "access/user_edit.html", {"target": target, "profile_form": profile, "password_form": password})


# Controlla che l’operazione sia consentita prima di applicare la rimozione del profilo.
@login_required
@require_http_methods(["GET", "POST"])
def user_delete(request, user_id):
    target = get_object_or_404(User, pk=user_id, deleted_at__isnull=True)
    form = DeleteUserForm(request.POST if request.method == "POST" else None)
    allowed = target.pk != request.user.pk and (not target.is_active or User.objects.filter(is_active=True).exclude(pk=target.pk).exists())
    if request.method == "POST" and form.is_valid():
        try:
            delete_user(target.pk, request.user)
        except ValidationError as exc:
            form.add_error(None, exc)
        else:
            messages.success(request, "Utente eliminato. I PIN saranno rimossi dai telefoni alla prossima sincronizzazione; lo storico è conservato.")
            return redirect("access-users")
    response = render(request, "access/user_delete.html", {"target": target, "form": form, "allowed": allowed},
                      status=400 if request.method == "POST" else 200)
    response["Cache-Control"] = "private, no-store"
    return response


# Mostra le concessioni PIN di un dispositivo e consente di abilitare un utente che ne è sprovvisto.
@login_required
def device_access(request, device_id):
    device = get_object_or_404(Device, id=device_id, enabled=True)
    if request.method == "POST":
        user = get_object_or_404(User, id=request.POST.get("user_id"), is_active=True)
        try:
            grant_pin(device.id, user.id, request.user)
            messages.success(request, "Abilitazione creata. Sul telefono apri Configura → Utenti e PIN per associare o creare il PIN.")
        except ValidationError as exc:
            messages.error(request, " ".join(exc.messages))
        return redirect("device-access", device_id=device.id)
    return render(request, "access/device.html", {"device": device,
        "grants": device.pin_grants.select_related("user").order_by("-created_at"),
        # grant_pin refuses a second active PIN, so only offer users without one.
        "managers": User.objects.filter(is_active=True).exclude(
            id__in=PinGrant.objects.filter(device=device, revoked_revision=None).values("user_id")).order_by("username"),
        "audits": AccessAudit.objects.filter(device=device).select_related("actor", "target_user").order_by("-created_at")[:20]})


# Tratta la richiesta web di revoca di una specifica concessione PIN.
@login_required
@require_POST
def pin_revoke(request, grant_id):
    grant = get_object_or_404(PinGrant, id=grant_id)
    revoke_pin(grant.id, request.user)
    messages.success(request, "PIN revocato nel cloud. Un telefono offline lo accetterà fino alla prossima sincronizzazione; verifica la conferma qui sotto.")
    return redirect("device-access", device_id=grant.device_id)


# Genera e presenta un codice temporaneo per la concessione scelta dal gestore.
@login_required
@require_POST
def pin_activation(request, grant_id):
    grant = get_object_or_404(PinGrant, id=grant_id, revoked_revision=None, user__is_active=True, installed=False)
    code = activation_code(grant.id, request.user)
    response = render(request, "access/activation.html", {"grant": grant, "code": code})
    response["Cache-Control"] = "no-store"
    response["Referrer-Policy"] = "no-referrer"
    return response
