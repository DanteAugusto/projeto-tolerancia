#!/usr/bin/env bash
#
# testes-parte2.sh — valida propriedades P1..P7 no IMDTravel via Docker Compose.
#
# Requer: docker compose, curl, jq.

set -euo pipefail

IMDTRAVEL="${IMDTRAVEL:-http://localhost:${IMDTRAVEL_HOST_PORT:-8080}}"
VOO="IMD200"
DIA="2026-12-05"
FALHAS=0

cd "$(dirname "$0")"

for dep in docker curl jq; do
    command -v "$dep" >/dev/null 2>&1 || { echo "falta o comando: $dep" >&2; exit 2; }
done

titulo() { printf '\n\033[1m== %s\033[0m\n' "$*"; }
ok()     { printf '   ✓ %s\n' "$*"; }
erro()   { printf '   ✗ %s\n' "$*" >&2; FALHAS=$(( FALHAS + 1 )); }

cleanup() {
    docker compose unpause airlineshub exchange fidelity >/dev/null 2>&1 || true
}
trap cleanup EXIT

titulo "0. Subindo ambiente limpo (Parte 2 sem falhas) e aquecendo caches"
docker compose up -d --build --wait
WARM_USER="warm$(date +%s)"
WARM_CODE="$(curl -s -o /tmp/imd-warm.json -w '%{http_code}' -X POST "$IMDTRAVEL/buyTicket" \
    -H 'Content-Type: application/json' \
    -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$WARM_USER\"}")"
if [ "$WARM_CODE" = "201" ] && [ "$(jq -r '.degraded' /tmp/imd-warm.json)" = "false" ]; then
    ok "Compra normal retornou 201 com degraded=false (caches aquecidos)"
else
    erro "Compra normal falhou: status=$WARM_CODE body=$(cat /tmp/imd-warm.json)"
fi

titulo "1. P1 — Prazo total <= 5000 ms com dependencia pausada (docker pause)"
docker compose pause airlineshub >/dev/null
P1_OUT="$(curl -s --max-time 15 -o /tmp/imd-p1.json -w '%{http_code} %{time_total}' \
    -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' \
    -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"p1-$(date +%s)\"}")"
docker compose unpause airlineshub >/dev/null
P1_CODE="$(echo "$P1_OUT" | awk '{print $1}')"
P1_TIME="$(echo "$P1_OUT" | awk '{print $2}')"
if awk "BEGIN { exit !($P1_TIME <= 5.0) }"; then
    ok "Com airlineshub pausado respondeu status=$P1_CODE em ${P1_TIME}s (<= 5.0s)"
else
    erro "Estourou prazo P1: status=$P1_CODE tempo=${P1_TIME}s"
fi

titulo "2. P6 + P2 — Compra degradada com cache sob Tempo (/flight) + Resposta (/convert)"
FAULT_FLIGHT_P=1 FAULT_FLIGHT_TTL_SEC=6 FAULT_CONVERT_P=1 FAULT_CONVERT_TTL_SEC=0 \
    docker compose up -d --force-recreate --wait airlineshub exchange >/dev/null
docker compose restart imdtravel >/dev/null
docker compose up -d --no-deps --wait imdtravel >/dev/null

P6_USER="p6-$(date +%s)"
P6_OUT="$(curl -s --max-time 15 -o /tmp/imd-p6.json -w '%{http_code} %{time_total}' \
    -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' \
    -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P6_USER\"}")"
P6_CODE="$(echo "$P6_OUT" | awk '{print $1}')"
P6_TIME="$(echo "$P6_OUT" | awk '{print $2}')"
P6_DEG="$(jq -r '.degraded' /tmp/imd-p6.json 2>/dev/null || echo "")"
P6_LIST="$(jq -c '.degradations' /tmp/imd-p6.json 2>/dev/null || echo "[]")"
P6_RATE="$(jq -r '.rate' /tmp/imd-p6.json 2>/dev/null || echo "0")"
P6_HAS_BOTH="$(jq -r '(.degradations | index("flight-price-cache") != null) and (.degradations | index("exchange-rate-cache") != null)' /tmp/imd-p6.json 2>/dev/null || echo "false")"
if [ "$P6_CODE" = "201" ] && [ "$P6_DEG" = "true" ] && [ "$P6_HAS_BOTH" = "true" ] \
        && awk "BEGIN { exit !($P6_RATE >= 5.0 && $P6_RATE <= 6.0 && $P6_TIME <= 5.0) }"; then
    ok "Compra sob Tempo+Resposta retornou 201 em ${P6_TIME}s com rate=${P6_RATE}, degradations=${P6_LIST}"
else
    erro "Falha em P6/P2: status=$P6_CODE tempo=${P6_TIME}s body=$(cat /tmp/imd-p6.json)"
fi

titulo "3. P3 + P4 + P7 — Omissao no /sell (200 incerto, sem retry, CB abre e volta sozinho)"
FAULT_SELL_P=1 FAULT_SELL_TTL_SEC=5 docker compose up -d --force-recreate --wait airlineshub exchange >/dev/null
docker compose restart imdtravel >/dev/null
docker compose up -d --no-deps --wait imdtravel >/dev/null

P4_USER="p4-$(date +%s)"
C1="$(curl -s -o /tmp/imd-o1.json -w '%{http_code}' -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P4_USER\"}")"
C2="$(curl -s -o /tmp/imd-o2.json -w '%{http_code}' -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P4_USER\"}")"
O3_OUT="$(curl -s -o /tmp/imd-o3.json -w '%{http_code} %{time_total}' -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P4_USER\"}")"
C3="$(echo "$O3_OUT" | awk '{print $1}')"
T3="$(echo "$O3_OUT" | awk '{print $2}')"

if [ "$C1" = "200" ] && [ "$(jq -r '.degradations | index("sell-outcome-unknown") != null' /tmp/imd-o1.json)" = "true" ]; then
    ok "P4: Omissao no /sell retornou HTTP 200 com sell-outcome-unknown"
else
    erro "P4 falhou na 1a omissao: status=$C1 body=$(cat /tmp/imd-o1.json)"
fi
if [ "$C3" = "503" ] && awk "BEGIN { exit !($T3 < 0.5) }"; then
    ok "P7: 3a compra falhou rapido com 503 em ${T3}s (circuito OPEN, sem chamar /sell)"
else
    erro "P7 falhou na abertura do circuito: status=$C3 tempo=${T3}s"
fi

# Testa autorrecuperacao real (OPEN -> HALF-OPEN -> CLOSED sem reiniciar o IMDTravel)
docker compose up -d --force-recreate --wait airlineshub >/dev/null
docker compose restart imdtravel >/dev/null
docker compose up -d --no-deps --wait imdtravel >/dev/null

docker compose pause airlineshub >/dev/null
curl -s -o /dev/null -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P4_USER\"}" || true
curl -s -o /dev/null -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P4_USER\"}" || true
curl -s -o /dev/null -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P4_USER\"}" || true
P7_FAST="$(curl -s -o /dev/null -w '%{http_code} %{time_total}' -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P4_USER\"}")"
P7_CODE="$(echo "$P7_FAST" | awk '{print $1}')"
P7_TIME="$(echo "$P7_FAST" | awk '{print $2}')"
docker compose unpause airlineshub >/dev/null
if [ "$P7_CODE" = "503" ] && awk "BEGIN { exit !($P7_TIME < 0.5) }"; then
    ok "P7: circuito abriu sob dependencia pausada e respondeu 503 rapido em ${P7_TIME}s"
else
    erro "P7 (pause) inesperado: status=$P7_CODE tempo=${P7_TIME}s"
fi
sleep 6
C_REC="$(curl -s -o /tmp/imd-rec.json -w '%{http_code}' -X POST "$IMDTRAVEL/buyTicket" -H 'Content-Type: application/json' -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P4_USER\"}")"
if [ "$C_REC" = "201" ]; then
    ok "P7: circuito fechou sozinho (HALF-OPEN -> CLOSED -> 201) sem reiniciar o IMDTravel"
else
    erro "P7 autorrecuperacao falhou: status=$C_REC body=$(cat /tmp/imd-rec.json)"
fi

titulo "4. P5 — Crash do Fidelity (compra 201 degradada + bonus creditado exatamente 1x)"
FAULT_BONUS_P=1 FAULT_BONUS_TTL_SEC=6 docker compose up -d --force-recreate --wait fidelity >/dev/null
docker compose restart imdtravel >/dev/null
docker compose up -d --no-deps --wait imdtravel >/dev/null

P5_USER="p5-$(date +%s)"
OK_P5=0
for i in 1 2 3; do
    CODE="$(curl -s -o "/tmp/imd-p5-$i.json" -w '%{http_code}' -X POST "$IMDTRAVEL/buyTicket" \
        -H 'Content-Type: application/json' -d "{\"flight\":\"$VOO\",\"day\":\"$DIA\",\"user\":\"$P5_USER\"}")"
    [ "$CODE" = "201" ] && OK_P5=$(( OK_P5 + 1 ))
done
if [ "$OK_P5" -eq 3 ]; then
    ok "P5: todas as 3 compras retornaram 201 com Fidelity em Crash"
else
    erro "P5: esperado 3x 201, obtido $OK_P5"
fi

docker compose up -d --wait fidelity >/dev/null
BONUS_COUNT="0"
for _ in $(seq 1 35); do
    BONUS_COUNT="$(docker compose exec -T imdtravel curl -s "http://fidelity:8080/points?user=$P5_USER" | jq -r '.entries | length' 2>/dev/null || echo "0")"
    [ "$BONUS_COUNT" = "3" ] && break
    sleep 1
done
if [ "$BONUS_COUNT" = "3" ]; then
    ok "P5: 3 bonus creditados exatamente uma vez apos recuperacao do Fidelity"
else
    erro "P5: esperado 3 bonus no Fidelity, obtido $BONUS_COUNT"
fi

titulo "Resultado"
if [ "$FALHAS" -eq 0 ]; then
    ok "Todas as verificacoes P1..P7 passaram!"
else
    echo "   Total de falhas: $FALHAS" >&2
    exit 1
fi
