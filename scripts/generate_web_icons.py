# Disegna ed esporta le icone raster originali del sito e delle notifiche.
from pathlib import Path

from PIL import Image, ImageDraw


DEST = Path(__file__).resolve().parents[1] / "server/fleet/static/fleet"
SCALE = 32


def scaled(coordinates):
    """Converte le coordinate del disegno da 48 unità ai pixel di lavoro."""
    return tuple(round(value * SCALE) for value in coordinates)


def camper(background, foreground):
    """Disegna il camper con forme geometriche e usa lo sfondo per i ritagli."""
    image = Image.new("RGBA", (48 * SCALE, 48 * SCALE), background)
    draw = ImageDraw.Draw(image)
    draw.polygon(
        [scaled(point) for point in (
            (8, 17), (12, 13), (27, 13), (30, 16), (30, 18),
            (34, 18), (39, 25), (39, 31), (10, 31), (8, 29),
        )],
        fill=foreground,
    )
    draw.rectangle(scaled((12, 17, 18, 22)), fill=background)
    draw.rectangle(scaled((21, 17, 26, 22)), fill=background)
    draw.polygon([scaled(point) for point in ((32, 21), (33, 21), (36, 25), (32, 25))], fill=background)
    for x in (17, 33):
        draw.ellipse(scaled((x - 6, 26, x + 6, 38)), fill=background)
        draw.ellipse(scaled((x - 4, 28, x + 4, 36)), fill=foreground)
    return image


if __name__ == "__main__":
    # La PWA usa un fondo opaco. Il badge lascia trasparente il contorno.
    pwa = camper("#0c343b", "#72d5b1").convert("RGB")
    for size in (192, 512):
        pwa.resize((size, size), Image.Resampling.LANCZOS).save(DEST / f"pwa-{size}.png")
    badge = camper((0, 0, 0, 0), "#ffffff")
    badge.resize((96, 96), Image.Resampling.LANCZOS).save(DEST / "push-badge.png")
