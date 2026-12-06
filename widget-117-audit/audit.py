#!/usr/bin/env python3
"""
117 桌面组件对齐审计工具（语义级 diff）。

规则（来自 2026-12-06 反思）：
  1. 代码优先：字色/尺寸/可见性/背景，权威只有 117 反编译产物，
     不靠看图猜、不引用自己写的注释。
  2. 先锁基准：dec117full 为唯一基准。
  3. 语义归一化：消除 @id/@+id、fill_parent/match_parent、
     #ffXXXXXX/#XXXXXX、26.0dip/26dp、属性顺序等反编译格式噪声
     —— 这些是伪差异，上次栽过跟头。
  4. 逐处看语义：颜色次数不等于逻辑，必须看调用上下文。

用法：
  python3 audit.py [--dec /path/to/dec117full] [--repo /path/to/qinl-car-git]
退出码：0=全部对齐；1=发现差异。
"""
import argparse, os, re, sys
from collections import Counter

def norm_val(v):
    v = v.replace('fill_parent', 'match_parent').replace('@+id/', '@id/').replace('dip', 'dp')
    v = re.sub(r'(\d+)\.0+(?=\D|$)', r'\1', v)
    v = re.sub(r'#[0-9a-fA-F]{8}',
               lambda m: ('#' + m.group()[3:]) if m.group()[1:3].lower() == 'ff' else m.group().lower(), v)
    v = re.sub(r'#[0-9a-fA-F]{6}', lambda m: m.group().lower(), v)
    return v

def layout_blocks(p):
    s = open(p, encoding='utf-8', errors='replace').read().replace('\r\n', '\n')
    s = re.sub(r'<!--.*?-->', '', s, flags=re.S)
    out = []
    for m in re.finditer(r'<(\w+)([^>]*?)/?>', s):
        attrs = {}
        for am in re.finditer(r'([\w:]+)="([^"]*)"', m.group(2)):
            k = am.group(1).replace('android:', '').replace('tools:', '')
            attrs[k] = norm_val(am.group(2))
        if 'id' in attrs:
            out.append(attrs)
    return out

def attr_multiset(p):
    s = open(p, encoding='utf-8', errors='replace').read().replace('\r\n', '\n')
    s = re.sub(r'<!--.*?-->', '', s, flags=re.S)
    return Counter(norm_val(m.group(2)) for m in re.finditer(r'([\w:]+)="([^"]*)"', s))

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--dec', default='/workspace/downloads/dec117full')
    ap.add_argument('--repo', default='/workspace/qinl-car-git')
    a = ap.parse_args()
    d_lay = os.path.join(a.dec, 'res/layout')
    o_lay = os.path.join(a.repo, 'app/src/main/res/layout')
    d_drw = os.path.join(a.dec, 'res/drawable')
    o_drw = os.path.join(a.repo, 'app/src/main/res/drawable')
    issues = []

    # 1. 布局语义 diff
    files = sorted(f for f in os.listdir(d_lay) if f.startswith('car_widget') and f.endswith('.xml'))
    for f in files:
        da = {x['id']: x for x in layout_blocks(os.path.join(d_lay, f))}
        db = {x['id']: x for x in layout_blocks(os.path.join(o_lay, f))}
        for i in sorted(set(da) | set(db)):
            if i not in db: issues.append(f'[布局] {f} 117有当前缺 {i}'); continue
            if i not in da: issues.append(f'[布局] {f} 当前新增 {i}'); continue
            for k in sorted(set(da[i]) | set(db[i])):
                if da[i].get(k) != db[i].get(k):
                    issues.append(f'[布局] {f} {i}[{k}]: 117={da[i].get(k)} 当前={db[i].get(k)}')

    # 2. drawable 语义 diff（仅共有文件；缺失的报出来单独判断）
    # 已核实为死资源：117 里仅在 R$drawable/public.xml 出现，无任何代码/布局引用
    DEAD = {'ic_w_bt_sup_u.xml', 'ic_w_bt_sup_u_off.xml'}
    ls = {f for f in os.listdir(d_drw) if f.startswith(('ic_w_', 'widget_'))}
    rs = {f for f in os.listdir(o_drw) if f.startswith(('ic_w_', 'widget_'))}
    for f in sorted(ls - rs - DEAD): issues.append(f'[资源] 117有当前缺 {f}（核对是否被引用）')
    for f in sorted(ls & rs):
        if attr_multiset(os.path.join(d_drw, f)) != attr_multiset(os.path.join(o_drw, f)):
            issues.append(f'[资源] {f} 语义不同')

    # 3. colors.xml widget 色值
    def colors(p):
        s = open(p, encoding='utf-8', errors='replace').read().replace('\r\n', '\n')
        s = re.sub(r'<!--.*?-->', '', s, flags=re.S)
        return {m.group(1): norm_val(m.group(2)).lower()
                for m in re.finditer(r'<(?:color|item)\s+name="([^"]+)"[^>]*>(.*?)</(?:color|item)>', s, re.S)
                if m.group(1).startswith('w_')}
    ca = colors(os.path.join(a.dec, 'res/values/colors.xml'))
    cb = colors(os.path.join(a.repo, 'app/src/main/res/values/colors.xml'))
    for k in sorted(set(ca) | set(cb)):
        if ca.get(k) != cb.get(k): issues.append(f'[色值] {k}: 117={ca.get(k)} 当前={cb.get(k)}')

    # 4. 关键运行时逻辑（从 smali 断言，防止再次误删）
    comp = os.path.join(a.dec, 'smali_classes2/com/qinl/car/pub/widget/CarWidgetProvider$Companion.smali')
    kt = os.path.join(a.repo, 'app/src/main/java/com/qinl/car/pub/widget/CarWidgetProvider.kt')
    S = open(comp, encoding='utf-8', errors='replace').read().replace('\r\n', '\n') if os.path.exists(comp) else ''
    K = open(kt, encoding='utf-8', errors='replace').read().replace('\r\n', '\n') if os.path.exists(kt) else ''
    runtime = [
        # 4x2 稳定显示车模+胎压：按用户诉求，不采用 117 的 tiny 隐藏逻辑
        ('胎压常显(不隐藏w_car_box/tire)', None, 'in 1..149' not in K),
        ('胶囊good绿(#1F9E5A)', '-0xe061a6' in S, ('0xFF1F9E5A' in K or '-0xe061a6' in K)),
        ('按钮ask红(#D03030)', '-0x2fcfd0' in S, ('0xFFD03030' in K or '-0x2fcfd0' in K)),
        ('按钮常态深蓝灰(#33415C)', '-0xccbea4' in S, ('0xFF33415C' in K or '-0xccbea4' in K)),
        ('w_st_chg绿字', '-0xe061a6' in S, '-0xe061a6' in K),
    ]
    for name, has117, hascur in runtime:
        if has117 is None:
            if not hascur: issues.append(f'[逻辑] 断言失败：{name}')
        elif has117 and not hascur:
            issues.append(f'[逻辑] 117有当前缺：{name}')

    # 5. 宽屏 6 格新功能（用户 5×2；超出117，属有意新增）自检
    wide = os.path.join(o_lay, 'car_widget_wide.xml')
    if os.path.exists(wide):
        ws = open(wide, encoding='utf-8', errors='replace').read()
        need6 = ['w_cell_5', 'w_lab_5', 'w_val_5', 'w_cell_6', 'w_lab_6', 'w_val_6']
        missing = [x for x in need6 if ('@+id/' + x) not in ws]
        if missing: issues.append(f'[宽屏] car_widget_wide.xml 缺6格id：{missing}')
        cfg = open(os.path.join(a.repo, 'app/src/main/java/com/qinl/car/pub/widget/WidgetCfg.kt'),
                   encoding='utf-8', errors='replace').read()
        if 'DATA_N_WIDE = 6' not in cfg: issues.append('[宽屏] WidgetCfg 缺 DATA_N_WIDE=6')
    else:
        issues.append('[宽屏] 缺 car_widget_wide.xml')

    if issues:
        print(f'发现 {len(issues)} 处差异：')
        for x in issues: print('  ' + x)
        return 1
    print('✅ 全部语义对齐（布局/drawable/色值/关键运行时逻辑）')
    return 0

if __name__ == '__main__':
    sys.exit(main())
