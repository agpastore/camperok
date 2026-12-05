# Migrazione Django che registra il nome del telefono distinto da quello del camper nello schema relazionale.
from django.db import migrations, models


# Ricava il valore da usare nel passaggio successivo del flusso.
def split_names(apps, schema_editor):
    Device = apps.get_model("fleet", "Device")
    for device in Device.objects.using(schema_editor.connection.alias).filter(name__contains=" · "):
        camper, phone = device.name.split(" · ", 1)
        if camper.strip() and phone.strip():
            device.name, device.phone_name = camper.strip(), phone.strip()
            device.save(update_fields=["name", "phone_name"])


# Raccoglie dipendenze e operazioni da applicare in questo passaggio dello schema Django.
class Migration(migrations.Migration):
    dependencies = [("fleet", "0010_notificationpolicy_armed_offline_seconds_and_more")]
    operations = [
        migrations.AddField(model_name="device", name="phone_name", field=models.CharField(max_length=120, blank=True, default="")),
        migrations.RunPython(split_names, migrations.RunPython.noop),
    ]
