# Audit dan simulasi jalur NoiseCut

Versi kerja: 0.3.0-audio-route. Dokumen ini memisahkan bagian yang dapat diuji dengan sinyal buatan dari bagian yang hanya dapat dipastikan setelah dijalankan pada perangkat Android.

## 1. Peta jalur utama

```text
PERANGKAT MASUK
  mic bawaan HP / mic headset kabel / mic USB
       │
       ▼
AudioRecord (PCM 16-bit mono; rate dipilih dari rate yang didukung)
       │  konversi Short -> Float [-1, +1]
       ├──────────────────────────────► meter MASUK (RMS dBFS)
       │
       ▼
Pipeline.process(hop)
       ├── salin data mentah
       ├── HPF (Biquad high-pass)
       ├── HumRemover (notch 50/60 Hz dan harmonik, bila aktif)
       ├── FeedbackSuppressor (notch adaptif, bila aktif)
       ├── SpectralGateDenoiser (FFT -> estimasi noise -> gain bin -> IFFT/OLA)
       ├── SceneAnalyzer membaca data mic mentah + statistik spektrum DSP
       ├── NoiseAgent memutuskan resep setiap ±0,5 detik
       └── pilih keluaran:
             bypass OFF -> hasil DSP
             bypass ON  -> suara mentah tertunda 1 hop
       │
       ▼
konversi Float -> Short PCM
       │
       ▼
AudioTrack (MODE_STREAM, LOW_LATENCY)
       │
       ▼
PERANGKAT KELUAR
  speaker HP / headset kabel / perangkat Bluetooth yang dipilih Android
       │
       └──────────────────────────────► meter KELUAR (RMS dBFS)
```

## 2. Audit komponen dan keputusan

### AudioEngine.kt — penghubung perangkat
- Memilih sample rate yang benar-benar dapat dibuka oleh `AudioRecord`: rate output bawaan Android lebih dahulu, lalu 48 kHz, 44,1 kHz, 32 kHz, dan 16 kHz tanpa duplikasi.
- Tidak menganggap `STATE_INITIALIZED` saja cukup: setelah `startRecording()`, status `RECORDSTATE_RECORDING` diperiksa.
- Memeriksa hasil baca dan tulis; kode error tidak lagi diam-diam diteruskan sebagai audio normal.
- Input dan output dapat dipilih terpisah dari daftar perangkat Android. `null` berarti serahkan rute ke Android.
- Rute yang benar-benar dipakai (`routedDevice`) dan sumber mic ditampilkan pada baris informasi.
- Stop mencoba menghentikan `AudioRecord` agar pembacaan blocking tidak menahan thread terlalu lama.
- Data yang tertinggal dibuang terbatas; buffer tidak dibiarkan menumpuk tanpa batas.

### Pipeline.kt — urutan pengolahan
1. Periksa versi konfigurasi agen.
2. Salin hop mentah ke buffer kerja.
3. HPF membuang komponen frekuensi sangat rendah sesuai resep.
4. HumRemover membuang dengung listrik bila deteksi/resep mengaktifkannya.
5. FeedbackSuppressor memproses notch yang sudah ditemukan.
6. Denoiser melakukan analisis spektral dan peredaman.
7. FeedbackSuppressor menganalisis spektrum hop itu untuk mencari nada feedback yang menetap.
8. SceneAnalyzer menganalisis hop mentah; ringkasan dikirim ke agen sekitar tiap setengah detik.
9. NoiseAgent mengembalikan konfigurasi; konfigurasi diterapkan pada hop berikutnya.
10. Bypass hanya memilih sumber keluaran. Ia tidak mematikan SceneAnalyzer atau NoiseAgent.

Catatan: bypass sengaja mengeluarkan data mentah dengan penundaan satu hop agar perpindahan A/B tidak mengubah urutan waktu. Hop pertama setelah mulai dapat berisi hening karena buffer dry belum terisi.

### SceneAnalyzer.kt — apa yang disebut “mendengar”
- Mengukur level RMS per hop.
- Mengambil sampel turun untuk deteksi pitch / aktivitas sekitar setiap 20 ms.
- Merangkum lantai bising, variasi level, frasa bernada, energi frekuensi rendah, flatness, SNR, dan dengung.
- Fitur pitch bukan pengenal bahasa atau pengenal penyanyi. Ia hanya estimasi sinyal periodik.
- Sumber suara yang tidak periodik tetap dapat masuk melalui jalur aktivitas energi.

### NoiseAgent.kt — otak keputusan
Ini bukan model neural network dan bukan AI generatif. Ini agen aturan + statistik sinyal yang berjalan lokal:
`fitur -> klasifikasi suara/bising -> histeresis -> pilih resep -> laporkan alasan`.
Ia membedakan ucapan, nyanyian, dan tanpa suara; serta sunyi, bising tetap, ramai, dan angin/gemuruh. Perubahan kategori ditahan beberapa pembacaan agar tidak berkedip.

### DSP
- `Biquad.kt`: HPF dan notch IIR.
- `HumRemover.kt`: notch 50/60 Hz beserta harmonik yang dipilih.
- `FeedbackSuppressor.kt`: mencari puncak sempit yang kuat dan menetap, lalu memasang notch terbatas.
- `SpectralGateDenoiser.kt`: FFT, pelacakan noise per-bin, gain attack/release, perlindungan nada, IFFT dan overlap-add.
- `Fft.kt`: transformasi spektrum.

## 3. Simulasi kasus jalur

| Skenario | Yang seharusnya terjadi di kode | Pemeriksaan |
|---|---|---|
| Bypass ON | Meter masuk bergerak; agen tetap memperbarui status; keluaran suara mentah tertunda 1 hop | tes bypass + tes analyzer dua keadaan |
| Bypass OFF | Meter masuk bergerak; pipeline DSP berjalan; meter keluar menampilkan hasil DSP | tes DSP sinyal buatan; cek lapangan |
| Mic tidak tersedia/ditolak | `AudioRecord` gagal dibuka atau gagal masuk RECORDING; error tampil di layar | cek `lastError` |
| Mic terbuka tetapi tidak menerima sampel | meter masuk tetap mendekati lantai digital; agen tidak boleh dianggap sudah mendengar suara | uji bicara dan pantau meter masuk |
| Speaker HP dipilih | AudioTrack diarahkan ke speaker bila Android menerima preferred device | baris `keluar ...` harus menunjukkan speaker |
| Headset kabel dipilih | AudioTrack diarahkan ke headset; mic headset dapat dipilih terpisah bila tersedia | baris `mic ...` dan `keluar ...` |
| Perangkat menolak rute | aplikasi menampilkan rute aktual, bukan mengklaim rute pilihan berhasil | cek `routedDevice` |
| Bluetooth | dapat bekerja tetapi latensi perangkat Bluetooth tetap ada | baris rute dan uji dengar |

## 4. Batas kepastian

Yang dapat diperiksa di lingkungan kode: urutan fungsi, pemilihan bypass, perhitungan DSP, klasifikasi berbasis sinyal buatan, serta tes unit.

Yang tidak dapat disimulasikan dengan jujur hanya dari kode: apakah mikrofon fisik Samsung M31 benar-benar mengirim sampel, apakah driver mengizinkan rute speaker/headset, volume akustik, feedback ruangan, dan kualitas suara nyata. Itu harus dikonfirmasi dari nilai meter MASUK/KELUAR dan nama rute aktual di perangkat.

NoiseCut tidak mengandung model RNNoise/DeepFilterNet/TFLite. Istilah “Agen AI” pada UI merujuk pada agen aturan-statistik lokal di atas, bukan jaringan saraf.
