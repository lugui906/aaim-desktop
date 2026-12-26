import sys
try:
    sys.stdout.reconfigure(encoding="utf-8")
except Exception:
    pass

path = sys.argv[1]
try:
    from rapidocr import RapidOCR
    engine = RapidOCR()
    res = engine(path)
    boxes = getattr(res, "boxes", None)
    txts = getattr(res, "txts", None)
    if boxes is None:
        data, _ = res
        boxes = [x[0] for x in data]
        txts = [x[1] for x in data]
except Exception as e:
    print("AAIM_OCR_ERROR: %s" % e)
    sys.exit(0)

rows = []
idx = 0
for box, txt in zip(boxes, txts):
    if not txt:
        continue
    try:
        xs = [p[0] for p in box]
        ys = [p[1] for p in box]
    except Exception:
        continue
    x = int(min(xs)); y = int(min(ys))
    w = int(max(xs) - x); h = int(max(ys) - y)
    idx += 1
    text = str(txt).replace("\t", " ").replace("\n", " ")
    rows.append("%d\ttext\t%s\t%d\t%d\t%d\t%d" % (idx, text, x, y, w, h))

print("AAIM_ELEM_BEGIN")
for r in rows:
    print(r)
