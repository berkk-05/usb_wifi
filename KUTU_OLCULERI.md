# Kutu tasarımı – ölçü kaydı

Kumpasla ölçülen değerler (mm). "Tahmin" yazanlar fotoğraftan çıkarıldı, kumpasla teyit edilecek.

## USB-C fişi (C-C kablodan sökülmüş, kalıpsız, küçük kartlı)
| Ölçü | Değer | Durum |
|---|---|---|
| Genişlik (metal kısım) | 8.45 | kumpasla ölçüldü |
| Toplam boy (fiş ucu → kart arkası) | 14.45 | kumpasla ölçüldü |
| Takılıyken telefon kenarından dışarıda kalan boy (kart arkası dahil) | 7.65 | kumpasla ölçüldü |
| Porta giren kısım (14.45 − 7.65) | 6.8 | hesaplandı |
| Metal kısım kalınlığı | ~2.6 (standart) | ölçülmedi, standart değer |
| Arka kart kalınlığı (lehim dahil, fişin en kalın yeri) | 3.0 | kumpasla ölçüldü |

Teller: 5 adet emaye kaplı ince bakır (siyah GND, mavi CC, yeşil D+, beyaz D−, kırmızı VBUS).

## Wi-Fi kartı (Linksys WUSB600N v2, RT3572, USB-A soketi sökülmüş)
| Ölçü | Değer | Durum |
|---|---|---|
| Boy | 46.0 | kumpasla ölçüldü |
| En | 18.4 | kumpasla ölçüldü |
| Toplam kalınlık (iki yüzdeki en yüksek parçalar dahil) | 4.7 | kumpasla ölçüldü; en kalın yer sırt sırta duran iki U.FL soketi (sökülmeyecek) |

Notlar:
- USB pedleri kısa kenarlardan birinde (4 ped + 2 delik, eski USB-A yeri).
- Diğer kısa kenarda U.FL anten test soketi var.
- Metal kalkan yok; ana çip çıplak QFN.
- İki yüzde de parça var (bir yüzde ana çip, diğer yüzde ikinci çip + kristal). U.FL soketleri anten ucunda.
- Kalınlık her iki yüzdeki en yüksek parça dahil ölçülmeli.

## Telefon (Samsung Galaxy Note 20) ve kılıf
| Ölçü | Değer | Durum |
|---|---|---|
| Telefon (fabrika) | 75.2 × 161.6 × 8.3 | üretici verisi |
| Kılıfsız kalınlık (ölçülen) | 8.3 | kumpasla ölçüldü (fabrika verisiyle aynı) |
| Kılıf USB deliği en × yükseklik | ? | bekleniyor |
| Kılıf arka duvar kalınlığı | ? | bekleniyor |

## Kararlar
- Kart yerleşimi: yatay (önerilen)
- U.FL soketleri sökülmeyecek (kullanıcı kararı)
- Kutu düz olacak, yerel tümsek yok (iç yükseklik 4.7 mm esas)
- Fotoğrafa göre USB-C portu kalınlığın ortasında; fiş takılıyken arka kartı porttan dışarıda kalıyor
- Kılıfsız kullanılacak → tasarım: telefon üstten kayarak takılan "alt kızak"

## Model v1 (kutu/Note20_WiFi_Kizak.stl, kaynak: kutu/model.py)
- Dış ölçü: 78.8 (en) × 26 (telefon boyunca) ; çene 13.2 en × 10.6 uzama
- Sırta eklenen kalınlık: 6.75 (cep 5.15 + kapak 1.4)
- Boşluklar: telefon her yüzde 0.2 ; kart cebi +0.6 ; fiş yuvası +0.3
- Alt kenar açık (S Pen, hoparlör, mikrofon serbest): malzeme sadece çene (±6.6) ve köşe fincanları (|x| 32.8–36.7)
- v1.1: köşelerde ince kanatçık hatası düzeltildi (eşmerkezli duvar + dudak, en ince yer 1.0 mm)
- Baskı: sırt yüzü tablaya, destek gerekmez; PETG önerilir

## Minimal model (kutu/Note20_WiFi_Minimal.stl, kaynak: kutu/model_min.py)
- Yanları sarmaz: sırtta 56 × 23.4 mm kapsül + çene (13.2 en × 10.6)
- Kart ortalanmış, yatay; sırta eklenen 6.75 mm; en ince duvar ~1.3 mm
- Tutma: kapsülün telefona bakan kenarına çift taraflı jel (nano) bant + fiş
