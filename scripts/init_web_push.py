# Crea o verifica la coppia VAPID dell’istanza mantenendo privata la chiave di firma.
"""Generate the stable VAPID pair once. Never print private key material.
Run with the server Python dependencies available; directory must be private.
"""
import base64
import os
from pathlib import Path
import argparse
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives import serialization


# Crea o verifica la coppia VAPID dell’istanza mantenendo privata la chiave di firma.
def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('directory', type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    args.directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    private_path = args.directory / 'web-push.env'
    public_path = args.directory / 'web-push-public.env'
    if private_path.exists():
        values = dict(line.split('=', 1) for line in private_path.read_text().splitlines() if '=' in line)
        public = values['WEB_PUSH_PUBLIC_KEY']
        if not public_path.exists():
            public_path.write_text('WEB_PUSH_PUBLIC_KEY=' + public + '\n')
        elif public_path.read_text().strip() != 'WEB_PUSH_PUBLIC_KEY=' + public:
            raise SystemExit('Public/private configuration mismatch: no files changed')
        print('Existing VAPID identity preserved')
        return
    if public_path.exists():
        raise SystemExit('Public key exists without private key: restore the private backup first')
    key = ec.generate_private_key(ec.SECP256R1())
    private = base64.urlsafe_b64encode(key.private_bytes(serialization.Encoding.DER, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())).decode().rstrip('=')
    public = base64.urlsafe_b64encode(key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)).decode().rstrip('=')
    with private_path.open('x') as stream:
        stream.write(f'WEB_PUSH_PRIVATE_KEY={private}\nWEB_PUSH_PUBLIC_KEY={public}\n')
    public_path.write_text('WEB_PUSH_PUBLIC_KEY=' + public + '\n')
    print('VAPID identity created; preserve both private configuration files across releases')

if __name__ == '__main__':
    main()
