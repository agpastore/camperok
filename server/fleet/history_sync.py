# Riallinea lo storico a eventi, comandi, accessi e avvisi già presenti senza ripeterne gli effetti.
"""Idempotent backfill from retained sources. Never creates or resends notifications."""
from django.db.models import Exists, OuterRef
from django.utils import timezone
from .models import OperationalEvent, RemoteCommand, AccessAudit, NotificationJob, EventLog
from .event_history import operational, command, record


# Completa lo storico dalle sorgenti persistenti in modo idempotente senza accodare nuovi invii.
def sync_history(limit=500):
    # Backfill progress uses source keys already in the journal; no time-window loss.
    from django.db.models.functions import Cast, Concat, Replace
    from django.db.models import CharField, Value
    # Seleziona gli oggetti per i quali manca ancora la corrispondente riga dello storico.
    def missing(query,prefix,field='pk'):
        query=query.annotate(history_key=Concat(Value(prefix),Replace(Cast(field,CharField()),Value('-'),Value(''))))
        history=EventLog.objects.filter(source_key=OuterRef('history_key'))
        if prefix=='event:': history=history.filter(device_id=OuterRef('identity__device_id'))
        return query.annotate(in_history=Exists(history)).filter(in_history=False)[:limit]
    count=0
    for event in missing(OperationalEvent.objects.select_related('identity'),'event:','identity__event_id'):
        operational(event);count+=1
    for item in RemoteCommand.objects.annotate(request_key=Concat(Value('command:'),Replace(Cast('pk',CharField()),Value('-'),Value('')),Value(':requested'))).annotate(
            done=Exists(EventLog.objects.filter(source_key=OuterRef('request_key')))).filter(done=False)[:limit]:
        command(item);count+=1
    for item in RemoteCommand.objects.filter(status__in=['applied','rejected','unconfirmed']).annotate(
            result_key=Concat(Value('command:'),Replace(Cast('pk',CharField()),Value('-'),Value('')),Value(':result'))).annotate(
            done=Exists(EventLog.objects.filter(source_key=OuterRef('result_key')))).filter(done=False)[:limit]:
        command(item);count+=1
    for audit in missing(AccessAudit.objects.filter(device__isnull=False),'access:'):
        record(audit.device_id,'access:'+str(audit.pk),'access',audit.created_at,
            {'action':audit.action,'actor_user_id':str(audit.actor_id) if audit.actor_id else None,
             'target_user_id':str(audit.target_user_id) if audit.target_user_id else None,
             'grant_id':str(audit.grant_id) if audit.grant_id else None},audit.created_at);count+=1
    for job in NotificationJob.objects.filter(event__isnull=True).select_related('target__policy__device').order_by('created_at')[:limit]:
        device=job.target.policy.device
        kind=job.kind
        event=None
        if kind=='arming':
            version=job.key.split(':')[-1]
            if version.isdigit():event=EventLog.objects.filter(device=device,kind__in=['armed','disarmed'],details__state_version=int(version)).first()
            kind='armed' if 'NON ATTIVO' not in job.subject else 'disarmed'
        elif kind=='movement':
            parts=job.key.split(':');kind='movement_'+parts[-1]
            if len(parts)==3:event=EventLog.objects.filter(device=device,kind=kind,details__episode_id=parts[1]).first()
        elif kind in ('offline','online'):
            event=EventLog.objects.filter(device=device,source_key='presence:'+job.key).first()
        if event is None:
            source_key='presence:'+job.key if kind in ('offline','online') else 'legacy-notification:'+str(job.generation)+':'+job.key
            event=record(device.pk,source_key,kind,job.occurred_at,
                {'description':'Evento ricostruito da una notifica conservata; alcuni dettagli originali possono non essere disponibili.'},job.created_at)
        NotificationJob.objects.filter(pk=job.pk,event__isnull=True).update(event=event)
        count+=1
    return count
