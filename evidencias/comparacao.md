# Comparacao Parte 3: `BASELINE` vs `FAULT-TOLERANT`

- **BASELINE:** tag `BASELINE` (`3b9830c`), em `2026-12-13T22:26:58Z`
- **FAULT-TOLERANT:** tag `FAULT-TOLERANT` (`d479deb`), em `2026-12-13T22:28:58Z`
- **Maquina:** Linux 6.6.87.2-microsoft-standard-WSL2 (x86_64) | 12 cores, RAM 7.6 GB | Docker version 28.5.2, build ecc6942
- **Carga:** 120 compras, concorrencia = 4 workers, cadencia = 1.8 s/onda, prazo = 5000 ms
- **Falhas simultaneas:** `flight` (0.17, 5s), `convert` (0.1, 3s), `sell` (0.03, 6s), `bonus` (0.12, 5s)

## Comparacao

| Medida | BASELINE | FAULT-TOLERANT |
|---|---|---|
| Compras tentadas | 120 | 120 |
| Compras concluidas (201) | 51 | 63 (2 normais, 61 degradadas) |
| Respostas por codigo | `201`: 51, `400`: 9, `500`: 60 | `200`: 13, `201`: 63, `503`: 44 |
| Tempo de resposta: medio / p95 / maximo | 2596.6 / 5906 / 11105 ms | 670.1 / 1719 / 1735 ms |
| Compras que passaram do prazo (> 5000 ms) | 40 | 0 |
| Vendas com valor invalido em `/sales` | 11 | 0 |
| Assentos consumidos sem venda registrada | 59 (110 vs 51) | 13 (76 vs 63) |
| Bonus devidos x bonus creditados | 110 (assentos) / 51 (vendas) x 52 | 63 (vendas) x 63 |

## Falhas observadas nos logs

| Falha | BASELINE | FAULT-TOLERANT |
|---|---|---|
| tempo | 43 | 24 |
| resposta | 48 | 15 |
| omissao | 12 | 13 |
| crash | 6 | 13 |

## Acoes dos mecanismos (`FAULT-TOLERANT`)

- `flight_cache`: 62
- `flight_shed`: 18
- `exchange_invalid`: 15
- `exchange_cache`: 63
- `exchange_shed`: 0
- `sell_unknown`: 13
- `sell_shed`: 26
- `bonus_enqueued`: 51
- `bonus_delivered`: 51
- `bonus_retry_later`: 11
- `cb_open_blocks`: 167

## Degradacoes declaradas (`FAULT-TOLERANT`)

- `bonus-deferred`: 51
- `exchange-rate-cache`: 55
- `flight-price-cache`: 51
- `sell-outcome-unknown`: 13
