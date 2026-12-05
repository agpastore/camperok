# Costruisce le pagine di licenza, panoramica, posizione, percorsi ed energia.
from django.conf import settings
from django.contrib.auth.decorators import login_required
from django.shortcuts import render
from .models import Device


# Rende pubbliche le note di licenza e l’indirizzo del sorgente configurato dal gestore.
def legal(request):
    return render(request, "legal.html", {"source_code_url": settings.SOURCE_CODE_URL})


# Mostra i dispositivi abilitati e l’ultimo evento operativo in ciascuna scheda.
@login_required
def dashboard(request):
    from .models import EventLog
    devices = list(Device.objects.filter(enabled=True).order_by("name"))
    for device in devices:
        device.last_event = EventLog.objects.filter(device=device).order_by("-occurred_at", "-id").first()
    return render(request, "dashboard.html", {"devices": devices})


# Prepara la pagina percorsi con l’intervallo iniziale nel fuso dell’istanza.
@login_required
def routes(request, device_id):
    from django.shortcuts import get_object_or_404
    from django.utils import timezone
    from datetime import timedelta
    from zoneinfo import ZoneInfo
    device = get_object_or_404(Device, pk=device_id, enabled=True)
    today = timezone.now().astimezone(ZoneInfo('Europe/Rome')).date()
    response = render(request, 'routes.html', {'device': device, 'from_date': (today-timedelta(days=6)).isoformat(),
        'to_date': today.isoformat(), 'maps_key': settings.GOOGLE_MAPS_WEB_KEY})
    response['Cache-Control'] = 'private, no-store'
    return response


# Mostra la pagina dell’ultimo fix GPS senza consentirne il caching condiviso.
@login_required
def position(request, device_id):
    from django.shortcuts import get_object_or_404
    device=get_object_or_404(Device,pk=device_id,enabled=True)
    response=render(request,'position.html',{'device':device,'maps_key':settings.GOOGLE_MAPS_WEB_KEY})
    response['Cache-Control']='private, no-store'
    return response


# Prepara la vista Energia del dispositivo senza consentire il caching condiviso.
@login_required
def telemetry(request, device_id):
    from django.shortcuts import get_object_or_404
    from django.utils import timezone
    from zoneinfo import ZoneInfo
    device=get_object_or_404(Device,pk=device_id,enabled=True)
    today=timezone.now().astimezone(ZoneInfo('Europe/Rome')).date().isoformat()
    response=render(request,'telemetry.html',{'device':device,'today':today})
    response['Cache-Control']='private, no-store'
    return response
