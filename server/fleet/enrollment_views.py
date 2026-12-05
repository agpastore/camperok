# Pagine web per cercare un codice di associazione e approvare il telefono corrispondente.
from django import forms
from django.contrib import messages
from django.contrib.auth.decorators import login_required
from django.core.exceptions import ValidationError
from django.shortcuts import render, redirect, get_object_or_404
from django.views.decorators.http import require_http_methods, require_POST
from django.utils import timezone
from .models import DeviceEnrollment, Device
from . import device_enrollment as enrollment

# Valida il codice numerico breve mostrato dal telefono durante l’associazione.
class CodeForm(forms.Form):
    # Existing 12-digit tickets remain valid until their original expiry.
    code=forms.RegexField(r'^(?:[0-9]{8}|[0-9]{12})$',label='Codice mostrato dal telefono',max_length=12,
        widget=forms.TextInput(attrs={'inputmode':'numeric','autocomplete':'off','placeholder':'8 cifre'}))
# Raccoglie i nomi del camper e del telefono da collegare alla nuova installazione.
class ApproveForm(forms.Form):
    name=forms.CharField(max_length=120,label='Nome camper',initial='Camper')
    phone_name=forms.CharField(max_length=120,label='Nome telefono',required=False)
    confirm=forms.BooleanField(label='Confermo che il codice appartiene al telefono che voglio associare o rinnovare.')

# Mostra il form di ricerca e apre il ticket corrispondente al codice del telefono.
@login_required
@require_http_methods(['GET','POST'])
def enrollment_home(request):
    form=CodeForm(request.POST if request.method=='POST' else None)
    if request.method=='POST' and form.is_valid():
        ticket=enrollment.lookup(form.cleaned_data['code'])
        if ticket:return redirect('enrollment-approve',request_id=ticket.pk)
        form.add_error('code','Codice non valido o scaduto.')
    pending=DeviceEnrollment.objects.filter(expires_at__gt=timezone.now(),cancelled_at=None,committed_at=None,approved_by=request.user)
    response=render(request,'access/enrollment.html',{'form':form,'pending':pending})
    response['Cache-Control']='private, no-store';return response

# Presenta lo stato del ticket e applica approvazione o annullamento al solo invio del form.
@login_required
@require_http_methods(['GET','POST'])
def approval(request,request_id):
    ticket=get_object_or_404(DeviceEnrollment,pk=request_id)
    device=Device.objects.filter(pk=ticket.device_id).first()
    form=ApproveForm(request.POST if request.method=='POST' else None,
                     initial={'name':device.name if device else 'Camper','phone_name':device.phone_name if device else ''})
    if device:
        for key in ('name','phone_name'):form.fields[key].disabled=True
    if request.method=='POST' and form.is_valid():
        try:
            if request.POST.get('action')=='cancel':enrollment.cancel(ticket.pk,request.user)
            else:enrollment.approve(ticket.pk,request.user,form.cleaned_data['name'],form.cleaned_data['phone_name'])
            messages.success(request,'Richiesta aggiornata. Il telefono completerà la connessione automaticamente.')
            return redirect('enrollment-approve',request_id=ticket.pk)
        except (ValidationError,Device.DoesNotExist) as exc:form.add_error(None,exc if isinstance(exc,ValidationError) else 'Dispositivo disabilitato.')
    response=render(request,'access/enrollment_approve.html',{'ticket':ticket,'device':device,'form':form,'expired':ticket.expires_at<=timezone.now()})
    response['Cache-Control']='private, no-store';return response
