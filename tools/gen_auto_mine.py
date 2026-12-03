"""生成 TurboMC 自动挖掘 sb3：11x11 水平、7 层向下、真实走位挖掘。

用法：python tools/gen_auto_mine.py
输出：run/config/turbomc/imports/自动挖矿-11x11x7.sb3
"""

import json
import os
import zipfile

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(HERE, "run", "config", "turbomc", "imports", "挖矿.sb3")
OUT = os.path.join(HERE, "run", "config", "turbomc", "imports", "自动挖矿-11x11x7.sb3")

# 可在此调整默认参数；导入 Scratch 后也可直接改同名变量
DEFAULTS = {
    "起点X": 0,
    "起点Y": 64,
    "起点Z": 0,
    "宽X": 11,
    "长Z": 11,
    "层数": 7,
}


class Builder:
    def __init__(self):
        self.blocks = {}
        self.n = 0

    def new(self, opcode, inputs=None, fields=None, shadow=False, top=False, mutation=None):
        self.n += 1
        bid = "b%d" % self.n
        block = {
            "opcode": opcode,
            "next": None,
            "parent": None,
            "inputs": inputs or {},
            "fields": fields or {},
            "topLevel": top,
        }
        if shadow:
            block["shadow"] = True
        if mutation:
            block["mutation"] = mutation
        self.blocks[bid] = block
        return bid

    def link(self, a, b):
        self.blocks[a]["next"] = b
        self.blocks[b]["parent"] = a

    def inp(self, bid, name, value):
        # reporter 积木 ID 以裸字符串传入时必须包成 [1, blockId]，
        # 否则 sb3 schema 校验失败（"inputs.VALUE should be array"）。
        if isinstance(value, str) and value in self.blocks:
            value = [1, value]
        self.blocks[bid]["inputs"][name] = value
        # [1, blockId] 菜单引用 / [2, blockId] 子堆栈：回写 parent
        if isinstance(value, list) and len(value) > 1 and isinstance(value[1], str):
            if value[1] in self.blocks:
                self.blocks[value[1]]["parent"] = bid

    def chain(self, ids):
        for i in range(len(ids) - 1):
            self.link(ids[i], ids[i + 1])
        return ids[0], ids[-1]


b = Builder()

# ---- 变量（挂在 Stage，作为全局变量）----
# ID 必须为纯 ASCII：TurboWarp 对含非 ASCII 的变量 ID 可能降级渲染为文字。
var_ids = {}
variables = {}
_seq = 0
for name, value in DEFAULTS.items():
    _seq += 1
    vid = "var%d" % _seq
    var_ids[name] = vid
    variables[vid] = [name, value]
for name in ("层号", "行号", "列号", "步进", "行步进", "当前Y", "目标X", "目标Z", "最后X", "最后Z"):
    _seq += 1
    vid = "var%d" % _seq
    var_ids[name] = vid
    variables[vid] = [name, 0]


def V(name):
    return [3, var_ids[name], [10, name]]


def N(v):
    return [1, [4, str(v)]]


def T(v):
    return [1, [10, v]]


def setvar(name, value):
    bid = b.new("data_setvariableto", fields={"VARIABLE": [name, var_ids[name]]})
    b.inp(bid, "VALUE", value)
    return bid


def changevar(name, value):
    bid = b.new("data_changevariableby", fields={"VARIABLE": [name, var_ids[name]]})
    b.inp(bid, "VALUE", value)
    return bid


def binop(opcode, a, c, k1="NUM1", k2="NUM2"):
    bid = b.new(opcode)
    b.inp(bid, k1, a)
    b.inp(bid, k2, c)
    return bid


def menu(kind, value):
    return b.new("turbomc_menu_" + kind, fields={kind: [value, None]}, shadow=True)


def keyblk(keyname, statevalue):
    k = menu("keyName", keyname)
    s = menu("keyState", statevalue)
    bid = b.new("turbomc_key")
    b.inp(bid, "KEY", [1, k])
    b.inp(bid, "STATE", [1, s])
    return bid


def move(x, y, z):
    bid = b.new("turbomc_moveToward")
    b.inp(bid, "X", x)
    b.inp(bid, "Y", y)
    b.inp(bid, "Z", z)
    return bid


def look(x, y, z):
    bid = b.new("turbomc_lookAt")
    b.inp(bid, "X", x)
    b.inp(bid, "Y", y)
    b.inp(bid, "Z", z)
    return bid


def dig_at(x, y, z):
    """返回挖一格并走进去的完整积木 ID 列表：瞄准 -> 按住左键 -> 等挖破 -> 松开 -> 走过去。"""
    return [
        look(x, y, z),
        keyblk("mouse.left", "true"),
        b.new("turbomc_breakWait"),
        keyblk("mouse.left", "false"),
        move(x, y, z),
    ]


# ================= 列循环体（每格）=================
col_first, _ = b.chain(dig_at(V("目标X"), V("当前Y"), V("目标Z")) + [
    changevar("列号", V("步进")),
])

# ================= 行循环体（蛇形方向）=================
even_first, _ = b.chain([
    setvar("列号", N(0)),
    setvar("步进", N(1)),
])
odd_first, _ = b.chain([
    setvar("列号", binop("operator_subtract", V("宽X"), N(1))),
    setvar("步进", N(-1)),
])
# 列方向由 (层号 + 行号) 的奇偶决定：偶则 0→宽-1，奇则 宽-1→0。
# 这样每层起点恰好是上一层终点，全程相邻推进，不会出现超距挖不到。
sum_mod = binop(
    "operator_mod",
    binop("operator_add", V("层号"), V("行号")),
    N(2),
    "OPERAND1",
    "OPERAND2",
)
cond_even = binop("operator_equals", sum_mod, N(0), "OPERAND1", "OPERAND2")
if_dir = b.new("control_if")
b.inp(if_dir, "CONDITION", [2, cond_even])
b.inp(if_dir, "SUBSTACK", [2, even_first])
b.inp(if_dir, "SUBSTACK2", [2, odd_first])

rep_col = b.new("control_repeat")
b.inp(rep_col, "TIMES", V("宽X"))
b.inp(rep_col, "SUBSTACK", [2, col_first])

row_first, _ = b.chain([
    setvar("目标Z", binop("operator_add", V("起点Z"), V("行号"))),
    if_dir,
    rep_col,
    changevar("行号", V("行步进")),
])

# ================= 层循环体 =================
# 行方向按层交替：偶层 0→长-1，奇层 长-1→0；与列方向共同构成 3D 蛇形，
# 保证相邻两格始终距离 1，且本层末格 = 下层首格。
cond_layer_even = binop(
    "operator_equals",
    binop("operator_mod", V("层号"), N(2), "OPERAND1", "OPERAND2"),
    N(0),
    "OPERAND1",
    "OPERAND2",
)
rowf_first, _ = b.chain([
    setvar("行号", N(0)),
    setvar("行步进", N(1)),
])
rowb_first, _ = b.chain([
    setvar("行号", binop("operator_subtract", V("长Z"), N(1))),
    setvar("行步进", N(-1)),
])
if_rowdir = b.new("control_if")
b.inp(if_rowdir, "CONDITION", [2, cond_layer_even])
b.inp(if_rowdir, "SUBSTACK", [2, rowf_first])
b.inp(if_rowdir, "SUBSTACK2", [2, rowb_first])

rep_row = b.new("control_repeat")
b.inp(rep_row, "TIMES", V("长Z"))
b.inp(rep_row, "SUBSTACK", [2, row_first])

layer_first, _ = b.chain([
    setvar("当前Y", binop("operator_subtract", V("起点Y"), V("层号"))),
    if_rowdir,
    rep_row,
    changevar("层号", N(1)),
])

# ================= 主脚本 =================
rep_layer = b.new("control_repeat")
b.inp(rep_layer, "TIMES", V("层数"))
b.inp(rep_layer, "SUBSTACK", [2, layer_first])

start_y = binop("operator_add", V("起点Y"), N(1))
main_first, _ = b.chain([
    b.new("event_whenflagclicked", top=True),
    setvar("起点X", N(DEFAULTS["起点X"])),
    setvar("起点Y", N(DEFAULTS["起点Y"])),
    setvar("起点Z", N(DEFAULTS["起点Z"])),
    setvar("宽X", N(DEFAULTS["宽X"])),
    setvar("长Z", N(DEFAULTS["长Z"])),
    setvar("层数", N(DEFAULTS["层数"])),
    setvar("层号", N(0)),
    move(V("起点X"), start_y, V("起点Z")),
    rep_layer,
    b.new("turbomc_log", inputs={"TEXT": T("自动挖掘完成")}),
])

# ================= 写回 sb3 =================
with zipfile.ZipFile(SRC) as z:
    proj = json.loads(z.read("project.json"))
    assets = {n: z.read(n) for n in z.namelist() if n != "project.json"}

stage = next(t for t in proj["targets"] if t.get("isStage"))
sprite = next(t for t in proj["targets"] if not t.get("isStage"))
stage["variables"] = variables
sprite["variables"] = {}
sprite["blocks"] = b.blocks

with zipfile.ZipFile(OUT, "w", zipfile.ZIP_DEFLATED) as z:
    z.writestr("project.json", json.dumps(proj, ensure_ascii=False))
    for name, data in assets.items():
        z.writestr(name, data)

print("生成:", OUT)
print("积木数:", len(b.blocks))
