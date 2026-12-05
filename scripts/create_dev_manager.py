# Crea l’account del gestore locale e conserva le credenziali in un file escluso da Git.
"""Create one local web manager; save its generated password privately, never print it."""
import json
import os
from pathlib import Path
import secrets
import subprocess
from configure_mqtt_dev import ROOT

path=ROOT/'infra/dev/secrets/accesso-web.json'
path.parent.mkdir(parents=True,exist_ok=True)
if not path.exists():
    data={'url':'http://127.0.0.1:8000','username':'gestore','password':secrets.token_urlsafe(24)}
    fd=os.open(path,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600)
    with os.fdopen(fd,'w') as stream: json.dump(data,stream,indent=2)
else:
    data=json.loads(path.read_text())
command=['docker','compose','--env-file',str(ROOT/'infra/dev/.env'),'-f',str(ROOT/'infra/dev/compose.yaml'),
         'exec','-T','web','python','manage.py','bootstrap_dev_user']
subprocess.run(command,input=json.dumps(data).encode(),check=True)
print('Accesso locale: infra/dev/secrets/accesso-web.json (permessi 0600).')
