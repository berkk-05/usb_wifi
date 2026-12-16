# USB Wi-Fi

Root gerektirmeden, USB Wi-Fi adaptörüyle Android telefonu internete bağlayan uygulama. Sürücü tamamen uygulamanın içinde, Android USB Host API üzerinden çalışır.

**Desteklenen çip:** Ralink RT3572

## Özellikler

- Linux `rt2800usb` sürücüsünden uyarlanmış kullanıcı alanı sürücüsü
- WPA2-Kişisel ve WPA2-Kurumsal (PEAP-MSCHAPv2)
- DHCP ve VPN üzerinden telefona internet aktarımı
- Kayıtlı ağlara otomatik bağlanma

## Kurulum

[Releases](../../releases) sayfasından son APK'yı indirip kur. Yeni sürümler eskisinin üstüne kurulur, ayarlar silinmez.

## Kullanım

1. Adaptörü OTG ile tak, USB iznini onayla.
2. Listeden ağı seç, şifreyi gir, **Bağlan**.
3. İlk seferde istenen **VPN iznini** ver; internet telefona bu yolla aktarılır.

Kurumsal ağlarda kullanıcı adı ve şifre istenir; sunucu sertifikası ilk bağlantıda kaydedilir.

**Sorun mu var?**
- Bağlı ama internet yok → VPN iznini ver, açık olan başka bir VPN varsa kapat.
- Play Store indirmeleri bekliyor → Play Store ayarlarında indirme tercihini "Herhangi bir ağ" yap.
- Hata bildirirken uygulamadaki **Günlük** ekranının görüntüsünü [Issues](../../issues) kısmına ekle.

## Sınırlamalar

- Şifresiz ağlar henüz desteklenmiyor.
- 5 GHz deneysel.

## Lisanslar

Sürücü mantığı Linux `rt2x00` sürücüsünden uyarlanmıştır. `rt2870.bin` Ralink'in firmware dosyasıdır ve [linux-firmware](https://git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git) lisansıyla değiştirilmeden dağıtılır.
