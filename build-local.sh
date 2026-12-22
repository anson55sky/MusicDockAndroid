#!/bin/sh
# 本地构建辅助脚本。
#
# 为什么需要它：
# 1. 本机沙箱里 brew 无法安装 SDK，所以 Android SDK / Gradle 都放在工程内的隐藏目录；
# 2. Java 不读 http_proxy 环境变量，必须显式传 -D 参数，否则依赖下载会报
#    "PKIX path building failed"（实际是被代理拦了，证书链本身没问题）。
#
# 用法：
#   ./build-local.sh assembleDebug
#   ./build-local.sh clean assembleRelease

set -eu

# ---- JDK 17（AGP 8.5 要求）----
if [ -z "${JAVA_HOME:-}" ]; then
    for candidate in \
        /opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
        /usr/local/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
    do
        if [ -x "$candidate/bin/java" ]; then
            JAVA_HOME="$candidate"
            break
        fi
    done
fi
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/java" ]; then
    echo "找不到 JDK 17，请先安装：brew install openjdk@17" >&2
    exit 1
fi
export JAVA_HOME

# ---- SDK / Gradle / 缓存都指向工程内，避开沙箱对家目录的限制 ----
export ANDROID_HOME="$PWD/.android-sdk"
export ANDROID_USER_HOME="$PWD/.android-home"
export GRADLE_USER_HOME="$PWD/.gradle-home"

if [ ! -d "$ANDROID_HOME/platforms/android-34" ]; then
    echo "缺少 Android SDK Platform 34：$ANDROID_HOME/platforms/android-34" >&2
    exit 1
fi

# ---- 代理：Java 只认 -D 系统属性，不认环境变量 ----
if [ -n "${HTTPS_PROXY:-}" ]; then
    proxy_host=$(printf '%s' "$HTTPS_PROXY" | sed -e 's|^[a-zA-Z]*://||' -e 's|:.*$||')
    proxy_port=$(printf '%s' "$HTTPS_PROXY" | sed -e 's|.*:||' -e 's|/.*$||')
    if [ -n "$proxy_host" ] && [ -n "$proxy_port" ]; then
        GRADLE_OPTS="${GRADLE_OPTS:-} -Dhttps.proxyHost=$proxy_host -Dhttps.proxyPort=$proxy_port"
        GRADLE_OPTS="$GRADLE_OPTS -Dhttp.proxyHost=$proxy_host -Dhttp.proxyPort=$proxy_port"
        GRADLE_OPTS="$GRADLE_OPTS -Dhttp.nonProxyHosts=localhost|127.0.0.1"
        export GRADLE_OPTS
    fi
fi

GRADLE_BIN="$PWD/.gradle-dist/gradle-8.7/bin/gradle"
if [ ! -x "$GRADLE_BIN" ]; then
    echo "找不到 Gradle：$GRADLE_BIN" >&2
    exit 1
fi

exec "$GRADLE_BIN" "$@"
