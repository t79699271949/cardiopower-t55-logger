#!/bin/bash
# Смок-прогон: живое ли приложение и отвечают ли ключевые эндпоинты.
#   bash tests/smoke.sh 192.168.1.50
HOST="${1:?укажите IP планшета: bash tests/smoke.sh 192.168.1.50}"
BASE="http://$HOST:8099"
fail=0

check() {
    local name="$1" path="$2" expect="$3"
    local body code
    body=$(curl -s -m 40 -w $'\n%{http_code}' "$BASE$path" 2>/dev/null)
    code=$(echo "$body" | tail -1)
    body=$(echo "$body" | sed '$d')
    if [ "$code" = "200" ] && echo "$body" | grep -q "$expect"; then
        echo "PASS  $name"
    else
        echo "FAIL  $name  (код $code, ожидалось «$expect»)"
        fail=$((fail+1))
    fi
}

echo "=== смок-тесты $BASE ==="
check "корень /"          "/"            '"port":8099'
check "/text"             "/text"        '.'
check "/rec/state"        "/rec/state"   '"recording"'
check "/log"              "/log"         '"files"'
check "/applog"           "/applog"      '"lines"'

echo "---"
if [ "$fail" -eq 0 ]; then
    echo "ИТОГО: всё живо"
    exit 0
else
    echo "ИТОГО: провалов $fail"
    exit 1
fi
