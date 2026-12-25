#!/usr/bin/env python3
"""
KizaKu Auto-Extension Bot (Keiyoushi-bot style)
Discovers, LIVE-probes, classifies, and generates real `.zaku` providers from:
  1. https://everythingmoe.com/ (Anime, Donghua, Manga, Manhwa, Novels, Drama/Series, Movies)
  2. https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.json (SFW EN/ALL Manga & Manhwa)

Strictly skips NSFW, Cloudflare challenges, dead/parked domains, and paywall-only stores.
Preserves the 5 flagship hand-crafted providers (mangafire, animepahe, blakitecine, royalroad, bilibili).
"""
import concurrent.futures
import html as htmllib
import json
import os
import re
import ssl
import urllib.parse
import urllib.request

UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
SSL_CTX = ssl.create_default_context()
SSL_CTX.check_hostname = False
SSL_CTX.verify_mode = ssl.CERT_NONE

FLAGSHIP_IDS = {"mangafire", "animepahe", "blakitecine", "royalroad", "bilibili", "freewebnovel", "novelbin", "animexin", "donghuastream", "mangakatana", "youtubeanime", "animekai", "hianime", "reanime", "webnovel", "movielinkbd", "animedekho", "animeheaven", "anipm", "vegasmovies"}
FLAGSHIP_HOSTS = {
    "mangafire.to", "animepahe.ch", "blakiteanime.buzz", "www.blakiteanime.buzz",
    "royalroad.com", "www.royalroad.com", "bilibili.tv", "www.bilibili.tv",
    "freewebnovel.com", "www.freewebnovel.com", "novelbin.com", "www.novelbin.com",
    "animexin.dev", "www.animexin.dev", "donghuastream.org", "www.donghuastream.org",
    "mangakatana.com", "www.mangakatana.com", "youtube.com", "www.youtube.com",
    "animekai.be", "www.animekai.be", "hianimes.se", "www.hianimes.se",
    "reanime.cz", "www.reanime.cz", "m.webnovel.com", "webnovel.com", "www.webnovel.com",
    "qu8qwu.movielinkbd.cx", "movielinkbd.cx", "animedekho.tv", "www.animedekho.tv",
    "animeheaven.me", "www.animeheaven.me", "anipm.pk", "www.anipm.pk",
    "vegasmovies.top", "www.vegasmovies.top",
}

BLOCK_HOSTS = {
    "youtube.com", "youtu.be", "crunchyroll.com", "netflix.com", "disneyplus.com", "hulu.com",
    "max.com", "amazon.com", "primevideo.com", "bookwalker.jp", "global.bookwalker.jp", "kobo.com",
    "rakuten.com", "viz.com", "mangaplus.shueisha.co.jp", "shonenjump.com", "tapas.io", "webtoons.com",
    "comikey.com", "kodansha.us", "yenpress.com", "j-novel.club", "webnovel.com", "wattpad.com",
    "discord.gg", "discord.com", "reddit.com", "twitter.com", "x.com", "facebook.com", "github.com",
    "google.com", "play.google.com", "apps.apple.com", "anilist.co", "myanimelist.net", "t.me",
    "patreon.com", "ko-fi.com", "steam.com", "store.steampowered.com", "bilibili.com", "iq.com", "wetv.vip",
    "viki.com", "tubitv.com", "pluto.tv", "plex.tv", "archive.org", "wikipedia.org",
    "toon18x.com", "toomics.com", "bookwalker.com", "global.manga-up.com", "mangaplaza.com",
    "dcuniverseinfinite.com", "characterdesignreferences.com", "digimon.net", "holoearth.com",
}

NSFW_WORDS = {"hentai", "porn", "xxx", "nsfw", "nhentai", "e-hentai", "hitomi", "erotic", "yaoi", "bara", "r18", "18+", "18x", "adult", "sex", "smut", "doujin", "hanime", "rule34", "fakku", "luscious", "gelbooru", "danbooru", "pururin", "tsumino", "multporn", "imhentai", "hentaifox", "3hentai", "hentai2read"}

MAX_TOTAL_BOT = 140
TARGET_PER_CATEGORY = {"Manga": 80, "Anime": 30, "Novel": 20, "Movie": 15, "Series": 15}


def fetch_url(url, timeout=8, max_bytes=300_000):
    req = urllib.request.Request(url, headers={
        "User-Agent": UA,
        "Accept": "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
        "Accept-Language": "en-US,en;q=0.9",
    })
    with urllib.request.urlopen(req, timeout=timeout, context=SSL_CTX) as resp:
        raw = resp.read(max_bytes)
        return resp.status, resp.geturl(), raw.decode("utf-8", "replace")


def slug_id(name, host):
    base = re.sub(r"[^a-z0-9]+", "", name.lower())
    if len(base) < 3:
        base = re.sub(r"[^a-z0-9]+", "", host.split(".")[0].lower())
    return f"em_{base[:24]}" if base else f"em_{abs(hash(host)) % 999999}"


def clean_host(url):
    try:
        h = urllib.parse.urlparse(url).netloc.lower()
        return h[4:] if h.startswith("www.") else h
    except Exception:
        return ""


def is_nsfw_or_blocked(name, url):
    low = f"{name} {url}".lower()
    h = clean_host(url)
    if not h or "." not in h:
        return True
    if h in BLOCK_HOSTS or h in FLAGSHIP_HOSTS:
        return True
    if any(h.endswith("." + b) for b in BLOCK_HOSTS):
        return True
    for w in NSFW_WORDS:
        if re.search(rf"(^|[^a-z0-9]){re.escape(w)}([^a-z0-9]|$)", low) or (len(w) >= 5 and w in low):
            return True
    return False


def harvest_everythingmoe():
    print("[bot] Fetching everythingmoe.com...")
    _, _, html = fetch_url("https://everythingmoe.com/", timeout=15)
    sections = [
        ("sec-anime", "Anime"),
        ("sec-donghua", "Anime"),
        ("sec-manga", "Manga"),
        ("sec-manhwa", "Manga"),
        ("sec-novel", "Novel"),
        ("sec-drama", "Series"),
        ("sec-western", "Movie"),
    ]
    positions = []
    for sid, cat in sections:
        m = re.search(rf'id="{sid}"', html)
        if m:
            positions.append((m.start(), sid, cat))
    positions.sort()

    candidates = []
    for i, (start, sid, cat) in enumerate(positions):
        chunk = html[start:]
        nxt = re.search(r'<div[^>]*id="sec-', chunk[25:])
        if nxt:
            chunk = chunk[:25 + nxt.start()]
        for m in re.finditer(r'data-link="(https?://[^"]+)"[^>]*>.*?<img[^>]*src="([^"]+)"[^>]*>\s*([^<]+?)</a>', chunk, re.S):
            url = m.group(1).strip()
            icon = m.group(2).strip()
            name = htmllib.unescape(m.group(3)).strip()
            if not name or is_nsfw_or_blocked(name, url):
                continue
            parsed = urllib.parse.urlparse(url)
            base = f"{parsed.scheme}://{parsed.netloc}"
            if icon.startswith("/"):
                icon = "https://everythingmoe.com" + icon
            candidates.append({
                "source": "everythingmoe",
                "name": name,
                "baseUrl": base,
                "language": "en",
                "category": cat,
                "iconUrl": icon if icon.startswith("http") else "",
                "priority": 1,
            })
    print(f"[bot] EverythingMoe SFW candidates: {len(candidates)}")
    return candidates


def harvest_keiyoushi():
    print("[bot] Fetching keiyoushi/extensions repo/index.json...")
    _, _, raw = fetch_url("https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.json", timeout=25, max_bytes=12_000_000)
    data = json.loads(raw)
    exts = data.get("extensionList", {}).get("extensions", [])
    candidates = []
    for e in exts:
        if e.get("contentWarning") == "CONTENT_WARNING_NSFW":
            continue
        icon = (e.get("resources") or {}).get("iconUrl") or ""
        sources = e.get("sources") or []
        chosen = None
        for s in sources:
            lang = (s.get("language") or "").lower()
            hurl = (s.get("homeUrl") or "").strip().rstrip("/")
            if lang in ("en", "all") and hurl.startswith("http"):
                chosen = s
                break
        if not chosen:
            continue
        name = (chosen.get("name") or e.get("name") or "").strip()
        hurl = chosen["homeUrl"].strip().rstrip("/")
        if not name or is_nsfw_or_blocked(name, hurl):
            continue
        parsed = urllib.parse.urlparse(hurl)
        base = f"{parsed.scheme}://{parsed.netloc}"
        candidates.append({
            "source": "keiyoushi",
            "name": name,
            "baseUrl": base,
            "language": chosen.get("language") or "en",
            "category": "Manga",
            "iconUrl": icon if icon.startswith("http") else "",
            "priority": 2,
        })
    print(f"[bot] Keiyoushi SFW EN/ALL candidates: {len(candidates)}")
    return candidates


def probe_candidate(c):
    url = c["baseUrl"]
    try:
        st, final_url, body = fetch_url(url, timeout=7)
    except Exception:
        return None
    if st >= 400 or len(body) < 1800:
        return None
    low = body.lower()
    # Reject Cloudflare / DDoS / bot challenges & parked domains
    challenge_markers = (
        "just a moment...", "cf-browser-verification", "challenges.cloudflare.com",
        "checking your browser", "/edge/challenge", "attention required! | cloudflare",
        "ddos-guard", "sucuri website firewall", "domain for sale", "buy this domain",
        "parked free", "sedoparking",
    )
    if any(m in low for m in challenge_markers):
        return None
    if any(w in low[:4000] for w in ("hentai", "18+ only", "adult content warning")):
        return None

    # Ensure it actually has real SSR images & anchors
    img_count = len(re.findall(r"<img\b", low))
    link_count = len(re.findall(r"<a\b[^>]+href=", low))
    if img_count < 4 or link_count < 10:
        return None

    # Update baseUrl if redirected cleanly to same-brand mirror
    p = urllib.parse.urlparse(final_url)
    clean_base = f"{p.scheme}://{p.netloc}".rstrip("/")
    if clean_host(clean_base) in BLOCK_HOSTS:
        return None

    cat = c["category"]
    # STRICT QUALITY RULE:
    # NEVER publish unverified GENERIC Anime/Movie/Series/Novel stubs that return
    # empty catalogs, 404 details, Episodes (0), or fake promo/ad videos!
    # Anime, Movie, Series & Novel sites are strictly hand-crafted & E2E-verified.
    # The bot auto-discovers & verifies real MADARA/THEMESIA Manga & Manhwa sites only.
    if cat != "Manga":
        return None
    if "wp-manga" in low or "madara" in low or "page-item-detail" in low:
        flavor = "MADARA"
    elif "themesia" in low or "class=\"bsx\"" in low or "class=\"utao\"" in low or "mangareader" in low:
        flavor = "THEMESIA"
    else:
        return None

    # Prefer site's own favicon if source didn't provide one
    icon = c.get("iconUrl") or ""
    if not icon:
        m_ic = re.search(r'<link[^>]+rel=["\'](?:apple-touch-icon|shortcut icon|icon)["\'][^>]+href=["\']([^"\']+)["\']', body, re.I)
        if m_ic:
            raw_ic = m_ic.group(1).strip()
            if raw_ic.startswith("http"):
                icon = raw_ic
            elif raw_ic.startswith("//"):
                icon = "https:" + raw_ic
            elif raw_ic.startswith("/"):
                icon = clean_base + raw_ic
        else:
            icon = f"{clean_base}/favicon.ico"

    return {
        **c,
        "baseUrl": clean_base,
        "flavor": flavor,
        "iconUrl": icon,
        "imgCount": img_count,
    }


def kt_str(s):
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"').replace("$", "\\$") + '"'


def main():
    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    plugins_path = os.path.join(repo_root, "plugins.json")
    gen_dir = os.path.join(repo_root, "providers", "generated")
    os.makedirs(gen_dir, exist_ok=True)

    with open(plugins_path, "r", encoding="utf-8") as f:
        existing_data = json.load(f)
    existing_by_id = {p["id"]: p for p in existing_data.get("plugins", [])}

    # Keep flagship hand-crafted providers verbatim
    flagship_plugins = [p for p in existing_data.get("plugins", []) if p["id"] in FLAGSHIP_IDS]

    # Harvest & deduplicate candidates
    raw_cands = harvest_everythingmoe() + harvest_keiyoushi()
    by_host = {}
    for c in raw_cands:
        h = clean_host(c["baseUrl"])
        if not h or h in by_host and by_host[h]["priority"] <= c["priority"]:
            continue
        by_host[h] = c

    # Probe up to 340 best candidates concurrently (keeps bot fast ~35s)
    ordered = sorted(by_host.values(), key=lambda x: (x["priority"], x["category"] != "Anime", x["category"] != "Movie", x["category"] != "Novel", x["name"].lower()))
    print(f"[bot] Live-probing {min(len(ordered), 340)} unique SFW candidates...")
    verified = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=28) as ex:
        for res in ex.map(probe_candidate, ordered[:340]):
            if res is not None:
                verified.append(res)

    print(f"[bot] Live-verified working sites: {len(verified)}")

    # Balance across categories up to MAX_TOTAL_BOT
    selected = []
    counts = {k: 0 for k in TARGET_PER_CATEGORY}
    used_ids = set(FLAGSHIP_IDS)
    # Sort EverythingMoe curated + flavor-matched sites first!
    verified.sort(key=lambda x: (x["priority"], x["flavor"] == "GENERIC", -x["imgCount"]))
    for v in verified:
        if len(selected) >= MAX_TOTAL_BOT:
            break
        cat = v["category"]
        if counts.get(cat, 0) >= TARGET_PER_CATEGORY.get(cat, 40):
            continue
        pid = slug_id(v["name"], clean_host(v["baseUrl"]))
        orig = pid
        idx = 2
        while pid in used_ids:
            pid = f"{orig}{idx}"
            idx += 1
        used_ids.add(pid)
        v["id"] = pid
        selected.append(v)
        counts[cat] = counts.get(cat, 0) + 1

    print(f"[bot] Selected {len(selected)} bot providers: {counts}")

    # Generate Kotlin subclasses in ONE file (compiles in ~4s!)
    kt_lines = [
        "// SPDX-License-Identifier: GPL-3.0-or-later",
        "// AUTO-GENERATED by scripts/zaku_bot.py — DO NOT EDIT MANUALLY.",
        "package com.kizaku.extensions.bot",
        "",
        "import com.kizaku.extensions.engine.GenericMangaZakuEngine",
        "import com.kizaku.extensions.engine.GenericNovelZakuEngine",
        "import com.kizaku.extensions.engine.GenericVideoZakuEngine",
        "import com.kizaku.sdk.ZakuMediaType",
        "",
    ]

    bot_plugins = []
    manifest_map = []
    for v in selected:
        pid = v["id"]
        cls_name = "Bot_" + re.sub(r"[^a-zA-Z0-9]", "", pid.title())
        fqcn = f"com.kizaku.extensions.bot.{cls_name}"
        cat = v["category"]
        flavor = v["flavor"]
        icon = v["iconUrl"]
        src_tag = "EverythingMoe" if v["source"] == "everythingmoe" else "Keiyoushi"
        desc = f"{v['name']} ({src_tag} • {flavor}) live {cat} provider — auto-verified by KizaKu Bot"

        if cat == "Manga":
            cats = ["Manga"]
            kt_lines.append(
                f"class {cls_name} : GenericMangaZakuEngine("
                f"{kt_str(pid)}, {kt_str(v['name'])}, {kt_str(v['baseUrl'])}, {kt_str(v['language'])}, "
                f"{kt_str(icon)}, {kt_str(flavor)})"
            )
        elif cat == "Novel":
            cats = ["Novel"]
            kt_lines.append(
                f"class {cls_name} : GenericNovelZakuEngine("
                f"{kt_str(pid)}, {kt_str(v['name'])}, {kt_str(v['baseUrl'])}, {kt_str(v['language'])}, "
                f"{kt_str(icon)})"
            )
        else:
            if cat == "Anime":
                cats = ["Anime", "Series", "Movie"]
                mtypes = "setOf(ZakuMediaType.ANIME, ZakuMediaType.SERIES, ZakuMediaType.MOVIE)"
            elif cat == "Movie":
                cats = ["Movie", "Series"]
                mtypes = "setOf(ZakuMediaType.MOVIE, ZakuMediaType.SERIES)"
            else:
                cats = ["Series", "Movie"]
                mtypes = "setOf(ZakuMediaType.SERIES, ZakuMediaType.MOVIE)"
            kt_lines.append(
                f"class {cls_name} : GenericVideoZakuEngine("
                f"{kt_str(pid)}, {kt_str(v['name'])}, {kt_str(v['baseUrl'])}, {kt_str(v['language'])}, "
                f"{kt_str(icon)}, {mtypes}, {kt_str(flavor)})"
            )

        prev = existing_by_id.get(pid)
        vc = prev["versionCode"] if prev else 1
        ver = prev["version"] if prev else "1.0.0"
        if prev and (prev.get("baseUrl") != v["baseUrl"] or prev.get("name") != v["name"]):
            vc += 1
            ver = f"1.0.{vc - 1}"

        rec = {
            "id": pid,
            "internalName": cls_name,
            "name": v["name"],
            "description": desc,
            "version": ver,
            "versionCode": vc,
            "apiVersion": 1,
            "baseUrl": v["baseUrl"],
            "language": v["language"],
            "categories": cats,
            "entryClass": fqcn,
            "packageUrl": f"dist/{pid}.zaku",
            "sha256": prev["sha256"] if prev else "PENDING",
            "fileSize": prev["fileSize"] if prev else 0,
            "developerId": "mdzisan01898-art",
            "iconMedia": {
                "imageUrl": icon,
                "preferredShape": "squircle",
            },
        }
        bot_plugins.append(rec)
        manifest_map.append({"id": pid, "class": cls_name, "fqcn": fqcn, "category": cat, "flavor": flavor, "source": v["source"], "baseUrl": v["baseUrl"]})

    with open(os.path.join(gen_dir, "GeneratedBotProviders.kt"), "w", encoding="utf-8") as f:
        f.write("\n".join(kt_lines) + "\n")

    all_plugins = flagship_plugins + bot_plugins
    with open(plugins_path, "w", encoding="utf-8") as f:
        json.dump({"plugins": all_plugins}, f, indent=2)
        f.write("\n")

    with open(os.path.join(repo_root, "bot-catalog.json"), "w", encoding="utf-8") as f:
        json.dump({
            "totalProviders": len(all_plugins),
            "flagshipCount": len(flagship_plugins),
            "botCount": len(bot_plugins),
            "categories": counts,
            "liveVerifiedPool": len(verified),
            "providers": manifest_map,
        }, f, indent=2)
        f.write("\n")

    print(f"[bot] DONE! Total plugins={len(all_plugins)} (flagship={len(flagship_plugins)}, bot={len(bot_plugins)})")


if __name__ == "__main__":
    main()
