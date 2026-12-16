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

Telefon tarafında USB OTG (USB Host) desteği ve Android 8.0 veya üstü yeterli.

## Kurulum

1. [Releases](../../releases) sayfasından en son `USB-WiFi-x.y.apk` dosyasını indir.
2. Dosyayı aç ve kur. Telefon "bilinmeyen uygulama" uyarısı verirse tarayıcına bu izni ver.
3. Yeni sürümleri de aynı yolla indirip **üstüne** kurabilirsin; kayıtlı ağlar ve ayarlar silinmez.

## Kullanım

### İlk bağlantı
1. Adaptörü USB OTG ile telefona tak. Android "USB Wi-Fi bu cihazı kullansın mı?" diye sorar: **Tamam** de. "Varsayılan olarak aç" kutusunu işaretlersen bir dahaki sefere sormaz.
2. Uygulama firmware'i yükler ve radyoyu başlatır (birkaç saniye sürer). Ardından **Kullanılabilir ağlar** listesi dolar.
3. Ağa dokun, şifreyi gir ve **Bağlan**'a bas.
4. İlk bağlantıda Android **VPN izni** ister: **Tamam** de. İnternet telefona bu VPN üzerinden aktarılır, trafik başka bir yere gitmez. Bu izin verilmeden adaptör bağlı görünse de uygulamaların interneti olmaz ("Bağlandı · VPN izni bekleniyor").

Bundan sonra adaptörü her taktığında kayıtlı ağlara otomatik bağlanır.

### Okul / şirket ağları (WPA2-Kurumsal)
Listede **WPA2-Kurumsal** yazan ağa dokununca ayrı bir ekran açılır:
- **Kimlik (kullanıcı adı):** öğrenci numarası veya `ad@okul.edu.tr`, kurumun verdiği neyse.
- **Şifre:** kurum şifren.
- **Anonim kimlik:** genelde boş bırakılabilir.
- **Sunucu sertifikasını hatırla ve doğrula:** açık kalsın. İlk bağlantıda sunucunun sertifikası kaydedilir, sonraki bağlantılarda sahte erişim noktalarına karşı kontrol edilir. Kurum sertifikasını yenilerse uygulama uyarır; o zaman **Yeni sunucu sertifikasını kabul et** ile devam edebilirsin.

Şu an yalnızca PEAP-MSCHAPv2 destekleniyor (eduroam ve çoğu okul ağı bunu kullanır).

### Kayıtlı ağlar
Bir ağa **uzun bas**arak şifreyi değiştirebilir, otomatik yeniden bağlanmayı açıp kapatabilir veya ağı unutabilirsin. Tüm liste **Kayıtlı ağları yönet** altında. Şifreler telefonun Android Keystore'u ile şifrelenerek saklanır.

### VPN ve bağlantı türü
Ayarlardaki bu menüden:
- **Kaynak:** Otomatik / Wi-Fi (adaptör) / Mobil veri. Mobil veri varsa trafiği ona da yönlendirebilirsin.
- **Uyumluluk modu (YouTube / Play Store):** açık kalmalı. Bazı uygulamalar VPN üzerinden gelen bağlantıyı "internet yok" ya da "ücretli bağlantı" sanıyor; bu mod onları düzeltir.
- **Uygulamaların gördüğü durum:** sorun giderirken uygulamaların bağlantıyı nasıl gördüğünü gösterir.

### Sorun giderme
| Belirti | Çözüm |
|---|---|
| "USB Wi-Fi adaptörünü takın" ekranında kalıyor | OTG kablosu/adaptörü veri taşıyor mu kontrol et; adaptörü çıkarıp yeniden tak. |
| Bağlandı ama internet yok | VPN iznini ver. Başka bir VPN uygulaması açıksa kapat (aynı anda tek VPN çalışabilir). |
| Play Store indirmeleri "bekleniyor"da kalıyor | Play Store → Profil → Ayarlar → Ağ tercihleri → Uygulama indirme tercihi → **Herhangi bir ağ üzerinden**. |
| "Kullanıcı adı veya şifre yanlış" | Kurumsal ağlarda kullanıcı adının biçimini (numara mı, e-posta mı) kontrol et. |
| Hız düşük | Adaptörü telefondan biraz uzaklaştır; telefonun gövdesi anteni perdeler. **Günlük** ekranındaki sinyal gücüne bak. |

Bir sorun bildirirken **Günlük** ekranının görüntüsünü [Issues](../../issues) kısmına eklemen çok yardımcı olur.

## Derleme

```bash
./gradlew assembleRelease
```

Her `main` push'unda GitHub Actions APK'yı derleyip yeni bir sürüm olarak yayınlar (`.github/workflows/build.yml`).

## Kutu

`kutu/` klasöründe adaptör kartını telefonun arkasına sabitleyen 3D yazdırılabilir kutunun modelleri (Python ile üretiliyor), ölçüler `KUTU_OLCULERI.md` dosyasında.

## Sınırlamalar

- Yalnızca RT3572 tabanlı adaptör destekleniyor.
- Varsayılan mod 2.4 GHz; 5 GHz ve 802.11n deneysel.
- Şifresiz (açık) ağlar henüz desteklenmiyor.
- PEAP'te crypto-binding ve 802.11w (PMF) desteklenmiyor.

## Teşekkür ve lisanslar

- Sürücü mantığı Linux çekirdeğindeki `rt2800usb` / `rt2x00` sürücüsünden uyarlanmıştır.
- `app/src/main/assets/rt2870.bin` Ralink Technology Corp.'un firmware dosyasıdır; [linux-firmware](https://git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git) deposundaki `LICENCE.ralink-firmware.txt` koşullarıyla, değiştirilmeden dağıtılır.
