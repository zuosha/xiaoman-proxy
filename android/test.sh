#!/usr/bin/env bash
# NodeConfig 纯 JVM 单元测试 +（若有官方 sing-box 二进制）配置 check
set -euo pipefail
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/javacheck/jdk-21.0.13.1+2}"
export PATH="$JAVA_HOME/bin:$PATH"

OUT="build-manual/test-classes"
mkdir -p "$OUT"
javac -encoding UTF-8 -d "$OUT" \
  src/com/xiaoman/proxy/NodeConfig.java \
  src/com/xiaoman/proxy/HealthMonitor.java \
  src/com/xiaoman/proxy/Latency.java \
  test/com/xiaoman/proxy/NodeConfigTest.java \
  test/com/xiaoman/proxy/CoreLogicTest.java
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$OUT" com.xiaoman.proxy.NodeConfigTest
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$OUT" com.xiaoman.proxy.CoreLogicTest

SING_BOX="../third-party/sing-box-1.14.12-linux-amd64/sing-box"
if [ -x "$SING_BOX" ]; then
  for mode in rule global; do
    cfg="build-manual/test-config-$mode.json"
    java -cp "$OUT" com.xiaoman.proxy.NodeConfigTest "$mode" > "$cfg"
    echo "[sing-box check] $mode"
    "$SING_BOX" check -c "$cfg" && echo "sing-box check $mode OK"
  done
fi
