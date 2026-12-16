# USB Wi-Fi — Root'suz Android için USB Wi-Fi adaptör sürücüsü

Wi-Fi çipi bozulmuş bir Samsung Galaxy Note 20'yi, USB'ye takılan harici bir Wi-Fi adaptörüyle internete bağlamak için yazılmış bir Android uygulaması. **Root gerektirmez**, sistemde hiçbir şeyi değiştirmez; sürücü tamamen uygulamanın içinde, Android'in USB Host API'si üzerinden çalışır.

> *USB Wi-Fi adapter driver for non-rooted Android. A userspace port of the Linux rt2800usb driver with its own WPA2 / 802.1X stack and a VpnService bridge, so the phone gets internet through a USB Wi-Fi dongle without root.*

## Ne yapıyor?

- **Kullanıcı alanında sürücü:** Linux `rt2800usb` sürücüsünün Ralink RT3572 kısmı Kotlin'e taşındı (firmware yükleme, RF ayarları, kanal seçimi, TX/RX).
- **WPA2-Kişisel:** 4'lü el sıkışma kendi kodumuzda; şifreleme (CCMP) adaptörün donanımında.
- **WPA2-Kurumsal (okul/şirket ağları):** PEAP-MSCHAPv2. TLS için Android'in `SSLEngine`'i, MSCHAPv2 için sıfırdan yazılmış MD4/DES. Sunucu sertifikası ilk bağlantıda sabitlenir.
- **DHCP + VPN köprüsü:** IP adresi DHCP ile alınır, trafik Android `VpnService` ile telefona aktarılır. Uyumluluk modu sayesinde YouTube ve Play Store bağlantıyı normal ağ olarak görür.
- **Arayüz:** Samsung One UI Wi-Fi ekranına benzer; ağ tarama, kayıtlı ağlar, otomatik bağlanma, günlük ekranı.

## Desteklenen donanım

| Adaptör | Çip | USB kimliği |
|---|---|---|
| Linksys WUSB600N v2 | Ralink RT3572 | `1737:0079` |

Telefon tarafında USB OTG (USB Host) desteği yeterli. Şu an 2.4 GHz, 802.11g modunda çalışıyor.

## Kurulum

1. [Releases](../../releases) sayfasından en son `USB-WiFi-x.y.apk` dosyasını indir.
2. Telefona kur (bilinmeyen kaynaklara izin vermen gerekebilir).
3. Adaptörü OTG ile tak, uygulama açılır; ağı seç ve bağlan.

## Derleme

```bash
./gradlew assembleRelease
```

Her `main` push'unda GitHub Actions APK'yı derleyip yeni bir sürüm olarak yayınlar (`.github/workflows/build.yml`).

## Kutu

`kutu/` klasöründe adaptör kartını telefonun arkasına sabitleyen 3D yazdırılabilir kutunun modelleri (Python ile üretiliyor), ölçüler `KUTU_OLCULERI.md` dosyasında.

## Sınırlamalar

- Yalnızca RT3572 tabanlı adaptör destekleniyor.
- 5 GHz ve 802.11n henüz kapalı.
- PEAP'te crypto-binding ve 802.11w (PMF) desteklenmiyor.

## Teşekkür ve lisanslar

- Sürücü mantığı Linux çekirdeğindeki `rt2800usb` / `rt2x00` sürücüsünden uyarlanmıştır.
- `app/src/main/assets/rt2870.bin` Ralink Technology Corp.'un firmware dosyasıdır; [linux-firmware](https://git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git) deposundaki `LICENCE.ralink-firmware.txt` koşullarıyla, değiştirilmeden dağıtılır.
