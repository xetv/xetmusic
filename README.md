# Xet Music Render (Android native)

Port native dari `xetmusic` web: latar shader Apple-Music-style + video lengkap (cover, vinyl, judul, lirik per kata).

## Cara build lewat GitHub
1. Buat repo baru, upload **isi** folder ini (pastikan folder `.github` ikut ter-upload).
2. Tab **Actions** → **Build APK** → **Run workflow**.
3. Selesai (±5–8 menit) → buka run-nya → **Artifacts** → unduh `XetMusicRender-apk` (berisi `app-release.apk` dan `app-debug.apk`).
4. Pasang `app-release.apk` (lebih cepat). Setiap build memakai debug key berbeda, jadi uninstall versi lama dulu kalau gagal update.

## Cara kerja
- GPU menggambar frame langsung ke input surface `MediaCodec` (zero-copy), seperti CapCut.
- Latar dirender di 1/4 resolusi (half-float) lalu di-upscale bilinear + dither di resolusi penuh.
- Teks/lirik dirasterisasi sekali per kata ke tekstur, per frame hanya digambar sebagai quad (blur lirik pakai mipmap).
- Berjalan sebagai foreground service + wake lock; hasil tersimpan di `Movies/XetMusic`.
- Tombol "Cek dukungan encoder" menunjukkan fps maksimum hardware (H.264/HEVC) per resolusi.
- Codec Otomatis: H.264, kalau 4K60 tidak didukung otomatis coba HEVC. Kalau keduanya tidak mendukung, muncul pesan dengan fps maksimum.

## Belum ada / berbeda dari versi web
- Font kustom, efek "per huruf" (dijadikan per kata), dan resume checkpoint belum ada.
- Kode belum pernah dikompilasi/diuji di perangkat saat ditulis: kalau workflow gagal, kirim log error-nya.
