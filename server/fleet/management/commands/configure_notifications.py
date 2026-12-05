# Applica una policy di notifica da input privato e accoda la prova solo quando richiesta.
"""Read recipient/policy JSON from stdin. Provider credentials are separate."""
import json
import sys
from uuid import UUID, uuid4
from django.core.management.base import BaseCommand, CommandError
from django.db import transaction
from django.utils import timezone
from fleet.models import Device, NotificationPolicy, NotificationTarget, NotificationPresence, NotificationJob
from fleet.notification_views import TargetForm, PolicyForm
from fleet.notifications import LIVE_STATUSES, enqueue


# Comando Django usato dagli operatori. Applica una policy di notifica da input privato e accoda la prova solo quando richiesta.
class Command(BaseCommand):
    help = "Apply private notification policy from stdin; optional explicit test to each configured target."

    # Dichiara le opzioni che Django deve convalidare prima di eseguire il comando.
    def add_arguments(self, parser):
        parser.add_argument('--enable', action='store_true')
        parser.add_argument('--send-test', action='store_true')

    # Applica una policy di notifica da input privato e accoda la prova solo quando richiesta.
    def handle(self, *args, **options):
        try:
            data=json.load(sys.stdin)
            device_id=UUID(data['device_id'])
            recipients=data['targets']
            if not isinstance(recipients,list) or not 1 <= len(recipients) <= 20:
                raise ValueError()
            forms=[TargetForm({'channel':r['channel'],'address':r['address'],'enabled':True}) for r in recipients]
            if not all(f.is_valid() for f in forms): raise ValueError()
            addresses=[(f.cleaned_data['channel'], f.cleaned_data['address']) for f in forms]
            if len(addresses)!=len({(c,a.casefold()) for c,a in addresses}): raise ValueError()
            values={'enabled':options['enable'],'movement':True,'arming':True,'presence':True,
                    'offline_seconds':data.get('offline_seconds',180),'recovery_seconds':data.get('recovery_seconds',30)}
            form=PolicyForm(values)
            if not form.is_valid(): raise ValueError()
            if options['send_test'] and not options['enable']: raise ValueError()
        except (ValueError,KeyError,TypeError):
            raise CommandError('Invalid notification configuration; no values logged.') from None
        now=timezone.now()
        with transaction.atomic():
            device=Device.objects.select_for_update().get(pk=device_id,enabled=True)
            policy,created=NotificationPolicy.objects.get_or_create(device=device)
            if created or policy.enabled!=options['enable']:
                policy.generation=uuid4()
                policy.activated_at=now if options['enable'] else None
                NotificationPresence.objects.filter(device=device).delete()
                NotificationJob.objects.filter(target__policy=policy,status__in=LIVE_STATUSES).update(status='cancelled',error_code='policy_changed')
            for key,value in form.cleaned_data.items(): setattr(policy,key,value)
            policy.save()
            selected=[]
            for channel,address in addresses:
                target,_=NotificationTarget.objects.get_or_create(policy=policy,channel=channel,address=address)
                target.enabled=True; target.save(update_fields=['enabled']); selected.append(target.pk)
            policy.targets.exclude(pk__in=selected).update(enabled=False)
            if options['send_test']:
                enqueue(policy, 'test:'+str(uuid4()), 'test', 'Prova notifiche',
                        'Messaggio di prova richiesto dal proprietario. Nessun allarme reale; lo stato del camper non cambia.', now, now)
        self.stdout.write('Notification policy saved; enabled='+str(policy.enabled)+'; targets='+str(len(addresses))+'; test queued='+str(options['send_test']))
