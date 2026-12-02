#!/usr/bin/env python3
"""电脑端独立构建：不依赖原手机目录，不下载游戏，不安装APK，不执行Root后端。"""
from pathlib import Path
import argparse
import hashlib
import json
import os
import shlex
import shutil
import struct
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def require_arm64_elf(path):
    data = path.read_bytes()
    if len(data) < 64 or data[:6] != b'\x7fELF\x02\x01' or struct.unpack_from('<H', data, 18)[0] != 183:
        raise RuntimeError('后端不是little-endian ELF64/AArch64，拒绝打包')
    # 静态后端不能带PT_INTERP；避免在手机上依赖Linux动态加载器。
    offset = struct.unpack_from('<Q', data, 32)[0]
    size, count = struct.unpack_from('<HH', data, 54)
    if size < 4 or offset + size * count > len(data):
        raise RuntimeError('ELF程序头无效')
    if any(struct.unpack_from('<I', data, offset + i * size)[0] == 3 for i in range(count)):
        raise RuntimeError('后端带动态解释器，要求使用-static')


def aligned_zip(resources, dex, destination):
    """给STORED条目补ZIP extra对齐，不改条目内容；本项目没有JNI .so。"""
    with zipfile.ZipFile(resources) as source, zipfile.ZipFile(destination, 'w') as target:
        for item in source.infolist():
            if item.compress_type == zipfile.ZIP_STORED:
                start = target.fp.tell() + 30 + len(item.filename.encode('utf-8')) + len(item.extra)
                padding = (-start) % 4
                if padding:
                    item.extra += struct.pack('<HH', 0xcafe, padding) + bytes(padding)
            target.writestr(item, source.read(item.filename))
        target.writestr('classes.dex', dex.read_bytes(), compress_type=zipfile.ZIP_DEFLATED)
    with zipfile.ZipFile(destination) as check:
        for item in check.infolist():
            if item.compress_type == zipfile.ZIP_STORED:
                with destination.open('rb') as stream:
                    stream.seek(item.header_offset)
                    header = stream.read(30)
                name_len, extra_len = struct.unpack_from('<HH', header, 26)
                if (item.header_offset + 30 + name_len + extra_len) % 4:
                    raise RuntimeError('ZIP条目未4字节对齐：' + item.filename)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk', default=os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT'))
    parser.add_argument('--build-tools', default='35.0.0')
    parser.add_argument('--api', default='35')
    parser.add_argument('--native-cc', default=os.environ.get('NATIVE_CC', 'aarch64-linux-gnu-gcc'))
    parser.add_argument('--native-binary', type=Path, help='使用自行编译的静态ARM64后端，省略则从RootUdp.c编译')
    args = parser.parse_args()
    if not args.sdk:
        parser.error('请设置ANDROID_HOME或传--sdk')
    sdk = Path(args.sdk).expanduser().resolve()
    tools = sdk / 'build-tools' / args.build_tools
    android = sdk / 'platforms' / ('android-' + args.api) / 'android.jar'
    suffix = '.bat' if os.name == 'nt' else ''
    required = [android, tools / ('d8' + suffix), tools / ('apksigner' + suffix),
                tools / ('aapt2.exe' if os.name == 'nt' else 'aapt2')]
    if any(not p.is_file() for p in required):
        raise RuntimeError('SDK不完整：需要platforms/android-%s和build-tools/%s' % (args.api, args.build_tools))
    if not all(shutil.which(x) for x in ('java', 'javac', 'keytool')):
        raise RuntimeError('需要完整JDK，推荐JDK17，并加入PATH')

    build = ROOT / 'build/portable'
    dist = ROOT / 'dist'
    local = ROOT / '.local'
    for directory in (build, dist, local, build / 'tmp'):
        directory.mkdir(parents=True, exist_ok=True)
    os.environ['TMPDIR'] = str(build / 'tmp')
    tempfile.tempdir = str(build / 'tmp')
    log_path = build / 'build.log'
    with log_path.open('w', encoding='utf-8') as log:
        def run(command):
            command = [str(x) for x in command]
            log.write('$ ' + shlex.join(command) + '\n')
            log.flush()
            # 自建调试签名使用公开默认密码；本入口不读取原签名，也不接受发布私钥。
            result = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, timeout=120)
            log.write('exit=%d\n' % result.returncode)
            log.flush()
            if result.returncode:
                raise RuntimeError('命令失败，请查看 ' + str(log_path))

        # 复制至构建目录，绝不把新编译后端写回冻结源码。
        assets = build / 'assets'
        if assets.exists():
            shutil.rmtree(assets)
        shutil.copytree(ROOT / 'src/app/src/main/assets', assets)
        native = assets / 'mf_root_udp'
        if args.native_binary:
            shutil.copy2(args.native_binary.expanduser().resolve(), native)
        else:
            compiler = shlex.split(args.native_cc)
            run(compiler + ['-std=c11', '-O2', '-Wall', '-Wextra', '-Werror', '-static',
                            '-fno-strict-aliasing', '-o', native, ROOT / 'src/native/RootUdp.c'])
        require_arm64_elf(native)

        for name in ('classes', 'dex'):
            directory = build / name
            if directory.exists():
                shutil.rmtree(directory)
            directory.mkdir()
        sources = sorted((ROOT / 'src/app/src/main/java').rglob('*.java'))
        run(['javac', '-encoding', 'UTF-8', '-source', '8', '-target', '8', '-classpath', android,
             '-d', build / 'classes'] + sources)
        classes = build / 'app-classes.jar'
        with zipfile.ZipFile(classes, 'w') as archive:
            for path in sorted((build / 'classes').rglob('*.class')):
                archive.write(path, path.relative_to(build / 'classes').as_posix())
        run([tools / ('d8' + suffix), '--min-api', '26', '--lib', android, '--output', build / 'dex', classes])
        run([required[3], 'link', '-o', build / 'resources.apk', '--manifest',
             ROOT / 'src/app/src/main/AndroidManifest.xml', '-I', android, '-A', assets,
             '--min-sdk-version', '26', '--target-sdk-version', '35'])
        aligned_zip(build / 'resources.apk', build / 'dex/classes.dex', build / 'aligned.apk')
        key = local / 'debug.keystore'
        if not key.exists():
            run(['keytool', '-genkeypair', '-keystore', key, '-storepass', 'android', '-keypass', 'android',
                 '-alias', 'androiddebugkey', '-keyalg', 'RSA', '-keysize', '2048', '-validity', '3650',
                 '-dname', 'CN=Android Debug,O=Android,C=US'])
        apk = dist / 'minifire-udp-skin-v0.21-selfbuild.apk'
        run([tools / ('apksigner' + suffix), 'sign', '--ks', key, '--ks-pass', 'pass:android',
             '--key-pass', 'pass:android', '--ks-key-alias', 'androiddebugkey', '--out', apk, build / 'aligned.apk'])
        run([tools / ('apksigner' + suffix), 'verify', '--verbose', apk])
        run([required[3], 'dump', 'badging', apk])
        manifest = {'apk': apk.name, 'sha256': digest(apk), 'bytes': apk.stat().st_size,
                    'nativeSha256': digest(native), 'javaSourceCount': len(sources),
                    'signing': '新建/本地调试签名，不是原成品签名，不能保证覆盖安装原APK',
                    'scope': '仅编译/封装/签名；没有运行后端或游戏，不等于自编译版本已经实机验收'}
        (dist / 'build-manifest.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        apk.with_name(apk.name + '.sha256').write_text(digest(apk) + '  ' + apk.name + '\n', encoding='utf-8')
    print(json.dumps(manifest, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
