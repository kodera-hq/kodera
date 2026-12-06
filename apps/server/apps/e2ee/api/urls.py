"""Customer routes for confidential transport, all under `gate.ROOT`, which the edge gate refuses
while the relay is off; each operation also enforces the gate itself."""

from django.urls import path

from . import views
from .gate import ROOT

ROOM = ROOT + "rooms/<uuid:room_id>/"
urlpatterns = [
    path(ROOT + "devices", views.devices),
    path(ROOT + "devices/revoke", views.revoke),
    path(ROOT + "key-packages", views.packages),
    path(ROOT + "rooms", views.rooms),
    path(ROOM + "key-packages/claims", views.claims),
    path(ROOM + "commits", views.commits),
    path(ROOM + "participants/retire", views.retire),
    path(ROOM + "envelopes", views.envelopes),
    path(ROOM + "operations/<uuid:operation_id>", views.operations),
]
