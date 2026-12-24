# USB Wi-Fi

<p align="center"><img src="docs/demo.gif" width="300" alt="Demo: no SIM, built-in Wi-Fi off — connecting through the USB adapter and running a speed test"></p>

<p align="center"><i>No SIM, built-in Wi-Fi off: connected through the USB adapter · <a href="docs/demo.mp4">video</a></i></p>

[English](#english) · [Türkçe](#türkçe)

## English

An Android app that connects the phone to the internet through a USB Wi-Fi adapter, without root. The driver runs entirely inside the app on top of the Android USB Host API.

**Supported chip:** Ralink RT3572

### Features

- Userspace driver ported from the Linux `rt2800usb` driver
- WPA2-Personal and WPA2-Enterprise (PEAP-MSCHAPv2)
- DHCP, with internet passed to the phone through a VPN
- Auto-connect to saved networks
- English and Turkish interface (follows the phone language, can be changed in the app)

### Install

Download the latest APK from [Releases](../../releases) and install it. New versions install over the old one and keep your settings. The app is under active development; updates are published on the Releases page.

### Usage

1. Plug in the adapter with an OTG cable and allow USB access.
2. Pick a network, enter the password, tap **Connect**.
3. Grant the **VPN permission** on first use; this is how internet reaches the phone.

Enterprise networks ask for a username and password; the server certificate is pinned on first connection.

**Trouble?**
- Connected but no internet → grant the VPN permission and turn off any other VPN app.
- Play Store downloads stuck on pending → set the download preference in Play Store settings to "Over any network".
- When reporting a bug, attach a screenshot of the app's **Log** screen in [Issues](../../issues).

### Privacy & security

- **No internet permission.** The app does not request Android's `INTERNET` permission, so it cannot open connections to any server by itself. It only moves packets between the USB adapter and the VPN interface. You can check this in [AndroidManifest.xml](app/src/main/AndroidManifest.xml).
- **No third-party libraries** besides AndroidX: no analytics, ads or tracking SDKs.
- **No root, sandboxed.** It runs as a normal Android app and cannot modify the system.
- **Built from public source.** Release APKs are built by [GitHub Actions](../../actions) from this repository with public logs, or you can build it yourself.
- Like any VPN app, your traffic passes through it on the device (most of it is HTTPS-encrypted anyway). Wi-Fi passwords are stored encrypted with the Android Keystore.
- Parts of this code were written with the help of an AI assistant (Claude). Review it yourself if that matters to you; the code base is small.

### Limitations

- Open (passwordless) networks are not supported yet.
- 5 GHz is experimental.

### License

GPL-2.0 (see [LICENSE](LICENSE)). The driver logic is adapted from the Linux `rt2x00` driver. `rt2870.bin` is Ralink firmware, redistributed unmodified under its [linux-firmware](https://git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git) license.

---

## Türkçe

Root gerektirmeden, USB Wi-Fi adaptörüyle Android telefonu internete bağlayan uygulama. Sürücü tamamen uygulamanın içinde, Android USB Host API üzerinden çalışır.

**Desteklenen çip:** Ralink RT3572

### Özellikler

- Linux `rt2800usb` sürücüsünden uyarlanmış kullanıcı alanı sürücüsü
- WPA2-Kişisel ve WPA2-Kurumsal (PEAP-MSCHAPv2)
- DHCP ve VPN üzerinden telefona internet aktarımı
- Kayıtlı ağlara otomatik bağlanma
- Türkçe ve İngilizce arayüz (telefonun diline göre, uygulamadan değiştirilebilir)

### Kurulum

[Releases](../../releases) sayfasından son APK'yı indirip kur. Yeni sürümler eskisinin üstüne kurulur, ayarlar silinmez. Uygulama geliştirilmeye devam ediyor; güncellemeler Releases sayfasında yayınlanır.

### Kullanım

1. Adaptörü OTG ile tak, USB iznini onayla.
2. Listeden ağı seç, şifreyi gir, **Bağlan**.
3. İlk seferde istenen **VPN iznini** ver; internet telefona bu yolla aktarılır.

Kurumsal ağlarda kullanıcı adı ve şifre istenir; sunucu sertifikası ilk bağlantıda kaydedilir.

**Sorun mu var?**
- Bağlı ama internet yok → VPN iznini ver, açık olan başka bir VPN varsa kapat.
- Play Store indirmeleri bekliyor → Play Store ayarlarında indirme tercihini "Herhangi bir ağ" yap.
- Hata bildirirken uygulamadaki **Günlük** ekranının görüntüsünü [Issues](../../issues) kısmına ekle.

### Gizlilik ve güvenlik

- **İnternet izni yok.** Uygulama Android'in `INTERNET` iznini istemiyor; yani kendisi hiçbir sunucuya bağlantı açamaz. Yalnızca paketleri USB adaptörle VPN arayüzü arasında taşır. Bunu [AndroidManifest.xml](app/src/main/AndroidManifest.xml) dosyasından kontrol edebilirsin.
- AndroidX dışında **üçüncü taraf kütüphane yok**: analiz, reklam ya da takip kütüphanesi bulunmuyor.
- **Root yok, sanal alanda çalışır.** Normal bir Android uygulaması olarak çalışır, sistemi değiştiremez.
- **Açık kaynaktan derlenir.** Sürüm APK'ları bu repodan [GitHub Actions](../../actions) ile, herkese açık kayıtlarla derlenir. İstersen kendin de derleyebilirsin.
- Her VPN uygulaması gibi trafiğin cihaz üzerinde bu uygulamadan geçer (çoğu zaten HTTPS ile şifreli). Wi-Fi şifreleri Android Keystore ile şifrelenerek saklanır.
- Kodun bir kısmı bir yapay zekâ asistanı (Claude) yardımıyla yazıldı. Senin için önemliyse kodu kendin incele; kod tabanı küçük.

### Sınırlamalar

- Şifresiz ağlar henüz desteklenmiyor.
- 5 GHz deneysel.

### Lisans

GPL-2.0 ([LICENSE](LICENSE)). Sürücü mantığı Linux `rt2x00` sürücüsünden uyarlanmıştır. `rt2870.bin` Ralink'in firmware dosyasıdır ve [linux-firmware](https://git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git) lisansıyla değiştirilmeden dağıtılır.
