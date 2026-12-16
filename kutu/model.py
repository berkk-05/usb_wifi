"""
Note 20 alt kızak + Wi-Fi kartı cebi + USB-C çenesi  (kılıfsız kullanım)
Koordinatlar (mm): x = telefon eni (merkez 0), y = kalınlık (sırt +4.15, ekran -4.15),
z = telefon boyu (alt kenar 0, yukarı +). Telefon yukarıdan kayarak takılır.
SDF ile modellenir, marching cubes ile STL'e çevrilir.
"""
import numpy as np, sys, struct
from skimage.measure import marching_cubes

# ---------------- Ölçüler (KUTU_OLCULERI.md) ----------------
PW, PT = 75.2, 8.3          # telefon eni, kalınlığı
C = 0.2                     # boşluk (her yüz)
HX, HY = PW/2 + C, PT/2 + C # boşluk dahil yarı ölçüler: 37.8, 4.35
R_PLAN = 5.0                # telefon alt köşe yarıçapı için güvenli alt değer (gerçeği ~7-8; küçük = köşede boşluk)
T_SIDE = 1.6                # yan duvar
LIP = 1.5                   # ekran tarafındaki tutma dudağı
T_LIP = 1.0
H = 26.0                    # kızak yüksekliği (telefon boyunca)

BRD_L, BRD_W, BRD_T = 46.0, 18.4, 4.7   # Wi-Fi kartı
CAV_D = BRD_T + 0.45                    # cep derinliği (kart kapağa bantlanır, telefonla ~0.25 boşluk)
T_LID = 1.4
Y_BACK = HY                              # telefon sırtı (boşluk dahil)
Y_TOP = Y_BACK + CAV_D + T_LID           # dış sırt yüzeyi

PLUG_W, PLUG_CARD_T, PLUG_OUT = 8.45, 3.0, 7.65   # fiş
SLOT_HW = PLUG_W/2 + 0.15                          # 4.375
SLOT_ZMIN = -(PLUG_OUT + 1.35)                     # tel dönüşü için pay → -9.0
CHIN_HW = SLOT_HW + 2.2                            # 6.575 → çene eni ~13.2
CHIN_ZMIN = SLOT_ZMIN - 1.6                        # -10.6

# kart cebi (yatay; antenli uç solda, pedli uç sağda/ortaya yakın)
BX0, BX1 = -34.6, -34.6 + BRD_L + 0.6             # -34.6 .. 12.0
BZ0, BZ1 = 3.0, 3.0 + BRD_W + 0.6                 # 3.0 .. 22.0
PAD_ROOM = 14.5                                    # ped/direnç/tel lehimi için ek yer

RES = float(sys.argv[1]) if len(sys.argv) > 1 else 0.2

# ---------------- SDF yardımcıları ----------------
def box(px, py, pz, lo, hi, r=0.0):
    c = [(l+h)/2 for l, h in zip(lo, hi)]
    hs = [(h-l)/2 - r for l, h in zip(lo, hi)]
    qx = np.abs(px-c[0])-hs[0]; qy = np.abs(py-c[1])-hs[1]; qz = np.abs(pz-c[2])-hs[2]
    out = np.sqrt(np.maximum(qx,0)**2 + np.maximum(qy,0)**2 + np.maximum(qz,0)**2)
    return out + np.minimum(np.maximum(np.maximum(qx,qy),qz),0) - r

def rrect2(a, b, lo, hi, rb, rt):
    """xz düzleminde köşe yarıçapı alt (rb) / üst (rt) farklı dikdörtgen"""
    ca, cb = (lo[0]+hi[0])/2, (lo[1]+hi[1])/2
    ha, hb = (hi[0]-lo[0])/2, (hi[1]-lo[1])/2
    r = np.where(b < cb, rb, rt)
    qa = np.abs(a-ca)-ha+r; qb = np.abs(b-cb)-hb+r
    return np.sqrt(np.maximum(qa,0)**2+np.maximum(qb,0)**2)+np.minimum(np.maximum(qa,qb),0)-r

def extrude(d2, py, y0, y1, e=0.0):
    """2B mesafeyi y boyunca uzat, kenarları e ile yuvarla"""
    wy = np.abs(py-(y0+y1)/2)-(y1-y0)/2+e
    wa = d2+e
    return np.sqrt(np.maximum(wa,0)**2+np.maximum(wy,0)**2)+np.minimum(np.maximum(wa,wy),0)-e

U = np.minimum
def S(a, b): return np.maximum(a, -b)

def model(px, py, pz):
    # telefon boşluğunun planı (alt köşeler R_PLAN ile yuvarlak); gövde bunun T_SIDE kadar dışı
    cav_plan = rrect2(px, pz, (-HX, 0.0), (HX, H + 20), R_PLAN, 0.0)
    body_plan = np.maximum(cav_plan - T_SIDE, pz - H)          # eşmerkezli → her yerde 1.6 mm duvar
    body = extrude(body_plan, py, -HY - T_LIP, Y_TOP, 1.0)
    xc = HX - R_PLAN                                           # köşe yayının başladığı x (32.8)
    # alt kenarın ortası açık (S Pen, hoparlör, mikrofon); köşelerde fincan gibi sarma kalır
    body = S(body, box(px, py, pz, (-xc, -20, -20), (xc, 20, 0.0)))
    # çene
    chin = box(px, py, pz, (-CHIN_HW, -HY, CHIN_ZMIN), (CHIN_HW, Y_TOP, 1.0), 1.2)
    d = U(body, chin)
    # telefon boşluğu (yukarıdan kayarak girer)
    d = S(d, extrude(cav_plan, py, -HY, HY))
    # ekran penceresi: boşlukla eşmerkezli, dudak her yerde LIP genişliğinde
    win = rrect2(px, pz, (-(HX - LIP), LIP), (HX - LIP, H + 20), R_PLAN - LIP, 0.0)
    win = U(win, rrect2(px, pz, (-xc, -20.0), (xc, R_PLAN + 1.0), 0.0, 0.0))
    d = S(d, extrude(win, py, -HY - 3, -HY + 0.3))
    # kart cebi (telefona doğru açık)
    yb0, yb1 = Y_BACK - 0.3, Y_BACK + CAV_D
    d = S(d, box(px, py, pz, (BX0, yb0, BZ0), (PAD_ROOM, yb1, BZ1), 0.3))
    # kablo kanalı: ped tarafından çeneye
    d = S(d, box(px, py, pz, (-SLOT_HW, yb0, -0.5), (PAD_ROOM, yb1, BZ0 + 0.6), 0.3))
    # fiş yuvası (çenede), üstü kanala açık
    d = S(d, box(px, py, pz, (-SLOT_HW, -2.0, SLOT_ZMIN), (SLOT_HW, yb1, 0.3), 0.25))
    # havalandırma yarıkları (çip üstü)
    for cx in (-22, -18, -14, -10, -6):
        d = S(d, box(px, py, pz, (cx-0.8, yb1-0.5, 7.5), (cx+0.8, Y_TOP+1, 17.5), 0.79))
    # çene tutma oluklarıyla
    for cy in (-2.4, -0.6, 1.2, 3.0, 4.8, 6.6):
        d = S(d, box(px, py, pz, (-CHIN_HW+1.4, cy-0.3, CHIN_ZMIN-1), (CHIN_HW-1.4, cy+0.3, CHIN_ZMIN+0.45), 0.25))
    return d

def build(res):
    xs = np.arange(-HX-T_SIDE-1.5, HX+T_SIDE+1.5, res, dtype=np.float32)
    ys = np.arange(-HY-T_LIP-1.5, Y_TOP+1.5, res, dtype=np.float32)
    zs = np.arange(CHIN_ZMIN-1.5, H+1.5, res, dtype=np.float32)
    vol = np.empty((len(xs), len(ys), len(zs)), np.float32)
    PY, PZ = np.meshgrid(ys, zs, indexing='ij')
    for i, x in enumerate(xs):
        vol[i] = model(np.float32(x), PY, PZ)
    verts, faces, _, _ = marching_cubes(vol, 0.0, spacing=(res, res, res))
    verts += np.array([xs[0], ys[0], zs[0]], np.float32)
    return verts, faces, vol, (xs, ys, zs)

def write_stl(path, v, f):
    tri = v[f]
    n = np.cross(tri[:,1]-tri[:,0], tri[:,2]-tri[:,0])
    n /= np.maximum(np.linalg.norm(n, axis=1, keepdims=True), 1e-12)
    rec = np.zeros(len(f), dtype=[('n','<f4',3),('v','<f4',(3,3)),('a','<u2')])
    rec['n'] = n; rec['v'] = tri
    with open(path, 'wb') as fh:
        fh.write(b'Note20 USB WiFi kizak'.ljust(80, b' '))
        fh.write(struct.pack('<I', len(f)))
        rec.tofile(fh)

if __name__ == '__main__':
    v, f, vol, grid = build(RES)
    # marching_cubes yüz yönü: SDF içi negatif → normaller dışarı bakmalı; kontrol için hacim işareti
    tri = v[f]
    vol6 = np.einsum('ij,ij->i', tri[:,0], np.cross(tri[:,1], tri[:,2])).sum()
    if vol6 < 0: f = f[:, ::-1]
    print('üçgen', len(f), 'hacim cm3', abs(vol6)/6/1000)
    write_stl(sys.argv[2] if len(sys.argv) > 2 else 'kizak.stl', v, f)
    np.save('/tmp/v.npy', v); np.save('/tmp/f.npy', f)
