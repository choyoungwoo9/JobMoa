#!/bin/sh
set -eu

# 창을 요구하는 사이트도 컨테이너 내부 가상 화면에서 처리한다.
# 고정 DISPLAY에 남은 소켓/lock이 있으면 Xvfb가 즉시 종료할 수 있고,
# 백그라운드 실행 직후 Java를 시작하면 브라우저가 화면 준비 전에 연결할 수 있다.
display_file=$(mktemp)
Xvfb -displayfd 3 -screen 0 1920x1080x24 -nolisten tcp 3>"$display_file" >/tmp/xvfb.log 2>&1 &
xvfb_pid=$!
attempt=0
while [ ! -s "$display_file" ] && kill -0 "$xvfb_pid" 2>/dev/null; do
  if [ "$attempt" -ge 50 ]; then break; fi
  sleep 0.1
  attempt=$((attempt + 1))
done

if [ ! -s "$display_file" ]; then
  echo "Xvfb가 제한 시간 안에 가상 화면을 준비하지 못했습니다." >&2
  cat /tmp/xvfb.log >&2
  rm -f "$display_file"
  exit 1
fi

display_number=$(cat "$display_file")
case "$display_number" in
  ''|*[!0-9]*)
    echo "Xvfb가 유효하지 않은 화면 번호를 반환했습니다: $display_number" >&2
    cat /tmp/xvfb.log >&2
    rm -f "$display_file"
    exit 1
    ;;
esac
export DISPLAY=":$display_number"
rm -f "$display_file"

# Java를 PID 1로 실행해 Docker 종료 신호가 Spring에 직접 전달되도록 한다.
exec java -jar /app/app.jar "$@"
