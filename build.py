# -*- coding: utf-8 -*-
"""言札 安卓版构建脚本：WebView 界面 + sherpa-onnx 原生识别，不依赖 Gradle。

流程：javac -> d8 -> aapt2 -> 合并 dex/.so -> zipalign -> apksigner

用法
----
    python build.py                 # 打 arm64-v8a（现有安卓手机都是这个）
    python build.py --abi x86_64    # 打模拟器用的（MuMu / 夜神）

需要准备三样东西，都通过环境变量指定（也可以改下面的 DEFAULT 常量）：

    YANZHA_BUILD_HOME  JDK 17 + Android SDK + build-tools 34 的根目录
                       目录结构：dl/jdk-17.0.13+11、sdk/build-tools/34.0.0、
                       sdk/platforms/android-34、lanlan.keystore
    YANZHA_SHERPA      sherpa-onnx 安卓预编译包解出来的目录
                       需要 aar/classes.jar、aar/jni/<abi>/*.so、kotlin-stdlib.jar
    YANZHA_MODEL_DIR   模型目录：model.int8.onnx、tokens.txt、punct.int8.onnx
                       （下载与转换方法见 README「自己打包」一节）

签名可选：设 YANZHA_KS 指向 keystore、YANZHA_KS_PASS 给密码；
没设就只产出一个未签名的 apk，自己用 apksigner 签。
"""
import os
import shutil
import subprocess
import sys
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))

AB = os.environ.get('YANZHA_BUILD_HOME', os.path.expanduser('~/android-build'))
JDK = os.path.join(AB, 'dl', 'jdk-17.0.13+11')
SDK = os.path.join(AB, 'sdk')
BT = os.path.join(SDK, 'build-tools', '34.0.0')
ANDROID_JAR = os.path.join(SDK, 'platforms', 'android-34', 'android.jar')

KS = os.environ.get('YANZHA_KS', os.path.join(AB, 'lanlan.keystore'))
KS_PASS = os.environ.get('YANZHA_KS_PASS', '')

JAVA = os.path.join(JDK, 'bin', 'java.exe')
JAVAC = os.path.join(JDK, 'bin', 'javac.exe')
AAPT2 = os.path.join(BT, 'aapt2.exe')
D8 = os.path.join(BT, 'd8.bat')
ZIPALIGN = os.path.join(BT, 'zipalign.exe')
APKSIGNER = os.path.join(BT, 'apksigner.bat')

SHERPA = os.environ.get('YANZHA_SHERPA', os.path.join(HERE, 'vendor', 'sherpa_android'))
AAR_DIR = os.path.join(SHERPA, 'aar')
CLASSES_JAR = os.path.join(AAR_DIR, 'classes.jar')
KOTLIN_JAR = os.path.join(SHERPA, 'kotlin-stdlib.jar')
JNI_DIR = os.path.join(AAR_DIR, 'jni')

MODEL_DIR = os.environ.get('YANZHA_MODEL_DIR', os.path.join(HERE, 'models'))

# (模型目录里的文件名, 打进 assets/models 后的名字)
ASSETS_MAP = [
    ('model.int8.onnx', 'model.int8.onnx'),
    ('tokens.txt', 'tokens.txt'),
    ('punct.int8.onnx', 'punct.int8.onnx'),
]

PKG = 'com.lanlan.yanzha'
WD = os.path.join(HERE, 'build')
OUT = os.path.join(HERE, 'dist')


def sh(cmd):
    r = subprocess.run(cmd, capture_output=True)
    out = r.stdout.decode('utf-8', 'replace') + r.stderr.decode('utf-8', 'replace')
    if r.returncode != 0:
        print('FAIL:', ' '.join(cmd)[:200])
        print(out[:2000])
        raise SystemExit(1)
    return out


def make_icon(path):
    """图标已随仓库提供就不动它；缺了才生成，避免无谓依赖 Pillow。"""
    if os.path.exists(path):
        return path
    from PIL import Image, ImageDraw
    n = 432
    im = Image.new('RGBA', (n, n), (0, 0, 0, 0))
    d = ImageDraw.Draw(im)
    d.rounded_rectangle([0, 0, n - 1, n - 1], radius=96, fill=(21, 101, 192, 255))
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


def prep_assets():
    dst = os.path.join(HERE, 'assets', 'models')
    os.makedirs(dst, exist_ok=True)
    for src_name, dst_name in ASSETS_MAP:
        s = os.path.join(MODEL_DIR, src_name)
        d = os.path.join(dst, dst_name)
        if not os.path.exists(s):
            print('缺少模型文件:', s)
            print('模型不在仓库里（体积太大），下载方法见 README「自己打包」。')
            raise SystemExit(1)
        if not os.path.exists(d) or os.path.getsize(d) != os.path.getsize(s):
            shutil.copy2(s, d)
            print('  拷入模型 %-18s %.1f MB' % (dst_name, os.path.getsize(d) / 1048576.0))


def build(abis):
    for t in [JAVA, JAVAC, AAPT2, D8, ZIPALIGN, APKSIGNER, ANDROID_JAR, CLASSES_JAR, KOTLIN_JAR]:
        if not os.path.exists(t):
            print('缺少工具:', t)
            print('用环境变量 YANZHA_BUILD_HOME / YANZHA_SHERPA 指向正确位置，见文件开头说明。')
            raise SystemExit(1)

    print('[1/8] 准备资源与图标')
    prep_assets()
    icon = make_icon(os.path.join(HERE, 'res', 'mipmap-xxxhdpi', 'ic_launcher.png'))
    print('  图标', icon)

    if os.path.isdir(WD):
        shutil.rmtree(WD)
    os.makedirs(WD)

    print('[2/8] javac')
    cls_dir = os.path.join(WD, 'classes')
    os.makedirs(cls_dir)
    srcs = []
    for dp, dn, fn in os.walk(os.path.join(HERE, 'src')):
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
    print('  dex: %s' % ', '.join('%s %.1fMB' % (d, os.path.getsize(os.path.join(dex_dir, d)) / 1048576.0)
                                  for d in dexes))

    print('[4/8] aapt2 资源')
    res_dir = os.path.join(HERE, 'res')
    reszip = os.path.join(WD, 'res.zip')
    sh([AAPT2, 'compile', '--dir', res_dir, '-o', reszip])

    print('[5/8] aapt2 link')
    base = os.path.join(WD, 'base.apk')
    # -0: 模型与词表不压缩，native 直接 mmap，避免解压到内存
    sh([AAPT2, 'link', '-o', base,
        '--manifest', os.path.join(HERE, 'AndroidManifest.xml'),
        '-I', ANDROID_JAR, '-A', os.path.join(HERE, 'assets'),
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
    fname = 'YanZha.apk' if abis == ['arm64-v8a'] else 'YanZha-%s.apk' % '-'.join(abis)
    if not (KS_PASS and os.path.exists(KS)):
        final = os.path.join(OUT, fname.replace('.apk', '-unsigned.apk'))
        shutil.copy2(aligned, final)
        print('  未签名（没设 YANZHA_KS / YANZHA_KS_PASS）-> %s' % final)
        return final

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
    build(abis)
