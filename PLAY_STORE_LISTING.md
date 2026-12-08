# Vavan — Google Play Console Mağaza & Form Hazırlık Rehberi

Bu dosya, Google Play Console'daki tüm metin alanlarına ve zorunlu beyan formlarına doğrudan kopyalayıp yapıştırabileceğiniz hazır içerikleri barındırır.

---

## 1. İletişim ve Bağlantılar
- **Geliştirici E-postası:** `vavanbuild@gmail.com`
- **Gizlilik Politikası URL'si:** `docs/index.html` dosyasını GitHub deponuzda **Settings > Pages > Branch: `main` / Folder: `/docs`** olarak yayınladığınızda oluşan URL:
  `https://<GITHUB_KULLANICI_ADINIZ>.github.io/<REPO_ADINIZ>/`

---

## 2. Türkçe Mağaza Girişi (Varsayılan Dil: Türkçe — `tr-TR`)

### Uygulama Adı *(maks. 30 karakter)*
`Vavan: Çevrimdışı DWG/DXF CAD` *(29 karakter)*

### Kısa Açıklama *(maks. 80 karakter)*
`İnternetsiz, reklamsız 2D DWG/DXF görüntüleyici, OSNAP ölçüm ve XREF yöneticisi.` *(80 karakter)*

### Tam Açıklama *(maks. 4000 karakter)*
```text
Vavan; mühendisler, mimarlar, şantiye şefleri ve teknik personel için geliştirilmiş, tek seferlik ödemeli, reklamsız, aboneliksiz ve %100 çevrimdışı (offline) çalışan 2D AutoCAD (.dwg / .dxf) görüntüleme ve ölçüm uygulamasıdır.

İnternet bağlantısının olmadığı şantiyelerde, bodrum katlarda veya saha kontrollerinde projelerinizi saniyeler içinde açın, katmanları yönetin ve hassas mühendislik ölçümleri alın.

NEDEN VAVAN?
• Tek Seferlik Ödeme: Aylık/yıllık abonelik yok, gizli ek ücret yok, reklam yok.
• %100 Çevrimdışı & Güvenli: İnternet izni dahi istemez. Çizimleriniz hiçbir bulut sunucusuna yüklenmez; yalnızca kendi cihazınızda işlenir.
• Gerçek DWG ve DXF Motoru: Gömülü GNU LibreDWG (WebAssembly) motoru ve yerel DXF ayrıştırıcısı ile AutoCAD R13–R2026 (AC1012–AC1032) çizimlerini doğrudan açar.

ÖNE ÇIKAN ÖZELLİKLER
• Hızlı Açma & Paylaşım Desteği: WhatsApp, Telegram, e-posta veya telefonunuzun dosya yöneticisinden gelen .dwg / .dxf dosyalarını tek dokunuşla açın.
• Hassas OSNAP Yakalama: Uç nokta, orta nokta, merkez ve kesişim yakalama ile hatasız ölçüm yapın.
• Mühendislik Ölçüm Araçları: Çoklu nokta uzunluk, açı, alan ve çevre ölçümleri alın; ölçüm geçmişini listeleyin.
• Birim & Ölçek Kalibrasyonu: cm, mm, m ve inç birimleri arasında geçiş yapın veya bilinen bir referans uzunluğa göre (örn. kapı genişliği = 90 cm) tek dokunuşla ölçek kalibre edin.
• Katman (Layer) Yönetimi & Metin Arama: Katmanları tek tek veya toplu açıp kapatın; mahal adı, aks veya metin arayarak doğrudan çizimde odaklanın.
• XREF / Altlık DWG Bağlama: Projenize bağlı dış referans (XREF) çizimlerini tespit edin ve üst üste bindirerek görüntüleyin.
• Ölçümlü Paylaşım: Aldığınız ölçümleri proje üzerine işlenmiş PNG görseli, DXF/DWG dosyası veya metin raporu olarak paylaşın.
• Koyu & Açık Çizim Teması: Saha güneş ışığında veya ofis ortamında rahat okuma için anlık tema değiştirme ve ızgara (grid) kontrolü.

AÇIK KAYNAK BİLDİRİMİ (GNU GPLv3)
Vavan ve gömülü GNU LibreDWG motoru GNU Genel Kamu Lisansı sürüm 3 (GPLv3) kapsamında özgür yazılımdır. Kaynak kodu erişimi ve destek için: vavanbuild@gmail.com
```

### Sürüm Notları (`v1.0.0`)
```text
• İlk kararlı sürüm (v1.0.0)
• Çevrimdışı DWG (R13–R2026) ve DXF görüntüleme
• OSNAP destekli uzunluk, açı, alan/çevre ölçümü ve ölçek kalibrasyonu
• Katman yönetimi, metin arama ve XREF altlık bağlama
• PNG, DXF, DWG ve metin ölçüm raporu paylaşımı
```

---

## 3. İngilizce Mağaza Girişi (Opsiyonel Ek Dil: `en-US` — Global Satış İçin)

### App Name *(max 30 chars)*
`Vavan: Offline DWG & DXF CAD` *(28 chars)*

### Short Description *(max 80 chars)*
`Ad-free, offline 2D DWG/DXF CAD viewer with OSNAP measurement, layers & XREF.` *(77 chars)*

### Full Description
```text
Vavan is a one-time paid, ad-free, subscription-free, 100% offline 2D AutoCAD (.dwg / .dxf) viewer and precision measurement app built for engineers, architects, site supervisors, and field technicians.

Open drawings instantly on job sites without internet connectivity, toggle CAD layers, attach XREF overlays, and take accurate measurements directly on your Android device.

WHY VAVAN?
• One-Time Purchase: No subscriptions, no recurring fees, no ads.
• 100% Offline & Private: Does not even request the INTERNET permission. Your drawings never leave your device.
• Native DWG & DXF Engine: Embedded GNU LibreDWG (WebAssembly) engine and local DXF parser supporting AutoCAD R13–R2026 (AC1012–AC1032).

KEY FEATURES
• Open Directly from Anywhere: Open .dwg and .dxf files from Android Files, WhatsApp, Telegram, or email.
• Precision OSNAP: Snap accurately to endpoints, midpoints, centers, and intersections.
• Measurement Suite: Measure multi-segment length, angle, area, and perimeter with saved history.
• Unit & Reference Scale Calibration: Switch between cm, mm, m, and inches, or calibrate scale from a known reference measurement.
• Layer Manager & Text Search: Toggle layers individually or all at once, and jump straight to rooms, grids, or labels via text search.
• XREF Overlay Support: Detect and attach external reference (XREF) drawings onto your active project.
• Share Annotated Results: Export annotated PNG snapshots, DXF/DWG files with measurements, or text measurement summaries.

OPEN SOURCE LICENSE (GNU GPLv3)
Vavan and its embedded GNU LibreDWG engine are licensed under GNU GPLv3. Support & source requests: vavanbuild@gmail.com
```

---

## 4. Play Console Zorunlu Form Cevapları

1. **Veri Güvenliği (Data Safety):**
   - Uygulamanız gerekli kullanıcı verisi türlerinden herhangi birini topluyor veya paylaşıyor mu? -> **Hayır**
   - Gizlilik Politikası URL'si -> GitHub Pages URL'niz (`docs/index.html`)
2. **Reklamlar (Ads):**
   - Uygulamanız reklam içeriyor mu? -> **Hayır, uygulamam reklam içermiyor**
3. **Uygulama Erişimi (App Access):**
   - Tüm işlevler özel erişim (giriş/hesap) olmadan kullanılabilir mi? -> **Evet, tüm işlevler özel erişim gerekmeden kullanılabilir**
4. **İçerik Derecelendirmesi (IARC):**
   - Kategori: **Yardımcı Araç / Üretkenlik (Utility / Productivity)**
   - Şiddet, cinsellik, küfür, kumar, kullanıcılar arası etkileşim, konum paylaşımı: **Tümü Hayır** (sonuç: Herkes / PEGI 3)
5. **Hedef Kitle (Target Audience):**
   - **18 yaş ve üzeri** (veya 13+ — "Çocuklara yönelik değil" seçin; böylece aile politikası ek incelemelerine takılmazsınız).
6. **Kategori & Etiketler:**
   - Kategori: **Araçlar (Tools)** veya **Üretkenlik (Productivity)**
   - Etiketler: `CAD`, `Araçlar`, `Mühendislik`, `Çevrimdışı`
7. **Uygulama Fiyatlandırması & Bütünlük:**
   - **Para Kazanma > Uygulama Fiyatlandırması:** **Ücretli** (Önerilen: Türkiye `299,99 TL`, Global `$7,99` + lansmanda 7 günlük `149,99 TL` indirim kampanyası).
   - **Sürüm > Uygulama Bütünlüğü (App Integrity):** **Play App Signing** + **Automatic Integrity Protection (Otomatik Koruma)** mutlaka **Açık**.
   - **Hizmet Bedeli:** **%15 hizmet bedeli katmanına (ilk $1M gelir)** mutlaka kaydolun.
