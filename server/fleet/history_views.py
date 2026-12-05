# Mostra gli eventi di un camper, le relative notifiche e l’eventuale posizione associata.
import json
from uuid import UUID
from datetime import datetime, time, timedelta
from zoneinfo import ZoneInfo
from django.views.decorators.http import require_GET, require_http_methods
from django import forms
from django.contrib.auth.decorators import login_required
from django.core.paginator import Paginator
from django.http import HttpResponseBadRequest
from django.shortcuts import get_object_or_404, render
from django.utils import timezone
from .models import Device, EventLog, User
from .event_history import KINDS

# Convalida combinazioni di date e filtri della pagina degli eventi.
class HistoryFilter(forms.Form):
    from_date=forms.DateField(required=False,label='Dal',widget=forms.DateInput(attrs={'type':'date'}))
    to_date=forms.DateField(required=False,label='Al',widget=forms.DateInput(attrs={'type':'date'}))
    kind=forms.ChoiceField(required=False,label='Tipologia',choices=[('','Tutti gli eventi')]+list(KINDS.items()))
    # Convalida i valori del form e restituisce quelli normalizzati al chiamante.
    def clean(self):
        data=super().clean()
        if data.get('from_date') and data.get('to_date') and data['from_date']>data['to_date']:
            raise forms.ValidationError('La data iniziale deve precedere quella finale.')
        if data.get('to_date') and data['to_date'].year>=9999:raise forms.ValidationError('Data finale non valida.')
        return data

# Mostra gli eventi del dispositivo con filtri e paginazione coerenti con il fuso locale.
@login_required
@require_GET
def history(request,device_id):
    device=get_object_or_404(Device,pk=device_id)
    form=HistoryFilter(request.GET)
    events=EventLog.objects.filter(device=device).order_by('-occurred_at','-id')
    valid=form.is_valid()
    if valid:
        data=form.cleaned_data;zone=ZoneInfo('Europe/Rome')
        if data.get('from_date'):events=events.filter(occurred_at__gte=datetime.combine(data['from_date'],time.min,zone))
        if data.get('to_date'):events=events.filter(occurred_at__lt=datetime.combine(data['to_date']+timedelta(days=1),time.min,zone))
        if data.get('kind'):events=events.filter(kind=data['kind'])
    else:events=events.none()
    page=Paginator(events,50).get_page(request.GET.get('page',1))
    params=request.GET.copy();params.pop('page',None)
    with timezone.override('Europe/Rome'):
        response=render(request,'history.html',{'device':device,'form':form,'page':page,'filters':params.urlencode()},status=200 if valid else 400)
    response['Cache-Control']='private, no-store';return response

# Mostra il dettaglio dell’evento e risolve l’indirizzo solo su richiesta autorizzata.
@login_required
@require_http_methods(["GET", "POST"])
def detail(request,device_id,event_id):
    event=get_object_or_404(EventLog.objects.select_related('device'),pk=event_id,device_id=device_id)
    address='';address_status=''
    if request.method=='POST':
        if request.POST.get('action')!='address':return HttpResponseBadRequest('Operazione non valida')
        from .event_location import enrich, reverse_geocode
        if event.latitude is None:event=enrich(event)
        if event.latitude is not None:address,address_status=reverse_geocode(event.latitude,event.longitude)
        else:address_status='no_position'
    jobs=event.notifications.order_by('created_at')
    participants = {}
    for key in ('actor_user_id', 'target_user_id'):
        try:
            identity = UUID(str(event.details.get(key)))
        except (TypeError, ValueError):
            continue
        participant = User.objects.filter(pk=identity).first()
        if participant:
            participants[key] = participant.display_label
    with timezone.override('Europe/Rome'):
        response=render(request,'event_detail.html',{'event':event,'jobs':jobs,
            'participants': participants,
            'delayed':(event.recorded_at-event.occurred_at).total_seconds()>60,
            'details_json':json.dumps(event.details,ensure_ascii=False,indent=2),'address':address,'address_status':address_status})
    response['Cache-Control']='private, no-store';return response
