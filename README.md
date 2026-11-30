# Warung Hint

Menyorot barang yang harus diketuk berdasarkan kartu PESANAN di game warung.
Pakai hanya di mode latihan. Aplikasi ini tidak mengetuk apa pun otomatis.

## Cara membangun APK lewat GitHub (dari HP)
1. Buat repo baru di GitHub.
2. Add file > Upload files: pilih SEMUA file di folder ini (kecuali README boleh), lalu Commit.
3. Add file > Create new file. Isi nama file: `.github/workflows/build.yml`
   Tempel seluruh isi file `build.yml` dari folder ini, lalu Commit.
4. Buka tab Actions, tunggu build selesai (centang hijau).
5. Klik run tersebut, bagian Artifacts, unduh `WarungHint-APK`, ekstrak, pasang `app-debug.apk`.

## Cara pakai
Buka Warung Hint > MULAI > beri izin (tampil di atas aplikasi lain, notifikasi, rekam layar) > buka game.
Untuk berhenti: tombol Berhenti di notifikasi atau di aplikasi.

## Penyesuaian
- Daftar produk: `CATALOG` di OrderParser.kt.
- Ukuran lingkaran: `RING_RADIUS` di OverlayView.kt.
- Posisi lingkaran relatif terhadap label: `0.035f * h` di OrderParser.kt.
