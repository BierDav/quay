#!/usr/bin/env python3
"""Makes short films with invented pictures and sound, to see on a TV which formats it plays. Needs numpy, pillow and ffmpeg.

  make.py <new folder>        sources: *.mp4, which package.go.in then puts into the form that Quay's server makes. make.sh does both.
                              A clip that is there already stays.

surround   HEVC 8 bit with E-AC-3 5.1 or AC-3 5.1: one speaker after the other says its name
hdr10      HEVC Main 10 with HDR10's metadata, 1080p and 4K: fields that say their colour, brighter and brighter white, a ramp of grey
try        three short ones with a large number, for which of them can be seen at all: 1 is HDR10, 2 the same without HDR but in 10 bits too,
           3 is HDR10 and the playlist says so. In all of them sound and picture share their files (package.go.in)
mixed      the same minute as HEVC 1080p and as H.264 720p. Each says which one it is
"""
import subprocess
import sys
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

RATE, FPS = 48_000, 24
SPEAKERS = [  # channel in FL FR FC LFE SL SR, what it says, where it is on the picture
    (0, "Vorne links", (0.17, 0.42)), (2, "Mitte", (0.5, 0.42)), (1, "Vorne rechts", (0.83, 0.42)),
    (5, "Hinten rechts", (0.83, 0.8)), (4, "Hinten links", (0.17, 0.8)), (3, "Tiefer Ton", (0.5, 0.8))]
SECONDS_EACH = 4


def ffmpeg(*args, feed=None):
    process = subprocess.Popen(["ffmpeg", "-hide_banner", "-loglevel", "error", "-y", *map(str, args)], stdin=subprocess.PIPE)
    for piece in feed or ():
        process.stdin.write(piece)
    process.stdin.close()
    if process.wait():
        sys.exit("ffmpeg failed")


def font(size):
    return ImageFont.truetype("/System/Library/Fonts/Helvetica.ttc", size)


def centred(draw, at, text, size, fill):
    draw.text(at, text, font=font(size), fill=fill, anchor="mm")


# Sound

def spoken(text, folder):
    file = folder / "said.aiff"
    subprocess.run(["say", "-v", "Anna", "-o", file, text], check=True)
    raw = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", file, "-ac", "1", "-ar", str(RATE), "-f", "s16le", "-"], check=True, stdout=subprocess.PIPE).stdout
    file.unlink()
    return np.frombuffer(raw, "<i2").astype(float) / 32768


def tone(frequency, seconds, loud=0.3):
    t = np.arange(int(seconds * RATE)) / RATE
    fade = np.clip(np.minimum(t, seconds - t) * 50, 0, 1)
    return np.sin(2 * np.pi * frequency * t) * fade * loud


def surround_sound(name, folder):
    """The name from the front, then each speaker alone."""
    sound = np.zeros(((len(SPEAKERS) + 1) * SECONDS_EACH * RATE, 6))
    said = spoken(name, folder)[:SECONDS_EACH * RATE]
    sound[RATE // 2:RATE // 2 + len(said), 2] = said[:len(sound) - RATE // 2]
    for number, (channel, text, _) in enumerate(SPEAKERS, 1):
        said = tone(55, 3, 0.8) if channel == 3 else spoken(f"{text}. {text}.", folder)
        start = number * SECONDS_EACH * RATE
        sound[start:start + min(len(said), SECONDS_EACH * RATE), channel] = said[:SECONDS_EACH * RATE]
    return sound


def beeps(seconds):
    sound = np.zeros((seconds * RATE, 2))
    for second in range(seconds):
        beep = tone(880 if second % 10 else 1320, 0.08)
        sound[second * RATE:second * RATE + len(beep)] += beep[:, None]
    return sound


def pcm(sound, file):
    file.write_bytes((np.clip(sound, -1, 1) * 32767).astype("<i2").tobytes())
    layout = "5.1(side)" if sound.shape[1] == 6 else "stereo"
    return ["-f", "s16le", "-ar", RATE, "-ch_layout", layout, "-i", file]


# Pictures

def moving(picture, frame, frames, height=0.02):
    """A bar that goes along the bottom: whether it moves smoothly shows at once."""
    h, w = picture.shape[:2]
    out = picture.copy()
    width = w // 40
    left = int((w - width) * frame / frames)
    out[h - int(h * height):, left:left + width] = np.iinfo(picture.dtype).max
    return out


def surround_pictures(name):
    for lit in range(len(SPEAKERS) + 1):
        image = Image.new("RGB", (1920, 1080), (12, 20, 40))
        draw = ImageDraw.Draw(image)
        centred(draw, (960, 130), name, 90, "white")
        for number, (_, text, (x, y)) in enumerate(SPEAKERS, 1):
            on = number == lit
            box = (x * 1920 - 270, y * 1080 - 120, x * 1920 + 270, y * 1080 + 120)
            draw.rounded_rectangle(box, 30, fill=(255, 190, 40) if on else (40, 55, 90))
            centred(draw, (x * 1920, y * 1080), text, 64, "black" if on else (130, 145, 180))
        yield np.asarray(image)


def mixed_pictures(name, colour, size, seconds):
    noise = np.random.default_rng(1)
    for second in range(seconds):
        image = Image.new("RGB", size, colour)
        draw = ImageDraw.Draw(image)
        centred(draw, (size[0] // 2, size[1] // 3), name, size[1] // 6, "white")
        centred(draw, (size[0] // 2, size[1] * 2 // 3), f"{second + 1}", size[1] // 4, "white")
        base = np.asarray(image).astype(np.int16)
        for _ in range(FPS):
            # Something that takes data, as the grain of a film does.
            yield np.clip(base + noise.integers(-7, 8, base.shape[:2], np.int16)[..., None], 0, 255).astype(np.uint8)


def pq(nits):
    """SMPTE ST 2084."""
    y = np.clip(nits / 10_000, 0, 1) ** 0.1593017578125
    return ((0.8359375 + 18.8515625 * y) / (1 + 18.6875 * y)) ** 78.84375


# BT.2020 from the colours of P3, which HDR films use and a good TV can show in full.
P3_TO_2020 = np.array([[0.753833, 0.198597, 0.047570], [0.045744, 0.941777, 0.012479], [-0.001210, 0.017602, 0.983609]])


def hdr_picture(width, height):
    """R'G'B' in 0..1 as HDR10 has it."""
    light = np.zeros((height, width, 3))
    label = Image.new("L", (width, height), 0)
    draw = ImageDraw.Draw(label)
    size = height // 16

    def fields(top, bottom, entries):
        for number, (text, rgb) in enumerate(entries):
            left, right = width * number // len(entries), width * (number + 1) // len(entries)
            light[int(height * top):int(height * bottom), left:right] = rgb
            centred(draw, ((left + right) // 2, int(height * (top + bottom) / 2)), text, size, 255)

    fields(0.12, 0.42, [("ROT", (200, 0, 0)), ("GRÜN", (0, 200, 0)), ("BLAU", (0, 0, 200)), ("GELB", (200, 200, 0)), ("TÜRKIS", (0, 200, 200)), ("LILA", (200, 0, 200))])
    fields(0.45, 0.65, [(f"WEISS {n}", (n, n, n)) for n in (50, 100, 200, 400, 1000)])
    light = np.clip(light @ P3_TO_2020.T, 0, None)
    coded = pq(light)
    # From black to 200 nits, in steps that only 10 bits make small enough.
    ramp = slice(int(height * 0.68), int(height * 0.88))
    coded[ramp] = (np.linspace(0, pq(np.array(200.0)), width))[None, :, None]
    # One pixel wide lines: grey from afar, and lines up close if every pixel of the panel gets its own.
    lines = slice(int(height * 0.9), int(height * 0.96))
    coded[lines, ::2] = pq(np.array(100.0))
    coded[lines, 1::2] = 0
    centred(draw, (width // 2, int(height * 0.06)), f"HDR10 · 10 Bit · {width} × {height}", size, 128)
    text = np.asarray(label)[..., None] / 255
    dark = np.where(np.arange(height)[:, None, None] < height * 0.1, pq(np.array(150.0)), 0)
    return coded * (1 - text) + dark * text


def yuv420p10(rgb, red=0.2627, blue=0.0593):
    """Limited range; BT.2020 non-constant luminance, unless told otherwise."""
    y = rgb @ [red, 1 - red - blue, blue]
    small = lambda c: (c[::2, ::2] + c[1::2, ::2] + c[::2, 1::2] + c[1::2, 1::2]) / 4
    u, v = small((rgb[..., 2] - y) / (2 - 2 * blue)), small((rgb[..., 0] - y) / (2 - 2 * red))
    return [np.clip(np.round(p), 0, 1023).astype("<u2") for p in (64 + 876 * y, 512 + 896 * u, 512 + 896 * v)]


def numbered_frames(number, hdr, seconds):
    """A large number, white on blue, and a bar that moves."""
    width, height = 1920, 1080
    label = Image.new("L", (width, height), 0)
    centred(ImageDraw.Draw(label), (width // 2, height // 2), number, height * 3 // 4, 255)
    text = np.asarray(label)[..., None] / 255
    white, blue = (pq(np.array(200.0)), pq(np.array([2.0, 8.0, 40.0]))) if hdr else (0.9, np.array([0.1, 0.25, 0.6]))
    y, u, v = yuv420p10(white * text + blue * (1 - text), *(() if hdr else (0.2126, 0.0722)))
    for frame in range(seconds * FPS):
        bar = y.copy()
        left = int((width - width // 40) * frame / (seconds * FPS))
        bar[height - height // 25:, left:left + width // 40] = 720
        yield bar.tobytes() + u.tobytes() + v.tobytes()


def hdr_frames(width, height, seconds):
    y, u, v = yuv420p10(hdr_picture(width, height))
    colours = u.tobytes() + v.tobytes()
    for frame in range(seconds * FPS):
        bar = y.copy()
        left = int((width - width // 40) * frame / (seconds * FPS))
        bar[height - height // 50:, left:left + width // 40] = 720
        yield bar.tobytes()
        yield colours


KEYS = ["-force_key_frames", "expr:gte(t,n_forced*2)"]
# The mastering screen: P3, 1000 nits at the most.
LIGHT = ":hdr10=1:colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc:range=limited:max-cll=1000,120" \
        ":master-display=G(13250,34500)B(7500,3000)R(34000,16000)WP(15635,16450)L(10000000,50)"
HDR = ["-colorspace", "bt2020nc", "-color_primaries", "bt2020", "-color_trc", "smpte2084", "-color_range", "tv"]
SDR = ["-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv"]


def raw(size, form):
    return ["-f", "rawvideo", "-pix_fmt", form, "-s", f"{size[0]}x{size[1]}", "-r", FPS, "-i", "-"]


def hevc(extra="", *, crf=20, form="yuv420p"):
    return ["-c:v", "libx265", "-preset", "fast", "-crf", crf, "-pix_fmt", form, "-tag:v", "hvc1", "-forced-idr", "1", *KEYS,
            "-x265-params", "open-gop=0:log-level=error" + extra]


def make(folder):
    folder.mkdir(parents=True, exist_ok=True)
    want = lambda name: not (folder / f"{name}.mp4").exists()
    for name, codec in (("eac3", "E-AC-3"), ("ac3", "AC-3")):
        if not want(name):
            continue
        title = {"eac3": "Dolby Digital Plus 5.1", "ac3": "Dolby Digital 5.1"}[name]
        sound = surround_sound(title.replace("5.1", "fünf punkt eins"), folder)
        pictures = [p for p in surround_pictures(f"{title} · {codec}")]
        frames = SECONDS_EACH * FPS * len(pictures)
        feed = (moving(pictures[f // (SECONDS_EACH * FPS)], f, frames).tobytes() for f in range(frames))
        ffmpeg(*raw((1920, 1080), "rgb24"), *pcm(sound, folder / "sound.raw"), "-map", "0:v", "-map", "1:a", "-vf", "scale=out_color_matrix=bt709:out_range=tv",
               *hevc(), *SDR, "-c:a", name, "-b:a", "640k", folder / f"{name}.mp4", feed=feed)
    for name, size in (("hdr10-1080", (1920, 1080)), ("hdr10-2160", (3840, 2160))):
        if not want(name):
            continue
        seconds = 26
        ffmpeg(*raw(size, "yuv420p10le"), *pcm(beeps(seconds), folder / "sound.raw"), "-map", "0:v", "-map", "1:a", *hevc(LIGHT, crf=16, form="yuv420p10le"),
               *HDR, "-c:a", "aac", "-b:a", "160k", folder / f"{name}.mp4", feed=hdr_frames(*size, seconds))
    for name, hdr in (("try-1-hdr", True), ("try-2-sdr", False), ("try-3-hdr-listed", True)):
        if not want(name):
            continue
        seconds = 30
        ffmpeg(*raw((1920, 1080), "yuv420p10le"), *pcm(beeps(seconds), folder / "sound.raw"), "-map", "0:v", "-map", "1:a",
               *hevc(LIGHT if hdr else "", crf=16, form="yuv420p10le"), *(HDR if hdr else SDR),
               "-c:a", "aac", "-b:a", "160k", folder / f"{name}.mp4", feed=numbered_frames(name[4], hdr, seconds))
    # The second is only there for its small rendition, which package.go.in puts beside the first one's large one.
    for name, text, colour in (("mixed", "HEVC 1080p", (20, 60, 150)), ("mixed-small", "H.264 720p", (170, 80, 10))):
        if not want(name):
            continue
        seconds = 60
        ffmpeg(*raw((1920, 1080), "rgb24"), *pcm(beeps(seconds), folder / "sound.raw"), "-map", "0:v", "-map", "1:a", "-vf", "scale=out_color_matrix=bt709:out_range=tv",
               *hevc(":vbv-maxrate=5500:vbv-bufsize=5500", crf=18), *SDR, "-c:a", "aac", "-b:a", "160k", folder / f"{name}.mp4",
               feed=(p.tobytes() for p in mixed_pictures(text, colour, (1920, 1080), seconds)))
    (folder / "sound.raw").unlink(missing_ok=True)


if __name__ == "__main__":
    make(Path(sys.argv[1]))
