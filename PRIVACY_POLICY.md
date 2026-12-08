# Vavan (com.vavan.cad) — Gizlilik Politikası / Privacy Policy

**Son Güncelleme / Last Updated:** 2026

---

## Türkçe — Gizlilik Politikası

**Vavan**, Android cihazlar için geliştirilmiş tamamen çevrimdışı (offline) çalışan bir 2D CAD (`.dwg` / `.dxf`) görüntüleme ve ölçüm uygulamasıdır. Kullanıcı gizliliği uygulamamızın temel prensibidir.

### 1. Toplanan Veriler
**Hiçbir veri toplanmaz.** Vavan:
- Herhangi bir kişisel veri (ad, e-posta, telefon, konum, cihaz kimliği vb.) toplamaz.
- Hiçbir analitik, telemetri, hata raporlama (crashlytics) veya reklam SDK'sı içermez.
- Açtığınız `.dwg` ve `.dxf` projelerini, XREF altlıklarını veya yaptığınız ölçümleri hiçbir sunucuya yüklemez ya da üçüncü taraflarla paylaşmaz.

### 2. İnternet Erişimi ve Çevrimdışı Çalışma
Uygulamanın Android manifest dosyasında `INTERNET` izni dahi bulunmamaktadır. Tüm çizim çözümleme (GNU LibreDWG WebAssembly motoru) ve ölçüm işlemleri %100 cihaz içinde, yerel olarak gerçekleştirilir.

### 3. Dosya Erişimi ve İzinler
- Uygulama yalnızca kullanıcının kendi seçtiği `.dwg` / `.dxf` dosyalarını Android Sistem Dosya Seçicisi (Storage Access Framework / `OpenDocument`) veya "Paylaş / Birlikte Aç" niyeti üzerinden okur.
- Geçici önbellek dosyaları (örneğin kullanıcı "Paylaş" butonuna bastığında oluşturulan `.png`, `.dxf` veya `.dwg` çıktıları) yalnızca kullanıcının seçtiği hedef uygulamaya (`FileProvider` aracılığıyla) aktarılmak üzere cihazın uygulama önbelleğinde tutulur ve dışarıdan erişime kapalıdır.

### 4. Üçüncü Taraf Hizmetler ve Reklamlar
Uygulama tek seferlik ücretli bir uygulamadır. Uygulama içinde reklam, abonelik veya üçüncü taraf takip aracı yoktur. Google Play Store üzerinden yapılan satın alma ve lisans doğrulama işlemleri Google'ın kendi Gizlilik Politikası'na tabidir.

### 5. Açık Kaynak Lisansı (GNU GPLv3)
Vavan ve gömülü GNU LibreDWG DWG çözümleme motoru **GNU General Public License v3.0 (GPLv3)** altında lisanslanmıştır.

### 6. İletişim
Gizlilik politikası veya GPLv3 kaynak kodu talepleri için Google Play Store mağaza sayfasındaki geliştirici e-posta adresi üzerinden iletişime geçebilirsiniz:
- **Geliştirici İletişim / Developer Contact:** `vavanbuild@gmail.com`

---

## English — Privacy Policy

**Vavan** is a completely offline 2D CAD (`.dwg` / `.dxf`) viewer and measurement application for Android. Protecting your privacy is fundamental to how Vavan is built.

### 1. Data Collection
**We collect zero data.** Vavan:
- Does NOT collect, store, or transmit any personal information, location data, or device identifiers.
- Does NOT include any analytics, telemetry, crash-reporting, or advertising SDKs.
- Does NOT upload or transmit your `.dwg` / `.dxf` drawings, XREF overlays, or measurement reports to any external server.

### 2. Internet Access & Offline Operation
Vavan does not even request the Android `INTERNET` permission. All CAD parsing (powered locally by GNU LibreDWG WebAssembly) and measurement calculations run 100% offline on your device.

### 3. File Access & Permissions
- Files are accessed only when explicitly selected or opened by the user through the Android System File Picker (Storage Access Framework / `OpenDocument`) or via system "Open with / Share" intents.
- Temporary export files created when you explicitly tap "Share" (`.dwg`, `.dxf`, or `.png`) are stored solely in the app's private cache and shared via Android `FileProvider` strictly with the target app you select.

### 4. Third-Party Services & Ads
Vavan is a one-time paid application with no advertisements, no subscriptions, and no third-party tracking. Purchases and license verification through Google Play are governed by Google's Privacy Policy.

### 5. Open Source License (GNU GPLv3)
Vavan and its embedded GNU LibreDWG parsing engine are licensed under the **GNU General Public License v3.0 (GPLv3)**.

### 6. Contact
For privacy inquiries or GNU GPLv3 source code requests, please contact the developer via the email listed on the Google Play Store listing:
- **Developer Email:** `vavanbuild@gmail.com`
