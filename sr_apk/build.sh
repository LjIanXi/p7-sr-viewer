#!/bin/sh
# SR 渲染测试 APK 构建（无 Gradle / 无 Android Studio）
#
# 依赖（复用 p7-8295-assistant 的工具链）：
#   tools/jdk/<jdk>/bin/{java,javac}
#   tools/bt/<build-tools>/{aapt2.exe,d8.bat,zipalign.exe,apksigner.bat}
#   tools/plat/<platform>/android.jar
#   tools/testkey/testkey.{pk8,x509.pem}   （AOSP 测试密钥，车机信任）
#   tools/addzip.py
#
# 用法：sh build.sh
set -e

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/.." && pwd)

# 工具链与前端源码位置，可用环境变量覆盖，便于换机器/换目录构建：
#   SR_TOOLS=... sh build.sh
# 默认值：优先用本机既有 p7-8295-assistant 工具链，找不到再看同级的 tools/
if [ -z "$SR_TOOLS" ]; then
  if [ -d "/c/Users/27601/WorkBuddy/2026-11-13-13-49-04/p7-8295-assistant/tools" ]; then
    SR_TOOLS="/c/Users/27601/WorkBuddy/2026-11-13-13-49-04/p7-8295-assistant/tools"
  else
    SR_TOOLS="$ROOT/tools"
  fi
fi
TOOLS="$SR_TOOLS"
SR="${SR_PREVIEW:-$ROOT/sr_preview}"

[ -d "$TOOLS/jdk" ] || { echo "找不到工具链：$TOOLS/jdk（用 SR_TOOLS=<路径> 指定）"; exit 1; }
[ -f "$SR/sr_live.html" ] || { echo "找不到前端源码：$SR/sr_live.html（用 SR_PREVIEW=<路径> 指定）"; exit 1; }

JDK=$(echo "$TOOLS"/jdk/* | awk '{print $1}')
BT=$(echo "$TOOLS"/bt/*/ | awk '{print $1}')
AJAR=$(echo "$TOOLS"/plat/*/android.jar | awk '{print $1}')
export PATH="$JDK/bin:$PATH"

echo "== JDK         $JDK"
echo "== build-tools $BT"
echo "== android.jar $AJAR"

cd "$HERE"
rm -rf build dist
mkdir -p build/compiled build/gen build/classes build/dex build/apk
mkdir -p build/assets/vendor/package/build
mkdir -p build/assets/vendor/package/examples/jsm/controls
mkdir -p build/assets/vendor/package/examples/jsm/geometries
mkdir -p build/assets/vendor/package/examples/jsm/loaders
mkdir -p build/assets/vendor/package/examples/jsm/utils

# ---- 1) assets：页面 + three，import 改成相对路径（不依赖 importmap，兼容旧 WebView）
cp "$SR/vendor/package/build/three.module.js" build/assets/vendor/package/build/

sed "s|from 'three'|from '../../../build/three.module.js'|g" \
    "$SR/vendor/package/examples/jsm/controls/OrbitControls.js" \
    > build/assets/vendor/package/examples/jsm/controls/OrbitControls.js

sed "s|from 'three'|from '../../../build/three.module.js'|g" \
    "$SR/vendor/package/examples/jsm/geometries/RoundedBoxGeometry.js" \
    > build/assets/vendor/package/examples/jsm/geometries/RoundedBoxGeometry.js

# GLTFLoader 用来加载原厂白模轿车；它内部 import 了 ../utils/BufferGeometryUtils.js，
# 相对路径保持不变，两个文件一起拷。
sed "s|from 'three'|from '../../../build/three.module.js'|g" \
    "$SR/vendor/package/examples/jsm/loaders/GLTFLoader.js" \
    > build/assets/vendor/package/examples/jsm/loaders/GLTFLoader.js

sed "s|from 'three'|from '../../../build/three.module.js'|g" \
    "$SR/vendor/package/examples/jsm/utils/BufferGeometryUtils.js" \
    > build/assets/vendor/package/examples/jsm/utils/BufferGeometryUtils.js

# ---- 1a) 车辆模型（原厂白模提取的 glb）
# 只打实际被 sr_live.html 引用的文件。models/ 目录下还有早期的试验素材
# （kenney_* / polypizza_* / matrix_*.obj），全拷会让 APK 从 1.5 MB 涨到 2.2 MB。
# bicycle.glb 已不再引用：type 5（自行车槽位）改用 motorcycle.glb。
MODELS="car_sedan.glb bus.glb truck.glb motorcycle.glb tricycle.glb pedestrian.glb cone.glb xpeng_p7.glb"
mkdir -p build/assets/models
for m in $MODELS; do
  if [ -f "$SR/models/$m" ]; then
    cp "$SR/models/$m" build/assets/models/
    echo "   模型：$m"
  else
    echo "   !! 缺模型 $SR/models/$m（轿车会退回程序化车模）"
  fi
done

python - "$SR/sr_live.html" build/assets/index.html << 'PY'
import re, sys
src, dst = sys.argv[1], sys.argv[2]
s = open(src, encoding='utf-8').read()
s = s.replace("from 'three'", "from './vendor/package/build/three.module.js'")
s = s.replace("from 'three/addons/controls/OrbitControls.js'",
              "from './vendor/package/examples/jsm/controls/OrbitControls.js'")
s = s.replace("from 'three/addons/geometries/RoundedBoxGeometry.js'",
              "from './vendor/package/examples/jsm/geometries/RoundedBoxGeometry.js'")
s = s.replace("from 'three/addons/loaders/GLTFLoader.js'",
              "from './vendor/package/examples/jsm/loaders/GLTFLoader.js'")
s = re.sub(r'<script type="importmap">.*?</script>\s*', '', s, flags=re.S)
assert "from 'three'" not in s, "仍有 bare specifier 未替换"
open(dst, 'w', encoding='utf-8').write(s)
print("   assets/index.html 生成完成（%d 字节，已去除 importmap）" % len(s))
PY

# ---- 1b) 仪表脚本包（部署工具会把它们投到仪表 /data/sr/）
mkdir -p build/assets/sr_probe
cp assets/sr_probe/* build/assets/sr_probe/

# 仪表端常驻取数二进制（Go 交叉编译，linux/arm 32 位，静态，无依赖）
FWD="$HERE/../sr_fwd/srfwd"
if [ -f "$FWD" ]; then
  cp "$FWD" build/assets/sr_probe/srfwd
  echo "   srfwd 已拷入（$(wc -c < "$FWD") 字节）"
else
  echo "   !! 未找到 sr_fwd/srfwd，仪表端将回落 srmon / srstream"
fi

# ---- 2) 资源
"$BT/aapt2.exe" compile --dir res -o build/compiled/res.zip

# ---- 3) 链接资源 + 生成 R.java
"$BT/aapt2.exe" link \
    -o build/apk/base.apk \
    -I "$AJAR" \
    --manifest AndroidManifest.xml \
    --min-sdk-version 28 --target-sdk-version 28 \
    --version-code 228 --version-name "1.10.115" \
    --java build/gen \
    build/compiled/res.zip

# ---- 4) 编译 Java（相对路径，避免 Windows 版 javac 读不懂 /c/... 形式）
find src build/gen -name '*.java' | sed 's|^|./|' > build/srcs.txt
if ! javac -nowarn -encoding UTF-8 -source 8 -target 8 \
    -bootclasspath "$AJAR" -classpath "$AJAR" \
    -d build/classes @build/srcs.txt > build/javac.log 2>&1; then
    echo "!! javac 失败："
    cat build/javac.log
    exit 1
fi
grep -v 'bootstrap class path' build/javac.log || true

# ---- 5) dex
find build/classes -name '*.class' | sed 's|^|./|' > build/classes.txt
"$BT/d8.bat" --lib "$AJAR" --min-api 28 --output build/dex @build/classes.txt

# ---- 6) 组装：base.apk + classes.dex + assets
cp build/apk/base.apk build/apk/unsigned.apk
python "$TOOLS/addzip.py" build/apk/unsigned.apk build/dex/classes.dex
python "$TOOLS/addzip.py" build/apk/unsigned.apk --prefix assets/ --dir build/assets

# ---- 7) 对齐 + 签名（AOSP 测试密钥，与 P7 仪表助手同源）
mkdir -p dist
"$BT/zipalign.exe" -f 4 build/apk/unsigned.apk build/apk/aligned.apk
"$BT/apksigner.bat" sign \
    --key "$TOOLS/testkey/testkey.pk8" \
    --cert "$TOOLS/testkey/testkey.x509.pem" \
    --out "dist/SRViewer_v1.10.115.apk" \
    build/apk/aligned.apk

echo ""
echo "== 产物"
ls -la "dist/SRViewer_v1.10.115.apk"
echo "== assets 清单"
find build/assets -type f | sed 's|build/assets/|  |' | sort
