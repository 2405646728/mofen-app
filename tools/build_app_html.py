from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
proto = (ROOT / "prototype.html").read_text(encoding="utf-8")
overrides = (ROOT / "android-build/app/app-overrides.css").read_text(encoding="utf-8")
compact = (ROOT / "android-build/app/app-compact.css").read_text(encoding="utf-8")

head_end = proto.index("</head>")
style_end = proto.rindex("</style>", 0, head_end) + len("</style>")
injection = (
    "\n<style id=\"android-app\">\n"
    + overrides.rstrip()
    + "\n</style>\n<style id=\"android-app-compact\">\n"
    + compact.rstrip()
    + "\n</style>"
)
out = proto[:style_end] + injection + proto[style_end:]

dest = ROOT / "android-build/app/assets/app.html"
dest.write_text(out, encoding="utf-8", newline="\n")
print("wrote", dest, len(out), "chars")
