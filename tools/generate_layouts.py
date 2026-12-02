#!/usr/bin/env python3
"""从随包静态布局记录重现运行TSV；默认仅核对，不分析新版本游戏。"""
from pathlib import Path
import argparse
import json

ROOT = Path(__file__).resolve().parents[1]
HEADER = '# mode\tavatar\tsizes\tlegacyReaders; source=ProcessFilterDatas RVA2783648 + recursive field sorting; -2=unknown Delta type'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--write', action='store_true', help='确认静态记录已更新时重写运行TSV')
    args = parser.parse_args()
    profiles = json.loads((ROOT / 'data/avatar-layout-profiles.json').read_text(encoding='utf-8'))
    modes = set()
    rows = [HEADER]
    for profile in profiles:
        mode, avatar = profile['mode'], profile['avatar']
        names, sizes, readers = profile['names'], profile['sizes'], profile['readers']
        if mode in modes or not 0 <= mode <= 17:
            raise ValueError('模式重复/无效')
        modes.add(mode)
        if len(names) != len(sizes) or len(sizes) != len(readers) or len(sizes) != profile['count']:
            raise ValueError('字段表长度不一致')
        if not 168 <= len(sizes) <= 256 or not 41 <= avatar < len(sizes):
            raise ValueError('字段边界无效')
        if names[avatar] != 'PlayerInfo.AvatarSetting' or sizes[avatar] != 132:
            raise ValueError('外观字段不一致')
        if any(size < -2 or size > 4096 for size in sizes):
            raise ValueError('字段宽度超界')
        rows.append('\t'.join([str(mode), str(avatar), ','.join(map(str, sizes)), ','.join(map(str, readers))]))
    if modes != set(range(18)):
        raise ValueError('布局不是完整mode0..17')
    content = ('\n'.join(rows) + '\n').encode('utf-8')
    target = ROOT / 'src/app/src/main/assets/avatar-layouts.tsv'
    if args.write:
        target.write_bytes(content)
        print('已从静态记录写入18种布局；这不是对新游戏的重新取证。')
    elif target.read_bytes() != content:
        raise RuntimeError('布局TSV与静态记录不同；先确认来源，必要时用--write明确重生成')
    else:
        print('18种布局与随包静态记录逐字节一致。')


if __name__ == '__main__':
    main()