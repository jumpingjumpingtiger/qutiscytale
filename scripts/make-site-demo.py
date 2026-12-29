"""Render an illustrative LAN message walkthrough. Requires FFmpeg with drawtext."""
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parent.parent / "site"
font = "/System/Library/Fonts/Supplemental/Arial.ttf"
if not Path(font).exists():
    font = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"

filters = []
def box(x, y, w, h, color):
    filters.append(f"drawbox=x={x}:y={y}:w={w}:h={h}:color={color}:t=fill")
def label(text, x, y, size, color, enable=None):
    f = f"drawtext=fontfile='{font}':text='{text}':x={x}:y={y}:fontsize={size}:fontcolor={color}"
    if enable: f += f":enable='{enable}'"
    filters.append(f)

box(0, 0, 960, 8, "0x76e1d1")
box(50, 420, 860, 1, "0x3b5870")
label("Qutiscytale", 55, 35, 27, "0xe9f3ff")
label("LAN MESSAGE / ILLUSTRATION", 55, 78, 15, "0x76e1d1")
for x, name in [(140, "Device A"), (690, "Device B")]:
    box(x, 160, 130, 220, "0x4b7088")
    box(x+4, 164, 122, 212, "0x1c334b")
    box(x+45, 172, 40, 5, "0x7195a9")
    box(x+14, 218, 102, 37, "0x315777")
    box(x+14, 263, 78, 24, "0x407b88")
    label(name, x+17, 390, 17, "0xc6d8e9")
for x in range(300, 665, 22):
    box(x, 270, 10, 2, "0x4b7088")
stages = [
    ("01  Discover", "Nearby devices announce their presence."),
    ("02  Connect", "Peers establish a reachable session."),
    ("03  Encrypt", "Content is sealed for its recipient."),
    ("04  Deliver", "The receiver processes the message.")
]
for i, (title, caption) in enumerate(stages):
    enabled = f"gte(t,{i*3})*lt(t,{(i+1)*3})"
    label(title, 55, 440, 27, "0x76e1d1", enabled)
    label(caption, 55, 483, 19, "0xe9f3ff", enabled)
graph = "[0:v]" + ",".join(filters) + "[base];[base][1:v]overlay=x='300+mod(t,3)*120':y=263:shortest=1[out]"
subprocess.run([
    "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
    "-f", "lavfi", "-i", "color=c=0x101c32:s=960x540:r=24:d=12",
    "-f", "lavfi", "-i", "color=c=0x76e1d1:s=16x16:r=24:d=12",
    "-filter_complex_threads", "1", "-filter_complex", graph,
    "-map", "[out]", "-t", "12", "-c:v", "libx264", "-pix_fmt", "yuv420p",
    "-crf", "23", "-movflags", "+faststart", str(root / "lan-walkthrough.mp4")
], check=True)
