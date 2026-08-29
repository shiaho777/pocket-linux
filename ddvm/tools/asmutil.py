def movz(rd, imm, hw=0):
    return 0xD2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd

def movk(rd, imm, hw=0):
    return 0xF2800000 | (hw << 21) | ((imm & 0xFFFF) << 5) | rd

def mov64(rd, val):
    out = [movz(rd, val & 0xFFFF, 0)]
    for hw in range(1, 4):
        part = (val >> (16 * hw)) & 0xFFFF
        if part:
            out.append(movk(rd, part, hw))
    return out

def msr_key(key, rt):
    op0 = (key >> 16) & 3
    op1 = (key >> 12) & 7
    crn = (key >> 8) & 15
    crm = (key >> 4) & 15
    op2 = key & 7
    enc = (op0 << 14) | (op1 << 11) | (crn << 7) | (crm << 3) | op2
    return 0xD5100000 | (enc << 5) | rt

def mrs_key(key, rt):
    op0 = (key >> 16) & 3
    op1 = (key >> 12) & 7
    crn = (key >> 8) & 15
    crm = (key >> 4) & 15
    op2 = key & 7
    enc = (op0 << 14) | (op1 << 11) | (crn << 7) | (crm << 3) | op2
    return 0xD5300000 | (enc << 5) | rt

def str_w(rt, rn, imm=0):
    return 0xB9000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt

def str_x(rt, rn, imm=0):
    return 0xF9000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt

def ldr_w(rt, rn, imm=0):
    return 0xB9400000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt

def ldr_x(rt, rn, imm=0):
    return 0xF9400000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt

def ldrb(rt, rn, imm=0):
    return 0x39400000 | ((imm & 0xFFF) << 10) | (rn << 5) | rt

def add_imm(rd, rn, imm):
    return 0x91000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rd

def sub_imm(rd, rn, imm):
    return 0xD1000000 | ((imm & 0xFFF) << 10) | (rn << 5) | rd

def b(off):
    return 0x14000000 | (off & 0x03FFFFFF)

def cbz(rt, off):
    return 0x34000000 | ((off & 0x7FFFF) << 5) | rt

def cbnz(rt, off):
    return 0x35000000 | ((off & 0x7FFFF) << 5) | rt

def svc(imm=0):
    return 0xD4000001 | ((imm & 0xFFFF) << 5)

def hlt():
    return 0xD4400000

def eret():
    return 0xD69F03E0

def wfi():
    return 0xD503207F

def isb():
    return 0xD5033FDF

def nop():
    return 0xD503201F

def br(rn):
    return 0xD61F0000 | (rn << 5)

def ret():
    return 0xD65F03C0
