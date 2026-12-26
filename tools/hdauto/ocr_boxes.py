import json
import sys
from rapidocr import RapidOCR

img = sys.argv[1]
r = RapidOCR()(img)
txts = list(r.txts or [])
boxes = r.boxes
out = []
for i, t in enumerate(txts):
    b = None
    try:
        b = boxes[i].tolist()
    except Exception:
        try:
            b = list(boxes[i])
        except Exception:
            b = None
    out.append({"t": t, "box": b})
print("JSON=" + json.dumps(out, ensure_ascii=False))
