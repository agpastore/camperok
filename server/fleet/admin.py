# Registra le viste amministrative Django compatibili con le regole del modello di accesso.
from django.contrib import admin
from django.contrib.auth.admin import UserAdmin
from .models import Device, User

# Configurazione amministrativa degli utenti del perimetro di gestione globale.
@admin.register(User)
class GlobalUserAdmin(UserAdmin):
    # Limita i record allo scope richiesto per la vista amministrativa.
    def get_queryset(self, request):
        return super().get_queryset(request).filter(deleted_at__isnull=True)

    # Applica le regole di autenticazione e accesso specifiche del componente.
    def has_delete_permission(self, request, obj=None):
        return False
    fieldsets = (
        (None, {"fields": ("username", "password")}),
        ("Profilo", {"fields": ("first_name", "last_name", "email", "is_active")}),
        ("Accessi", {"fields": ("last_login", "date_joined")}),
    )
    list_display = ("username", "email", "is_active")
    list_filter = ("is_active",)

# Configurazione amministrativa dei dispositivi con le protezioni previste per lo storico.
@admin.register(Device)
class DeviceAdmin(admin.ModelAdmin):
    list_display = ("name", "id", "armed", "last_seen_at")
    readonly_fields = ("id", "armed", "state_version", "last_seen_at", "created_at", "command_revision", "config_version",
        "tracking_active", "tracking_state_version", "queue_count", "session_id", "session_started_at", "state_sequence",
        "access_revision", "access_applied_revision", "access_seen_at")
    exclude = ("access_token_hash", "access_failures", "access_blocked_until")
