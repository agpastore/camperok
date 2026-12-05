# Descrive il manifest OTA e il controllo dell’origine del file scaricabile.
"""Public OTA metadata: contains no device identities or credentials."""
from typing import Annotated, Literal
from urllib.parse import urlsplit
from pydantic import Field, StrictInt
from contracts import StrictModel

# Schema del catalogo OTA con versione, firma, impronta, note e URL dell’APK.
class AndroidUpdateManifest(StrictModel):
    schema_version: Literal[1]
    package_name: Literal['cc.pastore.camperok']
    version_code: Annotated[StrictInt, Field(ge=1, le=2100000000)]
    version_name: Annotated[str, Field(min_length=1, max_length=80)]
    min_sdk: Annotated[StrictInt, Field(ge=26, le=100)]
    size_bytes: Annotated[StrictInt, Field(ge=1, le=150 * 1024 * 1024)]
    sha256: Annotated[str, Field(pattern=r'^[0-9a-f]{64}$')]
    signer_sha256: Annotated[str, Field(pattern=r'^[0-9a-f]{64}$')]
    download_url: Annotated[str, Field(max_length=512)]
    release_notes: Annotated[str, Field(max_length=2000)]

    # Consente il download solo dall’origine HTTPS e dal percorso previsti per l’APK dichiarato.
    def validate_origin(self, base_url):
        origin = urlsplit(base_url)
        if origin.scheme != 'https' or not origin.hostname or origin.username or origin.password or origin.query or origin.fragment or origin.path not in ('', '/'):
            raise ValueError('Invalid update origin')
        expected = base_url.rstrip('/') + '/updates/android/apks/' + self.sha256 + '.apk'
        if self.download_url != expected: raise ValueError('Invalid APK URL')
        return self
