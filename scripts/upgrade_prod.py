# Coordina backup, migrazioni additive, ACL e attivazione di una nuova release server.
"""Activate a prebuilt release on the deployment host, after private database backups.

Run only from a new /opt/camperok/releases/<release> directory on the server.
Never drops databases/volumes or reverses migrations. On failure the old code is
restarted (the access migrations are additive and compatible with the old app).
"""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import shutil
from datetime import datetime, timezone

ROOT = Path(__file__).resolve().parents[1]


# Coordina backup, migrazioni additive, ACL e attivazione di una nuova release server.
def main():
    if ROOT.parent != Path('/opt/camperok/releases'):
        raise SystemExit('Run from a prepared release under /opt/camperok/releases')
    link = Path('/opt/camperok/current')
    previous = link.resolve()
    if ROOT == previous:
        raise SystemExit('Release is already current')
    # Production references shared bootstrap files under infra/dev. Missing bind
    # sources otherwise become empty directories and may produce an exit-0 loop.
    for relative in (
        'infra/dev/mosquitto/start.sh', 'infra/dev/mosquitto/mosquitto.conf',
        'infra/dev/mosquitto/acl', 'infra/dev/clickhouse-init.sql',
        'infra/prod/clickhouse/config.xml', 'infra/prod/clickhouse/users.xml',
        'infra/prod/secrets/mqtt-passwords',
    ):
        source = ROOT / relative
        if not source.is_file() or source.stat().st_size == 0:
            raise SystemExit('Missing release file: ' + relative)
    rotation = ROOT/'infra/prod/nginx/camperok.logrotate'
    subprocess.run(['logrotate', '--debug', str(rotation)], check=True)
    backup = Path('/opt/camperok/backups') / ('before-' + ROOT.name)
    if backup.exists():
        backup = backup.with_name(backup.name + '-' + datetime.now(timezone.utc).strftime('%H%M%S%f'))
    backup.mkdir(mode=0o700, parents=True, exist_ok=False)
    os.umask(0o077)
    old = ['sh', str(previous/'infra/prod/compose.sh')]
    new = ['sh', str(ROOT/'infra/prod/compose.sh')]
    stopped = False
    old_services = subprocess.check_output(old+['config','--services'], text=True).split()
    old_workers = ['worker'] + (['notifications'] if 'notifications' in old_services else [])
    try:
        subprocess.run(old+['stop']+old_workers,check=True)
        stopped = True
        with (backup/'mysql.sql').open('wb') as stream:
            subprocess.run(old+['exec','-T','mysql','sh','-c',
                'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysqldump --single-transaction --no-tablespaces --routines --triggers -u root camperok'],stdout=stream,check=True)
        code="""import base64,sys
from django.conf import settings
from urllib.request import Request,urlopen
from urllib.parse import urlencode
r=Request(settings.CLICKHOUSE_URL+'/?'+urlencode({'query':'SELECT * FROM camperok.positions_raw FORMAT JSONEachRow'}))
r.add_header('Authorization','Basic '+base64.b64encode((settings.CLICKHOUSE_USER+':'+settings.CLICKHOUSE_PASSWORD).encode()).decode())
with urlopen(r,timeout=30) as response: sys.stdout.buffer.write(response.read())
"""
        with (backup/'positions.jsonl').open('wb') as stream:
            subprocess.run(old+['exec','-T','web','python','manage.py','shell','--no-imports','-c',code],stdout=stream,check=True)
        # Back up optional telemetry tables before any additive schema changes.
        for telemetry in ('solar', 'charger', 'bms'):
            exists_code = code.replace("SELECT * FROM camperok.positions_raw FORMAT JSONEachRow",
                                       f"EXISTS TABLE camperok.{telemetry}_raw")
            exists = subprocess.check_output(old+['exec','-T','web','python','manage.py','shell','--no-imports','-c',exists_code],text=True).strip()
            if exists == '1':
                with (backup/f'{telemetry}.jsonl').open('wb') as stream:
                    subprocess.run(old+['exec','-T','web','python','manage.py','shell','--no-imports','-c',
                        code.replace('positions_raw',f'{telemetry}_raw')],stdout=stream,check=True)
                for line in (backup/f'{telemetry}.jsonl').read_bytes().splitlines(): json.loads(line)
        manifest={p.name:{'bytes':p.stat().st_size,'sha256':hashlib.sha256(p.read_bytes()).hexdigest()} for p in backup.iterdir()}
        if not manifest['mysql.sql']['bytes']:
            raise RuntimeError('Empty MySQL backup')
        for line in (backup/'positions.jsonl').read_bytes().splitlines():json.loads(line)
        (backup/'manifest.json').write_text(json.dumps(manifest,indent=2)+'\n')
        print('Private database backups verified: '+str(backup),flush=True)
        # CREATE IF NOT EXISTS only: append-only schema, no destructive changes.
        ddl = '\n'.join(line for line in (ROOT/'infra/dev/clickhouse-init.sql').read_text().splitlines() if not line.lstrip().startswith('--'))
        ddl_code = """import base64
from django.conf import settings
from urllib.request import Request,urlopen
statements = """ + repr(ddl.split(';')) + """
for sql in statements:
    if not sql.strip(): continue
    r=Request(settings.CLICKHOUSE_URL+'/',data=sql.encode(),method='POST')
    r.add_header('Authorization','Basic '+base64.b64encode((settings.CLICKHOUSE_USER+':'+settings.CLICKHOUSE_PASSWORD).encode()).decode())
    with urlopen(r,timeout=30) as response: response.read()
"""
        subprocess.run(old+['exec','-T','web','python','manage.py','shell','--no-imports','-c',ddl_code],check=True)
        subprocess.run(['python3',str(ROOT/'scripts/sync_notification_templates.py'),'--destination','/opt/camperok/notification-templates'],check=True)
        subprocess.run(new+['run','--rm','--no-deps','web','python','manage.py','migrate','--noinput'],check=True)
        # Only the ingestion worker can write broker authentication snapshots.
        auth_directory=Path('/opt/camperok/broker-auth')
        auth_directory.mkdir(mode=0o755,exist_ok=True)
        os.chown(auth_directory,10001,10001)
        shutil.copyfile(ROOT/'infra/prod/secrets/mqtt-passwords',auth_directory/'bootstrap-passwords')
        os.chmod(auth_directory/'bootstrap-passwords',0o600)
        os.chown(auth_directory/'bootstrap-passwords',10001,10001)
        subprocess.run(new+['run','--rm','--no-deps','worker','python','manage.py','publish_broker_credentials'],check=True)
        # Bootstrap creates generation directories as root; future publications run as app uid.
        subprocess.run(['chown','-R','10001:10001',str(auth_directory)],check=True)
        subprocess.run(new+['run','--rm','--no-deps','web','python','manage.py','backfill_event_history'],check=True)
        subprocess.run(new+['up','-d','--no-deps','--wait','web','worker','broker','notifications'],check=True)
        subprocess.run(['docker','cp','camperok-web-1:/app/staticfiles/.','/opt/camperok/static'],check=True)
        subprocess.run(['install', '-m', '0644', str(rotation), '/etc/logrotate.d/camperok'], check=True)
        temporary=link.with_name('current.next')
        temporary.symlink_to(ROOT)
        temporary.replace(link)
        stopped = False
        print('Production release active: '+ROOT.name,flush=True)
    except Exception:
        # The old release is kept. No downgrade/drop of newly added schema.
        if stopped:
            subprocess.run(new+['stop','notifications'],check=False)
            subprocess.run(old+['up','-d','--no-deps','web','broker']+old_workers,check=True)
        raise


if __name__ == '__main__':
    main()
