# NOTICE

This project is licensed under the GNU AGPL-3.0 (see `LICENSE`).

## Third-party components

* **LibreTorrent** — https://github.com/proninyaroslav/libretorrent (GPL-3.0)
  The UI is a port of LibreTorrent's Material 3 interface: theme system,
  component styles, drawable icons, list/card/dialog/menu layouts and the
  EmptyRecyclerView/EmptyListPlaceholder custom views are copied (GPL-3.0,
  compatible with this project's AGPL-3.0 one-way) from the source above and
  adapted to the qBittorrent Web API data layer. Original copyright belongs to
  Yaroslav Pronin and LibreTorrent contributors.

* **qBittorrent Enhanced Edition** — https://github.com/c0re100/qBittorrent-Enhanced-Edition
  (GPL) and **qBittorrent** — https://github.com/qbittorrent/qBittorrent (GPL):
  the `enhanced` flavor bundles a `qbittorrent-enhanced-nox` binary built from
  the pinned source commit `07dd446f6a654187c5e24f6156bc934b4c6b8110`
  (release-5.3.1.10) during CI. The client communicates with it over the
  standard qBittorrent Web API v2. The launcher icon uses the **official
  qBittorrent logo** (`src/icons/qbittorrent-tray.svg` and the monochrome
  `qbittorrent-tray-dark.svg`, GPL) converted to Android vector drawables
  with all transforms baked into the path data.

* **CPython 3.13.15** (pinned) — https://www.python.org/ (PSF License Agreement,
  https://docs.python.org/3/license.html):
  a statically-extension-built, bionic-linked CPython 3.13.x CLI interpreter
  and its pure-Python standard library are compiled from the pinned source
  tarball during CI and bundled with each APK for the qBittorrent Search
  engine plugins (`nova2.py`). 3.13 is required by the pinned
  qBittorrent-Enhanced engine (`src/base/utils/foreignapps.h` sets
  `PythonInfo::MINIMUM_SUPPORTED_VERSION` to 3.13.0). The interpreter is
  packaged as `libpython3.13.so`; the standard library archive is packaged as
  `libpython313.zip.so` (a `.so` suffix is required for Android's installer to
  extract it into the executable native library directory). CPython is
  Copyright © Python Software Foundation and contributors; All Rights Reserved.
  The complete upstream license and historical notices are bundled in the APK
  at `assets/licenses/CPython-3.13.15-LICENSE.txt`.

* **bzip2** — https://sourceware.org/bzip2/ (BSD-style license):
  statically linked `libbz2.a` provides CPython's `bz2` module for compressed
  torrent payloads. Copyright © Julian Seward and contributors.
  The complete upstream license text is bundled in the APK at
  `assets/licenses/bzip2-1.0.8-LICENSE.txt`.

* **XZ Utils / liblzma** — https://tukaani.org/xz/ (liblzma is under the
  BSD Zero Clause License, 0BSD): statically linked `liblzma.a` provides
  CPython's `lzma` module for compressed torrent payloads.
  The complete upstream licensing notice and license texts are bundled in the
  APK at:

  - `assets/licenses/XZ-Utils-5.6.4-COPYING.txt`
  - `assets/licenses/XZ-Utils-5.6.4-COPYING.0BSD.txt`
  - `assets/licenses/XZ-Utils-5.6.4-COPYING.GPLv2.txt`
  - `assets/licenses/XZ-Utils-5.6.4-COPYING.GPLv3.txt`
  - `assets/licenses/XZ-Utils-5.6.4-COPYING.LGPLv2.1.txt`

* **AndroidX / Material Components** (Apache-2.0), **Retrofit / OkHttp / Gson**
  (Apache-2.0) — used as libraries.
