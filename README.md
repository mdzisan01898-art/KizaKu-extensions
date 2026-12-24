# KizaKu Extension Repository

Official `.zaku` extension repository for [KizaKu](https://github.com/mdzisan01898-art/KizaKu).

## Add in KizaKu

Open **Settings → Extensions & Sources → Kizaku (.zaku)** and tap **Official Repo**, or paste:

```
https://raw.githubusercontent.com/mdzisan01898-art/KizaKu-extensions/main/repo.json
```

## Included Extensions

| Extension | Category | Site |
|---|---|---|
| **MangaFire** | Manga | https://mangafire.to |
| **AnimePahe** | Anime · Series · Movie | https://animepahe.ch |
| **BlakiteCine** | Movie · Series · Anime (Fan Dub) | https://www.blakiteanime.buzz |
| **RoyalRoad Novels** | Novel | https://www.royalroad.com |

## Build

Every push to `main` automatically compiles the Kotlin providers with `kotlinc` and Android SDK `d8` into signed `.zaku` packages (`manifest.json` + `classes.dex`) inside `dist/` and updates `plugins.json` with verified SHA-256 checksums.
