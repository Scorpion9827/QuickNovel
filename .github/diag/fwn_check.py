# Temporary diagnostic: mimics FreewebnovelAPI.load + loadHtml for one novel
# and reports which chapters the app's parser would fail on.
import json, os, sys, time, urllib.parse
import requests
from bs4 import BeautifulSoup

UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
MAIN = "https://freewebnovel.com"
out = sys.argv[1]
os.makedirs(out, exist_ok=True)
s = requests.Session()
s.headers["User-Agent"] = UA

novel = sys.argv[2]
limit = int(sys.argv[3])
r = s.get(novel, timeout=30)
print("novel page", r.status_code, "redirected:", r.url != novel)
doc = BeautifulSoup(r.text, "html.parser")
a = doc.select_one("a.set-case.add")
aid = a.get("data-articleid") if a else None
if not aid:
    m = doc.select_one("meta[name=image]")
    aid = m["content"].rsplit("/", 1)[-1].split("s.jpg")[0] if m else None
acode = r.url.rstrip("/").removesuffix(".html").rsplit("/", 1)[-1]
print("aid found:", bool(aid))
res = s.post(MAIN + "/api/chapterlist.php", data={"aid": aid, "acode": acode, "cid": "1"}, timeout=30)
print("chapterlist", res.status_code)
html = res.json().get("html", "")
opts = BeautifulSoup(html, "html.parser").select("option")
print("chapters in list:", len(opts))
open(os.path.join(out, "chapterlist.json"), "w").write(res.text)

def check(idx, url):
    for attempt in range(3):
        try:
            p = s.get(url, timeout=30)
            d = BeautifulSoup(p.text, "html.parser")
            t = d.select_one("div.txt")
            if t:
                for sel in ["div.txt>.notice-text", ".slot-frame", "div.reader-ad-skip"]:
                    for e in d.select(sel): e.decompose()
            body = t.decode_contents().strip() if t else None
            return p, body
        except Exception as e:
            print(idx, "exception", type(e).__name__)
            time.sleep(3)
    return None, None

bad = []
for idx, o in enumerate(opts[:limit]):
    url = f"{MAIN}/novel/{acode}/{o.get('value','').rsplit('/',1)[-1]}"
    p, body = check(idx, url)
    status = p.status_code if p is not None else "ERR"
    redir = (p is not None and p.url != url)
    ok = bool(body)
    if not ok or idx % 50 == 0:
        print(f"idx={idx} status={status} redirected={redir} txt_div={'yes' if body is not None else 'no'} len={len(body or '')} value_tail={o.get('value','').rsplit('/',1)[-1][:40]!r}")
    if not ok:
        bad.append(idx)
        if len(bad) <= 5 and p is not None:
            open(os.path.join(out, f"bad_{idx}.html"), "w").write(p.text)
    elif idx in (0,):
        open(os.path.join(out, f"good_{idx}.html"), "w").write(p.text)
    time.sleep(1.1)
print("failing indices:", bad)
