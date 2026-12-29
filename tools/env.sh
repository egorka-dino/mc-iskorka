# Общие пути: всё внутри проекта, система не меняется.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]:-${(%):-%x}}")/.." && pwd)"
JDK="jdk-25.0.5.1+2"
export JAVA_HOME="$ROOT/.tools/$JDK/Contents/Home"
export GRADLE_USER_HOME="$ROOT/.tools/gradle-home"
export UV_PYTHON_INSTALL_DIR="$ROOT/.tools/python" UV_CACHE_DIR="$ROOT/.tools/uv-cache"
export PATH="$JAVA_HOME/bin:$PATH"
