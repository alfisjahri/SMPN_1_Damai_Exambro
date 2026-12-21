# SMPN 1 Damai Exambro

![Android](https://img.shields.io/badge/Platform-Android-3DDC84?style=flat-square&logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Language-Kotlin-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Version](https://img.shields.io/badge/Version-0.3.4-blue?style=flat-square)
![Status](https://img.shields.io/badge/Status-Stable-success?style=flat-square)

**SMPN 1 Damai Exambro** ini aplikasi *Exam Browser* Android yang saya buat khusus untuk menjaga keamanan dan kenyamanan ujian digital anak-anak di sekolah (pakai Google Forms atau platform ujian lain). Dibangun murni pakai **Kotlin Native**, jadi aplikasinya ringan banget, responsif, dan aman dari kecurangan.

## 🔥 Fitur Unggulan (Update v0.3.4)

*   **Universal ARM + x86 (BARU di v0.3.2, label splash diperbaiki di v0.3.3, logo WebP di v0.3.4):** Satu APK yang sama sekarang jalan di ARM 32-bit (armeabi-v7a), ARM 64-bit (arm64-v8a), x86, dan x86_64 — termasuk emulator dan perangkat x86 lama. Ukuran APK tetap sekitar 2,2 MB karena scanner ZXing murni Java/Kotlin.
*   **QR Token + Dashboard Pengawas (v0.3.1):** QR ujian kini berupa token server per ruang (QR lama berisi `?pwd=` ditolak). Setelah scan, header menampilkan kode sesi dua digit (01–29) dan pengawas bisa melepas siswa dari dashboard tanpa mengetik sandi di HP siswa. Sesi juga memeriksa Shizuku aktif dan integritas aplikasi lewat Android Key Attestation; perangkat yang tidak terverifikasi ditandai kuning di dashboard untuk diawasi lebih ketat, bukan langsung diblokir.
*   **Versi Android + Hemat Baterai (v0.2.1):** Versi Android HP selalu tampil di header scanner dan ujian; Android di bawah 10 diberi warna merah agar pengawas mengeceknya lebih ketat, tanpa memblokir siswa jujur ber-HP lama. Ping indikator jaringan adaptif (30 detik saat koneksi sehat, 5 detik saat jelek/gagal) agar radio HP tidak terus bangun. Tombol scanner dibuat berwarna dua baris dan logo sekolah kini transparan.
*   **Scanner ZXing Ringan (v0.1.2):** Mesin scan QR diganti dari ML Kit bundled ke ZXing + CameraX, ukuran APK turun dari sekitar 10,3 MB menjadi sekitar 2 MB. Fitur pengaman ujian dari v0.1.1 tetap sama, dan scanner sekarang bisa diganti ke kamera depan bila kamera belakang rusak.
*   **Blokir Aksesibilitas Asing:** Kalau ada layanan aksesibilitas non-sistem yang aktif (jalur yang biasa dipakai aplikasi floating/AI buat membaca dan menjawab soal), ujian tidak dibuka. Kalau layanan itu dinyalakan di tengah ujian, layar langsung terkunci ke panel sandi pengawas.
*   **Anti-Overlay:** Di Android 12+ jendela melayang aplikasi lain disembunyikan dari layar ujian. Di Android di bawah 12 ada verifikasi layar bersih sebelum soal tampil, dan sentuhan yang tertutup overlay atau kehilangan fokus langsung mengunci ujian (panel sandi pengawas tidak bisa dibatalkan siswa; sandi benar = keluar dan scan ulang).
*   **Copy Teks Soal Dimatikan:** Long-press, seleksi teks, dan copy di halaman soal dinonaktifkan (kolom isian seperti nama/kelas tetap bisa diketik).
*   **Keypad Sandi Pengawas Bawaan:** Sandi keluar dimasukkan lewat keypad QWERTY bawaan Exambro, bukan keyboard HP siswa, jadi sandi tidak tersimpan di keyboard/clipboard/autofill HP.
*   **Update Wajib:** Aplikasi mengecek `version.json` di server sekolah; versi di bawah minimum yang ditetapkan akan berhenti di splash dan diarahkan untuk update.
*   **Scan dari Galeri & Input Manual:** Kalau kamera HP anak-anak lagi bermasalah, sekarang bisa masukin soal ujian lewat tombol *Ketik Kode* manual atau ambil gambar QR Code langsung dari *Galeri*.
*   **Tombol Keluar Dinamis / Auto-Hide:** Tombol keluar (gembok) bakal otomatis sembunyi waktu siswa lagi *scroll* baca soal, jadi gak menutupi layar dan lebih nyaman.
*   **Toleransi Anti-Cheat:** Sistem gak langsung ngunci/alarm di awal. Ada toleransi peringatan (maksimal 3 kali) kalau anak-anak nyoba keluar lewat *swipe* tepi, tombol navigasi, atau tombol *Back*, sebelum akhirnya memicu pelanggaran maksimal (panel sandi pengawas yang sama dengan tombol gembok).
*   **Simpan Sesi Login / Cookie Nempel:** Fitur hapus riwayat otomatis sekarang ditiadakan. Cookie Google sengaja dibiarkan nempel biar anak-anak gak usah repot *login* berulang kali kalau aplikasinya gak sengaja ketutup.
*   **Zero-Delay Loading:** Soal ujian langsung dimuat di *background*, jadi gak ada lagi layar putih nunggu *loading*.
*   **Kiosk Mode (Pinned App):** Mengunci aplikasi di layar depan. Siswa gak bisa buka aplikasi lain atau ngecek notifikasi.
*   **Anti-Screenshot & Screen Record:** Pakai sistem keamanan tingkat kernel (`FLAG_SECURE`), mustahil buat direkam atau di-screenshot.
*   **Smart Custom Status Bar:** Status bar bawaan HP ditimpa pakai indikator mandiri untuk nampilin Jam, Dot Sinyal (warnanya ikut PING), dan Ikon Baterai minimalis dengan persen di dalam (sistem nge-ping server Exambro secara adaptif untuk ngecek kestabilan jaringan).

## 📖 Panduan Buat Guru / Panitia

Pembuatan QR Code ujian dilakukan lewat web generator resmi: **[exambro.smpn1damai.web.id/kode](https://exambro.smpn1damai.web.id/kode/)** (mode Exambro). QR lama berisi `?pwd=` sudah tidak diterima aplikasi.

1. Buka QR Code Generator Exambro.
2. Isi mata pelajaran, ruang, dan tempel link Google Forms ujian (wajib HTTPS, tanpa `pwd`).
3. Isi sandi keluar (A-Z/0-9, 4–12 karakter) dan PIN guru.
4. Buat QR Code-nya, lalu simpan link dashboard dan sandi pengawas yang ditampilkan.

> **PENTING:**
> Tidak ada sandi default — setiap ujian wajib memakai sandi sendiri. Sandi keluar hanya huruf besar A-Z dan angka 0-9 (4–12 karakter) agar selalu bisa diketik keypad HP siswa.

## 🚀 Cara Instalasi

1. Buka halaman [Releases](../../releases) di repository ini.
2. Download file APK versi terbaru (`ExamBro_v0.3.4.apk`).
3. **PENTING:** Versi 0.3.4 bisa langsung menimpa versi sebelumnya tanpa uninstall. Minimum Android 8. APK 0.3.4 terverifikasi VirusTotal: https://www.virustotal.com/gui/file/6682f6a5a4958722faaa9bae7edcd55b7732f152c9ae8214ba1408b8df4bafc0 — peringatan Play Protect saat instal adalah reputasi aplikasi sideload baru, pilih *install anyway*. Tapi kalau di HP masih ada Exambro 1.3 atau versi debug, hapus dulu (*uninstall*) sebelum install — tanda tangan release baru, jadi tidak bisa timpa langsung.
4. Install di HP Android siswa atau Tablet Sekolah (pastikan *Install from Unknown Sources* sudah diaktifkan).
5. Kasih izin Akses Kamera waktu pertama kali dibuka.
6. Aplikasi siap dipakai buat scan QR Code ujian!

## 🛠 Tech Stack & Library

*   **Language:** Kotlin
*   **Minimum SDK:** API 26 (Android 8.0 Oreo)
*   **Target SDK:** API 37
*   **Scanner Engine:** ZXing & CameraX
*   **Architecture:** Native Android (Empty Views Activity)
