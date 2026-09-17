
import struct
from pathlib import Path

def movz(rd, imm, hw=0): return 0xD2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd
def movk(rd, imm, hw=0): return 0xF2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd
def movz_w(rd, imm): return 0x52800000 | ((imm & 0xFFFF) << 5) | rd
def movk_w(rd, imm, hw): return 0x72800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd
def strb(rt, rn, imm=0): return 0x39000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt
def strh(rt, rn, imm=0): return 0x79000000 | (((imm // 2) & 0xFFF) << 10) | (rn << 5) | rt
def str_w(rt, rn, imm=0): return 0xB9000000 | (((imm // 4) & 0xFFF) << 10) | (rn << 5) | rt
def str_x(rt, rn, imm=0): return 0xF9000000 | (((imm // 8) & 0xFFF) << 10) | (rn << 5) | rt
def ldrb(rt, rn, imm=0): return 0x39400000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt
def ldrh(rt, rn, imm=0): return 0x79400000 | (((imm // 2) & 0xFFF) << 10) | (rn << 5) | rt
def ldr_w(rt, rn, imm=0): return 0xB9400000 | (((imm // 4) & 0xFFF) << 10) | (rn << 5) | rt
def ldr_x(rt, rn, imm=0): return 0xF9400000 | (((imm // 8) & 0xFFF) << 10) | (rn << 5) | rt
def add_w(rd, rn, imm): return 0x11000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rd
def add_x(rd, rn, imm): return 0x91000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rd
def lsr_x(rd, rn, imm): return 0xD340FC00 | ((imm & 0x3F) << 16) | (rn << 5) | rd
def hlt(): return 0xD4400000

# field splices on clang-assembled bases
def set_rn(w, r): return (w & ~0x3E0) | (r << 5)
def set_rt(w, r): return (w & ~0x1F) | r
def set_rs(w, r): return (w & ~0x1F0000) | (r << 16)
def set_rt2(w, r): return (w & ~0x7C00) | (r << 10)
def set_imm9(w, v): return (w & ~0x1FF000) | ((v & 0x1FF) << 12)

code = []
def emit(w): code.append(w)

# x28 = UART (0x09000000), x27 = data buffer (0x81000000), x26 = slot ptr
emit(movz(28, 0)); emit(movk(28, 0x900, 1))
emit(movz(27, 0)); emit(movk(27, 0x8100, 1))

def out_r(reg): emit(strb(reg, 28, 0))
def store8(off, val): emit(movz_w(9, val)); emit(strb(9, 27, off))
def store16(off, val): emit(movz_w(9, val)); emit(strh(9, 27, off))
def store32(off, val):
    emit(movz_w(9, val & 0xFFFF)); emit(movk_w(9, (val >> 16) & 0xFFFF, 1))
    emit(str_w(9, 27, off))
def store64(off, val):
    emit(movz(9, val & 0xFFFF))
    for hw in (1, 2, 3): emit(movk(9, (val >> (16 * hw)) & 0xFFFF, hw))
    emit(str_x(9, 27, off))
def setptr(reg, off): emit(add_x(reg, 27, off))

# ---------------- LDAPR (all sizes; no offset field — store at [x27]) ------
store8(0, 0x41)
emit(0x38BFC368)          # ldaprb w8, [x27]
out_r(8)                  # 'A'
store16(0, 0x42)
emit(0x78BFC368)          # ldaprh w8, [x27]
out_r(8)                  # 'B'
store32(0, 0x43)
emit(0xB8BFC368)          # ldapr w8, [x27]
out_r(8)                  # 'C'
store64(0, 0x44)
emit(0xF8BFC368)          # ldapr x8, [x27]
out_r(8)                  # 'D'

# ---------------- LDAPUR/STLUR (unscaled, imm9 at 20:12) -------------------
store8(16, 0x45)
emit(set_imm9(0x19404368, 16))   # ldapurb w8, [x27, #16]
out_r(8)                  # 'E'
store16(18, 0x0046)
emit(set_imm9(0x59404368, 18))   # ldapurh w8, [x27, #18]
out_r(8)                  # 'F'
store16(20, 0x8047)
emit(set_imm9(0x59804368, 20))   # ldapursh x8, [x27, #20] (sign->64)
emit(lsr_x(9, 8, 63)); emit(add_w(9, 9, 0x2F)); out_r(9)   # '0' if sign-ext
out_r(8)                  # 'G'
store32(24, 0x80000048)
emit(set_imm9(0x999F8368, 24))   # ldapursw x8, [x27, #24] (sign->64)
emit(lsr_x(9, 8, 63)); emit(add_w(9, 9, 0x2F)); out_r(9)   # '0'
out_r(8)                  # 'H'
emit(movz_w(8, 0x49))
emit(set_imm9(0x19004368, 28))   # stlurb w8, [x27, #28]
emit(ldrb(8, 27, 28)); out_r(8)  # 'I'
emit(movz_w(8, 0x4A))
emit(set_imm9(0x59004368, 30))   # stlurh w8, [x27, #30]
emit(ldrh(8, 27, 30)); out_r(8)  # 'J'
emit(movz_w(8, 0x4B))
emit(set_imm9(0x99004368, 32))   # stlur w8, [x27, #32]
emit(ldr_w(8, 27, 32)); out_r(8) # 'K'
emit(movz(8, 0x4C))
emit(set_imm9(0xD9008368, 40))   # stlur x8, [x27, #40]
emit(ldr_x(8, 27, 40)); out_r(8) # 'L'

# ---------------- LDXR*/STXR* ---------------------------------------------
store8(48, 0x4D)
# exclusive ops carry no offset — point x26 at the slot
setptr(26, 48)
emit(set_rn(0x085F7F68, 26))     # ldxrb w8, [x26]
out_r(8)                  # 'M'
emit(movz_w(10, 0x4E))
emit(set_rn(0x08097F6A, 26))     # stxrb w9, w10, [x26] (reservation held)
emit(add_w(9, 9, 0x30)); out_r(9)  # status '0'
emit(ldrb(8, 26, 0)); out_r(8)   # 'N'
emit(set_rn(0x08097F6A, 26))     # stxrb again -> cleared -> fails
emit(add_w(9, 9, 0x30)); out_r(9)  # '1'
store16(50, 0x4F)
setptr(26, 50)
emit(set_rn(0x485F7F68, 26))     # ldxrh w8, [x26]
out_r(8)                  # 'O'
emit(set_rn(0x48097F6A, 26))     # stxrh w9, w10, [x26]
emit(add_w(9, 9, 0x30)); out_r(9)  # '0'
store32(52, 0x50)
setptr(26, 52)
emit(set_rn(0x885F7F68, 26))     # ldxr w8, [x26]
out_r(8)                  # 'P'
emit(set_rn(0x88097F6A, 26))     # stxr w9, w10, [x26]
emit(add_w(9, 9, 0x30)); out_r(9)  # '0'
store64(56, 0x51)
setptr(26, 56)
emit(set_rn(0xC85FFF68, 26))     # ldaxr x8, [x26]
out_r(8)                  # 'Q'
emit(set_rn(0xC809FF6A, 26))     # stlxr w9, x10, [x26]
emit(add_w(9, 9, 0x30)); out_r(9)  # '0'
# Rt2!=11111 store encoding from kernelcache text — silicon executes as stxrb
emit(set_rn(0x085F7F68, 26))             # ldxrb w8, [x26] (re-arm)
emit(set_rt2(set_rn(0x08097F6A, 26), 0x1D))  # stxrb w9, w10, [x26], Rt2=0x1D
emit(add_w(9, 9, 0x30)); out_r(9)  # '0' if tolerated

# ---------------- LDXP/STXP ------------------------------------------------
store64(64, 0x5252)
setptr(26, 64)
emit(set_rn(0xC87FA768, 26))     # ldaxp x8, x9, [x26]
out_r(8)                  # 'R'
emit(movz(12, 0x53)); emit(movz(13, 0x53))
emit(set_rn(0xC82BB76C, 26))     # stlxp w11, x12, x13, [x26]
emit(add_w(11, 11, 0x30)); out_r(11)  # '0'
emit(ldr_x(8, 26, 8)); out_r(8)  # 'S'

# ---------------- CAS -------------------------------------------------------
store32(72, 0x54)
setptr(26, 72)
emit(movz_w(8, 0x54)); emit(movz_w(9, 0x55))
emit(set_rn(0x88A87F69, 26))     # cas w8, w9, [x26]
out_r(8)                  # old 'T'
emit(ldr_w(8, 26, 0)); out_r(8)  # 'U'
emit(movz_w(8, 0x30))            # expected mismatch
emit(set_rn(0x88A87F69, 26))
out_r(8)                  # rs gets old 'U'
emit(ldr_w(8, 26, 0)); out_r(8)  # still 'U'
store8(76, 0x56)
setptr(26, 76)
emit(movz_w(8, 0x56)); emit(movz_w(9, 0x57))
emit(set_rn(0x08A87F69, 26))     # casb w8, w9, [x26]
emit(ldrb(8, 26, 0)); out_r(8)   # 'W'
store16(78, 0x58)
setptr(26, 78)
emit(movz_w(8, 0x58)); emit(movz_w(9, 0x59))
emit(set_rn(0x48E87F69, 26))     # casalh w8, w9, [x26]
emit(ldrh(8, 26, 0)); out_r(8)   # 'Y'

# ---------------- CASP ------------------------------------------------------
store64(80, 0x5A); store64(88, 0x5B)
setptr(26, 80)
emit(movz(8, 0x5A)); emit(movz(9, 0x5B))
emit(movz(10, 0x5C)); emit(movz(11, 0x5D))
emit(set_rn(0x48287F6A, 26))     # casp x8,x9,x10,x11,[x26]
out_r(8)                  # old lo 'Z'
out_r(9)                  # old hi '['
emit(ldr_x(8, 26, 0)); out_r(8)  # '\'
emit(ldr_x(8, 26, 8)); out_r(8)  # ']'
emit(movz(8, 0x30)); emit(movz(9, 0x30))  # expected mismatch
emit(set_rn(0x48287F6A, 26))
out_r(8)                  # old lo '\'
emit(ldr_x(8, 26, 0)); out_r(8)  # still '\'
store32(96, 0x5E); store32(100, 0x5F)
setptr(26, 96)
emit(movz_w(8, 0x5E)); emit(movz_w(9, 0x5F))
emit(movz_w(10, 0x60)); emit(movz_w(11, 0x61))
emit(set_rn(0x08287F6A, 26))     # casp w8,w9,w10,w11,[x26]
emit(ldr_w(8, 26, 0)); out_r(8)  # '`'

# ---------------- SWP / LDADD / min-max ------------------------------------
store32(104, 0x62)
setptr(26, 104)
emit(movz_w(8, 0x63))
emit(set_rn(0xB8288349, 26))     # swp w8, w9, [x26]
out_r(9)                  # old 'b'
emit(ldr_w(8, 26, 0)); out_r(8)  # 'c'
store32(108, 0x64)
setptr(26, 108)
emit(movz_w(8, 1))
emit(set_rn(0xB8280349, 26))     # ldadd w8, w9, [x26]
out_r(9)                  # old 'd'
emit(ldr_w(8, 26, 0)); out_r(8)  # 'e'
store8(112, 0x30)
setptr(26, 112)
emit(movz_w(8, 2))
emit(set_rn(0x38280349, 26))     # ldaddb w8, w9, [x26]
emit(ldrb(8, 26, 0)); out_r(8)   # '2'
store32(116, 5)
setptr(26, 116)
emit(movz_w(8, 9))
emit(set_rn(0xB8284349, 26))     # ldsmax w8, w9, [x26]
emit(ldr_w(8, 26, 0)); emit(add_w(8, 8, 0x2B)); out_r(8)  # 9+0x2B='4'
store32(120, 5)
setptr(26, 120)
emit(movz_w(8, 9))
emit(set_rn(0xB8287349, 26))     # ldumin w8, w9, [x26]
emit(ldr_w(8, 26, 0)); emit(add_w(8, 8, 0x2B)); out_r(8)  # 5+0x2B='0'
store32(124, 0x36)
setptr(26, 124)
emit(movz_w(8, 0x09))
emit(set_rn(0xB8282349, 26))     # ldeor w8, w9, [x26]
emit(ldr_w(8, 26, 0)); out_r(8)  # 0x36^0x09='?'
store32(128, 0x36)
setptr(26, 128)
emit(movz_w(8, 0x09))
emit(set_rn(0xB8283349, 26))     # ldset w8, w9, [x26]
emit(ldr_w(8, 26, 0)); out_r(8)  # 0x36|0x09='?'
store32(132, 0x36)
setptr(26, 132)
emit(movz_w(8, 0x30))
emit(set_rn(0xB8281349, 26))     # ldclr w8, w9, [x26]
emit(ldr_w(8, 26, 0)); emit(add_w(8, 8, 0x30)); out_r(8)  # 6+0x30='6'

# ---------------- ADC/SBC carry chain --------------------------------------
emit(movz(8, 5)); emit(movz(9, 3))
emit(0xEB09011F)          # cmp x8, x9 -> C=1 (5>=3)
emit(0x1A1F03EA)          # adc w10, wzr, wzr -> 0+0+1 = 1
emit(add_w(10, 10, 0x2F)); out_r(10)  # '0'
emit(0x5A09010B)          # sbc w11, w8, w9 -> 5-3-0 = 2
emit(add_w(11, 11, 0x30)); out_r(11)  # '2'
emit(0xEB08013F)          # cmp x9, x8 -> C=0 (3<5)
emit(0x5A09010B)          # sbc w11, w8, w9 -> 5-3-1 = 1
emit(add_w(11, 11, 0x30)); out_r(11)  # '1'
emit(0x3A1F03EC)          # adcs w12, wzr, wzr -> 0 (C=0), sets flags
emit(add_w(12, 12, 0x30)); out_r(12)  # '0'
emit(0xEB09011F)          # cmp x8, x9 -> C=1
emit(0x7A09010D)          # sbcs w13, w8, w9 -> 5-3-0 = 2, sets flags
emit(add_w(13, 13, 0x30)); out_r(13)  # '2'
emit(0xEB08013F)          # cmp x9, x8 -> C=0
emit(0xDA0803EE)          # sbc x14, xzr, x8 -> 0-5-1 = -6 (NGC)
emit(lsr_x(15, 14, 63)); emit(add_w(15, 15, 0x30)); out_r(15)  # '1' (neg)

emit(hlt())
out_path = Path(__file__).resolve().parents[1] / "guest" / "atomic.bin"
out_path.write_bytes(b"".join(struct.pack("<I", w) for w in code))
print("wrote atomic.bin", len(code) * 4)
