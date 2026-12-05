# Collega pagine, API, autenticazione, asset PWA e catalogo Android ai rispettivi handler.
from django.contrib import admin
from django.urls import include, path
from fleet.api import api
from fleet import enrollment_views
from fleet.views import dashboard, legal, routes, position, telemetry
from fleet import access_views, notification_views, history_views, update_views, push_views

urlpatterns = [
    path("manifest.webmanifest", push_views.manifest, name="web-manifest"),
    path("service-worker.js", push_views.service_worker, name="service-worker"),
    path("devices/<uuid:device_id>/push/", push_views.subscriptions, name="push-subscriptions"),
    path("devices/<uuid:device_id>/push/<uuid:subscription_id>/<str:operation>/", push_views.action, name="push-action"),
    path("updates/android/manifest.json", update_views.manifest, name="android-update-manifest"),
    path("updates/android/apks/<str:digest>.apk", update_views.apk, name="android-update-apk"),
    path("", dashboard, name="dashboard"),
    path("licenza/", legal, name="legal"),
    path("devices/<uuid:device_id>/events/", history_views.history, name="event-history"),
    path("devices/<uuid:device_id>/events/<uuid:event_id>/", history_views.detail, name="event-detail"),
    path("devices/<uuid:device_id>/notifications/", notification_views.settings_view, name="device-notifications"),
    path("devices/<uuid:device_id>/telemetry/", telemetry, name="device-telemetry"),
    path("devices/<uuid:device_id>/routes/", routes, name="device-routes"),
    path("devices/<uuid:device_id>/position/", position, name="device-position"),
    path("enrollment/", enrollment_views.enrollment_home, name="enrollment-home"),
    path("enrollment/<uuid:request_id>/", enrollment_views.approval, name="enrollment-approve"),
    path("users/", access_views.users, name="access-users"),
    path("users/<uuid:user_id>/", access_views.user_edit, name="access-user-edit"),
    path("users/<uuid:user_id>/delete/", access_views.user_delete, name="access-user-delete"),
    path("devices/<uuid:device_id>/access/", access_views.device_access, name="device-access"),
    path("pins/<uuid:grant_id>/revoke/", access_views.pin_revoke, name="pin-revoke"),
    path("pins/<uuid:grant_id>/activate/", access_views.pin_activation, name="pin-activation"),
    path("accounts/", include("django.contrib.auth.urls")),
    path("admin/", admin.site.urls),
    path("api/v1/", api.urls),
]
