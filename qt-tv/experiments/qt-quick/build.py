"""Build the Qt TV client. Android uses the Kotlin bridge jars."""
from pathlib import Path
import argparse
import json
import os
import platform
import shutil
import subprocess

R = Path(__file__).resolve().parents[2]
W = R.parent / 'work'
p = argparse.ArgumentParser(description=__doc__)
p.add_argument('--target', choices=['android', 'macos', 'windows', 'ios'])
p.add_argument('--desktop', action='store_true', help='Compatibility alias for --target macos')
p.add_argument('--n3-jars', type=Path, help='Use N3urda sources behind the existing Qt UI (independent Android package)')
p.add_argument('--local-sidebar-dir', type=Path, help='Optional generated SVG overrides for a local simulator build')
p.add_argument('--pico-landscape', action='store_true', help='Launch the PICO Android edition in a landscape window')
p.add_argument('--pico-spatial', action='store_true', help='Keep Qt UI and connect to the optional PICO Spatial SDK cinema')
p.add_argument('--profileable', action='store_true', help='Allow shell stack sampling in the independent Android trial only')
p.add_argument('--qt', type=Path, default=W / 'qt-sdk/6.12.0')
p.add_argument('--kit', type=Path, help='Explicit Qt kit directory')
p.add_argument('--host-kit', type=Path, help='Host Qt tools for cross-compilation')
p.add_argument('--openssl', type=Path, default=W / 'qt-android-openssl/ssl_3/arm64-v8a')
p.add_argument('--output', type=Path, default=W / 'qt-interface-2026-11-12')
p.add_argument('--android-sdk', type=Path, default=Path(os.environ.get('ANDROID_HOME', W / 'android-build/sdk')))
p.add_argument('--ios-device', action='store_true', help='Build an unsigned device app; default is simulator')
a = p.parse_args()
target = a.target or ('macos' if a.desktop else 'android')
if a.pico_landscape and (target != 'android'): p.error('--pico-landscape requires the independent Android build')
if a.pico_spatial and (not a.pico_landscape or not a.n3_jars): p.error('--pico-spatial requires --pico-landscape and --n3-jars')
if a.profileable and (target != 'android'): p.error('--profileable is limited to the independent Android trial')
if a.n3_jars and (target != 'android'): p.error('--n3-jars requires an independent Android build')
if a.local_sidebar_dir and (target != 'android' or not a.n3_jars): p.error('--local-sidebar-dir is only for the N3 Android preview')
if a.desktop and target != 'macos': p.error('--desktop conflicts with --target')
if target in ('macos', 'ios') and platform.system() != 'Darwin': p.error('Apple targets need a macOS host')
if target == 'windows' and platform.system() != 'Windows': p.error('Windows needs a Windows Qt/compiler host')
kit = (a.kit or a.qt / {'android': 'android_arm64_v8a', 'macos': 'macos', 'windows': 'msvc2022_64', 'ios': 'ios'}[target]).resolve()
host = (a.host_kit or a.qt / ('macos' if platform.system() == 'Darwin' else 'msvc2022_64')).resolve()
qcmake = kit / 'bin' / ('qt-cmake.bat' if os.name == 'nt' else 'qt-cmake')
if not qcmake.is_file(): raise SystemExit(f'Qt kit not installed: {qcmake}')
b = a.output.resolve() / (('build-mac' if target == 'macos' else 'build-' + target) + ('-n3-local-sidebar' if a.local_sidebar_dir else '-n3' if a.n3_jars else ''))
b.mkdir(parents=True, exist_ok=True)
env = os.environ.copy()
if platform.system() == 'Darwin': env.setdefault('JAVA_HOME', '/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home')
generator = 'Xcode' if target == 'ios' else 'Ninja'
args = [str(qcmake), '-S', str(Path(__file__).parent), '-B', str(b), '-G', generator,
        '-DCMAKE_BUILD_TYPE=Release', '-DHONGGUO_PICO_SPATIAL=' + ('ON' if a.pico_spatial else 'OFF'), '-DHONGGUO_PICO_LANDSCAPE=' + ('ON' if a.pico_landscape else 'OFF'),
        '-DHONGGUO_BUNDLE=' + 'OFF',
        '-DHONGGUO_PROFILEABLE=' + ('ON' if a.profileable else 'OFF')]
if target != 'ios':
    ninja = shutil.which('ninja') or str(a.android_sdk / 'cmake/3.22.1/bin/ninja')
    args += ['-DCMAKE_MAKE_PROGRAM=' + ninja]
if target == 'android':
    ndk = Path(os.environ.get('ANDROID_NDK_HOME', a.android_sdk / 'ndk/28.2.13676358'))
    args += ['-DANDROID_SDK_ROOT=' + str(a.android_sdk), '-DANDROID_NDK_ROOT=' + str(ndk),
             '-DANDROID_PLATFORM=android-28', '-DQT_HOST_PATH=' + str(host),
             '-DHONGGUO_ANDROID_OPENSSL_DIR=' + str(a.openssl.resolve())]
if target == 'ios':
    args += ['-DQT_HOST_PATH=' + str(host), '-DCMAKE_OSX_SYSROOT=' + ('iphoneos' if a.ios_device else 'iphonesimulator'),
             '-DCMAKE_OSX_ARCHITECTURES=' + ('arm64' if a.ios_device else 'x86_64'), '-DCMAKE_XCODE_ATTRIBUTE_CODE_SIGNING_ALLOWED=NO']
if a.n3_jars:
    args += ['-DHONGGUO_N3_BRIDGE_JARS=' + str(a.n3_jars.resolve())]
if a.local_sidebar_dir:
    args += ['-DHONGGUO_LOCAL_SIDEBAR_DIR=' + str(a.local_sidebar_dir.resolve())]
subprocess.run(args, env=env, check=True)
subprocess.run(['cmake', '--build', str(b), '--config', 'Release', '-j', '4'] +
               (['--target', 'apk'] if target == 'android' else []), env=env, check=True)
artifact = b
if target == 'android':
    artifact = a.output / ('hongguo-tv-qt-n3-local-sidebar.apk' if a.local_sidebar_dir else 'hongguo-tv-qt-n3.apk' if a.n3_jars else 'qt-trial.apk')
    artifact.parent.mkdir(parents=True, exist_ok=True)
    signer = a.android_sdk / 'build-tools/36.0.0' / ('apksigner.bat' if os.name == 'nt' else 'apksigner')
    subprocess.run([str(signer), 'sign', '--ks', str(Path.home() / '.android/debug.keystore'), '--ks-pass', 'pass:android',
                    '--key-pass', 'pass:android', '--out', str(artifact),
                    str(b / 'android-build/build/outputs/apk/release/android-build-release-unsigned.apk')], env=env, check=True)
(a.output / ('artifact-' + target + '.json')).write_text(json.dumps({
    'target': target, 'artifact': str(artifact), 'pico_spatial': a.pico_spatial,
    'local_sidebar': bool(a.local_sidebar_dir), 'pico_landscape': a.pico_landscape,
    'probe_enabled': True, 'profileable': a.profileable, 'version': '0.4.4-qt-pico' if a.pico_spatial else '0.4.4-qt-n3' if a.n3_jars else '0.4.4-qt',
    'signing': 'unsigned' if target == 'ios' else 'ad-hoc' if target == 'macos' else 'Android debug key' if target == 'android' else 'unsigned',
}, indent=2))
print('Built', artifact)
