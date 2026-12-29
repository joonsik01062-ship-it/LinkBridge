"""앱 파일(APK)에 폰 안의 AI가 켜지는 데 필요한 것이 들어 있는지 본다. python3 -I ai_parts.py 앱.apk"""
import struct
import sys
import zipfile

a = zipfile.ZipFile(sys.argv[1])
bad = []
so = "lib/arm64-v8a/liblitertlm_jni.so"
for i in a.infolist():
    if not i.filename.startswith("lib/"):
        continue
    a.fp.seek(i.header_offset + 26)
    n, x = struct.unpack("<HH", a.fp.read(4))
    off = i.header_offset + 30 + n + x
    print(i.filename, i.file_size, "압축 안 함" if i.compress_type == 0 else "압축함", "16K 맞음" if off % 16384 == 0 else "16K 안 맞음")
if so not in a.namelist():
    bad.append(so + " 이 없다")
else:
    head = a.read(so)[:20]
    if head[:4] != b"\x7fELF" or struct.unpack("<H", head[18:20])[0] != 183:
        bad.append(so + " 이 arm64 가 아니다")
m = a.read("AndroidManifest.xml")
for w in ("uses-native-library", "libOpenCL.so", "libvndksupport.so"):
    if w.encode("utf-16le") not in m and w.encode() not in m:
        bad.append("매니페스트에 " + w + " 이 없다")
print("\n".join(bad) or "AI 부품이 다 있다")
sys.exit(1 if bad else 0)
