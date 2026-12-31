#!/usr/bin/env bash
# 小满专线 Windows 便携包构建（在 Linux 上交叉打包，无需 Wine / NSIS）
# 产物：~/workspace/your_files/xiaoman-proxy-windows.zip（解压即用）
# 可用 OUT_ZIP=/path/to.zip 覆盖产物路径。
set -euo pipefail

cd "$(dirname "$0")"
ROOT="$(cd .. && pwd)"                 # xiaoman-proxy/
OUT_ZIP="${OUT_ZIP:-$HOME/workspace/your_files/xiaoman-proxy-windows.zip}"
APP_NAME="小满专线"

echo "==> 同步共享逻辑 shared/config.js"
node scripts/sync-shared.js

echo "==> 生成图标"
node scripts/make-icon.js

echo "==> 准备 sing-box（extraResource）"
rm -rf build-resources
mkdir -p build-resources
# 官方 Windows 包内含 sing-box.exe + libcronet.dll + LICENSE，扁平解出
unzip -o -j "$ROOT/third-party/sing-box-windows.zip" \
  '*/sing-box.exe' '*/libcronet.dll' -d build-resources >/dev/null
cp "$ROOT/licenses/sing-box-LICENSE.txt" build-resources/sing-box-LICENSE.txt
cp assets/icon.png build-resources/icon.png
cp assets/icon.ico build-resources/icon.ico
ls -lh build-resources/

if [ ! -d node_modules/@electron/packager ]; then
  echo "==> npm install（首次）"
  npm install
fi

echo "==> electron-packager 打包 win32-x64"
rm -rf dist
# 注意：不传 --icon。在非 Windows 上给 exe 嵌图标/版本信息需要 Wine+rcedit，
# 本机没有 Wine；exe 用 Electron 默认图标，窗口/托盘图标用自绘 icon.png。
# 自绘 icon.ico 也随包放在 resources/ 里，真机或有 Wine 时可再嵌。
./node_modules/.bin/electron-packager . "$APP_NAME" \
  --platform=win32 \
  --arch=x64 \
  --out=dist \
  --overwrite \
  --prune=true \
  --app-version="$(node -p "require('./package.json').version")" \
  --ignore='^/dist($|/)' \
  --ignore='^/build-resources($|/)' \
  --ignore='^/scripts($|/)' \
  --ignore='^/test($|/)' \
  --ignore='^/package-lock\.json$' \
  --ignore='^/build\.sh$' \
  --ignore='^/\.gitignore$' \
  --extra-resource=build-resources/sing-box.exe \
  --extra-resource=build-resources/libcronet.dll \
  --extra-resource=build-resources/sing-box-LICENSE.txt \
  --extra-resource=build-resources/icon.png \
  --extra-resource=build-resources/icon.ico

# dist/小满专线-win32-x64 -> dist/小满专线，zip 里就是一个干净的文件夹
mv "dist/${APP_NAME}-win32-x64" "dist/${APP_NAME}"

# 瘦身：Chromium 语言包只留中文和英文（其余约 48MB 用不上）
find "dist/${APP_NAME}/locales" -name '*.pak' \
  ! -name 'zh-CN.pak' ! -name 'en-US.pak' -delete
cp README.md "dist/${APP_NAME}/使用说明.md"

echo "==> 检查包内容"
test -f "dist/${APP_NAME}/${APP_NAME}.exe"
test -f "dist/${APP_NAME}/resources/sing-box.exe"
test -f "dist/${APP_NAME}/resources/libcronet.dll"
test -f "dist/${APP_NAME}/resources/sing-box-LICENSE.txt"
test -f "dist/${APP_NAME}/resources/app.asar"
du -sh "dist/${APP_NAME}"

echo "==> 压缩到 $OUT_ZIP"
mkdir -p "$(dirname "$OUT_ZIP")"
rm -f "$OUT_ZIP"
(cd dist && zip -r -q -9 "$OUT_ZIP" "$APP_NAME")
ls -lh "$OUT_ZIP"
# 用 sed 而不是 head：pipefail 下 head 提前关管道会让 unzip 吃 SIGPIPE 误报失败
unzip -l "$OUT_ZIP" | sed -n '1,40p'
echo "==> 完成"
