# Espone ai template la versione web e la selezione del camper per la navigazione mobile.
from django.conf import settings

# Aggiunge alle pagine la versione web configurata per la release corrente.
def release(request):
    return {"web_version": settings.WEB_VERSION}


# Passa al template una ricerca differita del dispositivo da usare nella navigazione mobile.
def tab_device(request):
    """Device for the mobile tab bar: the one in the URL, otherwise the only enabled one.

    A callable, so templates query the database only when they render the tab bar.
    """
    # Seleziona il dispositivo presente nell’URL, altrimenti usa l’unico dispositivo attivo se disponibile.
    def resolve():
        from fleet.models import Device
        if not request.user.is_authenticated:
            return None
        match = getattr(request, "resolver_match", None)
        device_id = match.kwargs.get("device_id") if match else None
        if device_id:
            return Device.objects.filter(pk=device_id).first()
        devices = list(Device.objects.filter(enabled=True)[:2])
        return devices[0] if len(devices) == 1 else None
    return {"tab_device": resolve}
