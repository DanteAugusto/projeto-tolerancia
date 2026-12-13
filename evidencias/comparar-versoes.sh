#!/usr/bin/env bash
#
# Executa uma comparação BASELINE x FAULT-TOLERANT sob as quatro falhas.
# Uso: bash ./evidencias/comparar-versoes.sh [tag-baseline] [tag-fault-tolerant]

set -Eeuo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(git -C "$SCRIPT_DIR" rev-parse --show-toplevel)"
BASELINE_REF="${1:-BASELINE}"
FAULT_TOLERANT_REF="${2:-FAULT-TOLERANT}"
RUN_ID="$(date -u +%Y%m%d%H%M%S)-$$"
RESULT_ROOT="$ROOT/evidencias/resultados/$RUN_ID"
TMP_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/imdtravel-p3.XXXXXX")"

PURCHASES="${PURCHASES:-100}"
CONCURRENCY="${CONCURRENCY:-10}"
REQUEST_TIMEOUT_SEC="${REQUEST_TIMEOUT_SEC:-30}"
BONUS_WAIT_SEC="${BONUS_WAIT_SEC:-60}"
TOTAL_DEADLINE_SEC="${TOTAL_DEADLINE_SEC:-5}"
IMDTRAVEL_HOST_PORT="${IMDTRAVEL_HOST_PORT:-18080}"
CATALOG_SEATS="${CATALOG_SEATS:-150}"
CATALOG_FLIGHTS="${CATALOG_FLIGHTS:-IMD100,IMD200,IMD300}"
CATALOG_BASE_PRICES="${CATALOG_BASE_PRICES:-350.50,420.50,510.50}"
CATALOG_PRICE_STEP_PER_DAY="${CATALOG_PRICE_STEP_PER_DAY:-12.25}"
CATALOG_START_DATE="${CATALOG_START_DATE:-2026-12-01}"
CATALOG_DAYS="${CATALOG_DAYS:-7}"
EXCHANGE_INITIAL_RATE="${EXCHANGE_INITIAL_RATE:-5.50}"
EXCHANGE_TICK_S="${EXCHANGE_TICK_S:-10}"
EXCHANGE_MAX_STEP_PCT="${EXCHANGE_MAX_STEP_PCT:-0.3}"
EXCHANGE_MIN="${EXCHANGE_MIN:-5.00}"
EXCHANGE_MAX="${EXCHANGE_MAX:-6.00}"
SELL_MIN_MS="${SELL_MIN_MS:-300}"
SELL_MAX_MS="${SELL_MAX_MS:-900}"
FLIGHT="IMD200"
DAY="2026-12-05"
TOTAL_DEADLINE_MS=$((TOTAL_DEADLINE_SEC * 1000))
ACTIVE_PROJECT=""
ACTIVE_BUILD_CONTEXT=""
ACTIVE_RUN_DIR=""
BASELINE_WORKTREE="$TMP_ROOT/baseline"
FAULT_TOLERANT_WORKTREE="$TMP_ROOT/fault-tolerant"
BASELINE_PROJECT="imdtravel-p3-${RUN_ID}-baseline"
FAULT_TOLERANT_PROJECT="imdtravel-p3-${RUN_ID}-fault-tolerant"

# Probabilidades diferentes de 1 permitem que algumas compras avancem até /bonus.
# O relatório precisa confirmar que cada falha disparou várias vezes.
FAULT_FLIGHT_P="${FAULT_FLIGHT_P:-0.30}"
FAULT_FLIGHT_TTL_SEC="${FAULT_FLIGHT_TTL_SEC:-3}"
FAULT_SELL_P="${FAULT_SELL_P:-0.30}"
FAULT_SELL_TTL_SEC="${FAULT_SELL_TTL_SEC:-5}"
FAULT_CONVERT_P="${FAULT_CONVERT_P:-0.30}"
FAULT_CONVERT_TTL_SEC="${FAULT_CONVERT_TTL_SEC:-0}"
FAULT_BONUS_P="${FAULT_BONUS_P:-0.30}"
FAULT_BONUS_TTL_SEC="${FAULT_BONUS_TTL_SEC:-10}"
MEASURE_FAULT_FLIGHT_P="$FAULT_FLIGHT_P"
MEASURE_FAULT_FLIGHT_TTL_SEC="$FAULT_FLIGHT_TTL_SEC"
MEASURE_FAULT_SELL_P="$FAULT_SELL_P"
MEASURE_FAULT_SELL_TTL_SEC="$FAULT_SELL_TTL_SEC"
MEASURE_FAULT_CONVERT_P="$FAULT_CONVERT_P"
MEASURE_FAULT_CONVERT_TTL_SEC="$FAULT_CONVERT_TTL_SEC"
MEASURE_FAULT_BONUS_P="$FAULT_BONUS_P"
MEASURE_FAULT_BONUS_TTL_SEC="$FAULT_BONUS_TTL_SEC"

require_command() {
    command -v "$1" >/dev/null 2>&1 || {
        echo "Erro: comando obrigatório não encontrado: $1" >&2
        exit 2
    }
}

validate_positive_integer() {
    local name="$1"
    local value="$2"
    case "$value" in
        ''|*[!0-9]*|0)
            echo "Erro: $name deve ser um inteiro positivo; recebido: '$value'" >&2
            exit 2
            ;;
    esac
}

validate_nonnegative_integer() {
    local name="$1"
    local value="$2"
    case "$value" in
        ''|*[!0-9]*)
            echo "Erro: $name deve ser um inteiro não negativo; recebido: '$value'" >&2
            exit 2
            ;;
    esac
}

validate_probability() {
    local name="$1"
    local value="$2"
    python3 - "$name" "$value" <<'PY'
import sys

name, raw = sys.argv[1:]
try:
    value = float(raw)
except ValueError:
    raise SystemExit(f"Erro: {name} deve estar entre 0 e 1; recebido: {raw!r}")
if not 0 < value <= 1:
    raise SystemExit(f"Erro: {name} deve estar entre 0 e 1; recebido: {raw!r}")
PY
}

compose() {
    docker compose \
        --project-name "$ACTIVE_PROJECT" \
        --file "$ROOT/docker-compose.yml" \
        --file "$SCRIPT_DIR/compose.parte3.override.yml" \
        "$@"
}

path_for_docker() {
    if command -v cygpath >/dev/null 2>&1; then
        cygpath -m "$1"
    else
        printf '%s\n' "$1"
    fi
}

save_logs() {
    local since="${1:-}"
    local output="${2:-$ACTIVE_RUN_DIR/logs.jsonl}"
    if [ -n "$since" ]; then
        compose logs --no-color --no-log-prefix --since "$since" >"$output" 2>&1 || {
            echo "Aviso: não foi possível coletar logs desde $since" >&2
        }
    else
        compose logs --no-color --no-log-prefix >"$output" 2>&1 || {
            echo "Aviso: não foi possível coletar os logs completos" >&2
        }
    fi
}

cleanup() {
    local exit_code=$?
    trap - EXIT INT TERM

    if [ -n "$ACTIVE_PROJECT" ]; then
        if [ -n "$ACTIVE_RUN_DIR" ] && [ -d "$ACTIVE_RUN_DIR" ]; then
            save_logs "" "$ACTIVE_RUN_DIR/logs-final.jsonl"
        fi
        if ! compose down --volumes --remove-orphans; then
            echo "Aviso: falha ao remover o Compose isolado $ACTIVE_PROJECT" >&2
        fi
    fi

    if [ -d "$BASELINE_WORKTREE" ]; then
        git -C "$ROOT" worktree remove --force "$BASELINE_WORKTREE" || {
            echo "Aviso: falha ao remover worktree temporária $BASELINE_WORKTREE" >&2
        }
    fi
    if [ -d "$FAULT_TOLERANT_WORKTREE" ]; then
        git -C "$ROOT" worktree remove --force "$FAULT_TOLERANT_WORKTREE" || {
            echo "Aviso: falha ao remover worktree temporária $FAULT_TOLERANT_WORKTREE" >&2
        }
    fi
    if [ -d "$TMP_ROOT" ]; then
        rm -rf "$TMP_ROOT"
    fi
    exit "$exit_code"
}

trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

for dependency in git docker curl python3 tee; do
    require_command "$dependency"
done

validate_positive_integer PURCHASES "$PURCHASES"
validate_positive_integer CONCURRENCY "$CONCURRENCY"
validate_positive_integer REQUEST_TIMEOUT_SEC "$REQUEST_TIMEOUT_SEC"
validate_positive_integer BONUS_WAIT_SEC "$BONUS_WAIT_SEC"
validate_positive_integer TOTAL_DEADLINE_SEC "$TOTAL_DEADLINE_SEC"
validate_positive_integer CATALOG_SEATS "$CATALOG_SEATS"
validate_positive_integer IMDTRAVEL_HOST_PORT "$IMDTRAVEL_HOST_PORT"
if [ "$PURCHASES" -lt 100 ]; then
    echo "Erro: a Parte 3 exige pelo menos 100 compras por versão." >&2
    exit 2
fi
if [ "$CONCURRENCY" -lt 2 ]; then
    echo "Erro: CONCURRENCY deve ser pelo menos 2." >&2
    exit 2
fi
if [ "$CATALOG_SEATS" -lt "$PURCHASES" ]; then
    echo "Erro: CATALOG_SEATS deve ser >= PURCHASES para evitar esgotar o catálogo." >&2
    exit 2
fi
validate_probability FAULT_FLIGHT_P "$FAULT_FLIGHT_P"
validate_probability FAULT_SELL_P "$FAULT_SELL_P"
validate_probability FAULT_CONVERT_P "$FAULT_CONVERT_P"
validate_probability FAULT_BONUS_P "$FAULT_BONUS_P"
validate_nonnegative_integer FAULT_FLIGHT_TTL_SEC "$FAULT_FLIGHT_TTL_SEC"
validate_nonnegative_integer FAULT_SELL_TTL_SEC "$FAULT_SELL_TTL_SEC"
validate_nonnegative_integer FAULT_CONVERT_TTL_SEC "$FAULT_CONVERT_TTL_SEC"
validate_nonnegative_integer FAULT_BONUS_TTL_SEC "$FAULT_BONUS_TTL_SEC"

git -C "$ROOT" rev-parse --verify "${BASELINE_REF}^{commit}" >/dev/null
git -C "$ROOT" rev-parse --verify "${FAULT_TOLERANT_REF}^{commit}" >/dev/null
mkdir -p "$RESULT_ROOT"

export IMAGE_TAG=parte2
export IMDTRAVEL_HOST_PORT
export CATALOG_SEATS CATALOG_FLIGHTS CATALOG_BASE_PRICES
export CATALOG_PRICE_STEP_PER_DAY CATALOG_START_DATE CATALOG_DAYS
export EXCHANGE_INITIAL_RATE EXCHANGE_TICK_S EXCHANGE_MAX_STEP_PCT EXCHANGE_MIN EXCHANGE_MAX
export SELL_MIN_MS SELL_MAX_MS
export FAULT_FLIGHT_P FAULT_FLIGHT_TTL_SEC
export FAULT_SELL_P FAULT_SELL_TTL_SEC
export FAULT_CONVERT_P FAULT_CONVERT_TTL_SEC
export FAULT_BONUS_P FAULT_BONUS_TTL_SEC

exec > >(tee -a "$RESULT_ROOT/execucao.log") 2>&1

cat >"$RESULT_ROOT/parametros.txt" <<EOF
Run ID: $RUN_ID
Baseline ref: $BASELINE_REF
Fault-tolerant ref: $FAULT_TOLERANT_REF
IMAGE_TAG: $IMAGE_TAG
Compras por versão: $PURCHASES
Concorrência (lotes): $CONCURRENCY
Timeout do cliente: ${REQUEST_TIMEOUT_SEC}s
Prazo total avaliado: ${TOTAL_DEADLINE_SEC}s
CATALOG_SEATS: $CATALOG_SEATS
Catálogo: $CATALOG_FLIGHTS
Preços base: $CATALOG_BASE_PRICES
Data inicial/dias: $CATALOG_START_DATE / $CATALOG_DAYS
Preço de venda (ms): $SELL_MIN_MS-$SELL_MAX_MS
Exchange inicial/tick/faixa: $EXCHANGE_INITIAL_RATE / ${EXCHANGE_TICK_S}s / [$EXCHANGE_MIN,$EXCHANGE_MAX]
Data de compra: $DAY
FAULT_FLIGHT_P=$MEASURE_FAULT_FLIGHT_P FAULT_FLIGHT_TTL_SEC=$MEASURE_FAULT_FLIGHT_TTL_SEC
FAULT_SELL_P=$MEASURE_FAULT_SELL_P FAULT_SELL_TTL_SEC=$MEASURE_FAULT_SELL_TTL_SEC
FAULT_CONVERT_P=$MEASURE_FAULT_CONVERT_P FAULT_CONVERT_TTL_SEC=$MEASURE_FAULT_CONVERT_TTL_SEC
FAULT_BONUS_P=$MEASURE_FAULT_BONUS_P FAULT_BONUS_TTL_SEC=$MEASURE_FAULT_BONUS_TTL_SEC
Máquina: $(uname -a)
Docker: $(docker version --format '{{.Client.Version}} / {{.Server.Version}}' 2>&1)
EOF

git -C "$ROOT" worktree add --detach "$BASELINE_WORKTREE" "$BASELINE_REF"
git -C "$ROOT" worktree add --detach "$FAULT_TOLERANT_WORKTREE" "$FAULT_TOLERANT_REF"

run_one_purchase() {
    local id="$1"
    local cid="bench-${RUN_ID}-${VERSION}-${id}"
    local body="$ACTIVE_RUN_DIR/respostas/compra-${id}.json"
    local meta="$ACTIVE_RUN_DIR/respostas/meta-${id}.txt"
    local request_file="$ACTIVE_RUN_DIR/requisicoes/request-${id}.tsv"
    local curl_exit
    local curl_meta
    local http_status
    local elapsed

    if curl --silent --show-error --max-time "$REQUEST_TIMEOUT_SEC" \
        --output "$body" --write-out '%{http_code}\t%{time_total}' \
        --request POST "$IMDTRAVEL_URL/buyTicket" \
        --header 'Content-Type: application/json' \
        --header "X-Correlation-Id: $cid" \
        --data "{\"flight\":\"$FLIGHT\",\"day\":\"$DAY\",\"user\":\"$BENCH_USER\"}" \
        >"$meta" 2>"$ACTIVE_RUN_DIR/respostas/curl-${id}.err"; then
        curl_exit=0
    else
        curl_exit=$?
    fi

    curl_meta="$(cat "$meta")"
    http_status="$(printf '%s' "$curl_meta" | cut -f1)"
    elapsed="$(printf '%s' "$curl_meta" | cut -f2)"
    if [ -z "$http_status" ]; then
        http_status="000"
    fi
    if ! [[ "$elapsed" =~ ^[0-9]+([.][0-9]+)?$ ]]; then
        elapsed="0"
    fi

    printf '%s\t%s\t%s\t%s\t%s\t%s\n' \
        "$id" "$cid" "$BENCH_USER" "$http_status" "$curl_exit" "$elapsed" \
        >"$request_file"
}

run_version() {
    local version="$1"
    local ref="$2"
    local worktree="$3"
    local project="$4"
    local id
    local start
    local end
    local batch_number=1
    local batch_total=$(((PURCHASES + CONCURRENCY - 1) / CONCURRENCY))
    local batch_start
    local warm_code
    local sales_count
    local bonus_count
    local bonus_waited=0
    local sales_file
    local points_file
    local inventory_file
    local seats_after
    local build_context
    local fault_env_file
    local -a pids=()

    VERSION="$version"
    ACTIVE_PROJECT="$project"
    ACTIVE_RUN_DIR="$RESULT_ROOT/$version"
    mkdir -p "$ACTIVE_RUN_DIR/respostas" "$ACTIVE_RUN_DIR/requisicoes"
    ACTIVE_BUILD_CONTEXT="$(path_for_docker "$worktree/IMDTravel")"
    export IMDTRAVEL_BUILD_CONTEXT="$ACTIVE_BUILD_CONTEXT"
    build_context="$ACTIVE_BUILD_CONTEXT"
    IMDTRAVEL_URL="http://127.0.0.1:$IMDTRAVEL_HOST_PORT"
    BENCH_USER="parte3-${RUN_ID}-${version}"

    echo
    echo "=== Executando $version ($ref) ==="
    echo "Build do IMDTravel: $build_context"

    # Primeiro sobe tudo sem falhas para aquecer os caches usando uma compra real.
    export FAULT_FLIGHT_P=0 FAULT_FLIGHT_TTL_SEC=0
    export FAULT_SELL_P=0 FAULT_SELL_TTL_SEC=0
    export FAULT_CONVERT_P=0 FAULT_CONVERT_TTL_SEC=0
    export FAULT_BONUS_P=0 FAULT_BONUS_TTL_SEC=0
    compose up --detach --build --wait

    warm_code="$(curl --silent --show-error --max-time "$REQUEST_TIMEOUT_SEC" \
        --output "$ACTIVE_RUN_DIR/aquecimento.json" --write-out '%{http_code}' \
        --request POST "$IMDTRAVEL_URL/buyTicket" \
        --header 'Content-Type: application/json' \
        --header "X-Correlation-Id: warm-${RUN_ID}-${version}" \
        --data "{\"flight\":\"$FLIGHT\",\"day\":\"$DAY\",\"user\":\"aquecimento-${RUN_ID}-${version}\"}")"
    if [ "$warm_code" != "201" ]; then
        echo "Erro: aquecimento de $version retornou HTTP $warm_code; veja $ACTIVE_RUN_DIR/aquecimento.json" >&2
        return 1
    fi

    # Limpa somente vendas/outbox do aquecimento; os caches permanecem no volume.
    compose exec --no-TTY imdtravel sh -c 'rm -f /data/sales.jsonl /data/bonus-outbox.jsonl'

    # Recriar as dependências restaura estoque e pontos. Reiniciar o app limpa o
    # estado em memória e suas conexões DNS, preservando o volume com os caches.
    export FAULT_FLIGHT_P="$MEASURE_FAULT_FLIGHT_P"
    export FAULT_FLIGHT_TTL_SEC="$MEASURE_FAULT_FLIGHT_TTL_SEC"
    export FAULT_SELL_P="$MEASURE_FAULT_SELL_P"
    export FAULT_SELL_TTL_SEC="$MEASURE_FAULT_SELL_TTL_SEC"
    export FAULT_CONVERT_P="$MEASURE_FAULT_CONVERT_P"
    export FAULT_CONVERT_TTL_SEC="$MEASURE_FAULT_CONVERT_TTL_SEC"
    export FAULT_BONUS_P="$MEASURE_FAULT_BONUS_P"
    export FAULT_BONUS_TTL_SEC="$MEASURE_FAULT_BONUS_TTL_SEC"
    compose up --detach --force-recreate --wait airlineshub exchange fidelity
    compose restart imdtravel
    compose up --detach --no-deps --wait imdtravel

    sales_file="$ACTIVE_RUN_DIR/sales-inicial.json"
    curl --fail --silent --show-error "$IMDTRAVEL_URL/sales" >"$sales_file"
    sales_count="$(python3 "$SCRIPT_DIR/resumir.py" count-sales --sales "$sales_file")"
    if [ "$sales_count" -ne 0 ]; then
        echo "Erro: /sales não está vazio antes da medição de $version." >&2
        return 1
    fi

    fault_env_file="$ACTIVE_RUN_DIR/fault-vars.txt"
    {
        compose exec --no-TTY airlineshub printenv FAULT_FLIGHT_P FAULT_FLIGHT_TTL_SEC FAULT_SELL_P FAULT_SELL_TTL_SEC
        compose exec --no-TTY exchange printenv FAULT_CONVERT_P FAULT_CONVERT_TTL_SEC
        compose exec --no-TTY fidelity printenv FAULT_BONUS_P FAULT_BONUS_TTL_SEC
    } >"$fault_env_file"

    date -u +%Y-%m-%dT%H:%M:%SZ >"$ACTIVE_RUN_DIR/inicio-medicao.txt"
    start="$(cat "$ACTIVE_RUN_DIR/inicio-medicao.txt")"
    echo "Tentativas: $PURCHASES; concorrência: $CONCURRENCY; falhas ativas nos três serviços."

    id=1
    while [ "$id" -le "$PURCHASES" ]; do
        local batch_end=$((id + CONCURRENCY - 1))
        batch_start="$(date +%s)"
        pids=()
        if [ "$batch_end" -gt "$PURCHASES" ]; then
            batch_end="$PURCHASES"
        fi
        while [ "$id" -le "$batch_end" ]; do
            run_one_purchase "$id" &
            pids+=("$!")
            id=$((id + 1))
        done
        # Espera apenas pelas compras; um wait sem PID também esperaria o tee.
        for pid in "${pids[@]}"; do
            wait "$pid"
        done
        echo "Lote $batch_number/$batch_total concluído em $(( $(date +%s) - batch_start )) s."
        batch_number=$((batch_number + 1))
    done

    printf 'id\tcid\tuser\thttp_status\tcurl_exit\tresponse_seconds\n' \
        >"$ACTIVE_RUN_DIR/requisicoes.tsv"
    id=1
    while [ "$id" -le "$PURCHASES" ]; do
        cat "$ACTIVE_RUN_DIR/requisicoes/request-${id}.tsv" >>"$ACTIVE_RUN_DIR/requisicoes.tsv"
        id=$((id + 1))
    done

    # Recolhe pontos antes de ler estoque; a leitura de /flight também pode sofrer
    # a falha de Tempo e fica fora da carga medida.
    sales_file="$ACTIVE_RUN_DIR/sales.json"
    curl --fail --silent --show-error "$IMDTRAVEL_URL/sales" >"$sales_file"
    sales_count="$(python3 "$SCRIPT_DIR/resumir.py" count-sales --sales "$sales_file" --user "$BENCH_USER")"

    points_file="$ACTIVE_RUN_DIR/points.json"
    while [ "$bonus_waited" -lt "$BONUS_WAIT_SEC" ]; do
        if compose exec --no-TTY imdtravel curl --silent --show-error --max-time 5 \
            "http://fidelity:8080/points?user=$BENCH_USER" >"$points_file"; then
            if ! bonus_count="$(python3 "$SCRIPT_DIR/resumir.py" count-points --points "$points_file")"; then
                echo "Erro: resposta inválida de /points para $version." >&2
                return 1
            fi
            if [ "$bonus_count" -ge "$sales_count" ]; then
                break
            fi
        else
            bonus_count=0
        fi
        sleep 1
        bonus_waited=$((bonus_waited + 1))
    done
    if [ ! -s "$points_file" ]; then
        echo "Erro: não foi possível coletar /points para $version." >&2
        return 1
    fi

    inventory_file="$ACTIVE_RUN_DIR/inventory.json"
    if compose exec --no-TTY imdtravel curl --silent --show-error --max-time 30 \
        --header "X-Correlation-Id: bench-${RUN_ID}-${version}-inventory" \
        "http://airlineshub:8080/flight?flight=$FLIGHT&day=$DAY" >"$inventory_file"; then
        seats_after="$(python3 "$SCRIPT_DIR/resumir.py" read-seats --inventory "$inventory_file")"
    else
        seats_after=""
    fi
    if ! [[ "$seats_after" =~ ^[0-9]+$ ]]; then
        echo "Aviso: não foi possível obter seatsAvailable para $version." >&2
        seats_after="null"
    fi

    end="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    printf '%s\n' "$end" >"$ACTIVE_RUN_DIR/fim-medicao.txt"
    save_logs "$start" "$ACTIVE_RUN_DIR/logs.jsonl"
    if grep -F "bench-${RUN_ID}-${version}-" "$ACTIVE_RUN_DIR/logs.jsonl" \
        >"$ACTIVE_RUN_DIR/logs-correlacionados.txt"; then
        :
    else
        printf 'Nenhuma linha de log com os X-Correlation-Id da carga foi encontrada.\n' \
            >"$ACTIVE_RUN_DIR/logs-correlacionados.txt"
    fi

    printf '%s\n' "$seats_after" >"$ACTIVE_RUN_DIR/assentos-finais.txt"
    python3 "$SCRIPT_DIR/resumir.py" summarize \
        --requests "$ACTIVE_RUN_DIR/requisicoes.tsv" \
        --sales "$sales_file" \
        --points "$points_file" \
        --logs "$ACTIVE_RUN_DIR/logs.jsonl" \
        --user "$BENCH_USER" \
        --seats-before "$CATALOG_SEATS" \
        --seats-after "$seats_after" \
        --deadline-ms "$TOTAL_DEADLINE_MS" \
        --min-rate "$EXCHANGE_MIN" \
        --max-rate "$EXCHANGE_MAX" \
        --output "$ACTIVE_RUN_DIR/resumo.json" \
        --csv "$ACTIVE_RUN_DIR/compras.csv" \
        --text "$ACTIVE_RUN_DIR/resumo.txt"
    cat "$ACTIVE_RUN_DIR/resumo.txt"

    # O projeto e seu volume são exclusivos desta rodada e removidos antes da
    # próxima versão; os resultados ficam persistidos em evidencias/resultados.
    compose down --volumes --remove-orphans
    ACTIVE_PROJECT=""
    ACTIVE_BUILD_CONTEXT=""
    ACTIVE_RUN_DIR=""
}

run_version baseline "$BASELINE_REF" "$BASELINE_WORKTREE" "$BASELINE_PROJECT"
run_version fault-tolerant "$FAULT_TOLERANT_REF" "$FAULT_TOLERANT_WORKTREE" "$FAULT_TOLERANT_PROJECT"

python3 "$SCRIPT_DIR/resumir.py" compare \
    --baseline "$RESULT_ROOT/baseline/resumo.json" \
    --fault-tolerant "$RESULT_ROOT/fault-tolerant/resumo.json" \
    --output "$RESULT_ROOT/comparacao.csv" \
    --text "$RESULT_ROOT/comparacao.txt"

echo
echo "=== Comparação BASELINE x FAULT-TOLERANT ==="
cat "$RESULT_ROOT/comparacao.txt"
echo
echo "Resultados persistidos em: $RESULT_ROOT"
