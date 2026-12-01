"""12dB launcher icon: "+12dB" in VCR OSD Mono, white camcorder OSD text
on black. usage: python3 -I icon2.py FONT OUTDIR"""
import os, sys
from PIL import Image, ImageDraw, ImageFont, ImageFilter

S = 2048
BG = (10, 10, 11, 255)
TEXT = "+12dB"


def text_layer(font_path, width_frac):
    """the text centred on an S x S transparent canvas, width_frac of S wide"""
    size = 400
    f = ImageFont.truetype(font_path, size)
    w = f.getbbox(TEXT)[2] - f.getbbox(TEXT)[0]
    f = ImageFont.truetype(font_path, int(size * S * width_frac / w))
    l, t, r, b = f.getbbox(TEXT)
    im = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    x, y = (S - (r - l)) / 2 - l, (S - (b - t)) / 2 - t
    # soft CRT bloom under crisp white
    glow = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(glow).text((x, y), TEXT, font=f, fill=(255, 255, 255, 90))
    im.alpha_composite(glow.filter(ImageFilter.GaussianBlur(S * 0.012)))
    ImageDraw.Draw(im).text((x, y), TEXT, font=f, fill=(255, 255, 255, 255))
    return im


def main(font, out):
    # full icon (legacy launchers, store 512): rounded dark square
    full = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(full).rounded_rectangle((0, 0, S - 1, S - 1), radius=int(S * 0.2), fill=BG)
    full.alpha_composite(text_layer(font, 0.80))
    rnd = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    ImageDraw.Draw(rnd).ellipse((0, 0, S - 1, S - 1), fill=BG)
    rnd.alpha_composite(text_layer(font, 0.78))
    # adaptive foreground (108dp canvas): keep the text inside the 66dp safe circle
    fg = text_layer(font, 0.58)
    full.resize((512, 512), Image.LANCZOS).save(f"{out}/store_icon_512.png")
    for n, m in {"mdpi": 1, "hdpi": 1.5, "xhdpi": 2, "xxhdpi": 3, "xxxhdpi": 4}.items():
        d = f"{out}/res/mipmap-{n}"; os.makedirs(d, exist_ok=True)
        full.resize((int(48 * m),) * 2, Image.LANCZOS).save(f"{d}/ic_launcher.png")
        rnd.resize((int(48 * m),) * 2, Image.LANCZOS).save(f"{d}/ic_launcher_round.png")
        fg.resize((int(108 * m),) * 2, Image.LANCZOS).save(f"{d}/ic_launcher_foreground.png")
    # preview: store icon, circle-masked adaptive icon, home-screen sizes
    prev = Image.new("RGBA", (1100, 560), (235, 235, 235, 255))
    prev.alpha_composite(full.resize((512, 512), Image.LANCZOS), (20, 24))
    ad = Image.new("RGBA", (S, S), BG); ad.alpha_composite(fg)
    c = int(S * 18 / 108); ad = ad.crop((c, c, S - c, S - c))
    m = Image.new("L", ad.size, 0); ImageDraw.Draw(m).ellipse((0, 0, ad.size[0] - 1, ad.size[1] - 1), fill=255)
    circ = Image.new("RGBA", ad.size, (0, 0, 0, 0)); circ.paste(ad, (0, 0), m)
    prev.alpha_composite(circ.resize((300, 300), Image.LANCZOS), (580, 40))
    prev.alpha_composite(circ.resize((96, 96), Image.LANCZOS), (620, 400))
    prev.alpha_composite(full.resize((96, 96), Image.LANCZOS), (760, 400))
    prev.save(f"{out}/preview.png")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
