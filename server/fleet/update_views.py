# Distribuisce il catalogo Android attivo e l’APK firmato identificato dalla sua impronta.
"""Optional, read-only OTA catalog. No active manifest means no offered update."""
import re
from pathlib import Path
from django.conf import settings
from django.http import FileResponse, Http404, HttpResponse, JsonResponse
from django.views.decorators.http import require_GET
from .update_manifest import AndroidUpdateManifest

# Serve il catalogo attivo quando supera i controlli di formato e origine.
@require_GET
def manifest(request):
    root = Path(settings.ANDROID_UPDATE_DIR)
    path = root / 'latest.json'
    if not path.is_file(): response = HttpResponse(status=204)
    else:
        try:
            if path.stat().st_size > 16384: raise ValueError('Manifest too large')
            update = AndroidUpdateManifest.model_validate_json(path.read_bytes()).validate_origin(settings.PUBLIC_BASE_URL)
            apk = root / 'apks' / (update.sha256 + '.apk')
            if apk.is_symlink() or not apk.is_file() or apk.stat().st_size != update.size_bytes:
                raise ValueError('Missing APK')
            response = JsonResponse(update.model_dump())
        except (ValueError, OSError):
            response = JsonResponse({'error':'Catalogo aggiornamenti temporaneamente non disponibile'}, status=503)
    response['Cache-Control'] = 'no-store'
    return response

# Serve il file immutabile identificato dall’impronta dichiarata nel catalogo OTA.
@require_GET
def apk(request, digest):
    if not re.fullmatch(r'[0-9a-f]{64}', digest): raise Http404
    path = Path(settings.ANDROID_UPDATE_DIR) / 'apks' / (digest + '.apk')
    if path.is_symlink() or not path.is_file(): raise Http404
    response = FileResponse(path.open('rb'), as_attachment=True, filename='CamperOk-'+digest[:12]+'.apk',
                            content_type='application/vnd.android.package-archive')
    response['Cache-Control'] = 'public, max-age=31536000, immutable'
    response['X-Content-Type-Options'] = 'nosniff'
    return response
