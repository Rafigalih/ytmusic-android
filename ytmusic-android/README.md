# YT Music Android (WebView)

## Cara build lewat GitHub (tanpa Android Studio)
1. Buat repository baru di GitHub.
2. Upload SEMUA isi folder ini (termasuk folder `.github`) ke repository.
3. Buka tab **Actions** -> workflow **Build APK** jalan otomatis (atau klik Run workflow).
4. Tunggu +- 3-6 menit sampai hijau, klik run-nya, lalu unduh **ytmusic-apk** di bagian Artifacts (isinya ZIP berisi app-debug.apk).
5. Ekstrak, pasang APK di HP (izinkan "Install dari sumber tidak dikenal").

Mau APK muncul di tab Releases (lebih gampang diunduh dari HP)?
Buat tag: `git tag v1.0 && git push origin v1.0`, atau lewat GitHub: Releases -> Draft a new release -> tag `v1.0`.

## Setelah terpasang
Pengaturan HP -> Aplikasi -> YT Music -> Baterai -> "Tanpa batasan",
supaya musik tidak dimatikan sistem saat layar mati.
