# The page of teluma.thoxy.xyz

`text.json` holds the words (French and English), `page.html` the page, `static/` the rest. To look at it:

```bash
python3 -I site/build.py && python3 -m http.server -d site/dist 8000
```

Put online by itself: a push to `main` that changes `site/` runs `.forgejo/workflows/site.yml`, which builds the page and
leaves it in the branch `pages`. The server fetches that branch every five minutes (`teluma-site.timer`) and serves it with
`nginx.conf`: the workflow needs no access to the server.

The links of the APKs follow the latest release by themselves: the server reads it every five minutes (`/latest.json`).

Fonts: Sofia Sans and Sofia Sans Extra Condensed (`static/font/OFL.txt`). Icons: Lucide (`icons/LICENSE`). The pictures are
screenshots of Teluma on the made-up provider `tools/demo_provider.py`: invented channels, films and clubs over free photos
(Unsplash, StockSnap). The QR code on the TV was replaced by one that leads to the page.
