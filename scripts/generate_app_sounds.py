# Genera i brevi campioni WAV usati per il feedback della dashboard.
"""Generate CamperOk's original, reproducible PCM effects (no external samples)."""
import math
from pathlib import Path
import struct
import wave

RATE = 44100
DEST = Path(__file__).resolve().parents[1] / 'android/app/src/main/res/raw'

# Sintetizza un tono con frequenza, volume e durata scelti per il suono dell’app.
def tone(frequency, seconds, amplitude=.5):
    count = round(seconds * RATE)
    return [amplitude * math.sin(2 * math.pi * frequency * i / RATE)
            * min(1, i / (RATE * .004), (count - 1 - i) / (RATE * .012))
            for i in range(count)]

# Combina toni e pause nel campione audio salvato su disco.
def phrase(notes, duration, gap):
    samples = []
    for frequency in notes:
        samples += tone(frequency, duration) + [0.] * round(gap * RATE)
    return samples

if __name__ == '__main__':
    DEST.mkdir(parents=True, exist_ok=True)
    effects = {
        'click': tone(1600, .025, .32),
        'armed': phrase([660, 990], .13, .045),
        'disarmed': phrase([990, 660], .17, .055),
        'low_battery': phrase([440, 440, 330], .17, .10),
    }
    for name, samples in effects.items():
        with wave.open(str(DEST / (name + '.wav')), 'wb') as output:
            output.setnchannels(1)
            output.setsampwidth(2)
            output.setframerate(RATE)
            output.writeframes(b''.join(struct.pack('<h', round(max(-1, min(1, s)) * 32767)) for s in samples))
