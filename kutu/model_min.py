"""
Minimal tasarım: yanları sarmayan küçük sırt kapsülü + çene.
Telefona çift taraflı jel (nano) bantla tutturulur; fiş porta girer.
Koordinatlar model.py ile aynı (x en, y kalınlık, z boy; alt kenar z=0).
"""
import numpy as np, sys
import model as M
from model import box, rrect2, extrude, U, S

HY, Y_BACK, Y_TOP = M.HY, M.Y_BACK, M.Y_TOP
CAV_D = M.CAV_D
yb0, yb1 = Y_BACK - 0.3, Y_BACK + CAV_D

# kart ortalanmış, yatay; pedli uç sağda
BX0 = -(M.BRD_L + 0.6) / 2          # -23.3
BX1 = -BX0                          # +23.3
PAD_ROOM = BX1 + 2.9                # ped/direnç lehimi için ek yer → 26.2
BZ0, BZ1 = 2.6, 2.6 + M.BRD_W + 0.6 # 2.6 .. 21.6
WALL = 1.8
POD_X = PAD_ROOM + WALL             # 28.0 (simetrik)
POD_Z1 = BZ1 + WALL                 # 23.4

def model(px, py, pz):
    # kapsül: sırtta, köşeleri yuvarlak, kenarları 1 mm pahlı
    plan = rrect2(px, pz, (-POD_X, 0.0), (POD_X, POD_Z1), 2.0, 4.0)
    pod = extrude(plan, py, Y_BACK - 0.6, Y_TOP, 1.0)
    chin = box(px, py, pz, (-M.CHIN_HW, -HY, M.CHIN_ZMIN), (M.CHIN_HW, Y_TOP, 1.0), 1.2)
    d = U(pod, chin)
    # telefon gövdesi (boşluklu)
    d = S(d, box(px, py, pz, (-M.HX, -HY, 0.0), (M.HX, HY, 300)))
    # kart cebi, kanal, fiş yuvası
    d = S(d, box(px, py, pz, (BX0, yb0 - 1, BZ0), (PAD_ROOM, yb1, BZ1), 0.3))
    d = S(d, box(px, py, pz, (-M.SLOT_HW, yb0 - 1, -0.5), (PAD_ROOM, yb1, BZ0 + 0.6), 0.3))
    d = S(d, box(px, py, pz, (-M.SLOT_HW, -2.0, M.SLOT_ZMIN), (M.SLOT_HW, yb1, 0.3), 0.25))
    # havalandırma
    for cx in (-10, -6, -2, 2, 6, 10):
        d = S(d, box(px, py, pz, (cx - 0.8, yb1 - 0.5, 7.0), (cx + 0.8, Y_TOP + 1, 17.0), 0.79))
    # çene tutma olukları
    for cy in (-2.4, -0.6, 1.2, 3.0, 4.8, 6.6):
        d = S(d, box(px, py, pz, (-M.CHIN_HW + 1.4, cy - 0.3, M.CHIN_ZMIN - 1), (M.CHIN_HW - 1.4, cy + 0.3, M.CHIN_ZMIN + 0.45), 0.25))
    return d

if __name__ == '__main__':
    res = float(sys.argv[1]) if len(sys.argv) > 1 else 0.15
    M.model = model
    M.HX_SAVE = M.HX
    xs0 = -POD_X - 2
    import numpy as np
    from skimage.measure import marching_cubes
    xs = np.arange(-POD_X - 2, POD_X + 2, res, dtype=np.float32)
    ys = np.arange(-HY - 2, Y_TOP + 1.5, res, dtype=np.float32)
    zs = np.arange(M.CHIN_ZMIN - 1.5, POD_Z1 + 1.5, res, dtype=np.float32)
    vol = np.empty((len(xs), len(ys), len(zs)), np.float32)
    PY, PZ = np.meshgrid(ys, zs, indexing='ij')
    for i, x in enumerate(xs):
        vol[i] = model(np.float32(x), PY, PZ)
    v, f, _, _ = marching_cubes(vol, 0.0, spacing=(res, res, res))
    v += np.array([xs[0], ys[0], zs[0]], np.float32)
    tri = v[f]
    vol6 = np.einsum('ij,ij->i', tri[:, 0], np.cross(tri[:, 1], tri[:, 2])).sum()
    if vol6 < 0: f = f[:, ::-1]
    print('üçgen', len(f), 'hacim cm3', abs(vol6) / 6 / 1000)
    M.write_stl(sys.argv[2] if len(sys.argv) > 2 else 'minimal.stl', v, f)
    np.save('/tmp/f.npy', f)
