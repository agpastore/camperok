#!/usr/bin/env python3
# Punto di ingresso per i comandi Django usati da operatori, test e container.
import os
import sys

if __name__ == "__main__":
    os.environ.setdefault("DJANGO_SETTINGS_MODULE", "camperok.settings")
    from django.core.management import execute_from_command_line
    execute_from_command_line(sys.argv)
