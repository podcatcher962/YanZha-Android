# -*- coding: utf-8 -*-
"""言札 APK 构建：WebView 界面 + sherpa-onnx 原生识别，免 Gradle 手工打包。

javac -> d8 -> aapt2 -> 合并 dex/.so -> zipalign -> apksigner
用法：python build.py [--abi arm64-v8a]
"""
import os
import shutil
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
AB = r'D:\Workuddy\android-build'
JDK = os.path.join(AB, 'dl', 'jdk-17.0.13+11')
SDK = os.path.join(AB, 'sdk')
BT = os.path.join(SDK, 'build-tools', '34.0.0')
ANDROID_JAR = os.path.join(SDK, 'platforms', 'android-34', 'android.jar')
KS = os.path.join(AB, 'lanlan.keystore')
KS_PASS = 'lanlan2026'

JAVA = os.path.join(JDK, 'bin', 'java.exe')
JAVAC = os.path.join(JDK, 'bin', 'javac.exe')
AAPT2 = os.path.join(BT, 'aapt2.exe')
D8 = os.path.join(BT, 'd8.bat')
ZIPALIGN = os.path.join(BT, 'zipalign.exe')
APKSIGNER = os.path.join(BT, 'apksigner.bat')

SHERPA = r'D:\Workuddy\_tools\sherpa_android'
AAR_DIR = os.path.join(SHERPA, 'aar')
CLASSES_JAR = os.path.join(AAR_DIR, 'classes.jar')
KOTLIN_JAR = os.path.join(SHERPA, 'kotlin-stdlib.jar')
JNI_DIR = os.path.join(AAR_DIR, 'jni')

MODEL_SRC = r'D:\Workuddy\2026-11-06-16-19-16\_tools\dl\asr\sherpa-onnx-paraformer-zh-small-2024-03-09'
PRO_MODEL_SRC = (r'D:\Workuddy\2026-11-06-16-19-16\_tools\dl\asr'
                 r'\sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17')
PUNCT_SRC = (r'D:\Workuddy\2026-11-06-16-19-16\_tools\dl\punct'
             r'\sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12-int8')

# 增强版：模型换成 SenseVoice Small（自带标点，不再打 punct 包）
PRO = False

PKG = 'com.lanlan.yanzha'
NAME = 'YanZha'
WD = os.path.join(HERE, 'build')
OUT = os.path.join(HERE, 'dist')


def sh(cmd, quiet=False):
    r = subprocess.run(cmd, capture_output=True)
    out = r.stdout.decode('utf-8', 'replace') + r.stderr.decode('utf-8', 'replace')
    if r.returncode != 0:
        print('FAIL:', ' '.join(cmd)[:200])
        print(out[:2000])
        raise SystemExit(1)
    if not quiet:
        pass
    return out


def make_icon(path):
    from PIL import Image, ImageDraw
    n = 432
    im = Image.new('RGBA', (n, n), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle([0, 0, n - 1, n - 1], radius=96, fill=(21, 101, 192, 255))
    # 声波：五根竖条，中间高两侧低
    bars = [(0.30, 0.34), (0.40, 0.52), (0.50, 0.72), (0.60, 0.52), (0.70, 0.34)]
    w = int(n * 0.048)
    for cx, hh in bars:
        x = n * cx - w / 2
        y0 = n / 2 - n * hh / 2
        y1 = n / 2 + n * hh / 2
        d.rounded_rectangle([x, y0, x + w, y1], radius=w / 2, fill=(255, 255, 255, 255))
    os.makedirs(os.path.dirname(path), exist_ok=True)
    im.save(path)
    return path


def _link(src, dst):
    """同一块盘上直接硬链接，省掉 150~230 MB 的复制时间。"""
    if os.path.exists(dst):
        os.remove(dst)
    try:
        os.link(src, dst)
    except Exception:
        shutil.copy2(src, dst)


def stage_assets():
    """把这次要打的资源拼到 build/assets 下：标准版与增强版只带自己需要的文件。"""
    src = os.path.join(HERE, 'assets')
    dst = os.path.join(WD, 'assets')
    mdir = os.path.join(dst, 'models')
    if os.path.isdir(dst):
        shutil.rmtree(dst)
    os.makedirs(mdir)
    for f in sorted(os.listdir(src)):
        p = os.path.join(src, f)
        if os.path.isfile(p):
            _link(p, os.path.join(dst, f))
        elif os.path.isdir(p) and f != 'models':
            shutil.copytree(p, os.path.join(dst, f))
    msrc = PRO_MODEL_SRC if PRO else MODEL_SRC
    _link(os.path.join(msrc, 'model.int8.onnx'), os.path.join(mdir, 'model.int8.onnx'))
    _link(os.path.join(msrc, 'tokens.txt'), os.path.join(mdir, 'tokens.txt'))
    if not PRO:
        _link(os.path.join(PUNCT_SRC, 'model.int8.onnx'), os.path.join(mdir, 'punct.int8.onnx'))
    with open(os.path.join(mdir, 'meta.txt'), 'w', encoding='utf-8') as f:
        f.write('sense_voice\n' if PRO else 'paraformer\n')
    for f in sorted(os.listdir(mdir)):
        print('  %-18s %6.1f MB' % (f, os.path.getsize(os.path.join(mdir, f)) / 1048576.0))


def build(abis):
    for t in [JAVA, JAVAC, AAPT2, D8, ZIPALIGN, APKSIGNER, ANDROID_JAR, CLASSES_JAR, KOTLIN_JAR]:
        if not os.path.exists(t):
            print('缺少工具:', t)
            raise SystemExit(1)

    print('[1/8] 准备资源与图标')
    icon = make_icon(os.path.join(HERE, 'tpl', 'res', 'mipmap-xxxhdpi', 'ic_launcher.png'))
    print('  图标', icon)

    if os.path.isdir(WD):
        shutil.rmtree(WD)
    os.makedirs(WD)
    stage_assets()

    print('[2/8] javac')
    cls_dir = os.path.join(WD, 'classes')
    os.makedirs(cls_dir)
    srcs = []
    for dp, dn, fn in os.walk(os.path.join(HERE, 'tpl', 'src')):
        for f in fn:
            if f.endswith('.java'):
                srcs.append(os.path.join(dp, f))
    sh([JAVAC, '-source', '8', '-target', '8', '-encoding', 'UTF-8',
        '-classpath', ANDROID_JAR + os.pathsep + CLASSES_JAR + os.pathsep + KOTLIN_JAR,
        '-d', cls_dir] + srcs)
    n = sum(1 for dp, dn, fn in os.walk(cls_dir) for f in fn if f.endswith('.class'))
    print('  %d 个 class' % n)

    print('[3/8] d8 -> dex')
    dex_dir = os.path.join(WD, 'dex')
    os.makedirs(dex_dir)
    cls_files = sorted(os.path.join(dp, f) for dp, dn, fn in os.walk(cls_dir)
                       for f in fn if f.endswith('.class'))
    sh([D8, '--release', '--lib', ANDROID_JAR, '--min-api', '24',
        '--output', dex_dir] + cls_files + [CLASSES_JAR, KOTLIN_JAR])
    dexes = [f for f in os.listdir(dex_dir) if f.endswith('.dex')]
    print('  dex: %s' % ', '.join('%s %.1fMB' % (d, os.path.getsize(os.path.join(dex_dir, d)) / 1048576.0) for d in dexes))

    print('[4/8] aapt2 资源')
    res_dir = os.path.join(HERE, 'tpl', 'res')
    reszip = os.path.join(WD, 'res.zip')
    sh([AAPT2, 'compile', '--dir', res_dir, '-o', reszip])

    print('[5/8] aapt2 link')
    base = os.path.join(WD, 'base.apk')
    assets = os.path.join(WD, 'assets')
    # 增强版换桌面名称，装在同一台手机上时能看出来是哪个包
    man = os.path.join(HERE, 'tpl', 'AndroidManifest.xml')
    if PRO:
        txt = open(man, encoding='utf-8').read().replace(
            'android:label="言札"', 'android:label="言札 增强版"')
        man = os.path.join(WD, 'AndroidManifest.xml')
        open(man, 'w', encoding='utf-8', newline='').write(txt)
    # -0: 模型与词表不压缩，native 直接 mmap，避免解压到内存
    sh([AAPT2, 'link', '-o', base,
        '--manifest', man,
        '-I', ANDROID_JAR, '-A', assets,
        '-0', 'onnx', '-0', 'txt',
        '--auto-add-overlay', reszip])

    print('[6/8] 合并 dex 与原生库')
    with zipfile.ZipFile(base, 'a', zipfile.ZIP_STORED) as z:
        z.write(os.path.join(dex_dir, 'classes.dex'), 'classes.dex')
        for abi in abis:
            d = os.path.join(JNI_DIR, abi)
            if not os.path.isdir(d):
                print('  跳过（无此 ABI）:', abi)
                continue
            for f in sorted(os.listdir(d)):
                if f.endswith('.so'):
                    p = os.path.join(d, f)
                    z.write(p, 'lib/%s/%s' % (abi, f))
                    print('  lib/%s/%-30s %.1f MB' % (abi, f, os.path.getsize(p) / 1048576.0))

    print('[7/8] zipalign')
    aligned = os.path.join(WD, 'aligned.apk')
    sh([ZIPALIGN, '-f', '-p', '4', base, aligned])

    print('[8/8] 签名')
    os.makedirs(OUT, exist_ok=True)
    fname = 'YanZha-Pro.apk' if PRO else 'YanZha.apk'
    if abis != ['arm64-v8a']:
        fname = 'YanZha-%s%s.apk' % ('Pro-' if PRO else '', '-'.join(abis))
    final = os.path.join(OUT, fname)
    sh([APKSIGNER, 'sign', '--ks', KS, '--ks-pass', 'pass:' + KS_PASS,
        '--out', final, aligned])
    v = sh([APKSIGNER, 'verify', '--print-certs', final])
    size = os.path.getsize(final)
    print('=' * 56)
    print('✓ %s  %.1f MB' % (final, size / 1048576.0))
    print('  签名 %s' % ('OK' if 'Signer #1' in v else 'FAIL'))
    return final


if __name__ == '__main__':
    abis = ['arm64-v8a']
    if '--abi' in sys.argv:
        abis = sys.argv[sys.argv.index('--abi') + 1].split(',')
    if '--variant' in sys.argv:
        PRO = sys.argv[sys.argv.index('--variant') + 1] == 'pro'
        print('变体：%s' % ('增强版 SenseVoice' if PRO else '标准版 Paraformer'))
    build(abis)
